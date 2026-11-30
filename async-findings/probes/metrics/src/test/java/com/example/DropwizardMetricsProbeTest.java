package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.codahale.metrics.Counter;
import com.codahale.metrics.Histogram;
import com.codahale.metrics.Meter;
import com.codahale.metrics.MetricRegistry;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

class DropwizardMetricsProbeTest {
    private MetricRegistry registry;
    private Counter counter;
    private Meter meter;
    private Histogram histogram;
    private final AtomicInteger recorded = new AtomicInteger();

    @BeforeEach
    void setUp() {
        registry = new MetricRegistry();
        counter = registry.counter("probe.counter");
        meter = registry.meter("probe.meter");
        histogram = registry.histogram("probe.histogram");
    }

    @AfterEach
    void tearDown() {
        assertEquals((long) recorded.get(), counter.getCount(), "a counter increment was lost");
        assertEquals((long) recorded.get(), meter.getCount(), "a meter mark was lost");
        assertEquals((long) recorded.get(), histogram.getCount(), "a histogram update was lost");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void concurrentUpdatesLoseNothing() {
        counter.inc();
        meter.mark();
        histogram.update(1);
        recorded.incrementAndGet();
    }
}
