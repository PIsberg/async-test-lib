package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Invariants on org.eclipse.collections.impl.map.mutable.ConcurrentHashMap:
 * updateValue is atomic (sum of counters == calls); getIfAbsentPut hands every caller of a key the same instance.
 */
class EclipseConcurrentHashMapProbeTest {
    private org.eclipse.collections.impl.map.mutable.ConcurrentHashMap<Integer, Integer> counts;
    private org.eclipse.collections.impl.map.mutable.ConcurrentHashMap<Integer, Object> singletons;
    private final AtomicInteger calls = new AtomicInteger();
    private final Map<Integer, Object> firstSeen = new ConcurrentHashMap<>();
    private final AtomicInteger mismatches = new AtomicInteger();

    @BeforeEach
    void setUp() {
        counts = org.eclipse.collections.impl.map.mutable.ConcurrentHashMap.newMap(4);
        singletons = org.eclipse.collections.impl.map.mutable.ConcurrentHashMap.newMap(4);
    }

    @AfterEach
    void tearDown() {
        int sum = counts.valuesView().injectInto(0, Integer::sum);
        assertEquals(calls.get(), sum, "updateValue increments lost");
        assertEquals(0, mismatches.get(), "getIfAbsentPut returned different instances for one key");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void updatesAreAtomic() {
        int k = ThreadLocalRandom.current().nextInt(16);
        counts.updateValue(k, () -> 0, v -> v + 1);
        calls.incrementAndGet();
        int s = ThreadLocalRandom.current().nextInt(64);
        Object got = singletons.getIfAbsentPut(s, Object::new);
        Object prev = firstSeen.putIfAbsent(s, got);
        if (prev != null && prev != got) {
            mismatches.incrementAndGet();
        }
    }
}
