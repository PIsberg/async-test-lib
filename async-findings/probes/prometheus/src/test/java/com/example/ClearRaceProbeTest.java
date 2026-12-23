package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.prometheus.metrics.core.metrics.Counter;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AfterEachInvocation;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;

/**
 * Each round builds a fresh unlabelled Counter. 4 threads released together call inc() 50 times each, with one call in
 * eight a clear() instead. No call may throw, and once they are done one more inc() must show up in collect().
 * Fails on 1.10.0.
 */
class ClearRaceProbeTest {
    static volatile Counter counter;
    static final LongAdder npe = new LongAdder(), lostRounds = new LongAdder();

    @BeforeEachInvocation
    void freshCounter() {
        counter = Counter.builder().name("clear_probe_total").build();
    }

    @AsyncTest(threads = 4, invocations = 1000, timeoutMs = 300_000, useVirtualThreads = false)
    void incAndClear() {
        for (int i = 0; i < 50; i++) {
            try {
                if (ThreadLocalRandom.current().nextInt(8) == 0) counter.clear();
                else counter.inc();
            } catch (NullPointerException e) {
                npe.increment();
            }
        }
    }

    @AfterEachInvocation
    void aLaterIncIsVisible() {
        double before = value();
        counter.inc();
        if (value() != before + 1) lostRounds.increment();
    }

    private static double value() {
        var points = counter.collect().getDataPoints();
        return points.isEmpty() ? 0 : points.get(0).getValue();
    }

    @AfterAll
    static void verify() {
        System.out.println("RESULT rounds=1000 calls that threw NullPointerException=" + npe + " counters where a later inc() never showed in collect()=" + lostRounds);
        assertEquals("0 NPE, 0 lost", npe.sum() + " NPE, " + lostRounds.sum() + " lost");
    }
}
