package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** Invariant: ConfigFactory.load() always sees the system property, also while another thread calls invalidateCaches(). */
class ConfigFactoryCacheProbeTest {
    private final AtomicInteger wrong = new AtomicInteger();
    private final AtomicInteger errors = new AtomicInteger();
    private final Map<String, StackTraceElement[]> firstByType = new ConcurrentHashMap<>();

    @BeforeEach
    void setUp() {
        System.setProperty("probe.key", "expected");
        ConfigFactory.invalidateCaches();
    }

    @AfterEach
    void tearDown() {
        firstByType.forEach((k, st) -> System.out.println("PROBE-EXC " + k + "\n  at " + String.join("\n  at ", java.util.Arrays.stream(st).limit(10).map(String::valueOf).toList())));
        assertEquals(0, errors.get(), "load()/invalidateCaches() calls that threw");
        assertEquals(0, wrong.get(), "loads without the system property");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void loadWhileInvalidating() {
        try {
            if (ThreadLocalRandom.current().nextInt(10) == 0) {
                ConfigFactory.invalidateCaches();
            } else {
                Config c = ConfigFactory.load();
                if (!c.hasPath("probe.key") || !"expected".equals(c.getString("probe.key"))) wrong.incrementAndGet();
            }
        } catch (RuntimeException e) {
            errors.incrementAndGet();
            firstByType.putIfAbsent(String.valueOf(e), e.getStackTrace());
        }
    }
}
