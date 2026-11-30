package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.cache.concurrent.ConcurrentMapCache;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.util.ConcurrentLruCache;
import se.deversity.asynctest.AsyncTest;

/**
 * Invariants: SimpleAsyncTaskExecutor with concurrencyLimit 2 never runs more than 2 tasks at once and runs
 * them all; ConcurrentMapCache.get(key, loader) loads once per key; ConcurrentLruCache(8) holds at most 8 once
 * quiescent and always returns the generated value.
 */
class SpringCanaryProbeTest {
    private SimpleAsyncTaskExecutor executor;
    private ConcurrentMapCache cache;
    private ConcurrentLruCache<Integer, String> lru;
    private final AtomicInteger running = new AtomicInteger();
    private final AtomicInteger maxRunning = new AtomicInteger();
    private final AtomicInteger submitted = new AtomicInteger();
    private final AtomicInteger completed = new AtomicInteger();
    private final Map<Integer, AtomicInteger> loads = new ConcurrentHashMap<>();
    private final AtomicInteger wrong = new AtomicInteger();
    private final java.util.HashMap<Integer, Integer> canary = new java.util.HashMap<>();

    @BeforeEach
    void setUp() {
        executor = new SimpleAsyncTaskExecutor("probe-");
        executor.setConcurrencyLimit(2);
        cache = new ConcurrentMapCache("probe");
        lru = new ConcurrentLruCache<>(8, k -> "v" + k);
    }

    @AfterEach
    void tearDown() throws Exception {
        long deadline = System.nanoTime() + 30_000_000_000L;
        while (completed.get() < submitted.get() && System.nanoTime() < deadline) Thread.sleep(10);
        executor.close();
        assertEquals(submitted.get(), completed.get(), "tasks completed");
        assertTrue(maxRunning.get() <= 2, "tasks running at once with concurrencyLimit 2: " + maxRunning.get());
        loads.forEach((k, n) -> assertEquals(1, n.get(), "cache loader ran " + n.get() + " times for key " + k));
        assertTrue(lru.size() <= 8, "ConcurrentLruCache(8) holds " + lru.size());
        assertEquals(0, wrong.get(), "wrong values from the caches");
    }

    @AsyncTest(threads = 6, invocations = 200, detectAll = true, timeoutMs = 300_000)
    void operate() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        submitted.incrementAndGet();
        executor.execute(() -> {
            maxRunning.accumulateAndGet(running.incrementAndGet(), Math::max);
            Thread.onSpinWait();
            running.decrementAndGet();
            completed.incrementAndGet();
        });
        int k = r.nextInt(32);
        Object v = cache.get(k, () -> {
            loads.computeIfAbsent(k, x -> new AtomicInteger()).incrementAndGet();
            return "c" + k;
        });
        if (!("c" + k).equals(v)) wrong.incrementAndGet();
        canary.put(r.nextInt(64), 1); // deliberate race: proves the detectors are live
        int l = r.nextInt(32);
        if (!("v" + l).equals(lru.get(l))) wrong.incrementAndGet();
    }
}
