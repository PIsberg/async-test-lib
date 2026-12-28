package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for CountDownLatchDetector.
 */
public class CountDownLatchDetectorTest {

    @Test
    void testNormalLatchUsage() throws Exception {
        CountDownLatchDetector detector = new CountDownLatchDetector();
        CountDownLatch latch = new CountDownLatch(2);

        detector.registerLatch(latch, "normalLatch", 2);
        detector.recordCountDown(latch);
        detector.recordCountDown(latch);
        detector.recordAwaitSuccess(latch);

        CountDownLatchDetector.CountDownLatchReport report = detector.analyze();

        assertNotNull(report);
        assertFalse(report.hasIssues(), "Normal usage should not report issues");
    }

    @Test
    void testExtraCountDownDetection() {
        CountDownLatchDetector detector = new CountDownLatchDetector();
        CountDownLatch latch = new CountDownLatch(2);

        detector.registerLatch(latch, "extra-countdown", 2);
        detector.recordCountDown(latch);
        detector.recordCountDown(latch);
        detector.recordCountDown(latch);  // one more than the latch was created for

        CountDownLatchDetector.CountDownLatchReport report = detector.analyze();

        assertNotNull(report);
        assertTrue(report.hasIssues(), "Should detect extra countDown");
    }

    // #1771: at zero countDown() does nothing, and a latch of one cannot open too early.
    @Test
    void aLatchOfOneCountedDownAgainIsCorrect() {
        CountDownLatchDetector detector = new CountDownLatchDetector();
        CountDownLatch done = new CountDownLatch(1);
        detector.registerLatch(done, "done", 1);
        for (int i = 0; i < 5; i++) {
            detector.recordCountDown(done);
            done.countDown();
        }
        assertFalse(detector.analyze().hasIssues(), detector.analyze().toString());
    }

    // #1771: two numbers cannot tell an arrival counted twice from one signal sent from two places.
    @Test
    void anExtraCountDownIsAPromptAndATimeoutAVerdict() {
        CountDownLatchDetector detector = new CountDownLatchDetector();
        CountDownLatch over = new CountDownLatch(2);
        detector.registerLatch(over, "over", 2);
        for (int i = 0; i < 3; i++) {
            detector.recordCountDown(over);
            over.countDown();
        }
        CountDownLatch never = new CountDownLatch(2);
        detector.registerLatch(never, "never", 2);
        detector.recordTimeout(never);

        CountDownLatchDetector.CountDownLatchReport report = detector.analyze();
        assertEquals(java.util.List.of("never VERDICT CRITICAL", "over PROMPT HIGH"),
                report.grades().stream().map(g -> g.summary().split(" ")[0] + " " + g.tier() + " "
                        + g.severity()).toList());
        assertEquals(java.util.List.of("never CRITICAL", "over HIGH"),
                report.structuredViolations.stream().map(v -> v.message().split(" ")[0] + " "
                        + v.severity()).toList());
        String text = report.toString();
        assertTrue(text.indexOf("never (") < text.indexOf("over ("), "the order the grades have: " + text);
        assertTrue(text.contains("only if each call stands for one arrival"), text);
        assertTrue(new CountDownLatchDetector().analyze().grades().isEmpty(), "no finding, no grade");
    }

    @Test
    void testTimeoutDetection() {
        CountDownLatchDetector detector = new CountDownLatchDetector();
        CountDownLatch latch = new CountDownLatch(1);

        detector.registerLatch(latch, "timeoutLatch", 1);
        detector.recordTimeout(latch);  // Simulate timeout

        CountDownLatchDetector.CountDownLatchReport report = detector.analyze();

        assertNotNull(report);
        assertTrue(report.hasIssues(), "Should detect timeout");
    }

    @Test
    void testMissingCountDown() {
        CountDownLatchDetector detector = new CountDownLatchDetector();
        CountDownLatch latch = new CountDownLatch(2);

        detector.registerLatch(latch, "missing-countdown", 2);
        detector.recordCountDown(latch);  // Only one countdown (missing one)
        // Missing second countdown

        CountDownLatchDetector.CountDownLatchReport report = detector.analyze();

        assertNotNull(report);
        // Note: Missing countdown alone doesn't trigger issue without timeout
        // The issue is detected when await times out
    }

