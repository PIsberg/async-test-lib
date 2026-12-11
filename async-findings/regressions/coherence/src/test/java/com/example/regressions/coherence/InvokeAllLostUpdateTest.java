package com.example.regressions.coherence;

// caught-by #1994: INVARIANT

import com.example.regressions.usefulness.Usefulness;
import com.tangosol.net.CacheFactory;
import com.tangosol.net.NamedCache;
import com.tangosol.util.filter.AlwaysFilter;
import com.tangosol.util.processor.NumberIncrementor;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.regressions.coherence.Runs.causeChain;
import static com.example.regressions.coherence.Runs.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Oracle Coherence CE 26.10: concurrent {@code invokeAll(Filter, EntryProcessor)} calls lose
 * updates on one entry (async-findings report 133, #1994). An entry processor runs atomically per
 * entry, so 4 callers each incrementing every one of 1,000 keys once per round must leave every
 * key at the number of calls made. With a worker pool ({@code thread-count} 4),
 * {@code Storage.createQueryResult} reads an entry's value before {@code lockEntry} and hands the
 * processor that value after the lock, so a request that waited for the lock increments a value
 * another request has already replaced: in the report one key ended at 25 to 55 of 200 while the
 * other 999 reached 200.
 *
 * <p>Each round, 4 workers call {@code invokeAll(AlwaysFilter, NumberIncrementor)} at once on a
 * cache of 1,000 keys, line up, and check that every key equals the number of calls returned so
 * far. The twin runs the same workload on a service with {@code thread-count} 0, where every
 * request runs on the service thread one at a time (the report's control, 1,000 of 1,000 keys at
 * 200 in 12 or more runs), and asserts that all 200 calls ran and every key reached 200.
 *
 * <p>The member is a single storage-enabled node in this JVM: cluster discovery through a
 * well-known address on loopback at a free port, {@code ttl} 0, no multicast, a cluster name of
 * its own, management and the metrics HTTP server off. Coherence CE has no telemetry or update
 * check, so nothing leaves the host.
 */
class InvokeAllLostUpdateTest {

    private static final int KEYS = 1_000;
    private static final int THREADS = 4;
    private static final int ROUNDS = 50;

    @BeforeAll
    static void startMember() throws IOException {
        int port;
        try (ServerSocket free = new ServerSocket(0)) {
            port = free.getLocalPort();
        }
        System.setProperty("coherence.wka", "127.0.0.1");
        System.setProperty("coherence.wka.port", Integer.toString(port));
        System.setProperty("coherence.localhost", "127.0.0.1");
        System.setProperty("coherence.localport", Integer.toString(port));
        System.setProperty("coherence.ttl", "0");
        System.setProperty("coherence.cluster", "regression-" + ProcessHandle.current().pid());
        System.setProperty("coherence.distributed.localstorage", "true");
        System.setProperty("coherence.management", "none");
        System.setProperty("coherence.metrics.http.enabled", "false");
        System.setProperty("coherence.log.level", "1");
        System.setProperty("coherence.cacheconfig", "invokeall-cache-config.xml");
    }

    @AfterAll
    static void stopMember() {
        CacheFactory.shutdown();
    }

    /** Runs the rounds on the named cache and returns the number of invokeAll calls that returned. */
    private static int run(String cacheName) throws Throwable {
        NamedCache<Integer, Integer> cache = CacheFactory.getCache(cacheName);
        Map<Integer, Integer> zeros = new HashMap<>();
        for (int k = 0; k < KEYS; k++) {
            zeros.put(k, 0);
        }
        cache.putAll(zeros);
        Set<Integer> keys = new TreeSet<>(zeros.keySet());
        AtomicInteger calls = new AtomicInteger();
        Usefulness.run(config(THREADS, ROUNDS).build(), () -> {
            cache.invokeAll(AlwaysFilter.INSTANCE(), new NumberIncrementor<Integer, Integer, Integer>((String) null, 1, false));
            calls.incrementAndGet();
            Usefulness.meet(); // every call of this round has returned
            int expected = calls.get();
            Map<Integer, Integer> values = cache.getAll(keys);
            for (int k : keys) {
                Integer v = values.get(k);
                if (v == null || v != expected) {
                    throw new AssertionError("invokeAll lost updates: key " + k + " holds " + v + " after "
                            + expected + " calls that each incremented every key");
                }
            }
        });
        return calls.get();
    }

    @Test
    @Tag("async-finding-1994")
    void concurrentInvokeAllOnAWorkerPoolLosesUpdatesOnOneKey() {
        Throwable thrown = assertThrows(Throwable.class, () -> run("pooled-counters"));
        String chain = causeChain(thrown);
        assertTrue(chain.contains("invokeAll lost updates: key "), chain);
        // Which call the first short key showed after, so a CI log tells how fast the defect showed.
        chain.lines().filter(line -> line.contains("invokeAll lost updates")).findFirst().ifPresent(System.out::println);
    }

    @Test
    void concurrentInvokeAllOnTheServiceThreadKeepsEveryUpdate() throws Throwable {
        int calls = run("service-thread-counters");
        assertEquals(THREADS * ROUNDS, calls, "every invokeAll call ran");
        NamedCache<Integer, Integer> cache = CacheFactory.getCache("service-thread-counters");
        for (int k = 0; k < KEYS; k++) {
            assertEquals(THREADS * ROUNDS, cache.get(k), "key " + k);
        }
    }
}
