package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.springframework.integration.jdbc.lock.JdbcLockRegistry;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;

/**
 * Two "nodes", each a JdbcLockRegistry on one H2 database. In each round one thread holds a lock on the first node,
 * and the other waits for the same key on the second node with tryLock(30 s). The holder interrupts the waiter after
 * 300 ms. Lock.tryLock(long, TimeUnit) says an interrupted wait throws InterruptedException; the waiter must see that,
 * or at least still have its interrupt flag set.
 */
class InterruptedTryLockProbeTest {
    static JdbcLockRegistry first, second;
    static final AtomicInteger slots = new AtomicInteger(), rounds = new AtomicInteger();
    static final Map<String, AtomicInteger> outcomes = new ConcurrentHashMap<>();
    static volatile CountDownLatch held, waited;
    static volatile Thread waiter;

    @BeforeAll
    static void start() {
        DataSource database = Nodes.database("InterruptedTryLockProbeTest");
        first = Nodes.node(database);
        second = Nodes.node(database);
    }

    @BeforeEachInvocation
    void newRound() {
        held = new CountDownLatch(1);
        waited = new CountDownLatch(1);
        waiter = null;
    }

    @AsyncTest(threads = 2, invocations = 20, timeoutMs = 120_000, useVirtualThreads = false)
    void interruptAWaitingTryLock() throws Exception {
        int slot = slots.getAndIncrement();
        String key = "job-" + slot / 2;
        if (slot % 2 == 0) {
            Lock lock = first.obtain(key);
            lock.lock();
            try {
                held.countDown();
                while (waiter == null) Thread.onSpinWait();
                Thread.sleep(300);
                waiter.interrupt();
                waited.await(30, TimeUnit.SECONDS);
            } finally {
                lock.unlock();
            }
        } else {
            held.await();
            waiter = Thread.currentThread();
            String outcome;
            try {
                boolean got = second.obtain(key).tryLock(30, TimeUnit.SECONDS);
                outcome = "returned " + got;
                if (got) second.obtain(key).unlock();
            } catch (InterruptedException e) {
                outcome = "InterruptedException";
            } catch (Exception e) {
                outcome = e.getClass().getSimpleName() + ", interrupt flag " + Thread.currentThread().isInterrupted();
            }
            Thread.interrupted();            // leave the worker clean for the next round
            outcomes.computeIfAbsent(outcome, k -> new AtomicInteger()).incrementAndGet();
            rounds.incrementAndGet();
            waited.countDown();
        }
    }

    @AfterAll
    static void everyInterruptedWaitSaidSo() {
        int right = outcomes.getOrDefault("InterruptedException", new AtomicInteger()).get();
        System.out.println("RESULT rounds=" + rounds + " " + outcomes);
        assertEquals(rounds.get(), right, "interrupted tryLock calls that did not throw InterruptedException");
    }
}
