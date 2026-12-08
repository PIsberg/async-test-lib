package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.jayway.jsonpath.DocumentContext;
import com.jayway.jsonpath.JsonPath;
import com.jayway.jsonpath.spi.cache.CacheProvider;
import com.jayway.jsonpath.spi.cache.LRUCache;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.LongAccumulator;
import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AfterEachInvocation;
import se.deversity.asynctest.AsyncTest;

/**
 * Upstream reproducer: the path cache JsonPath reads go through stays within its limit.
 * The cache is the library's own LRUCache, made small (8) so a few threads can show the drift that the
 * default LRUCache(400) shows under a larger set of paths. Every read goes through DocumentContext.read,
 * which is JsonContext.pathFromCache: get, then put on a miss.
 */
class PathCacheBoundProbeTest {
    static final int LIMIT = 8;
    static final int PATHS = 32;
    static final LRUCache cache = new LRUCache(LIMIT);
    static DocumentContext doc;
    static final LongAdder threw = new LongAdder();
    static final LongAdder roundsOverLimit = new LongAdder();
    static final LongAccumulator largest = new LongAccumulator(Math::max, 0);

    @BeforeAll
    static void smallCache() {
        CacheProvider.setCache(cache);
        StringBuilder json = new StringBuilder("{");
        for (int k = 0; k < PATHS; k++) {
            json.append(k == 0 ? "" : ",").append("\"k").append(k).append("\":").append(k);
        }
        doc = JsonPath.parse(json.append('}').toString());
    }

    @AsyncTest(threads = 6, invocations = 300, timeoutMs = 300_000, useVirtualThreads = false)
    void readPaths() {
        for (int i = 0; i < 4; i++) {
            int k = ThreadLocalRandom.current().nextInt(PATHS);
            try {
                doc.read("$.k" + k);
            } catch (RuntimeException e) {
                threw.increment();
            }
        }
    }

    @AfterEachInvocation
    void sizeAfterTheRound() {
        int size = cache.size();
        largest.accumulate(size);
        if (size > LIMIT) roundsOverLimit.increment();
    }

    @AfterAll
    static void verify() {
        System.out.println("RESULT reads threw=" + threw.sum() + " rounds ending above " + LIMIT + "=" + roundsOverLimit.sum()
                + " of 300, largest size=" + largest.get() + ", size at the end=" + cache.size());
        assertEquals("0 threw, 0 rounds above the limit", threw.sum() + " threw, " + roundsOverLimit.sum() + " rounds above the limit");
    }
}
