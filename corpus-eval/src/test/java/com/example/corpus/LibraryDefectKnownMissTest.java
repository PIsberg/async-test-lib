package com.example.corpus;

// caught-by #1884: MISS compact() throws and no detector reports it

import org.apache.datasketches.theta.UpdateSketch;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A confirmed third-party defect that no detector names, pinned as a miss (#1707).
 *
 * <p>DataSketches documents its shared theta sketch as able to "serve queries at any time", and
 * {@code compact()} on it throws {@code ArrayIndexOutOfBoundsException} while writers update
 * (async-findings report 25). The defect was found by counting exceptions. This class holds two
 * facts at once: the defect happens in this very run, and every detector stays silent on it. The
 * first is what makes the second a miss rather than nothing to see.
 *
 * <p>The day a detector reports it, this class fails, and the row belongs in
 * {@link CorpusAgentPairLaneTest} as a firing pair beside the JGroups and MINA ones.
 */
class LibraryDefectKnownMissTest {

    private static final int NOMINAL_ENTRIES = 1 << 15;
    private static final int UPDATES_PER_BODY = 8;

    private static final UpdateSketch SHARED =
            UpdateSketch.builder().setNominalEntries(NOMINAL_ENTRIES).buildShared();
    private static final ThreadLocal<UpdateSketch> LOCAL = ThreadLocal.withInitial(
            () -> UpdateSketch.builder().setNominalEntries(NOMINAL_ENTRIES).buildLocal(SHARED));

    private static final AtomicLong KEYS = new AtomicLong();
    private static final AtomicInteger BODIES = new AtomicInteger();
    private static final AtomicInteger THROWN = new AtomicInteger();

    private static AsyncFindings findings;
    private static long eventsBefore;

    @BeforeAll
    static void collect() {
        findings = AsyncFindings.collect();
        eventsBefore = TelemetryRegistry.publishedEvents();
    }

    /** Every thread writes through its own local sketch; every second body also reads. */
    @AsyncTest(threads = 6, invocations = 40, timeoutMs = 20_000, detectAll = true)
    void compactWhileOtherThreadsWrite() {
        boolean reads = BODIES.getAndIncrement() % 2 == 0;
        UpdateSketch local = LOCAL.get();
        for (int i = 0; i < UPDATES_PER_BODY; i++) {
            local.update(KEYS.getAndIncrement());
        }
        if (reads) {
            try {
                SHARED.compact();
            } catch (RuntimeException theDefect) {
                THROWN.incrementAndGet();
            }
        }
    }

    @AfterAll
    static void theDefectHappenedAndNothingNamedIt() throws InterruptedException {
        try {
            assertNotEquals(0, THROWN.get(),
                    "compact() never threw, so this run says nothing about what detectors see");
            assertTrue(TelemetryRegistry.publishedEvents() > eventsBefore,
                    "no woven event was published, so the silence below would mean the agent is off");
            assertEquals(List.of(), findings.violations(),
                    "a detector now reports on this run. If it names the sketch, the miss is "
                            + "closed: move it to CorpusAgentPairLaneTest as a firing pair. If it "
                            + "names something else, that is new noise on this library");
            assertCompactSucceedsOnceQuiet();
        } finally {
            findings.close();
        }
    }

    /** The control: with no writer left, the same call works, so the throws were the concurrency. */
    private static void assertCompactSucceedsOnceQuiet() throws InterruptedException {
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (true) {
            try {
                assertTrue(SHARED.compact().getRetainedEntries(true) > 0);
                return;
            } catch (RuntimeException stillPropagating) {
                if (System.nanoTime() > deadline) {
                    throw stillPropagating;
                }
                Thread.sleep(50);
            }
        }
    }
}
