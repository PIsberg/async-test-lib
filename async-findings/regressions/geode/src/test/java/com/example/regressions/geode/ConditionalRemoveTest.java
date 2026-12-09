package com.example.regressions.geode;

// caught-by #2030: INVARIANT

import org.apache.geode.cache.Cache;
import org.apache.geode.cache.CacheFactory;
import org.apache.geode.cache.Region;
import org.apache.geode.cache.RegionShortcut;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.regressions.geode.Runs.causeChain;
import static com.example.regressions.geode.Runs.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Apache Geode 2.0.4 {@code geode-core}: {@code Region.remove(key, value)} on a LOCAL region returns
 * {@code true} to more than one of the threads racing on the same present entry (async-findings report
 * 149, #2030). {@code LocalRegionDataView.destroyExistingEntry} discards the boolean
 * {@code mapDestroy} returns, so a thread that finds the entry already removed reports success. The
 * report saw 998 of 1,000 rounds with more than one {@code true} and 6,370 {@code true} returns for
 * 1,000 removals with 8 threads.
 *
 * <p>The invariant is the {@code ConcurrentMap.remove(key, value)} contract: of the callers removing
 * one present mapping, exactly one is told it removed it, which is what a claim-once work queue or
 * lease relies on. Each round puts one fresh key, then 8 workers call {@code remove(key, "a")} on it
 * at once. The twin makes the same calls under one lock, and every round has exactly one
 * {@code true}.
 *
 * <p>The cache is a loner in this JVM: no locator, {@code mcast-port} 0, statistics sampling, the
 * HTTP service and the JMX manager off, so it opens no port and contacts no other host.
 */
class ConditionalRemoveTest {

    private static final int THREADS = 8;

    private static Cache cache;

    @BeforeAll
    static void start() {
        cache = new CacheFactory()
                .set("mcast-port", "0")
                .set("locators", "")
                .set("log-level", "warn")
                .set("statistic-sampling-enabled", "false")
                .set("enable-time-statistics", "false")
                .set("http-service-port", "0")
                .set("jmx-manager", "false")
                .set("enable-cluster-configuration", "false")
                .set("use-cluster-configuration", "false")
                .create();
    }

    @AfterAll
    static void stop() {
        cache.close();
    }

    /** Runs the rounds and returns how many {@code remove(key, value)} calls returned {@code true}. */
    private static int run(String regionName, boolean locked, int rounds) throws Throwable {
        Region<Integer, String> region = cache.<Integer, String>createRegionFactory(RegionShortcut.LOCAL).create(regionName);
        AtomicInteger bodies = new AtomicInteger();
        AtomicInteger removals = new AtomicInteger();
        Map<Integer, AtomicInteger> told = new ConcurrentHashMap<>();
        Object lock = new Object();
        try {
            AsyncTestRunner.run(config(THREADS, rounds).build(), () -> {
                int body = bodies.getAndIncrement();
                int round = body / THREADS;
                AtomicInteger removed = told.computeIfAbsent(round, key -> {
                    region.put(key, "a");
                    return new AtomicInteger();
                });
                AsyncTestContext.rendezvous();
                boolean result;
                if (locked) {
                    synchronized (lock) {
                        result = region.remove(round, "a");
                    }
                } else {
                    result = region.remove(round, "a");
                }
                if (result) {
                    removed.incrementAndGet();
                    removals.incrementAndGet();
                }
                AsyncTestContext.rendezvous();
                if (body % THREADS == 0) {
                    if (region.containsKey(round)) {
                        throw new AssertionError("round " + round + ": the entry is still present after " + THREADS + " removals");
                    }
                    if (removed.get() != 1) {
                        throw new AssertionError("round " + round + ": remove(key, value) returned true to " + removed.get()
                                + " of " + THREADS + " threads racing on one present entry, which only one of them removed");
                    }
                }
            });
        } finally {
            region.destroyRegion();
        }
        return removals.get();
    }

    @Test
    void racingConditionalRemovesAreAllToldTheyRemovedTheEntry() {
        Throwable thrown = assertThrows(Throwable.class, () -> run("racing", false, 200));
        String chain = causeChain(thrown);
        assertTrue(chain.contains("remove(key, value) returned true to ") && chain.contains("threads racing on one present entry"), chain);
    }

    @Test
    void conditionalRemovesUnderOneLockTellExactlyOneCaller() throws Throwable {
        int rounds = 50;
        assertEquals(rounds, run("locked", true, rounds));
    }
}
