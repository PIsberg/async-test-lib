package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.prometheus.metrics.core.metrics.Counter;
import io.prometheus.metrics.core.metrics.Histogram;
import io.prometheus.metrics.model.snapshots.CounterSnapshot;
import io.prometheus.metrics.model.snapshots.HistogramSnapshot;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** Invariants: labelled counter increments and histogram observations (classic and native) are all counted, also while scraped. */
class PrometheusCounterHistogramProbeTest {
    private Counter counter;
    private Histogram histogram;
    private final AtomicInteger incs = new AtomicInteger();
    private final AtomicInteger observations = new AtomicInteger();

    @BeforeEach
    void setUp() {
        counter = Counter.builder().name("probe_total").labelNames("k").build();
        histogram = Histogram.builder().name("probe_seconds").build();
    }

    @AfterEach
    void tearDown() {
        double c = 0;
        for (CounterSnapshot.CounterDataPointSnapshot d : counter.collect().getDataPoints()) c += d.getValue();
        long n = 0;
        for (HistogramSnapshot.HistogramDataPointSnapshot d : histogram.collect().getDataPoints()) n += d.getCount();
        assertEquals(incs.get(), c, 0.0, "counter increments");
        assertEquals(observations.get(), n, "histogram observations");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void countsEverything() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        counter.labelValues("v" + r.nextInt(16)).inc();
        incs.incrementAndGet();
        histogram.observe(r.nextDouble() * 10);
        observations.incrementAndGet();
        if (r.nextInt(20) == 0) {
            histogram.collect();
            counter.collect();
        }
    }
}
