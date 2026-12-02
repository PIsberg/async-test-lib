package com.example;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import se.deversity.asynctest.AsyncTest;

/**
 * E35 vs E36. Avro's GenericDatumReader keeps its resolver cache in a ThreadLocal of WeakIdentityHashMap, a wrapper whose
 * backing store is a ConcurrentHashMap (avro 1.12.2, GenericDatumReader.java:115, 150-158). Every thread reads and writes
 * only its own map, so nothing is shared. E35 is that shape: a ThreadLocal of ConcurrentHashMap, get-then-put per thread.
 * E36 is the real hazard, one shared ConcurrentHashMap with get-then-put from every thread, which must be reported.
 */
class ThreadLocalMapControlTest {
    private static final ThreadLocal<Map<String, Integer>> LOCAL = ThreadLocal.withInitial(ConcurrentHashMap::new);

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 120_000)
    void e35ThreadLocalMapGetThenPut() {
        Map<String, Integer> m = LOCAL.get();
        String k = "k" + (System.nanoTime() % 8);
        if (m.get(k) == null) m.put(k, 1);
    }
}
