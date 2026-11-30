package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

public class InterruptSwallowingDetectorTest {

    @Test
    void testNoIssuesWhenEmpty() {
        var d = new InterruptSwallowingDetector();
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void testNoIssueWhenRestoredOnSameThread() {
        var d = new InterruptSwallowingDetector();
        d.recordCatch(Thread.currentThread(), "MyService.work:42", true);
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void testDetectsSwallowedInterrupt() {
        var d = new InterruptSwallowingDetector();
        d.recordCatch(Thread.currentThread(), "MyService.work:42", false);
        assertTrue(d.analyze().hasIssues());
        assertTrue(d.analyze().violations.get(0).contains("MyService.work:42"));
    }

    @Test
    void testMixedRestoredAndSwallowed() throws Exception {
        var d = new InterruptSwallowingDetector();
        d.recordCatch(Thread.currentThread(), "TaskA:10", true);
        Thread t2 = new Thread(() -> d.recordCatch(Thread.currentThread(), "TaskB:20", false));
        t2.start(); t2.join();
        var report = d.analyze();
        assertTrue(report.hasIssues());
        assertEquals(1, report.violations.size());
        assertTrue(report.violations.get(0).contains("TaskB:20"));
    }

    @Test
    void testMultipleSwallowsReportedSeparately() throws Exception {
        var d = new InterruptSwallowingDetector();
        d.recordCatch(Thread.currentThread(), "A:1", false);
        Thread t2 = new Thread(() -> d.recordCatch(Thread.currentThread(), "B:2", false));
        t2.start(); t2.join();
        assertEquals(2, d.analyze().violations.size());
    }

    @Test
    void testNullSafety() {
        var d = new InterruptSwallowingDetector();
        assertDoesNotThrow(() -> d.recordCatch(null, "loc", false));
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void testNullLocation() {
        var d = new InterruptSwallowingDetector();
        d.recordCatch(Thread.currentThread(), null, false);
        var r = d.analyze();
        assertTrue(r.hasIssues());
        assertTrue(r.violations.get(0).contains("unknown"));
    }

    @Test
    void testReportToStringContainsFixHint() {
        var d = new InterruptSwallowingDetector();
        d.recordCatch(Thread.currentThread(), "loc", false);
        String s = d.analyze().toString();
        assertTrue(s.contains("INTERRUPT SWALLOWING"));
        assertTrue(s.contains("Fix"));
    }

    // #1612: Netty's HashedWheelTimer worker and OkHttp's TaskRunner coordinator take an
    // interrupt on their own thread as the command to stop. A swallowing handler there is the
    // thread's policy, not a caller's lost flag, so it is a prompt; on a run's worker it stays a fact.
    @Test
    void aSwallowOnALibrarysOwnThreadIsAPrompt() {
        var d = new InterruptSwallowingDetector();
        d.recordSwallowingHandlers("com.example.Pool.lease:10", new Thread("async-test-worker-1"), true);
        d.recordSwallowingHandlers("com.example.Timer.waitForNextTick:20", new Thread("timer-worker"), false);
        var report = d.analyze();
        assertEquals(2, report.violations.size(), report.toString());
        assertEquals(java.util.List.of(TrustTier.FACT, TrustTier.PROMPT),
                report.grades().stream().map(GradedFindings.Grade::tier).toList(), report.toString());
        assertTrue(report.violations.get(1).contains("not one of the run's workers"), report.toString());
    }

    @Test
    void aLocationSeenOnAWorkerIsAFactWhereverElseItRan() {
        var d = new InterruptSwallowingDetector();
        d.recordSwallowingHandlers("com.example.Timer.start:30", new Thread("timer-worker"), false);
        d.recordSwallowingHandlers("com.example.Timer.start:30", new Thread("async-test-worker-2"), true);
        var report = d.analyze();
        assertEquals(java.util.List.of(TrustTier.FACT),
                report.grades().stream().map(GradedFindings.Grade::tier).toList(), report.toString());
    }
}
