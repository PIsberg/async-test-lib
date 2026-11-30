package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.TypeCache;
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Invariants for Byte Buddy's TypeCache: findOrInsert(loader, key, generator, monitor) generates once per key and
 * every caller gets that class; findOrInsert without a monitor may generate more than once but every caller still
 * gets the one class that won.
 */
class ByteBuddyTypeCacheProbeTest {
    private TypeCache<Integer> locked;
    private TypeCache<Integer> unlocked;
    private ClassLoader loader;
    private final Object monitor = new Object();
    private final Map<Integer, AtomicInteger> generated = new ConcurrentHashMap<>();
    private final Map<Integer, Class<?>> firstLocked = new ConcurrentHashMap<>();
    private final Map<Integer, Class<?>> firstUnlocked = new ConcurrentHashMap<>();
    private final AtomicInteger mismatches = new AtomicInteger();
    private final AtomicInteger errors = new AtomicInteger();

    @BeforeEach
    void setUp() {
        locked = new TypeCache<>(TypeCache.Sort.SOFT);
        unlocked = new TypeCache<>(TypeCache.Sort.SOFT);
        loader = getClass().getClassLoader();
    }

    private Class<?> make(int key) {
        return new ByteBuddy().subclass(Object.class).name("com.example.gen.T" + key + "_" + System.nanoTime() + "_" + ThreadLocalRandom.current().nextInt(Integer.MAX_VALUE))
                .make().load(loader, ClassLoadingStrategy.Default.WRAPPER).getLoaded();
    }

    @AfterEach
    void tearDown() {
        assertEquals(0, errors.get(), "calls that threw");
        generated.forEach((k, n) -> assertEquals(1, n.get(), "locked findOrInsert generated key " + k + " " + n.get() + " times"));
        assertEquals(0, mismatches.get(), "callers that got a different class for one key");
    }

    @AsyncTest(threads = 6, invocations = 200, detectAll = true, timeoutMs = 300_000)
    void findOrInsert() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        try {
            int k = r.nextInt(16);
            Class<?> a = locked.findOrInsert(loader, k, () -> {
                generated.computeIfAbsent(k, x -> new AtomicInteger()).incrementAndGet();
                return make(k);
            }, monitor);
            Class<?> pa = firstLocked.putIfAbsent(k, a);
            if (pa != null && pa != a) mismatches.incrementAndGet();
            int u = r.nextInt(16);
            Class<?> b = unlocked.findOrInsert(loader, u, () -> make(100 + u));
            Class<?> pb = firstUnlocked.putIfAbsent(u, b);
            if (pb != null && pb != b) mismatches.incrementAndGet();
        } catch (RuntimeException e) {
            errors.incrementAndGet();
            e.printStackTrace();
        }
    }
}
