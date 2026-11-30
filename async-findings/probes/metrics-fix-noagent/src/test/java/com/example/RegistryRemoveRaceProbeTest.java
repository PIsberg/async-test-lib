package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.codahale.metrics.Counter;
import com.codahale.metrics.MetricRegistry;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** Invariant: MetricRegistry.counter(name) (get-or-create) never throws while other threads remove the same names. */
class RegistryRemoveRaceProbeTest {
    private MetricRegistry registry;
    private final AtomicInteger errors = new AtomicInteger();
    private final Map<String, StackTraceElement[]> firstByType = new ConcurrentHashMap<>();

    @BeforeEach
    void setUp() {
        registry = new MetricRegistry();
    }

    @AfterEach
    void tearDown() {
        firstByType.forEach((k, st) -> System.out.println("PROBE-EXC " + k + "\n  at " + String.join("\n  at ", java.util.Arrays.stream(st).limit(8).map(String::valueOf).toList())));
        assertEquals(0, errors.get(), "counter()/remove() calls that threw");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void getOrAddWhileRemoving() {
        String name = "c" + ThreadLocalRandom.current().nextInt(4);
        try {
            if (ThreadLocalRandom.current().nextInt(3) == 0) {
                registry.remove(name);
            } else {
                Counter c = registry.counter(name);
                c.inc();
            }
        } catch (RuntimeException e) {
            errors.incrementAndGet();
            firstByType.putIfAbsent(String.valueOf(e), e.getStackTrace());
        }
    }
}
