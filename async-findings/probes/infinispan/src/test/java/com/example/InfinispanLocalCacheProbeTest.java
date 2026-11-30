package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.infinispan.Cache;
import org.infinispan.configuration.cache.ConfigurationBuilder;
import org.infinispan.manager.DefaultCacheManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Invariants on an embedded local Infinispan cache: putIfAbsent has one winner per key; merge and compute
 * counters lose nothing; computeIfAbsent runs its function once per key; a bounded cache (max 16) stays bounded.
 */
class InfinispanLocalCacheProbeTest {
    private DefaultCacheManager cm;
    private Cache<Integer, Integer> map;
    private Cache<Integer, Integer> counters;
    private Cache<Integer, Integer> bounded;
    private final AtomicInteger winners = new AtomicInteger();
    private final AtomicInteger merges = new AtomicInteger();
    private final Map<Integer, AtomicInteger> computes = new ConcurrentHashMap<>();
    private final AtomicInteger errors = new AtomicInteger();

    @BeforeEach
    void setUp() {
        cm = new DefaultCacheManager();
        cm.defineConfiguration("plain", new ConfigurationBuilder().build());
        cm.defineConfiguration("bounded", new ConfigurationBuilder().memory().maxCount(16).build());
        map = cm.getCache("plain");
        counters = cm.getCache("plain");
        bounded = cm.getCache("bounded");
    }

    @AfterEach
    void tearDown() throws Exception {
        int size = (int) map.keySet().stream().filter(k -> k < 1000).count();
        int sum = 0;
        for (int i = 1000; i < 1004; i++) sum += counters.getOrDefault(i, 0);
        int boundedSize = bounded.size();
        cm.close();
        assertEquals(0, errors.get(), "calls that threw");
        assertEquals(winners.get(), size, "putIfAbsent winners vs size");
        assertEquals(merges.get(), sum, "merge increments");
        computes.forEach((k, n) -> assertEquals(1, n.get(), "computeIfAbsent ran " + n.get() + " times for key " + k));
        assertTrue(boundedSize <= 16, "bounded cache (max 16) holds " + boundedSize);
    }

    @AsyncTest(threads = 6, invocations = 200, detectAll = true, timeoutMs = 300_000)
    void operate() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        try {
            int k = r.nextInt(64);
            if (map.putIfAbsent(k, k) == null) winners.incrementAndGet();
            counters.merge(1000 + r.nextInt(4), 1, Integer::sum);
            merges.incrementAndGet();
            int c = 2000 + r.nextInt(32);
            map.computeIfAbsent(c, x -> {
                computes.computeIfAbsent(x, y -> new AtomicInteger()).incrementAndGet();
                return x;
            });
            bounded.put(r.nextInt(256), 1);
        } catch (RuntimeException e) {
            errors.incrementAndGet();
            e.printStackTrace();
        }
    }
}
