package com.example;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import se.deversity.asynctest.AsyncTest;

/** E36: one shared ConcurrentHashMap, get-then-put from 6 threads. A real hazard; the twin of E35 and must be reported. */
class SharedMapGetThenPutControlTest {
    private final Map<String, Integer> shared = new ConcurrentHashMap<>();

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 120_000)
    void e36SharedMapGetThenPut() {
        String k = "k" + (System.nanoTime() % 8);
        if (shared.get(k) == null) shared.put(k, 1);
    }
}
