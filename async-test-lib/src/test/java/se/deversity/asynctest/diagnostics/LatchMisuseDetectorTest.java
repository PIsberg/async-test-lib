package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class LatchMisuseDetectorTest {

    private LatchMisuseDetector detector;

    @BeforeEach
    void setUp() {
        detector = new LatchMisuseDetector();
    }

    @Test
    void anAwaitThatReturnedIsNotAMissingCountdown() {
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(2);
        detector.registerLatch(latch, "handoff", 2);

        // Two executor tasks count the latch down in code the agent never wove, so the detector
        // records neither. The woven await then returns, which it can only do at zero.
        latch.countDown();
        latch.countDown();
        detector.recordAwait(latch);
        detector.recordAwaitReturned(latch);

        LatchMisuseDetector.LatchMisuseReport report = detector.analyze();
        assertTrue(report.missingCountDowns.isEmpty(),
            "await() returned, so the latch reached zero. The countdowns the detector did not "
                + "see happened outside the weaving boundary, which is a gap in observation and "
                + "not a missing countDown(): " + report.missingCountDowns);
    }

    @Test
    void noLatchesReturnNoIssues() {
        LatchMisuseDetector.LatchMisuseReport report = detector.analyze();
        assertFalse(report.hasIssues());
        assertTrue(report.missingCountDowns.isEmpty());
        assertTrue(report.extraCountDowns.isEmpty());
    }

    @Test
    void correctCountdownCountNoIssues() {
        Object latch = new Object();
        detector.registerLatch(latch, "testLatch", 2);
        detector.recordCountDown(latch);
        detector.recordCountDown(latch);

        LatchMisuseDetector.LatchMisuseReport report = detector.analyze();
        assertFalse(report.hasIssues());
        assertTrue(report.missingCountDowns.isEmpty());
    }

    @Test
    void missingCountdownDetected() {
        Object latch = new Object();
        detector.registerLatch(latch, "incompleteLatch", 3);
        detector.recordCountDown(latch);
        detector.recordCountDown(latch);
        detector.recordAwait(latch);

        LatchMisuseDetector.LatchMisuseReport report = detector.analyze();
        assertTrue(report.hasIssues());
        assertFalse(report.missingCountDowns.isEmpty());
    }

    @Test
    void extraCountdownDetected() {
        Object latch = new Object();
        detector.registerLatch(latch, "overCountedLatch", 2);
        detector.recordCountDown(latch);
        detector.recordCountDown(latch);
        detector.recordCountDown(latch);

        LatchMisuseDetector.LatchMisuseReport report = detector.analyze();
        assertTrue(report.hasIssues());
        assertFalse(report.extraCountDowns.isEmpty());
    }

    // #1767: at zero countDown() does nothing, and a latch of one cannot open too early.
    @Test
    void aLatchOfOneCountedDownAgainIsCorrect() {
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        for (int i = 0; i < 5; i++) {
            detector.observeLatch(done);
            detector.recordCountDown(done);
            done.countDown();
        }
        assertFalse(detector.analyze().hasIssues(), detector.analyze().toString());
    }

    @Test
    void anExtraCountdownIsAPromptAndAMissingOneAVerdict() {
        Object over = new Object();
        detector.registerLatch(over, "over", 2);
        for (int i = 0; i < 3; i++) {
            detector.recordCountDown(over);
        }
        Object shortOf = new Object();
        detector.registerLatch(shortOf, "short", 2);
        detector.recordCountDown(shortOf);
        detector.recordAwait(shortOf);

        LatchMisuseDetector.LatchMisuseReport report = detector.analyze();
        assertEquals(1, report.extraCountDowns.size(), report.toString());
        assertEquals(1, report.missingCountDowns.size(), report.toString());
        assertEquals(java.util.List.of(
                        "short VERDICT CRITICAL", "over PROMPT HIGH"),
                report.grades().stream().map(g -> g.summary().split(":")[0] + " " + g.tier() + " "
                        + g.severity()).toList());
        assertEquals(java.util.Set.of("short CRITICAL", "over HIGH"),
                report.structuredViolations.stream().map(v -> v.message().split(":")[0] + " "
                        + v.severity()).collect(java.util.stream.Collectors.toSet()));
        assertTrue(report.toString().contains("only if each call stands for one arrival"), report.toString());
    }

    @Test
    void anUnusedReportHasNoGrades() {
        assertTrue(detector.analyze().grades().isEmpty());
    }

    @Test
    void nullLatchHandled() {
        assertDoesNotThrow(() -> detector.registerLatch(null, "nullLatch", 1));
    }

    @Test
    void reportToStringWithMissingCountdown() {
        Object latch = new Object();
        detector.registerLatch(latch, "missingCountLatch", 2);
        detector.recordCountDown(latch);
        detector.recordAwait(latch);

        LatchMisuseDetector.LatchMisuseReport report = detector.analyze();
        String str = report.toString();
        assertNotNull(str);
        assertFalse(str.isEmpty());
    }

    @Test
    void reportHasIssuesFalseWhenCorrect() {
        Object latch = new Object();
        detector.registerLatch(latch, "correctLatch", 1);
        detector.recordCountDown(latch);

        LatchMisuseDetector.LatchMisuseReport report = detector.analyze();
        assertFalse(report.hasIssues());
    }

    @Test
    void awaitWithoutCountdownDetected() {
        Object latch = new Object();
        detector.registerLatch(latch, "awaitOnlyLatch", 1);
        detector.recordAwait(latch);

        LatchMisuseDetector.LatchMisuseReport report = detector.analyze();
        assertTrue(report.hasIssues());
        assertFalse(report.missingCountDowns.isEmpty());
    }

    @Test
    void twoObservedLatchesSharingAnIdentityHashPrintAsTwoLines() {
        for (java.util.concurrent.CountDownLatch latch : IdentityCollisions.pair(
                () -> new java.util.concurrent.CountDownLatch(1))) {
            detector.observeLatch(latch);
            detector.recordAwait(latch);
        }

        LatchMisuseDetector.LatchMisuseReport report = detector.analyze();
        assertEquals(2, report.missingCountDowns.size(),
                "two latches the agent saw are two lines, even when their identity hashes collide "
                        + "(#854): " + report.missingCountDowns);
    }

    @Test
    void twoLatchesRegisteredWithoutANamePrintAsTwoLines() {
        for (int i = 0; i < 2; i++) {
            Object latch = new Object();
            detector.registerLatch(latch, i == 0 ? null : " ", 1);
            detector.recordAwait(latch);
        }

        LatchMisuseDetector.LatchMisuseReport report = detector.analyze();
        assertEquals(2, report.missingCountDowns.size(),
                "a latch registered with no name is labelled apart from every other one: "
                        + report.missingCountDowns);
    }

    /** The detector releases a subject the code under test dropped (#918). */
    @Test
    void doesNotKeepARecordedSubjectAlive() throws InterruptedException {
        LatchMisuseDetector d = new LatchMisuseDetector();
        AbstractInstanceDetectorTest.assertNotRetained(Object::new, l -> d.registerLatch(l, null, 1));
    }

    /**
     * #1501: an await that timed out, and countdowns made where the agent did not see them. The
     * latch reached zero, but with no await recorded as returned the shortfall in recorded
     * countdowns read as a CRITICAL missing countDown().
     */
    @org.junit.jupiter.api.Test
    void aLatchAtZeroAfterAnUnreturnedAwaitIsNotMissingACountDown() {
        LatchMisuseDetector detector = new LatchMisuseDetector();
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        detector.observeLatch(latch);
        detector.recordAwait(latch); // a timed await that returned false
        latch.countDown(); // in unwoven code: never recorded

        org.junit.jupiter.api.Assertions.assertFalse(detector.analyze().hasIssues(),
                "the latch is at zero, so its countdowns all happened");
    }

    @org.junit.jupiter.api.Test
    void aLatchStillAboveZeroAfterAnUnreturnedAwaitIsMissingACountDown() {
        LatchMisuseDetector detector = new LatchMisuseDetector();
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        detector.observeLatch(latch);
        detector.recordAwait(latch);

        org.junit.jupiter.api.Assertions.assertTrue(detector.analyze().hasIssues(),
                "nothing counted the latch down");
    }

    @Test
    void aSpentLatchCountsOnlyInARunThatAloneGoesTooFar() {
        Object latch = new Object();
        detector.registerLatch(latch, "first runs", 3);
        for (int i = 0; i < 3; i++) {
            detector.recordCountDown(latch);
        }
        detector.recordSpentCountDown(latch, 2); // a run whose first one brought the latch to zero
        detector.recordSpentCountDown(latch, 3);
        assertFalse(detector.analyze().hasIssues(), detector.analyze().toString());

        detector.recordSpentCountDown(latch, 4);
        assertEquals(1, detector.analyze().extraCountDowns.size(), "four in one run, for a latch of three");
        detector.recordSpentCountDown(null, 4);
    }

    @Test
    void aHandledTimedAwaitIsWithdrawnAndOnlyThatOne() {
        Object latch = new Object();
        detector.registerLatch(latch, "stop", 1);
        // A stop-latch poll: the await is recorded, times out, and the caller branches on it.
        detector.recordAwait(latch);
        detector.recordTimedAwaitHandled(latch);
        assertTrue(detector.analyze().missingCountDowns.isEmpty(),
            "the only await was a poll whose caller handled the timeout (#1501)");

        // A second thread's await whose timeout nobody read stays, whatever the poll withdrew.
        detector.recordAwait(latch);
        detector.recordTimedAwaitHandled(latch);
        detector.recordTimedAwaitHandled(latch);
        detector.recordAwait(latch);
        assertEquals(1, detector.analyze().missingCountDowns.size(),
            "a withdrawal never takes more than the awaits recorded, so the unhandled one counts");
    }
}
