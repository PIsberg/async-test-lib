package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** Caffeine: loader runs once per key while unevicted; bounded size holds; removal listener sees every eviction once. */
class CaffeineProbeTest {
    static final int MAX = 64;
    Cache<Integer, Integer> unbounded;
    Cache<Integer, Integer> bounded;
    final AtomicInteger loads = new AtomicInteger();
    final AtomicLong removed = new AtomicLong();
    final AtomicLong inserted = new AtomicLong();
    final AtomicInteger seq = new AtomicInteger();

    @BeforeEach
    void setUp() {
        unbounded = Caffeine.newBuilder().executor(Runnable::run).build();
        bounded = Caffeine.newBuilder().maximumSize(MAX).executor(Runnable::run)
                .removalListener((k, v, c) -> removed.incrementAndGet()).build();
    }

    @AfterEach
    void check() {
        assertEquals(1, loads.get(), "loader calls for one key");
        bounded.cleanUp();
        long size = bounded.estimatedSize();
        System.out.println("PROBE size=" + size + " inserted=" + inserted + " removed=" + removed);
        assertTrue(size <= MAX, "size " + size + " exceeds " + MAX);
        assertEquals(inserted.get(), size + removed.get(), "every entry is either resident or reported removed");
    }

    @AsyncTest(threads = 6, invocations = 200, detectAll = true, timeoutMs = 300_000)
    void body() {
        unbounded.get(1, k -> { loads.incrementAndGet(); return k; });
        int k = seq.getAndIncrement();
        bounded.put(k, k);
        inserted.incrementAndGet();
        bounded.getIfPresent(k - 3);
    }
}
