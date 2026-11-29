package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.googlecode.concurrentlinkedhashmap.ConcurrentLinkedHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Invariants: once quiescent, size() <= capacity and size() == keySet().size(); weightedSize() <= capacity;
 * the eviction listener plus the live entries account for every putIfAbsent winner minus removes.
 */
class ConcurrentLinkedHashMapProbeTest {
    private ConcurrentLinkedHashMap<Integer, Integer> map;
    private final AtomicInteger winners = new AtomicInteger();
    private final AtomicInteger removed = new AtomicInteger();
    private final AtomicInteger evicted = new AtomicInteger();

    @BeforeEach
    void setUp() {
        map = new ConcurrentLinkedHashMap.Builder<Integer, Integer>()
                .maximumWeightedCapacity(16)
                .listener((k, v) -> evicted.incrementAndGet())
                .build();
    }

    @AfterEach
    void tearDown() {
        map.get(-1); // a read drains pending buffers on most versions
        map.setCapacity(16); // forces a drain under the eviction lock
        assertTrue(map.size() <= 16, "size " + map.size() + " over capacity 16");
        assertTrue(map.weightedSize() <= 16, "weightedSize " + map.weightedSize());
        assertEquals(map.size(), map.keySet().size(), "size() vs keySet().size()");
        assertEquals(winners.get() - removed.get() - evicted.get(), map.size(),
                "winners - removed - evicted vs size (winners " + winners + ", removed " + removed + ", evicted " + evicted + ")");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 120_000)
    void boundAndAccountingHold() {
        int k = ThreadLocalRandom.current().nextInt(64);
        if (map.putIfAbsent(k, k) == null) {
            winners.incrementAndGet();
        }
        map.get(ThreadLocalRandom.current().nextInt(64));
        if (map.remove(ThreadLocalRandom.current().nextInt(64)) != null) {
            removed.incrementAndGet();
        }
    }
}
