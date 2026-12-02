package com.example;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import se.deversity.asynctest.AsyncTest;

/** E40: the SharedMapGetThenPut hazard of E36, but the key's toString() returns null. The detector must still report it, not skip itself. */
class NullToStringKeyControlTest {
    static final class NullKey {
        final int id;
        NullKey(int id) { this.id = id; }
        @Override public int hashCode() { return id; }
        @Override public boolean equals(Object o) { return o instanceof NullKey k && k.id == id; }
        @Override public String toString() { return null; }
    }

    private final Map<NullKey, Integer> shared = new ConcurrentHashMap<>();

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 120_000)
    void e40NullToStringKey() {
        NullKey k = new NullKey((int) (System.nanoTime() % 8));
        if (shared.get(k) == null) shared.put(k, 1);
    }
}
