package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import javassist.ClassPool;
import javassist.CtClass;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** Invariant: a shared ClassPool's get(name) returns one CtClass per name from every thread and never throws. */
class JavassistClassPoolProbeTest {
    private static final String[] NAMES = {
        "java.lang.String", "java.util.ArrayList", "java.util.HashMap", "java.util.concurrent.ConcurrentHashMap",
        "java.lang.Thread", "java.io.File", "java.net.URI", "java.time.Instant"};
    private ClassPool pool;
    private final Map<String, CtClass> first = new ConcurrentHashMap<>();
    private final AtomicInteger mismatches = new AtomicInteger();
    private final AtomicInteger errors = new AtomicInteger();

    @BeforeEach
    void setUp() {
        pool = new ClassPool(true);
    }

    @AfterEach
    void tearDown() {
        assertEquals(0, errors.get(), "get calls that threw");
        assertEquals(0, mismatches.get(), "get(name) returned a second CtClass for one name");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void get() {
        String n = NAMES[ThreadLocalRandom.current().nextInt(NAMES.length)];
        try {
            CtClass c = pool.get(n);
            CtClass prev = first.putIfAbsent(n, c);
            if (prev != null && prev != c) mismatches.incrementAndGet();
            c.getSuperclass();
        } catch (Exception e) {
            errors.incrementAndGet();
            e.printStackTrace();
        }
    }
}
