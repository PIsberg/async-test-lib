package com.example.regressions.datasketches;

// caught-by #1884: MISS compact() throws and no detector reports it

import com.example.regressions.usefulness.Usefulness;
import org.apache.datasketches.theta.UpdatableThetaSketch;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static com.example.regressions.datasketches.Runs.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Apache DataSketches 9.1.0: the concurrent theta sketch is documented to "serve queries at any
 * time", and {@code compact()} on the shared sketch throws {@code ArrayIndexOutOfBoundsException}
 * while local sketches propagate into it (async-findings report 25, #1884). The corpus pins the same
 * defect in 7.0.1, the newest release its Java 21 leg can load (#1711).
 *
 * <p>Pinned as a miss: with the library woven and every detector on, the defect happens in the run
 * and nothing reports it. Six workers update a local sketch each and every second body also
 * compacts the shared one. The day a detector reports it, this test fails and the row moves.
 *
 * <p>The twin runs the same readers on a sketch filled beforehand, with no writer left: every
 * {@code compact()} returns, so the throws above come from the concurrent writes.
 */
class CompactWhileWritingTest {

    private static final int THREADS = 6;
    private static final int ROUNDS = 40;
    private static final int NOMINAL_ENTRIES = 1 << 15;
    private static final int UPDATES_PER_BODY = 8;

    private static UpdatableThetaSketch sharedSketch() {
        return UpdatableThetaSketch.builder().setNominalEntries(NOMINAL_ENTRIES).buildShared();
    }

    private static UpdatableThetaSketch localOf(UpdatableThetaSketch shared) {
        return UpdatableThetaSketch.builder().setNominalEntries(NOMINAL_ENTRIES).buildLocal(shared);
    }

    /** The usefulness comparison leaves a recorded miss out: it measures catches, and here is none. */
    @Test
    @Tag("recorded-miss")
    void compactThrowsWhileWritersUpdateAndNoDetectorReportsIt() throws Throwable {
        UpdatableThetaSketch shared = sharedSketch();
        ThreadLocal<UpdatableThetaSketch> local = ThreadLocal.withInitial(() -> localOf(shared));
        AtomicLong keys = new AtomicLong();
        AtomicInteger bodies = new AtomicInteger();
        AtomicInteger thrown = new AtomicInteger();
        long eventsBefore = TelemetryRegistry.publishedEvents();
        try (AsyncFindings findings = AsyncFindings.collect()) {
            Usefulness.run(config(THREADS, ROUNDS).build(), () -> {
                boolean reads = bodies.getAndIncrement() % 2 == 0;
                UpdatableThetaSketch mine = local.get();
                for (int i = 0; i < UPDATES_PER_BODY; i++) {
                    mine.update(keys.getAndIncrement());
                }
                if (reads) {
                    try {
                        shared.compact();
                    } catch (ArrayIndexOutOfBoundsException theDefect) {
                        thrown.incrementAndGet();
                    }
                }
            });
            assertNotEquals(0, thrown.get(), "compact() never threw, so the silence below says nothing");
            assertTrue(TelemetryRegistry.publishedEvents() > eventsBefore,
                    "no woven event was published, so the silence below would mean the agent is off");
            assertEquals(List.of(), findings.violations(),
                    "a detector now reports on this run: if it names the sketch, the miss is closed");
        }
    }

    @Test
    void compactOnASketchNobodyWritesReturns() throws Throwable {
        UpdatableThetaSketch shared = sharedSketch();
        UpdatableThetaSketch writer = localOf(shared);
        for (long key = 0; key < 4 * NOMINAL_ENTRIES; key++) {
            writer.update(key);
        }
        awaitQuiet(shared);
        AtomicInteger started = new AtomicInteger();
        AtomicInteger compacted = new AtomicInteger();
        Usefulness.run(config(THREADS, ROUNDS).build(), () -> {
            started.incrementAndGet();
            assertTrue(shared.compact().getRetainedEntries(true) > 0);
            compacted.incrementAndGet();
        });
        assertNotEquals(0, started.get());
        assertEquals(started.get(), compacted.get());
    }

    /** Waits until the background propagation has finished: the count stands still for 500 ms. */
    private static void awaitQuiet(UpdatableThetaSketch shared) throws InterruptedException {
        long deadline = System.nanoTime() + 30_000_000_000L;
        int before = -1;
        int same = 0;
        while (same < 10) {
            assertTrue(System.nanoTime() < deadline, "the shared sketch never settled");
            int now = shared.getRetainedEntries(true);
            same = now == before && now > 0 ? same + 1 : 0;
            before = now;
            Thread.sleep(50);
        }
    }
}