    @Test
    void testMultiThreadLatchUsage() throws Exception {
        CountDownLatchDetector detector = new CountDownLatchDetector();
        CountDownLatch latch = new CountDownLatch(3);

        detector.registerLatch(latch, "multi-thread", 3);

        Thread t1 = new Thread(() -> {
            detector.recordCountDown(latch);
            latch.countDown();
        });

        Thread t2 = new Thread(() -> {
            detector.recordCountDown(latch);
            latch.countDown();
        });

        Thread t3 = new Thread(() -> {
            detector.recordCountDown(latch);
            latch.countDown();
        });

        t1.start();
        t2.start();
        t3.start();

        t1.join();
        t2.join();
        t3.join();

        detector.recordAwaitSuccess(latch);

        CountDownLatchDetector.CountDownLatchReport report = detector.analyze();

        assertNotNull(report);
        assertFalse(report.hasIssues(), "Multi-thread usage should work correctly");
    }

    @Test
    void testReportToString() {
        CountDownLatchDetector detector = new CountDownLatchDetector();
        CountDownLatch latch = new CountDownLatch(1);

        detector.registerLatch(latch, "testLatch", 1);
        detector.recordTimeout(latch);

        CountDownLatchDetector.CountDownLatchReport report = detector.analyze();

        String reportStr = report.toString();
        assertNotNull(reportStr);
        assertTrue(reportStr.contains("COUNTDOWNLATCH ISSUES DETECTED"), "Report should have header");
        assertTrue(reportStr.contains("Timed Out"), "Report should mention timeout");
    }

    @Test
    void aLatchThatTimedOutAndLaterSucceededIsNotAFinding() {
        // A CountDownLatch only ever counts down, and once it is at zero every await returns
        // immediately: a latch cannot succeed and then start timing out again. So a recorded
        // success proves the latch did reach zero, which makes every timeout recorded against it
        // a wait that started too early - a slow start, not a countDown() that never came.
        CountDownLatchDetector detector = new CountDownLatchDetector();
        CountDownLatch slowStarter = new CountDownLatch(1);

        detector.registerLatch(slowStarter, "slow-starter", 1);
        detector.recordTimeout(slowStarter);
        detector.recordCountDown(slowStarter);
        detector.recordAwaitSuccess(slowStarter);

        CountDownLatchDetector.CountDownLatchReport report = detector.analyze();

        assertFalse(report.hasIssues(),
                "the latch reached zero and a later await proved it; reporting the earlier "
                        + "timeout accuses code that worked. Report: " + report);
        assertFalse(report.toString().contains("slow-starter"),
                "and the latch must not be named in the report at all: " + report);
    }

    @Test
    void aLatchThatOnlyEverTimedOutIsStillAFinding() {
        // The other direction of the rule above. Without this, suppressing on success could be
        // implemented as suppressing everything and the test above would still pass.
        CountDownLatchDetector detector = new CountDownLatchDetector();
        CountDownLatch neverFell = new CountDownLatch(1);
        CountDownLatch succeeded = new CountDownLatch(1);

        detector.registerLatch(neverFell, "never-fell", 1);
        detector.registerLatch(succeeded, "succeeded", 1);
        detector.recordTimeout(neverFell);
        detector.recordTimeout(succeeded);
        detector.recordAwaitSuccess(succeeded);

        CountDownLatchDetector.CountDownLatchReport report = detector.analyze();

        assertTrue(report.hasIssues(), "the latch that never fell is still a finding: " + report);
        assertTrue(report.toString().contains("never-fell"),
                "and must be named: " + report);
        assertFalse(report.toString().contains("succeeded"),
                "while the one that later succeeded is not; a success on one latch may not "
                        + "silence another: " + report);
    }

    @Test
    void theSuppressionWorksForALatchNothingRegistered() {
        // The agent-fed path: AgentConcurrencyUtilHooks records timeouts and successes but never
        // calls registerLatch, so a rule that lived in the registry entry would do nothing there,
        // which is where these records mostly come from.
        CountDownLatchDetector detector = new CountDownLatchDetector();
        CountDownLatch unregistered = new CountDownLatch(1);

        detector.recordTimeout(unregistered);
        detector.recordAwaitSuccess(unregistered);

        assertFalse(detector.analyze().hasIssues(),
                "the same rule has to hold for a latch that only the hooks ever saw");
    }

