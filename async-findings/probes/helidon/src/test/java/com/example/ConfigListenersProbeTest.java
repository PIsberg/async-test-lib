package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.helidon.config.Config;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AfterEachInvocation;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;

/**
 * Each round opens a file config source polled every 5 ms; 16 threads register 200 onChange listeners each at once.
 * Then the file changes once, and every registered listener must be called. Fails on 27.0.2.
 */
class ConfigListenersProbeTest {
    static final int THREADS = 16, PER_THREAD = 200;
    static final AtomicInteger ids = new AtomicInteger(), rounds = new AtomicInteger();
    static final LongAdder lost = new LongAdder();
    static volatile Path file;
    static volatile Config config;
    static volatile Set<Integer> called;

    @BeforeEachInvocation
    void freshConfig() throws Exception {
        file = Files.createTempDirectory("helidon").resolve("app.properties");
        Cfg.write(file, 0);
        config = Lst.open(file);
        called = ConcurrentHashMap.newKeySet();
        ids.set(0);
    }

    @AsyncTest(threads = THREADS, invocations = 5, timeoutMs = 120_000)
    void registerListeners() {
        for (int i = 0; i < PER_THREAD; i++) {
            int id = ids.getAndIncrement();
            config.get("pair").onChange(changed -> called.add(id));
        }
    }

    @AfterEachInvocation
    void everyListenerIsCalled() throws Exception {
        Cfg.write(file, 1);
        int registered = ids.get();
        for (int w = 0; w < 100 && called.size() < registered; w++) Thread.sleep(20);
        Thread.sleep(200);
        lost.add(registered - called.size());
        rounds.incrementAndGet();
    }

    @AfterAll
    static void verify() {
        System.out.println("RESULT rounds=" + rounds + " listeners registered=" + rounds.get() * THREADS * PER_THREAD + " never called=" + lost);
        assertEquals(0, lost.sum(), "registered onChange listeners that were never called");
    }
}
