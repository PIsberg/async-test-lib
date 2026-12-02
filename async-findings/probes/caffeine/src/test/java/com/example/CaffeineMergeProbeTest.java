package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** asMap().merge and compute are atomic per key; a loading cache invalidated under load still loads once per live value. */
class CaffeineMergeProbeTest {
    Cache<String, Integer> counts;
    LoadingCache<Integer, Long> loading;
    final AtomicLong loadSeq = new AtomicLong();
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger wrongValue = new AtomicInteger();

    @BeforeEach
    void setUp() {
        counts = Caffeine.newBuilder().maximumSize(1000).executor(Runnable::run).build();
        loading = Caffeine.newBuilder().maximumSize(8).executor(Runnable::run).build(k -> loadSeq.incrementAndGet() * 1000L + k);
    }

    @AfterEach
    void check() {
        Integer a = counts.asMap().get("a");
        Integer b = counts.asMap().get("b");
        System.out.println("PROBE bodies=" + bodies + " a=" + a + " b=" + b + " wrong=" + wrongValue);
        assertEquals(bodies.get(), a, "merge increments lost on key a");
        assertEquals(bodies.get(), b, "compute increments lost on key b");
        assertEquals(0, wrongValue.get(), "a loaded value for key k had the wrong key");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void body() {
        int n = bodies.incrementAndGet();
        counts.asMap().merge("a", 1, Integer::sum);
        counts.asMap().compute("b", (k, v) -> v == null ? 1 : v + 1);
        int key = n % 12;
        if (n % 5 == 0) loading.invalidate(key);
        if (loading.get(key) % 1000 != key) wrongValue.incrementAndGet();
    }
}
