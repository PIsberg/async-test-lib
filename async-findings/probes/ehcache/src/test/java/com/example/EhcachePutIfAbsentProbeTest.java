package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.ehcache.Cache;
import org.ehcache.CacheManager;
import org.ehcache.config.builders.CacheConfigurationBuilder;
import org.ehcache.config.builders.CacheManagerBuilder;
import org.ehcache.config.builders.ResourcePoolsBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

class EhcachePutIfAbsentProbeTest {
    private CacheManager manager;
    private Cache<String, String> cache;
    private final AtomicInteger seq = new AtomicInteger();
    private final ConcurrentHashMap<String, AtomicInteger> winners = new ConcurrentHashMap<>();

    @BeforeEach
    void setUp() {
        manager = CacheManagerBuilder.newCacheManagerBuilder()
                .withCache("c", CacheConfigurationBuilder.newCacheConfigurationBuilder(
                        String.class, String.class, ResourcePoolsBuilder.heap(1_000_000)))
                .build(true);
        cache = manager.getCache("c", String.class, String.class);
    }

    @AfterEach
    void tearDown() {
        manager.close();
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void putIfAbsentHasOneWinnerPerKey() {
        String key = "k" + (seq.incrementAndGet() / 6);
        String prev = cache.putIfAbsent(key, Thread.currentThread().getName());
        if (prev == null) {
            assertEquals(1, winners.computeIfAbsent(key, k -> new AtomicInteger()).incrementAndGet(),
                    "two putIfAbsent calls both saw the key absent");
        }
    }
}
