package com.example.regressions.integrationjdbc;

// caught-by #1901: INVARIANT

import org.h2.jdbcx.JdbcConnectionPool;
import org.junit.jupiter.api.Test;
import org.springframework.integration.jdbc.lock.JdbcLockRegistry;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;

import static com.example.regressions.integrationjdbc.Runs.causeChain;
import static com.example.regressions.integrationjdbc.Runs.config;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spring Integration JDBC 7.2.0 {@code JdbcLockRegistry}: a thread interrupted while it waits in
 * {@code tryLock(30, SECONDS)} for a lock another node holds gets {@code CannotAcquireLockException},
 * whose cause is the {@code InterruptedException}, and its interrupt flag is cleared, where
 * {@code Lock.tryLock} promises {@code InterruptedException} (async-findings report 61, #1901; not
 * reported upstream). The {@code catch (Exception)} in {@code JdbcLock.tryLock(Duration, Duration)}
 * takes the interrupt of its own {@code Thread.sleep} between tries and rethrows it wrapped. The
 * report saw this in 5 of 5 runs.
 *
 * <p>Each round two workers share one key of their own on an embedded H2 database with two
 * registries, two nodes: the holder locks the key on one node, the waiter asks for it on the other,
 * and once the waiter is asleep between tries the holder interrupts it. The invariant: the waiter
 * sees {@code InterruptedException}. The twin waits in {@code lockInterruptibly()}, the same
 * registry's interruptible wait, which in 7.2.0 rethrows the interrupt as
 * {@code InterruptedException}.
 */
class InterruptedTryLockTest {

    private static final int ROUNDS = 10;

    /** One key per round, the waiting thread, and what its wait ended in. */
    private static final class Round {
        final String key;
        volatile Thread waiter;
        volatile boolean waiting;
        volatile String outcome = "never ran";

        Round(int index) {
            key = "invoice-" + index;
        }
    }

    private static void run(boolean interruptibly) throws Throwable {
        JdbcConnectionPool database = Nodes.database("interrupted" + interruptibly);
        try {
            JdbcLockRegistry holderNode = Nodes.node(database);
            JdbcLockRegistry waiterNode = Nodes.node(database);
            String call = interruptibly ? "lockInterruptibly()" : "tryLock(30, SECONDS)";
            AtomicInteger bodies = new AtomicInteger();
            Map<Integer, Round> rounds = new ConcurrentHashMap<>();
            AsyncTestRunner.run(config(2, ROUNDS).build(), () -> {
                int body = bodies.getAndIncrement();
                int index = body / 2;
                boolean holder = body % 2 == 0;
                Round round = rounds.computeIfAbsent(index, Round::new);
                Lock held = null;
                Lock wanted = null;
                if (holder) {
                    held = holderNode.obtain(round.key);
                    if (!held.tryLock()) {
                        throw new AssertionError("the holder could not lock the free key " + round.key);
                    }
                } else {
                    round.waiter = Thread.currentThread();
                    wanted = waiterNode.obtain(round.key);
                }
                AsyncTestContext.rendezvous(); // the other node holds the key
                if (holder) {
                    // Interrupt only once the waiter sleeps between tries, past the entry checks of
                    // ReentrantLock that would throw InterruptedException themselves.
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                    while (!(round.waiting && round.waiter.getState() == Thread.State.TIMED_WAITING)) {
                        if (System.nanoTime() > deadline) {
                            throw new AssertionError("the waiter never started waiting in round " + index);
                        }
                        Thread.onSpinWait();
                    }
                    round.waiter.interrupt();
                } else {
                    round.waiting = true;
                    try {
                        if (interruptibly) {
                            wanted.lockInterruptibly();
                            wanted.unlock();
                            round.outcome = "returned";
                        } else {
                            boolean got = wanted.tryLock(30, TimeUnit.SECONDS);
                            if (got) {
                                wanted.unlock();
                            }
                            round.outcome = "returned " + got;
                        }
                    } catch (InterruptedException expected) {
                        round.outcome = "InterruptedException";
                    } catch (RuntimeException e) {
                        round.outcome = "threw " + e.getClass().getName() + " (cause " + e.getCause()
                                + ") with the interrupt flag " + (Thread.currentThread().isInterrupted() ? "set" : "cleared");
                    }
                    Thread.interrupted(); // this worker goes on to the next round
                }
                AsyncTestContext.rendezvous(); // the wait has ended
                if (holder) {
                    held.unlock();
                } else {
                    rounds.remove(index);
                    if (!round.outcome.equals("InterruptedException")) {
                        throw new AssertionError("an interrupted " + call + " on lock " + round.key
                                + ", which another node held, " + round.outcome + " in round " + index
                                + ", expected InterruptedException");
                    }
                }
            });
        } finally {
            database.dispose();
        }
    }

    @Test
    void anInterruptedTimedTryLockThrowsCannotAcquireLockExceptionAndClearsTheFlag() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(false));
        String chain = causeChain(thrown);
        assertTrue(chain.contains("threw org.springframework.dao.CannotAcquireLockException (cause java.lang.InterruptedException")
                && chain.contains("with the interrupt flag cleared"), chain);
    }

    @Test
    void anInterruptedLockInterruptiblyThrowsInterruptedException() throws Throwable {
        run(true);
    }
}
