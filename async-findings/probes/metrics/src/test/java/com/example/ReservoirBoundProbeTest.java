package com.example;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.codahale.metrics.ExponentiallyDecayingReservoir;
import com.codahale.metrics.Histogram;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

class ReservoirBoundProbeTest {
    static final int BOUND = 4;
    private Histogram histogram;
    private final AtomicInteger recorded = new AtomicInteger();

    @BeforeEach
    void setUp() {
        histogram = new Histogram(new ExponentiallyDecayingReservoir(BOUND, 0.015));
    }

    @AfterEach
    void tearDown() {
        int size = histogram.getSnapshot().size();
        assertTrue(size <= BOUND, "reservoir holds " + size + " samples, bound is " + BOUND);
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void boundedReservoirStaysBounded() {
        histogram.update(recorded.incrementAndGet());
    }
}
