package com.example;

import com.tangosol.net.*;
import com.tangosol.util.filter.*;
import com.tangosol.util.processor.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import se.deversity.asynctest.AsyncTest;

/**
 * Four workers call invokeAll(AlwaysFilter, increment) on one shared cache with a four-thread service pool.
 * Invariant: every key ends at the number of calls; a key below it lost updates.
 */
class InvokeAllTest {
    static NamedCache<Integer, Integer> cache;
    static final int KEYS = 1000;
    static final AtomicInteger calls = new AtomicInteger();

    @BeforeAll
    static void start() {
        Probe.props(); System.setProperty("coherence.cacheconfig", "probe-cache-config.xml"); System.setProperty("probe.threads", "4");
        cache = CacheFactory.getCache("dist-ia-test");
        for (int i = 0; i < KEYS; i++) cache.put(i, 0);
    }

    @AsyncTest(threads = 4, invocations = 50, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void invokeAllIncrement() {
        cache.invokeAll(AlwaysFilter.INSTANCE(), new NumberIncrementor<Integer, Integer, Integer>((String) null, 1, false));
        calls.incrementAndGet();
    }

    @AfterAll
    static void report() {
        var h = new TreeMap<Integer, Integer>();
        for (int k = 0; k < KEYS; k++) h.merge(cache.get(k), 1, Integer::sum);
        System.out.println("RESULT calls=" + calls + " histogram(value=keys)=" + h);
        CacheFactory.shutdown();
        assertEquals(Map.of(calls.get(), KEYS), h, "keys by final value; every key must equal the number of calls");
    }
}
