package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;

/**
 * Two threads per round. One migrates into a new schema as a user that may not create schemas, so Flyway's schema
 * creation fails and it retries with one-second sleeps. The other interrupts it after 1.5 s, as an application
 * shutdown or a deployment timeout would. The migration must stop within 2 s of the interrupt, or at least leave
 * the interrupt flag set so the caller can tell.
 */
class InterruptedMigrateProbeTest {
    static final AtomicInteger slots = new AtomicInteger(), rounds = new AtomicInteger();
    static final Map<String, AtomicInteger> outcomes = new ConcurrentHashMap<>();
    static volatile Thread migrating;
    static volatile CountDownLatch started;

    @BeforeEachInvocation
    void newRound() {
        started = new CountDownLatch(1);
        migrating = null;
        interruptedAt = 0;
    }

    @AsyncTest(threads = 2, invocations = 5, timeoutMs = 300_000, useVirtualThreads = false)
    void interruptAMigrationThatRetries() throws Exception {
        int slot = slots.getAndIncrement();
        if (slot % 2 == 0) {
            String url = "jdbc:h2:mem:interrupted" + slot;
            // the admin connection keeps the in-memory database alive for the round
            try (Connection admin = DriverManager.getConnection(url, "sa", ""); Statement s = admin.createStatement()) {
                s.execute("create user lim password 'lim'");
                migrating = Thread.currentThread();
                started.countDown();
                try {
                    Flyway.configure().dataSource(url, "lim", "lim").schemas("NEW_SCHEMA").load().migrate();
                } catch (Exception expected) {
                    // schema creation is not allowed for this user; how soon and how it ends is the point
                }
                long end = System.nanoTime();
                boolean flag = Thread.interrupted();
                long at = InterruptedMigrateProbeTest.interruptedAt;
                long afterInterrupt = (end - at) / 1_000_000;
                String outcome = at == 0 ? "ended before the interrupt"
                        : (afterInterrupt <= 2_000 ? "stopped within 2 s" : "ran on " + (afterInterrupt / 1000) + " s") + ", interrupt flag " + flag;
                outcomes.computeIfAbsent(outcome, k -> new AtomicInteger()).incrementAndGet();
                rounds.incrementAndGet();
            }
        } else {
            started.await();
            Thread.sleep(1_500);
            interruptedAt = System.nanoTime();
            migrating.interrupt();
        }
    }

    static volatile long interruptedAt;

    @AfterAll
    static void everyInterruptedMigrationStoppedAndSaidSo() {
        int right = outcomes.getOrDefault("stopped within 2 s, interrupt flag true", new AtomicInteger()).get();
        System.out.println("RESULT rounds=" + rounds + " " + outcomes);
        assertEquals(rounds.get(), right, "interrupted migrations that ran on or lost the interrupt");
    }
}
