package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jayway.jsonpath.JsonPath;
import com.jayway.jsonpath.spi.cache.LRUCache;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Invariant: LRUCache(limit 8), driven the way JsonPath.compile drives the configured cache
 * (get, and put on a miss), never throws and never holds more than 8 paths once quiescent.
 */
class JsonPathLruBoundProbeTest {
    private static final JsonPath[] PATHS = new JsonPath[32];
    static {
        for (int i = 0; i < PATHS.length; i++) {
            PATHS[i] = JsonPath.compile("$.k" + i);
        }
    }

    private LRUCache cache;
    private final AtomicInteger errors = new AtomicInteger();
    private final java.util.Map<String, StackTraceElement[]> firstByType = new java.util.concurrent.ConcurrentHashMap<>();

    @BeforeEach
    void setUp() {
        cache = new LRUCache(8);
    }

    @AfterEach
    void tearDown() {
        firstByType.forEach((k, st) -> System.out.println("PROBE-EXC " + k + "\n  at " + String.join("\n  at ", java.util.Arrays.stream(st).limit(6).map(String::valueOf).toList())));
        assertEquals(0, errors.get(), "cache calls that threw");
        assertTrue(cache.size() <= 8, "LRUCache(8) holds " + cache.size() + " paths");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void getOrPut() {
        for (int j = 0; j < 4; j++) {
            int k = ThreadLocalRandom.current().nextInt(PATHS.length);
            String key = "$.k" + k;
            try {
                if (cache.get(key) == null) {
                    cache.put(key, PATHS[k]);
                }
            } catch (RuntimeException e) {
                errors.incrementAndGet();
                firstByType.putIfAbsent(String.valueOf(e), e.getStackTrace());
            }
        }
    }
}
