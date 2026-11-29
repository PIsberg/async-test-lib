package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.commons.configuration2.BaseConfiguration;
import org.apache.commons.configuration2.sync.ReadWriteSynchronizer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Invariant: with a ReadWriteSynchronizer (the documented way to make a configuration thread-safe),
 * every addProperty lands, and reads never fail.
 */
class ConfigurationSynchronizerProbeTest {
    private BaseConfiguration config;
    private final AtomicInteger adds = new AtomicInteger();
    private final AtomicInteger readErrors = new AtomicInteger();
    private final AtomicInteger listErrors = new AtomicInteger();
    private final java.util.Map<String, StackTraceElement[]> firstByType = new java.util.concurrent.ConcurrentHashMap<>();

    @BeforeEach
    void setUp() {
        config = new BaseConfiguration();
        config.setSynchronizer(new ReadWriteSynchronizer());
    }

    @AfterEach
    void tearDown() {
        int total = 0;
        for (int k = 0; k < 8; k++) {
            total += config.getList("key" + k).size();
        }
        assertEquals(adds.get(), total, "values added vs values stored");
        firstByType.forEach((k, st) -> System.out.println("PROBE-EXC " + k + "\n  at " + String.join("\n  at ", java.util.Arrays.stream(st).limit(8).map(String::valueOf).toList())));
        assertEquals(0, listErrors.get(), "getList calls that threw");
        assertEquals(0, readErrors.get(), "getKeys iterations that threw");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void addsLandAndReadsWork() {
        int k = ThreadLocalRandom.current().nextInt(8);
        config.addProperty("key" + k, Thread.currentThread().getName());
        adds.incrementAndGet();
        try {
            config.getList("key" + ThreadLocalRandom.current().nextInt(8));
        } catch (RuntimeException e) {
            listErrors.incrementAndGet();
            firstByType.putIfAbsent("getList " + e, e.getStackTrace());
        }
        try {
            config.getKeys().forEachRemaining(x -> { });
        } catch (RuntimeException e) {
            readErrors.incrementAndGet();
            firstByType.putIfAbsent("getKeys " + e, e.getStackTrace());
        }
    }
}
