package com.example;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** OGNL 3.4.17 ognl.internal.HashMapCache shape: unsynchronized first get, writes under synchronized (cache). */
class E15SyncOnFieldCacheTest {
    static final class Cache {
        private final Map<Integer, Object> cache = new HashMap<>(512);

        Object get(Integer key) {
            Object v = cache.get(key);
            if (v == null) {
                synchronized (cache) {
                    v = cache.get(key);
                    if (v != null) {
                        return v;
                    }
                    return put(key, new Object());
                }
            }
            return v;
        }

        Object put(Integer key, Object value) {
            synchronized (cache) {
                cache.put(key, value);
                return value;
            }
        }
    }

    private Cache cache;

    @BeforeEach void setUp() { cache = new Cache(); }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void lookups() {
        cache.get(ThreadLocalRandom.current().nextInt(64));
    }
}
