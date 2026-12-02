package com.example;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import se.deversity.asynctest.AsyncTest;

/**
 * E37. The exact shape of Avro's resolver cache: a ThreadLocal of a wrapper map whose backing store is a
 * ConcurrentHashMap keyed by an identity key wrapper (WeakIdentityHashMap.IdentityWeakReference), with the same shared
 * key object looked up by every thread in its own map. Nothing is shared between threads except the key object, so a
 * correct detector is silent. E35 (a plain ThreadLocal map, string keys) is silent; if E37 fires, the report depends on
 * the wrapper or on keys that are equal across the per-thread maps.
 */
class ThreadLocalWrapperMapControlTest {
    static final class IdKey {
        final Object ref;
        IdKey(Object ref) { this.ref = ref; }
        @Override public int hashCode() { return System.identityHashCode(ref); }
        @Override public boolean equals(Object o) { return o instanceof IdKey k && k.ref == ref; }
    }

    static final class IdentityCache<V> {
        private final Map<IdKey, V> store = new ConcurrentHashMap<>();
        V get(Object key) { return store.get(new IdKey(key)); }
        V put(Object key, V v) { return store.put(new IdKey(key), v); }
    }

    private static final ThreadLocal<IdentityCache<Integer>> LOCAL = ThreadLocal.withInitial(IdentityCache::new);
    private final Object schema = new Object();

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 120_000)
    void e37ThreadLocalIdentityWrapper() {
        IdentityCache<Integer> c = LOCAL.get();
        if (c.get(schema) == null) c.put(schema, 1);
    }
}
