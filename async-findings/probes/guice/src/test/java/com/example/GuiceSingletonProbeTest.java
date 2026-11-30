package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.google.inject.AbstractModule;
import com.google.inject.Guice;
import com.google.inject.Injector;
import com.google.inject.Provider;
import jakarta.inject.Singleton;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Invariant: a @Singleton (just-in-time binding, created on first request) and a provider bound in
 * Singleton scope are each constructed once per injector, and every caller gets that one instance.
 */
class GuiceSingletonProbeTest {
    static final AtomicInteger[] CONSTRUCTED = new AtomicInteger[5];
    @Singleton public static class Svc0 { public Svc0() { CONSTRUCTED[0].incrementAndGet(); } }
    @Singleton public static class Svc1 { public Svc1() { CONSTRUCTED[1].incrementAndGet(); } }
    @Singleton public static class Svc2 { public Svc2() { CONSTRUCTED[2].incrementAndGet(); } }
    @Singleton public static class Svc3 { public Svc3() { CONSTRUCTED[3].incrementAndGet(); } }

    static final class Product { }

    private Injector injector;
    private final AtomicInteger providerCalls = new AtomicInteger();
    private final Map<Class<?>, Object> seen = new ConcurrentHashMap<>();
    private final AtomicInteger mismatches = new AtomicInteger();
    private final AtomicInteger errors = new AtomicInteger();

    @BeforeEach
    void setUp() {
        for (int i = 0; i < CONSTRUCTED.length; i++) {
            CONSTRUCTED[i] = new AtomicInteger();
        }
        injector = Guice.createInjector(new AbstractModule() {
            @Override
            protected void configure() {
                bind(Product.class).toProvider((Provider<Product>) () -> {
                    providerCalls.incrementAndGet();
                    return new Product();
                }).in(com.google.inject.Singleton.class);
            }
        });
    }

    @AfterEach
    void tearDown() {
        for (int i = 0; i < 4; i++) {
            assertEquals(1, CONSTRUCTED[i].get(), "Svc" + i + " constructions");
        }
        assertEquals(1, providerCalls.get(), "Singleton-scoped provider calls");
        assertEquals(0, mismatches.get(), "callers that got a different instance");
        assertEquals(0, errors.get(), "getInstance calls that threw");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void singletonsAreSingle() {
        Class<?>[] types = {Svc0.class, Svc1.class, Svc2.class, Svc3.class, Product.class};
        Class<?> t = types[ThreadLocalRandom.current().nextInt(types.length)];
        try {
            Object o = injector.getInstance(t);
            Object prev = seen.putIfAbsent(t, o);
            if (prev != null && prev != o) {
                mismatches.incrementAndGet();
            }
        } catch (RuntimeException e) {
            errors.incrementAndGet();
            e.printStackTrace();
        }
    }
}
