package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.vavr.Lazy;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** Invariant from Lazy's javadoc (memoized, evaluated at most once): each supplier runs once and every get sees one value. */
class VavrLazyProbeTest {
    private static final int N = 256;
    private Lazy<Object>[] lazies;
    private AtomicIntegerArray evaluations;
    private Object[] firstSeen;
    private final AtomicInteger mismatches = new AtomicInteger();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        lazies = new Lazy[N];
        evaluations = new AtomicIntegerArray(N);
        firstSeen = new Object[N];
        for (int i = 0; i < N; i++) {
            int idx = i;
            lazies[i] = Lazy.of(() -> {
                evaluations.incrementAndGet(idx);
                return new Object();
            });
        }
    }

    @AfterEach
    void tearDown() {
        for (int i = 0; i < N; i++) {
            assertEquals(evaluations.get(i) > 0 ? 1 : 0, evaluations.get(i), "supplier " + i + " evaluated " + evaluations.get(i) + " times");
        }
        assertEquals(0, mismatches.get(), "get() returned different values for one Lazy");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void evaluatesOnce() {
        int i = ThreadLocalRandom.current().nextInt(N);
        Object v = lazies[i].get();
        synchronized (firstSeen) {
            if (firstSeen[i] == null) {
                firstSeen[i] = v;
            } else if (firstSeen[i] != v) {
                mismatches.incrementAndGet();
            }
        }
    }
}
