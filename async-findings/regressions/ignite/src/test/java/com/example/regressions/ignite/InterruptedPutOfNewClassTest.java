package com.example.regressions.ignite;

// caught-by #2014: INVARIANT

import com.example.regressions.usefulness.Usefulness;
import org.apache.ignite.Ignite;
import org.apache.ignite.IgniteCache;
import org.apache.ignite.cache.CacheAtomicityMode;
import org.apache.ignite.configuration.CacheConfiguration;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.Externalizable;
import java.io.IOException;
import java.io.ObjectInput;
import java.io.ObjectOutput;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;

import static com.example.regressions.ignite.Runs.causeChain;
import static com.example.regressions.ignite.Runs.config;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Apache Ignite 2.18.0: a {@code put} to an ATOMIC cache from an interrupted thread, with a value of
 * an {@code Externalizable} class the node has not registered yet, fails the wait for the class
 * registration, and {@code BPlusTree.invoke} reports that as {@code CorruptedTreeException: B+Tree is
 * corrupted}, a {@code CRITICAL_ERROR} that makes the default {@code StopNodeOrHaltFailureHandler}
 * stop the node or halt the JVM (async-findings report 141, #2014; known upstream as IGNITE-29241,
 * In Progress, reproduced there on 2.18.0). The report saw it on every interrupted first put of such
 * a class, and on a repeat of it.
 *
 * <p>One server node, persistence off, with a failure handler that records each call instead of
 * halting the JVM ({@link Node}). Each round two workers share one key: the canceller interrupts the
 * task, as {@code ExecutorService.shutdownNow} would, and the task, once it sees its interrupt, puts
 * an {@code Externalizable} value. The invariant: an interrupted put may fail, but it never calls the
 * failure handler, since that call takes the node down. The twin registers its value class first
 * with one put on a thread nobody interrupts, the workaround IGNITE-29241 names, then runs the same
 * interrupted puts and asserts that each one stored its value and that the handler was never called.
 */
class InterruptedPutOfNewClassTest {

    private static final int ROUNDS = 5;

    /** A value class no put has registered with the node yet. */
    public static class Order implements Externalizable {
        private int id;

        public Order() { /* for Externalizable */ }

        Order(int id) {
            this.id = id;
        }

        int id() {
            return id;
        }

        @Override
        public void writeExternal(ObjectOutput out) throws IOException {
            out.writeInt(id);
        }

        @Override
        public void readExternal(ObjectInput in) throws IOException {
            id = in.readInt();
        }
    }

    /** The same shape as {@link Order}, unrelated to it, for the twin to register first. */
    public static class Invoice implements Externalizable {
        private int id;

        public Invoice() { /* for Externalizable */ }

        Invoice(int id) {
            this.id = id;
        }

        int id() {
            return id;
        }

        @Override
        public void writeExternal(ObjectOutput out) throws IOException {
            out.writeInt(id);
        }

        @Override
        public void readExternal(ObjectInput in) throws IOException {
            id = in.readInt();
        }
    }

    /** One round's task thread. */
    private static final class Round {
        volatile Thread task;
    }

    private static int storedId(Object value) {
        if (value instanceof Order order) {
            return order.id();
        }
        if (value instanceof Invoice invoice) {
            return invoice.id();
        }
        return Integer.MIN_VALUE;
    }

    private static void run(boolean registerFirst) throws Throwable {
        IntFunction<Object> value = registerFirst ? Invoice::new : Order::new;
        String type = registerFirst ? "Invoice" : "Order";
        try (Ignite node = Node.start(registerFirst ? "registered" : "unregistered")) {
            IgniteCache<Integer, Object> cache = node.getOrCreateCache(new CacheConfiguration<Integer, Object>("orders")
                    .setAtomicityMode(CacheAtomicityMode.ATOMIC));
            int failuresBefore = Node.FAILURES.size();
            if (registerFirst) {
                cache.put(-1, value.apply(-1)); // registers the class on a thread nobody interrupts
            }
            AtomicInteger bodies = new AtomicInteger();
            AtomicInteger stored = new AtomicInteger();
            Map<Integer, Round> rounds = new ConcurrentHashMap<>();
            Usefulness.run(config(2, ROUNDS).build(), () -> {
                int body = bodies.getAndIncrement();
                int index = body / 2;
                boolean task = body % 2 == 0;
                Round round = rounds.computeIfAbsent(index, i -> new Round());
                if (task) {
                    round.task = Thread.currentThread();
                }
                Usefulness.meet(); // the task is known
                if (!task) {
                    round.task.interrupt();
                    return;
                }
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
                while (!Thread.currentThread().isInterrupted()) {
                    if (System.nanoTime() > deadline) {
                        throw new AssertionError("the task was never interrupted in round " + index);
                    }
                    Thread.onSpinWait();
                }
                int before = Node.FAILURES.size();
                String outcome;
                try {
                    cache.put(index, value.apply(index));
                    outcome = "returned";
                } catch (RuntimeException e) {
                    outcome = "threw " + e;
                }
                Thread.interrupted(); // this worker goes on to the next round
                rounds.remove(index);
                List<String> calls = Node.FAILURES.subList(before, Node.FAILURES.size());
                if (!calls.isEmpty()) {
                    throw new AssertionError("an interrupted put of a new " + type + " (it " + outcome
                            + ") called the failure handler, which by default stops the node or halts the JVM, in round "
                            + index + ": " + calls);
                }
                if (registerFirst) {
                    if (!outcome.equals("returned") || storedId(cache.get(index)) != index) {
                        throw new AssertionError("the interrupted put of a registered " + type + " " + outcome
                                + " and stored " + cache.get(index) + " in round " + index);
                    }
                    stored.incrementAndGet();
                }
            });
            if (registerFirst && stored.get() != ROUNDS) {
                throw new AssertionError(stored.get() + " of " + ROUNDS + " interrupted puts stored their value");
            }
            if (Node.FAILURES.size() != failuresBefore) {
                throw new AssertionError("the failure handler was called outside the rounds: "
                        + Node.FAILURES.subList(failuresBefore, Node.FAILURES.size()));
            }
        }
    }

    @Test
    @Tag("async-finding-2014")
    void anInterruptedPutOfANewExternalizableClassIsACriticalCorruptedTreeError() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(false));
        String chain = causeChain(thrown);
        assertTrue(chain.contains("an interrupted put of a new Order")
                && chain.contains("called the failure handler")
                && chain.contains("CRITICAL_ERROR: class org.apache.ignite.internal.processors.cache.persistence.tree.CorruptedTreeException: B+Tree is corrupted"), chain);
    }

    @Test
    void anInterruptedPutOfAClassRegisteredFirstStoresItsValue() throws Throwable {
        run(true);
    }
}
