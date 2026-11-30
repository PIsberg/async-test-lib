package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.jodah.expiringmap.ExpirationPolicy;
import net.jodah.expiringmap.ExpiringMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Invariants: a map with maxSize 16 never holds more than 16 entries once quiescent; on an unbounded map
 * putIfAbsent has one winner per key; with a 1 ms expiry every entry's expiration listener fires exactly once.
 */
class ExpiringMapProbeTest {
    private ExpiringMap<Integer, Integer> bounded;
    private ExpiringMap<Integer, Integer> plain;
    private ExpiringMap<Integer, Integer> expiring;
    private final AtomicInteger winners = new AtomicInteger();
    private final AtomicInteger next = new AtomicInteger();
    private final Map<Integer, AtomicInteger> expired = new ConcurrentHashMap<>();
    private final AtomicInteger errors = new AtomicInteger();

    @BeforeEach
    void setUp() {
        bounded = ExpiringMap.builder().maxSize(16).expiration(1, TimeUnit.HOURS).build();
        plain = ExpiringMap.builder().expiration(1, TimeUnit.HOURS).build();
        expiring = ExpiringMap.builder().expiration(1, TimeUnit.MILLISECONDS)
                .expirationPolicy(ExpirationPolicy.CREATED)
                .expirationListener((Integer k, Integer v) -> expired.computeIfAbsent(k, x -> new AtomicInteger()).incrementAndGet())
                .build();
    }

    @AfterEach
    void tearDown() throws Exception {
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (expired.size() < next.get() && System.nanoTime() < deadline) Thread.sleep(20);
        int twice = (int) expired.values().stream().filter(n -> n.get() > 1).count();
        assertEquals(0, errors.get(), "calls that threw");
        assertTrue(bounded.size() <= 16, "maxSize 16 map holds " + bounded.size());
        assertEquals(winners.get(), plain.size(), "putIfAbsent winners vs size");
        assertEquals(next.get(), expired.size(), "entries whose expiration listener fired");
        assertEquals(0, twice, "entries whose expiration listener fired twice");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void operate() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        try {
            bounded.put(r.nextInt(256), 1);
            int k = r.nextInt(64);
            if (plain.putIfAbsent(k, k) == null) winners.incrementAndGet();
            expiring.put(next.incrementAndGet(), 1);
        } catch (RuntimeException e) {
            errors.incrementAndGet();
            e.printStackTrace();
        }
    }
}
