package com.example;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jayway.jsonpath.JsonPath;
import com.jayway.jsonpath.spi.cache.CacheProvider;
import com.jayway.jsonpath.spi.cache.LRUCache;
import java.util.concurrent.ThreadLocalRandom;
import se.deversity.asynctest.AsyncTest;

/**
 * Invariant: JsonPath.read through the default LRU path cache (limit 400) returns the right value from
 * every thread, and the cache never holds more than its limit once quiescent.
 */
class JsonPathCacheProbeTest {

    private final java.util.concurrent.atomic.AtomicInteger wrong = new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.Map<String, StackTraceElement[]> firstByType = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicInteger errors = new java.util.concurrent.atomic.AtomicInteger();
    void fail(Throwable e) {
        errors.incrementAndGet();
        firstByType.putIfAbsent(String.valueOf(e), e.getStackTrace());
    }
    @org.junit.jupiter.api.AfterEach
    void report() {
        firstByType.forEach((k, st) -> System.out.println("PROBE-EXC " + k + "\n  at " + String.join("\n  at ", java.util.Arrays.stream(st).limit(10).map(String::valueOf).toList())));
        org.junit.jupiter.api.Assertions.assertEquals(0, errors.get(), "operations that threw");
        org.junit.jupiter.api.Assertions.assertEquals(0, wrong.get(), "operations that returned a wrong result");
    }

    private static final String JSON;
    static {
        StringBuilder sb = new StringBuilder("{");
        for (int k = 0; k < 2000; k++) {
            sb.append(k == 0 ? "" : ",").append("\"k").append(k).append("\":").append(k);
        }
        JSON = sb.append('}').toString();
    }

    @org.junit.jupiter.api.AfterEach
    void bound() {
        Object cache = CacheProvider.getCache();
        if (cache instanceof LRUCache lru) {
            assertTrue(lru.size() <= 400, "path cache holds " + lru.size() + " of limit 400");
        }
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void reads() {
        int k = ThreadLocalRandom.current().nextInt(2000);
        try {
            Object v = JsonPath.read(JSON, "$.k" + k);
            if (!Integer.valueOf(k).equals(v)) {
                wrong.incrementAndGet();
            }
        } catch (Throwable e) {
            fail(e);
        }
    }
}
