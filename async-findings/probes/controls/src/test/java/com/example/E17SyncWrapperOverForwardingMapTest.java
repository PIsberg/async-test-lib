package com.example;

import java.util.AbstractMap;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** StringConverter shape: Collections.synchronizedMap around a forwarding map around a WeakHashMap. */
class E17SyncWrapperOverForwardingMapTest {
    /** XStream 1.4.21 core.util.WeakCache shape: a Map that forwards to a WeakHashMap it owns. */
    static final class Forwarding extends AbstractMap<String, String> {
        private final Map<String, String> map = new WeakHashMap<>();
        @Override public String get(Object key) { return map.get(key); }
        @Override public String put(String key, String value) { return map.put(key, value); }
        @Override public Set<Entry<String, String>> entrySet() { return map.entrySet(); }
    }

    private Map<String, String> cache;

    @BeforeEach void setUp() { cache = Collections.synchronizedMap(new Forwarding()); }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void intern() {
        String s = String.valueOf(ThreadLocalRandom.current().nextInt(64));
        if (cache.get(s) == null) {
            cache.put(s, s);
        }
    }
}
