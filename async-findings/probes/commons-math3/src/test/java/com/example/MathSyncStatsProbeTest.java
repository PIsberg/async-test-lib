package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.atomic.AtomicInteger;
import org.apache.commons.math3.stat.descriptive.SynchronizedDescriptiveStatistics;
import org.apache.commons.math3.stat.descriptive.SynchronizedMultivariateSummaryStatistics;
import org.apache.commons.math3.stat.descriptive.SynchronizedSummaryStatistics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** The classes the library names Synchronized*: N adds of integers from 6 threads must give an exact count, sum and mean. */
class MathSyncStatsProbeTest {
    SynchronizedSummaryStatistics summary;
    SynchronizedDescriptiveStatistics descriptive;
    SynchronizedMultivariateSummaryStatistics multi;
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();

    @BeforeEach
    void setUp() {
        summary = new SynchronizedSummaryStatistics();
        descriptive = new SynchronizedDescriptiveStatistics();
        multi = new SynchronizedMultivariateSummaryStatistics(2, false);
    }

    @AfterEach
    void check() {
        int n = bodies.get();
        double sum = (double) n * (n + 1) / 2;
        System.out.println("PROBE bodies=" + n + " summaryN=" + summary.getN() + " summarySum=" + summary.getSum()
                + " descN=" + descriptive.getN() + " descSum=" + descriptive.getSum() + " multiN=" + multi.getN() + " errors=" + errors);
        assertEquals(0, errors.get(), "a stats call threw");
        assertEquals(n, summary.getN(), "SynchronizedSummaryStatistics lost an add");
        assertEquals(sum, summary.getSum(), 0.0, "SynchronizedSummaryStatistics sum");
        assertEquals(n, descriptive.getN(), "SynchronizedDescriptiveStatistics lost an add");
        assertEquals(sum, descriptive.getSum(), 0.0, "SynchronizedDescriptiveStatistics sum");
        assertEquals(n, multi.getN(), "SynchronizedMultivariateSummaryStatistics lost an add");
        assertEquals(sum, multi.getSum()[0], 0.0, "multivariate sum");
    }

    @AsyncTest(threads = 6, invocations = 400, detectAll = true, timeoutMs = 300_000)
    void body() {
        int n = bodies.incrementAndGet();
        try {
            summary.addValue(n);
            descriptive.addValue(n);
            multi.addValue(new double[] {n, -n});
            summary.getMean();
            descriptive.getMean();
            descriptive.getPercentile(50);
            multi.getMean();
        } catch (Throwable e) {
            errors.incrementAndGet();
            if (errors.get() < 4) System.out.println("PROBE error " + e);
        }
    }
}
