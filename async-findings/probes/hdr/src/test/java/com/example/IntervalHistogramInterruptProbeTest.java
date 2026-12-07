package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import org.HdrHistogram.Recorder;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;

/**
 * Upstream reproducer: Recorder.getIntervalHistogram() keeps the caller's interrupt flag. Each round one thread
 * samples the recorder 50 times with its interrupt flag set, as a reporting thread being shut down does, while
 * the other threads record values. getIntervalHistogram() calls flipPhase(500000), which sleeps while a writer
 * is inside recordValue.
 */
class IntervalHistogramInterruptProbeTest {
    static volatile Recorder recorder;
    static volatile boolean readerDone;
    static final AtomicInteger role = new AtomicInteger();
    static final LongAdder samples = new LongAdder();
    static final LongAdder lost = new LongAdder();
    static final LongAdder recorded = new LongAdder();

    @BeforeEachInvocation
    void freshRecorder() {
        recorder = new Recorder(3);
        readerDone = false;
        role.set(0);
    }

    @AsyncTest(threads = 6, invocations = 200, timeoutMs = 300_000, useVirtualThreads = false)
    void recordOrSample() {
        if (role.getAndIncrement() == 0) {
            for (int i = 0; i < 50; i++) {
                Thread.currentThread().interrupt();
                recorder.getIntervalHistogram();
                samples.increment();
                if (!Thread.interrupted()) { // reads and clears the flag for the next sample
                    lost.increment();
                }
            }
            readerDone = true;
        } else {
            long v = 0;
            while (!readerDone) {
                recorder.recordValue(1 + (v++ % 1000));
            }
            recorded.add(v);
        }
    }

    @AfterAll
    static void verify() {
        System.out.println("RESULT getIntervalHistogram calls by an interrupted thread=" + samples.sum()
                + " came back with the flag cleared=" + lost.sum() + " values recorded meanwhile=" + recorded.sum());
        assertEquals(0, lost.sum(), "getIntervalHistogram() calls that cleared the caller's interrupt flag");
    }
}
