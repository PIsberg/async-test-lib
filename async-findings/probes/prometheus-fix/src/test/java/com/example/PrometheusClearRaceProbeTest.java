package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.prometheus.metrics.core.metrics.Counter;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Invariant: after any mix of inc() and clear() on an unlabelled Counter, once quiescent, one more inc()
 * is visible in collect(). A noLabels cache left pointing at a data point clear() removed would swallow it.
 */
class PrometheusClearRaceProbeTest {
    private Counter counter;

    @BeforeEach
    void setUp() {
        counter = Counter.builder().name("clear_probe_total").build();
    }

    private double value() {
        return counter.collect().getDataPoints().get(0).getValue();
    }

    @AfterEach
    void tearDown() {
        double before = value();
        counter.inc();
        double after = value();
        assertEquals(before + 1, after, 0.0, "an inc() after the run is not visible in collect()");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void incAndClear() {
        if (ThreadLocalRandom.current().nextInt(8) == 0) {
            counter.clear();
        } else {
            counter.inc();
        }
    }
}
