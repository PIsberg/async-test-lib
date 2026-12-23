package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.report.Violation;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Writes that rest on a stale check or read of a file, and the orders that are fine (#2034, #1975). */
class FileCheckThenActDetectorTest {

    private static final Path MODEL = Path.of("cache", "model.bin");

    private final FileCheckThenActDetector detector = new FileCheckThenActDetector();
    private final ExecutorService first = Executors.newSingleThreadExecutor();
    private final ExecutorService second = Executors.newSingleThreadExecutor();

    @AfterEach
    void stopThreads() {
        first.shutdownNow();
        second.shutdownNow();
    }

    /** Runs one step on {@code thread} and waits for it, so the steps happen in the order written. */
    private static void on(ExecutorService thread, Runnable step) throws Exception {
        thread.submit(step).get();
    }

    private List<Violation> findings() {
        return detector.analyze().structuredViolations;
    }

    private void assertSilent() {
        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void aWithdrawnWriteIsNoWriteAndOnlyTheCallersOwnIsWithdrawn() throws Exception {
        on(first, () -> detector.recordCheckedAbsent(MODEL));
        on(second, () -> detector.recordCheckedAbsent(MODEL));
        long[] starts = new long[2];
        on(first, () -> {
            starts[0] = detector.moment();
            detector.recordObservedWrite(MODEL, starts[0], true, true, true);
        });
        on(second, () -> {
            starts[1] = detector.moment();
            detector.recordObservedWrite(MODEL, starts[1], true, true, true);
        });
        on(first, () -> detector.withdrawWrite(MODEL, starts[1])); // the other thread's: stays
        assertEquals(1, findings().size(), findings()::toString);

        on(second, () -> detector.withdrawWrite(MODEL.toAbsolutePath(), starts[1])); // the same file, named absolutely
        assertSilent();
    }

    @Test
    void twoThreadsThatBothFoundNoFileAndBothWroteItAreReported() throws Exception {
        on(first, () -> detector.recordCheckedAbsent(MODEL));
        on(second, () -> detector.recordCheckedAbsent(MODEL));
        on(first, () -> detector.recordWrite(MODEL));
        on(second, () -> detector.recordWrite(MODEL));

        assertEquals(1, findings().size(), findings()::toString);
        Violation v = findings().get(0);
        assertEquals(IssueSeverity.MEDIUM, v.severity());
        assertEquals("staleAbsence", v.attributes().get("issue"));
        assertEquals("model.bin", v.attributes().get("file"));
        assertEquals(1, v.attributes().get("count"), "the second write is the one that rested on a stale check");
        assertTrue(String.valueOf(v.attributes().get("location")).contains("FileCheckThenActDetectorTest"), v::toString);
        assertTrue(detector.analyze().toString().contains("ATOMIC_MOVE"), "the report names the fix");
    }

    @Test
    void aReadWrittenBackAfterAnotherThreadsWriteIsALostUpdate() throws Exception {
        on(first, () -> detector.recordRead(MODEL));
        on(second, () -> detector.recordRead(MODEL));
        on(second, () -> detector.recordWrite(MODEL));
        on(first, () -> detector.recordWrite(MODEL));

        assertEquals(1, findings().size(), findings()::toString);
        assertEquals("lostUpdate", findings().get(0).attributes().get("issue"));
    }

    @Test
    void oneThreadAfterTheOtherIsSilent() throws Exception {
        on(first, () -> detector.recordCheckedAbsent(MODEL));
        on(first, () -> detector.recordWrite(MODEL));
        on(second, () -> detector.recordRead(MODEL));
        on(second, () -> detector.recordWrite(MODEL));
        on(first, () -> detector.recordRead(MODEL));
        on(first, () -> detector.recordWrite(MODEL));

        assertSilent();
    }

    @Test
    void aFileDeletedAndFoundAbsentAgainIsSilent() throws Exception {
        on(first, () -> detector.recordWrite(MODEL));
        on(second, () -> detector.recordCheckedAbsent(MODEL));
        on(second, () -> detector.recordWrite(MODEL));

        assertSilent();
    }

    @Test
    void aWriteStillRunningWhenTheCheckAnsweredAbsentCounts() throws Exception {
        long writeStarts = detector.moment();
        on(second, () -> detector.recordCheckedAbsent(MODEL));
        on(first, () -> detector.recordObservedWrite(MODEL, writeStarts, true, true, true));
        on(second, () -> detector.recordWrite(MODEL));

        assertEquals(1, findings().size(), findings()::toString);
    }

    @Test
    void aWriteThatFailedBecauseTheFileHadAppearedIsReported() throws Exception {
        on(first, () -> detector.recordCheckedAbsent(MODEL));
        on(second, () -> detector.recordCheckedAbsent(MODEL));
        long failing = detector.moment();
        on(second, () -> detector.recordWrite(MODEL));
        on(first, () -> detector.recordObservedWrite(MODEL, failing, true, true, false));

        assertEquals(1, findings().size(), findings()::toString);
        assertEquals("staleAbsence", findings().get(0).attributes().get("issue"));
    }

    @Test
    void aWriteThatFailedChangedNothingForAnyoneElse() throws Exception {
        on(second, () -> detector.recordCheckedAbsent(MODEL));
        on(first, () -> detector.recordObservedWrite(MODEL, detector.moment(), true, true, false));
        on(second, () -> detector.recordWrite(MODEL));
        assertSilent();

        on(second, () -> detector.recordRead(MODEL));
        on(first, () -> detector.recordWrite(MODEL));
        on(second, () -> detector.recordObservedWrite(MODEL, detector.moment(), true, true, false));
        assertSilent();
    }

    @Test
    void aReadThatOverlapsTheWriteMayHaveSeenItAndIsSilent() throws Exception {
        long writeStarts = detector.moment();
        on(second, () -> detector.recordRead(MODEL));
        on(first, () -> detector.recordObservedWrite(MODEL, writeStarts, true, true, true));
        on(second, () -> detector.recordWrite(MODEL));

        assertSilent();
    }

    @Test
    void anAppendOrACreateNewDecidesInTheFileSystem() throws Exception {
        on(second, () -> detector.recordCheckedAbsent(MODEL));
        on(first, () -> detector.recordWrite(MODEL));
        on(second, () -> detector.recordObservedWrite(MODEL, detector.moment(), true, false, true));

        assertSilent();
    }

    @Test
    void aMoveIntoPlaceIsFineAfterAnAbsenceAndNotAfterARead() throws Exception {
        on(second, () -> detector.recordCheckedAbsent(MODEL));
        on(first, () -> detector.recordWrite(MODEL));
        on(second, () -> detector.recordObservedWrite(MODEL, detector.moment(), false, true, true));
        assertSilent();

        on(second, () -> detector.recordRead(MODEL));
        on(first, () -> detector.recordWrite(MODEL));
        on(second, () -> detector.recordObservedWrite(MODEL, detector.moment(), false, true, true));
        assertEquals("lostUpdate", findings().get(0).attributes().get("issue"));
    }

    @Test
    void onePathSpeltTwoWaysIsOneFileAndTwoPathsAreTwo() throws Exception {
        Path other = MODEL.resolveSibling("other.bin");
        on(second, () -> detector.recordCheckedAbsent(other));
        on(first, () -> detector.recordWrite(MODEL));
        on(second, () -> detector.recordWrite(other));
        assertSilent();

        on(second, () -> detector.recordCheckedAbsent(MODEL.resolveSibling("x").resolveSibling(Path.of("..", "cache",
                "model.bin"))));
        on(first, () -> detector.recordWrite(MODEL));
        on(second, () -> detector.recordWrite(MODEL.toAbsolutePath()));
        assertEquals(1, findings().size(), findings()::toString);
    }

    @Test
    void theThreadsOwnWriteSettlesItsCheck() throws Exception {
        on(first, () -> detector.recordCheckedAbsent(MODEL));
        on(first, () -> detector.recordWrite(MODEL));
        on(second, () -> detector.recordWrite(MODEL));
        on(first, () -> detector.recordWrite(MODEL));

        assertSilent();
    }

    @Test
    void roundsAreJudgedApartAndCounted() throws Exception {
        on(second, () -> detector.recordCheckedAbsent(MODEL));
        detector.markInvocationStart();
        on(first, () -> detector.recordWrite(MODEL));
        on(second, () -> detector.recordWrite(MODEL));
        assertSilent();

        for (int round = 0; round < 2; round++) {
            detector.markInvocationStart();
            on(second, () -> detector.recordCheckedAbsent(MODEL));
            on(first, () -> detector.recordWrite(MODEL));
            on(second, () -> detector.recordWrite(MODEL));
        }
        assertEquals(2, findings().get(0).attributes().get("count"), findings()::toString);
    }

    @Test
    void nullsAFullRoundAndACleanReport() throws Exception {
        detector.recordCheckedAbsent(null);
        detector.recordRead(null);
        detector.recordWrite(null);
        assertFalse(detector.analyze().hasIssues());
        assertFalse(detector.analyze().toString().isBlank());

        for (int i = 0; i < FileCheckThenActDetector.MAX_EVENTS_PER_ROUND; i++) {
            detector.recordRead(MODEL);
        }
        on(second, () -> detector.recordCheckedAbsent(MODEL));
        on(first, () -> detector.recordWrite(MODEL));
        on(second, () -> detector.recordWrite(MODEL));
        assertSilent();
    }
}
