package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.jctools.maps.NonBlockingHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** Invariant: one putIfAbsent winner per key; size() equals the number of winners after removes balance out. */
class NonBlockingHashMapProbeTest {
    private NonBlockingHashMap<Integer, Integer> map;
    private final AtomicInteger winners = new AtomicInteger();
    private final AtomicInteger removed = new AtomicInteger();

    @BeforeEach
    void setUp() {
        map = new NonBlockingHashMap<>(4);
    }

    @AfterEach
    void tearDown() {
        assertEquals(winners.get() - removed.get(), map.size(), "size vs putIfAbsent winners minus removes");
        assertEquals(map.size(), map.keySet().size(), "size() vs keySet().size()");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void putIfAbsentHasOneWinner() {
        int k = ThreadLocalRandom.current().nextInt(64);
        if (map.putIfAbsent(k, k) == null) {
            winners.incrementAndGet();
        }
        int r = ThreadLocalRandom.current().nextInt(64);
        if (map.remove(r) != null) {
            removed.incrementAndGet();
        }
    }
}
