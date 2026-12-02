package com.example;

import java.util.AbstractMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import se.deversity.asynctest.AsyncTest;

/**
 * E38 vs E39. Avro's FastReaderBuilder.getRecordReaderFromCache (avro 1.12.2, FastReaderBuilder.java:255-258) calls
 * Map.computeIfAbsent on a WeakIdentityHashMap, a Map that does not override it, so the interface default runs
 * get(...) then put(...) on a ConcurrentHashMap backing store; a lost update only duplicates a one-time initialisation
 * that the caller then guards with synchronized(recordReader). That is a miss-only memoizing cache, which since #1634
 * is a PROMPT. E39 is the plain form (get, null check, put), which the fix covers. E38 is the Avro form through the
 * default method. Both are benign by design, so neither should be graded VERDICT.
 */
class MemoViaDefaultComputeControlTest {
    static final class Holder { volatile boolean ready; }

    /** A Map that forwards to a ConcurrentHashMap and, like WeakIdentityHashMap, inherits Map.computeIfAbsent. */
    static final class ForwardingMap extends AbstractMap<String, Holder> {
        private final Map<String, Holder> store = new ConcurrentHashMap<>();
        @Override public Holder get(Object k) { return store.get(k); }
        @Override public Holder put(String k, Holder v) { return store.put(k, v); }
        @Override public Set<Entry<String, Holder>> entrySet() { return store.entrySet(); }
    }

    private final ForwardingMap viaDefault = new ForwardingMap();

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 120_000)
    void e38MemoThroughDefaultComputeIfAbsent() {
        Holder h = viaDefault.computeIfAbsent("k", k -> new Holder());
        synchronized (h) { h.ready = true; }
    }
}
