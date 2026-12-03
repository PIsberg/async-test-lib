package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.springframework.integration.jdbc.lock.JdbcLockRegistry;
import se.deversity.asynctest.AsyncTest;

/**
 * Two "nodes", each a JdbcLockRegistry on one H2 database, and two lock keys. Every body takes a
 * lock and checks that nobody else is inside. One body in four first runs the registry's cache cleanup,
 * expireUnusedOlderThan(0), as a scheduled housekeeping job would.
 */
class LockCleanupProbeTest {
    static JdbcLockRegistry first, second;
    static final AtomicInteger[] inside = {new AtomicInteger(), new AtomicInteger()};
    static final AtomicInteger bodies = new AtomicInteger(), acquired = new AtomicInteger(), together = new AtomicInteger(),
            togetherOneNode = new AtomicInteger();
    static final AtomicInteger[] onNode = {new AtomicInteger(), new AtomicInteger(), new AtomicInteger(), new AtomicInteger()};
    static final Map<String, Integer> failures = new ConcurrentHashMap<>();

    @BeforeAll
    static void start() {
        DataSource database = Nodes.database("LockCleanupProbeTest");
        first = Nodes.node(database);
        second = Nodes.node(database);
    }

    @AsyncTest(threads = 8, invocations = 100, detectAll = true, timeoutMs = 180000)
    void oneHolderAtATime() {
        int n = bodies.incrementAndGet();
        int key = n % 2, node = n % 8 < 4 ? 0 : 1;
        JdbcLockRegistry registry = node == 0 ? first : second;
        try {
            Lock lock = registry.obtain("invoice-" + key);
            if (ThreadLocalRandom.current().nextInt(4) == 0) registry.expireUnusedOlderThan(0);   // the periodic cache cleanup
            Thread.yield();
            if (!lock.tryLock(2, TimeUnit.SECONDS)) return;
            try {
                acquired.incrementAndGet();
                if (onNode[node * 2 + key].incrementAndGet() > 1) togetherOneNode.incrementAndGet();
                if (inside[key].incrementAndGet() > 1) together.incrementAndGet();
                Thread.sleep(2);
                inside[key].decrementAndGet();
                onNode[node * 2 + key].decrementAndGet();
            } finally {
                lock.unlock();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            failures.merge(e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).replaceAll("[0-9a-f-]{36}|\\d+", "N").replaceAll("(?s)(.{160}).*", "$1"), 1, Integer::sum);
        }
    }

    @AfterAll
    static void verify() {
        System.out.println("PROBE LockCleanupProbeTest bodies=" + bodies + " acquired=" + acquired + " heldByTwoAtOnce=" + together
                + " ofWhichSameNode=" + togetherOneNode + " failures=" + failures);
        assertEquals(0, together.get(), "two holders of one lock");
    }
}
