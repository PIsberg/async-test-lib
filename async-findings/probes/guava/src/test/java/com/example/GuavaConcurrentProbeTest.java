package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.collect.ConcurrentHashMultiset;
import com.google.common.collect.Interner;
import com.google.common.collect.Interners;
import com.google.common.util.concurrent.AtomicLongMap;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Striped;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** Guava concurrent utilities: exact counters, one lock per key, one load per key, set-once futures, interning. */
class GuavaConcurrentProbeTest {
    AtomicLongMap<String> longMap;
    ConcurrentHashMultiset<String> multiset;
    Striped<Lock> stripes;
    Cache<Integer, Integer> cache;
    Interner<String> interner;
    SettableFuture<Integer> future;
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger loads = new AtomicInteger();
    final AtomicInteger setWins = new AtomicInteger();
    final AtomicInteger internMismatch = new AtomicInteger();
    final Object[] firstIntern = new Object[1];
    int guarded; // plain int, guarded only by the striped lock for key "k"

    @BeforeEach
    void setUp() {
        longMap = AtomicLongMap.create();
        multiset = ConcurrentHashMultiset.create();
        stripes = Striped.lock(16);
        cache = CacheBuilder.newBuilder().concurrencyLevel(4).build();
        interner = Interners.newWeakInterner();
        future = SettableFuture.create();
    }

    @AfterEach
    void check() throws ExecutionException, InterruptedException {
        int n = bodies.get();
        System.out.println("PROBE bodies=" + n + " guarded=" + guarded + " multiset=" + multiset.count("m") + " longMap=" + longMap.get("l")
                + " loads=" + loads + " setWins=" + setWins + " internMismatch=" + internMismatch);
        assertEquals(n, longMap.get("l"), "AtomicLongMap.incrementAndGet lost increments");
        assertEquals(n, multiset.count("m"), "ConcurrentHashMultiset.add lost counts");
        assertEquals(n, guarded, "Striped lock did not exclude");
        assertEquals(1, loads.get(), "Cache.get loader calls for one key");
        assertEquals(1, setWins.get(), "SettableFuture.set returned true more than once");
        assertEquals(0, internMismatch.get(), "weak interner returned two instances for equal strings");
    }

    @AsyncTest(threads = 6, invocations = 200, detectAll = true, timeoutMs = 300_000)
    void body() throws Exception {
        bodies.incrementAndGet();
        longMap.incrementAndGet("l");
        multiset.add("m");
        Lock l = stripes.get("k");
        l.lock();
        try { guarded++; } finally { l.unlock(); }
        cache.get(1, () -> { loads.incrementAndGet(); return 1; });
        if (future.set(bodies.get())) setWins.incrementAndGet();
        String s = interner.intern(new String("shared-key"));
        synchronized (firstIntern) {
            if (firstIntern[0] == null) firstIntern[0] = s;
            else if (firstIntern[0] != s) internMismatch.incrementAndGet();
        }
    }
}
