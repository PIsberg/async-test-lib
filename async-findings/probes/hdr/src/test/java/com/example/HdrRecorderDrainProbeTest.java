package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import org.HdrHistogram.Histogram;
import org.HdrHistogram.Recorder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

class HdrRecorderDrainProbeTest {
    private Recorder recorder;
    private final Object drainLock = new Object();
    private final AtomicLong recorded = new AtomicLong();
    private final AtomicLong drained = new AtomicLong();

    @BeforeEach
    void setUp() {
        recorder = new Recorder(2);
    }

    private void drain() {
        synchronized (drainLock) {
            Histogram h = recorder.getIntervalHistogram();
            drained.addAndGet(h.getTotalCount());
        }
    }

    @AfterEach
    void tearDown() {
        drain();
        assertEquals(recorded.get(), drained.get(), "a recorded value was lost across the interval drains");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 60000)
    void recordWhileDraining() {
        recorder.recordValue(ThreadLocalRandom.current().nextLong(1, 1_000_000L));
        recorded.incrementAndGet();
        if (ThreadLocalRandom.current().nextInt(10) == 0) {
            drain();
        }
    }
}
