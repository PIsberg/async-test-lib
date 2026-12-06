package com.example;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AsyncTest;

/** The get / create / putIfAbsent / close-the-loser shape of RefreshScope.getOrCreate, without Micronaut, to see how the detector labels it. */
class MapShapeTest {
    static final ConcurrentHashMap<String, Object> map = new ConcurrentHashMap<>();
    static final AtomicInteger created = new AtomicInteger(), closed = new AtomicInteger();

    @AsyncTest(threads = 16, invocations = 1, detectAll = true, timeoutMs = 60_000, useVirtualThreads = false)
    void getOrCreate() throws Exception {
        Object v = map.get("k");
        if (v == null) {
            Object mine = new Object(); created.incrementAndGet(); Thread.sleep(1);
            v = map.putIfAbsent("k", mine);
            if (v != null) closed.incrementAndGet();
        }
    }

    @AfterAll static void report() { System.out.println("RESULT MapShapeTest created=" + created + " losers closed=" + closed); }
}
