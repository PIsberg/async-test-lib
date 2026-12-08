package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.commons.jcs3.JCS;
import org.apache.commons.jcs3.access.CacheAccess;
import org.apache.commons.jcs3.access.exception.ObjectExistsException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Invariant from CacheAccess.putSafe's contract: it fails when an object already exists for the key,
 * so with no removes and no eviction at most one putSafe per key succeeds, and the cached value
 * is the one that call put.
 */
class JcsPutSafeProbeTest {
    private CacheAccess<Integer, String> cache;
    private final Map<Integer, AtomicInteger> winners = new ConcurrentHashMap<>();
    private final Map<Integer, String> winningValue = new ConcurrentHashMap<>();

    @BeforeEach
    void setUp() {
        Properties p = new Properties();
        p.setProperty("jcs.default", "");
        p.setProperty("jcs.default.cacheattributes", "org.apache.commons.jcs3.engine.CompositeCacheAttributes");
        p.setProperty("jcs.default.cacheattributes.MaxObjects", "10000");
        p.setProperty("jcs.default.cacheattributes.MemoryCacheName", "org.apache.commons.jcs3.engine.memory.lru.LRUMemoryCache");
        p.setProperty("jcs.default.elementattributes.IsEternal", "true");
        JCS.setConfigProperties(p);
        cache = JCS.getInstance("probe" + System.nanoTime());
    }

    @AfterEach
    void tearDown() {
        Map<Integer, Integer> doubles = new java.util.TreeMap<>();
        winners.forEach((k, n) -> { if (n.get() > 1) doubles.put(k, n.get()); });
        JCS.shutdown();
        System.out.println("RESULT keys=" + winners.size() + " keysWithSeveralWinners=" + doubles.size());
        assertEquals(Map.of(), doubles, "keys whose putSafe succeeded more than once (key=successes)");
    }

    private final AtomicInteger bodies = new AtomicInteger();

    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void putSafeHasOneWinnerPerKey() {
        // the six threads of one round all race putSafe on the same new key
        int k = bodies.getAndIncrement() / 6;
        String v = Thread.currentThread().getName() + "#" + System.nanoTime();
        try {
            cache.putSafe(k, v);
            winners.computeIfAbsent(k, x -> new AtomicInteger()).incrementAndGet();
            winningValue.put(k, v);
        } catch (ObjectExistsException expected) {
            // lost the race or the key was already there
        }
    }
}
