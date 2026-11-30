package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

class MicrometerSimpleRegistryProbeTest {
    private SimpleMeterRegistry registry;
    private Counter counter;
    private Timer timer;
    private final AtomicInteger recorded = new AtomicInteger();

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        counter = registry.counter("probe.count");
        timer = registry.timer("probe.timer");
    }

    @AfterEach
    void tearDown() {
        assertEquals((double) recorded.get(), counter.count(), "a counter increment was lost");
        assertEquals((long) recorded.get(), timer.count(), "a timer recording was lost");
        registry.close();
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void concurrentRecordingLosesNothing() {
        counter.increment();
        timer.record(Duration.ofNanos(100));
        recorded.incrementAndGet();
    }
}
