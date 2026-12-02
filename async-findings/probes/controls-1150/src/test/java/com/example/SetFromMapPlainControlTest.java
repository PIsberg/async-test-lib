package com.example;

import java.util.Collections;
import java.util.HashMap;
import java.util.Set;
import se.deversity.asynctest.AsyncTest;

/** E33: newSetFromMap over a plain HashMap, written from 6 threads. A real hazard; the detector must report it. */
class SetFromMapPlainControlTest {
    private final Set<Integer> e33 = Collections.newSetFromMap(new HashMap<>());

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 120_000)
    void e33SetFromPlainMap() {
        e33.add(Thread.currentThread().hashCode() % 64);
        e33.contains(1);
    }
}
