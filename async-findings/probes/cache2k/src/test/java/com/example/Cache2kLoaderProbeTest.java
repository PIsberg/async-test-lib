package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.cache2k.Cache;
import org.cache2k.Cache2kBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** Invariant: with no eviction or expiry, the loader runs once per key and every get sees the loaded value. */
class Cache2kLoaderProbeTest {
    private Cache<Integer, String> cache;
    private final Map<Integer, AtomicInteger> loads = new ConcurrentHashMap<>();
    private final AtomicInteger wrongValues = new AtomicInteger();

    @BeforeEach
    void setUp() {
        cache = new Cache2kBuilder<Integer, String>() { }
                .name("probe" + System.nanoTime())
                .entryCapacity(10_000)
                .eternal(true)
                .loader(k -> {
                    loads.computeIfAbsent(k, x -> new AtomicInteger()).incrementAndGet();
                    return "v" + k;
                })
                .build();
    }

    @AfterEach
    void tearDown() {
        cache.close();
        assertEquals(0, wrongValues.get(), "a get returned a wrong value");
        loads.forEach((k, n) -> assertEquals(1, n.get(), "loader ran " + n.get() + " times for key " + k));
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void loaderRunsOncePerKey() {
        int k = ThreadLocalRandom.current().nextInt(32);
        if (!("v" + k).equals(cache.get(k))) {
            wrongValues.incrementAndGet();
        }
        int c = ThreadLocalRandom.current().nextInt(32);
        cache.computeIfAbsent(c, x -> "v" + x);
    }
}