    @Test
    void nullLatchIsIgnoredOnEveryRecordPath() {
        CountDownLatchDetector detector = new CountDownLatchDetector();
        assertDoesNotThrow(() -> {
            detector.registerLatch(null, "n", 1);
            detector.recordCountDown(null);
            detector.recordTimeout(null);
            detector.recordAwaitSuccess(null);
            detector.analyze();
        });
    }

    /**
     * #1501: a timed await that timed out, then the latch reached zero with no later await to say
     * so. The timeout was cleared only by a later successful await, so the run was reported
     * CRITICAL "await() timed out" on a latch that was fully counted down.
     */
    @org.junit.jupiter.api.Test
    void aTimeoutOnALatchThatLaterReachedZeroIsNotReported() {
        CountDownLatchDetector detector = new CountDownLatchDetector();
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        detector.recordTimeout(latch); // a poll that came too early
        latch.countDown();

        org.junit.jupiter.api.Assertions.assertFalse(detector.analyze().hasIssues(),
                "the latch is at zero: every countDown() it waited for came");
    }

    @org.junit.jupiter.api.Test
    void aTimeoutOnALatchThatNeverReachedZeroIsReported() {
        CountDownLatchDetector detector = new CountDownLatchDetector();
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(2);
        detector.recordTimeout(latch);
        latch.countDown();

        org.junit.jupiter.api.Assertions.assertTrue(detector.analyze().hasIssues(),
                "one countDown() of two never came");
    }

    @Test
    void aSpentLatchCountsOnlyInARunThatAloneGoesTooFar() {
        CountDownLatchDetector detector = new CountDownLatchDetector();
        CountDownLatch latch = new CountDownLatch(3);
        detector.recordSpentCountDown(latch, 4); // not registered
        detector.registerLatch(latch, "first runs", 3);
        for (int i = 0; i < 3; i++) {
            detector.recordCountDown(latch);
        }
        detector.recordSpentCountDown(latch, 2); // a run whose first one brought the latch to zero
        detector.recordSpentCountDown(latch, 3);
        assertFalse(detector.analyze().hasIssues(), detector.analyze().toString());

        detector.recordSpentCountDown(latch, 4);
        assertTrue(detector.analyze().hasIssues(), "four in one run, for a latch of three");
        detector.recordSpentCountDown(null, 4);
    }

    @Test
    void aHandledTimeoutIsWithdrawnAndOnlyThatOne() {
        CountDownLatchDetector detector = new CountDownLatchDetector();
        CountDownLatch stop = new CountDownLatch(1);
        detector.recordTimeout(stop);
        detector.recordTimeoutHandled(stop);
        assertFalse(detector.analyze().hasIssues(),
            "a stop-latch poll that branched on its timeout is handled (#1501)");

        // One handled and one discarded timeout on the same latch: the discarded one stands.
        detector.recordTimeout(stop);
        detector.recordTimeoutHandled(stop);
        detector.recordTimeoutHandled(stop);
        detector.recordTimeout(stop);
        assertTrue(detector.analyze().hasIssues(),
            "a withdrawal takes one timeout, never another thread's unhandled one");
        detector.recordTimeoutHandled(null);
    }

    /** Two of these are equal, as two of a subclass with a name for its {@code equals} would be. */
    private static final class Named extends CountDownLatch {
        Named() {
            super(1);
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Named;
        }

        @Override
        public int hashCode() {
            return 1;
        }
    }

    @Test
    void theSuccessOfOneLatchDoesNotHideTheTimeoutOfAnEqualOne() {
        CountDownLatchDetector detector = new CountDownLatchDetector();
        CountDownLatch opened = new Named();
        CountDownLatch stuck = new Named();
        assertEquals(opened, stuck);
        detector.registerLatch(opened, "opened", 1);
        detector.registerLatch(stuck, "stuck", 1);
        opened.countDown();
        detector.recordCountDown(opened);
        detector.recordAwaitSuccess(opened);
        detector.recordTimeout(stuck);

        String report = detector.analyze().toString();

        assertTrue(report.contains("stuck"), report);
        assertFalse(report.contains("opened"), report);
    }
}
