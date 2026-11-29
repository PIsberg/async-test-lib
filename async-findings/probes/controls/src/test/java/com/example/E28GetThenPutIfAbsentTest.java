package com.example;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Hystrix 1.5.18 HystrixPropertiesFactory.getCommandProperties shape: get; on a miss build a value, then
 * putIfAbsent and return whichever value won. Correct: every caller gets the one stored value.
 */
class E28GetThenPutIfAbsentTest {
    private ConcurrentHashMap<String, Object> cache;

    @BeforeEach void setUp() { cache = new ConcurrentHashMap<>(); }

    Object lookup(String key) {
        Object v = cache.get(key);
        if (v != null) return v;
        Object created = new Object();
        Object existing = cache.putIfAbsent(key, created);
        return existing == null ? created : existing;
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void lookups() {
        lookup("k" + ThreadLocalRandom.current().nextInt(4));
    }
}
