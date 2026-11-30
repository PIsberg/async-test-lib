package com.example;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Hystrix 1.5.18 HystrixMetricsPublisherFactory shape: ConcurrentHashMap get; on a miss, synchronized (this),
 * get again, then putIfAbsent. One publisher per key; the factory's monitor makes the second check and the put one step.
 */
class E26DoubleCheckedUnderOwnerLockTest {
    static final class Factory {
        private final ConcurrentHashMap<String, Object> publishers = new ConcurrentHashMap<>();

        Object get(String key) {
            Object p = publishers.get(key);
            if (p != null) return p;
            synchronized (this) {
                Object existing = publishers.get(key);
                if (existing != null) return existing;
                Object created = new Object();
                publishers.putIfAbsent(key, created);
                return created;
            }
        }
    }

    private Factory factory;

    @BeforeEach void setUp() { factory = new Factory(); }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void lookup() {
        factory.get("k" + ThreadLocalRandom.current().nextInt(8));
    }
}
