package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.commons.lang3.concurrent.AtomicSafeInitializer;
import org.apache.commons.lang3.concurrent.BackgroundInitializer;
import org.apache.commons.lang3.concurrent.LazyInitializer;
import org.apache.commons.lang3.concurrent.Memoizer;
import org.apache.commons.lang3.concurrent.ThresholdCircuitBreaker;
import org.apache.commons.lang3.concurrent.TimedSemaphore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** commons-lang3 concurrent package: exactly-once initialisation, a permit budget, an exact counter. */
class Lang3ConcurrentProbeTest {
    static final int LIMIT = 50;
    final AtomicInteger lazyInits = new AtomicInteger();
    final AtomicInteger safeInits = new AtomicInteger();
    final AtomicInteger memoCalls = new AtomicInteger();
    final AtomicInteger granted = new AtomicInteger();
    final AtomicInteger bgInits = new AtomicInteger();
    final AtomicInteger bgStarts = new AtomicInteger();
    LazyInitializer<Object> lazy;
    AtomicSafeInitializer<Object> safe;
    Memoizer<Integer, Integer> memo;
    TimedSemaphore sem;
    ThresholdCircuitBreaker breaker;
    BackgroundInitializer<Object> bg;
    final AtomicInteger bodies = new AtomicInteger();

    @BeforeEach
    void setUp() {
        lazy = new LazyInitializer<Object>() { @Override protected Object initialize() { lazyInits.incrementAndGet(); return new Object(); } };
        safe = new AtomicSafeInitializer<Object>() { @Override protected Object initialize() { safeInits.incrementAndGet(); return new Object(); } };
        memo = new Memoizer<Integer, Integer>((java.util.function.Function<Integer, Integer>) k -> { memoCalls.incrementAndGet(); return k * 2; });
        sem = new TimedSemaphore(1, TimeUnit.HOURS, LIMIT);
        breaker = new ThresholdCircuitBreaker(1_000_000L);
        bg = new BackgroundInitializer<Object>() { @Override protected Object initialize() { bgInits.incrementAndGet(); return new Object(); } };
    }

    @AfterEach
    void check() throws Exception {
        sem.shutdown();
        assertEquals(1, lazyInits.get(), "LazyInitializer initialize calls");
        assertEquals(1, safeInits.get(), "AtomicSafeInitializer initialize calls");
        assertEquals(1, memoCalls.get(), "Memoizer computations for one key");
        assertEquals(LIMIT, granted.get(), "permits granted within one period");
        assertEquals(1, bgStarts.get(), "BackgroundInitializer.start() returning true");
        bg.get();
        assertEquals(1, bgInits.get(), "BackgroundInitializer initialize calls");
        int n = bodies.get();
        System.out.println("PROBE bodies=" + n + " breaker=" + breaker.isOpen());
    }

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 300_000)
    void body() throws Exception {
        bodies.incrementAndGet();
        lazy.get();
        safe.get();
        memo.compute(7);
        if (sem.tryAcquire()) granted.incrementAndGet();
        if (bg.start()) bgStarts.incrementAndGet();
        breaker.incrementAndCheckState(1L);
    }
}
