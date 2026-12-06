package com.example.corpus;

import io.netty.util.HashedWheelTimer;
import org.HdrHistogram.Recorder;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTestRunner;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.example.corpus.LibraryDefectRuns.config;
import static com.example.corpus.LibraryDefectRuns.interruptFindingNames;
import static com.example.corpus.LibraryDefectRuns.interruptFindings;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Three library methods that catch {@link InterruptedException} and drop it, each found by the
 * interrupt detectors (FACT) during the async-findings hunt and confirmed by a plain repro:
 *
 * <ul>
 *   <li>HdrHistogram 2.2.2 {@code WriterReaderPhaser.flipPhase} (report 05, #1874)</li>
 *   <li>Eclipse Collections 13.0.0 {@code ConcurrentHashMap} resize,
 *       {@code ResizeContainer.waitForAllResizers} (report 12, #1878)</li>
 *   <li>Netty 4.2.21 {@code HashedWheelTimer.start} (report 19, #1881)</li>
 * </ul>
 *
 * <p>The agent reports such a handler when its method runs, so each test drives the library the
 * way the probe did and asserts that a finding names the method. Each twin does the same job
 * with JDK code that has no such handler, and must draw no interrupt finding at all: the
 * detectors are not just reporting every thread that runs.
 */
class InterruptSwallowingLibraryDefectTest {

    @Test
    void hdrHistogramFlipPhaseIsReported() throws Throwable {
        Recorder recorder = new Recorder(2);
        Object drain = new Object();
        AsyncFindings findings = AsyncTestRunner.run(config(6, 40).build(), () -> {
            recorder.recordValue(ThreadLocalRandom.current().nextLong(1, 1_000_000L));
            if (ThreadLocalRandom.current().nextInt(4) == 0) {
                synchronized (drain) {
                    recorder.getIntervalHistogram(); // flips the phase with a positive yield
                }
            }
        });
        assertTrue(interruptFindingNames(findings, "WriterReaderPhaser.flipPhase"),
                "no interrupt finding names WriterReaderPhaser.flipPhase: " + interruptFindings(findings));
    }

    @Test
    void eclipseCollectionsResizeIsReported() throws Throwable {
        AtomicReference<org.eclipse.collections.impl.map.mutable.ConcurrentHashMap<Integer, Integer>> map =
                new AtomicReference<>(org.eclipse.collections.impl.map.mutable.ConcurrentHashMap.newMap(2));
        AtomicInteger keys = new AtomicInteger();
        AsyncFindings findings = AsyncTestRunner.run(config(6, 40).build(),
                () -> growTogether(map, keys, () -> org.eclipse.collections.impl.map.mutable.ConcurrentHashMap.newMap(2)));
        assertTrue(interruptFindingNames(findings, "waitForAllResizers"),
                "no interrupt finding names ResizeContainer.waitForAllResizers: " + interruptFindings(findings));
    }

    /** Every worker grows the same map; a large one is swapped for a small one, so resizes keep coming. */
    private static <M extends java.util.Map<Integer, Integer>> void growTogether(
            AtomicReference<M> map, AtomicInteger keys, java.util.function.Supplier<M> small) {
        M current = map.get();
        for (int i = 0; i < 2_000; i++) {
            current.put(keys.incrementAndGet(), i);
        }
        if (current.size() > 50_000) {
            map.compareAndSet(current, small.get());
        }
    }

    @Test
    void nettyHashedWheelTimerStartIsReported() throws Throwable {
        HashedWheelTimer timer = new HashedWheelTimer(1, TimeUnit.MILLISECONDS, 64);
        try {
            AsyncFindings findings = AsyncTestRunner.run(config(6, 20).build(),
                    () -> timer.newTimeout(t -> { }, 1, TimeUnit.MILLISECONDS));
            assertTrue(interruptFindingNames(findings, "HashedWheelTimer.start"),
                    "no interrupt finding names HashedWheelTimer.start: " + interruptFindings(findings));
        } finally {
            timer.stop();
        }
    }

    /** The same three jobs on JDK classes: a sum under a lock, a map growing, a scheduled task. */
    @Test
    void theSameJobsOnJdkClassesDrawNoInterruptFinding() throws Throwable {
        AtomicReference<ConcurrentHashMap<Integer, Integer>> map = new AtomicReference<>(new ConcurrentHashMap<>(2));
        AtomicInteger keys = new AtomicInteger();
        ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1);
        Object drain = new Object();
        long[] sum = new long[1];
        try {
            AsyncFindings findings = AsyncTestRunner.run(config(6, 20).build(), () -> {
                synchronized (drain) {
                    sum[0] += ThreadLocalRandom.current().nextLong(1, 1_000_000L);
                }
                growTogether(map, keys, () -> new ConcurrentHashMap<>(2));
                timer.schedule(() -> { }, 1, TimeUnit.MILLISECONDS);
            });
            assertEquals(java.util.List.of(), interruptFindings(findings));
        } finally {
            timer.shutdownNow();
        }
    }
}
