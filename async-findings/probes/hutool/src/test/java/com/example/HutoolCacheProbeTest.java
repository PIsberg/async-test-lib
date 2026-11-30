package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.hutool.cache.CacheUtil;
import cn.hutool.cache.impl.LRUCache;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Invariants: an LRUCache of capacity 16 never holds more than 16 entries once quiescent; on a cache
 * too large to evict, get(key, supplier) runs the supplier once per key and every caller sees its value.
 */
class HutoolCacheProbeTest {
    private LRUCache<Integer, Integer> small;
    private LRUCache<Integer, Object> big;
    private final Map<Integer, AtomicInteger> supplied = new ConcurrentHashMap<>();
    private final Map<Integer, Object> firstSeen = new ConcurrentHashMap<>();
    private final AtomicInteger mismatches = new AtomicInteger();

    @BeforeEach
    void setUp() {
        small = CacheUtil.newLRUCache(16);
        big = CacheUtil.newLRUCache(10_000);
    }

    @AfterEach
    void tearDown() {
        small.prune();
        assertTrue(small.size() <= 16, "LRU cache of capacity 16 holds " + small.size());
        supplied.forEach((k, n) -> assertEquals(1, n.get(), "supplier ran " + n.get() + " times for key " + k));
        assertEquals(0, mismatches.get(), "callers that got a different value for one key");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void cacheHolds() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        small.put(r.nextInt(256), 1);
        small.get(r.nextInt(256));
        int k = r.nextInt(64);
        Object v = big.get(k, () -> {
            supplied.computeIfAbsent(k, x -> new AtomicInteger()).incrementAndGet();
            return new Object();
        });
        Object prev = firstSeen.putIfAbsent(k, v);
        if (prev != null && prev != v) {
            mismatches.incrementAndGet();
        }
    }
}
