package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

public class FutureIgnoredDetectorTest {

    @Test
    void testNoIssuesWhenEmpty() {
        var d = new FutureIgnoredDetector();
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void testNoIssueWhenInspected() throws Exception {
        var d = new FutureIgnoredDetector();
        Future<Void> f = CompletableFuture.completedFuture(null);
        d.recordSubmit(f, "task", Thread.currentThread());
        d.recordInspect(f, Thread.currentThread());
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void testDetectsUninspectedFuture() {
        var d = new FutureIgnoredDetector();
        Future<Void> f = CompletableFuture.completedFuture(null);
        d.recordSubmit(f, "backgroundTask", Thread.currentThread());
        var report = d.analyze();
        assertTrue(report.hasIssues());
        assertTrue(report.violations.get(0).contains("backgroundTask"));
    }

    @Test
    void testMultipleFuturesMixed() {
        var d = new FutureIgnoredDetector();
        Future<Void> f1 = CompletableFuture.completedFuture(null);
        Future<Void> f2 = CompletableFuture.completedFuture(null);
        d.recordSubmit(f1, "task1", Thread.currentThread());
        d.recordSubmit(f2, "task2", Thread.currentThread());
        d.recordInspect(f1, Thread.currentThread());
        var report = d.analyze();
        assertTrue(report.hasIssues());
        assertEquals(1, report.violations.size());
        assertTrue(report.violations.get(0).contains("task2"));
    }

    @Test
    void testInspectFromDifferentThread() throws Exception {
        var d = new FutureIgnoredDetector();
        Future<Void> f = CompletableFuture.completedFuture(null);
        d.recordSubmit(f, "crossTask", Thread.currentThread());
        Thread t2 = new Thread(() -> d.recordInspect(f, Thread.currentThread()));
        t2.start(); t2.join();
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void testAutoLabelWhenNameNull() {
        var d = new FutureIgnoredDetector();
        Future<Void> f = CompletableFuture.completedFuture(null);
        d.recordSubmit(f, null, Thread.currentThread());
        assertTrue(d.analyze().hasIssues());
        assertTrue(d.analyze().violations.get(0).contains("task@"));
    }

    @Test
    void testNullSafety() {
        var d = new FutureIgnoredDetector();
        assertDoesNotThrow(() -> d.recordSubmit(null, "t", Thread.currentThread()));
        assertDoesNotThrow(() -> d.recordSubmit(new Object(), "t", null));
        assertDoesNotThrow(() -> d.recordInspect(null, Thread.currentThread()));
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void testReportToStringContainsFixHint() {
        var d = new FutureIgnoredDetector();
        d.recordSubmit(new Object(), "t", Thread.currentThread());
        String s = d.analyze().toString();
        assertTrue(s.contains("IGNORED FUTURE"));
        assertTrue(s.contains("Fix"));
    }

    /**
     * A default virtual thread has no name, so the submitter printed as "thread ''" (#790). It is
     * named by its id instead.
     */
    @Test
    void anUnnamedVirtualSubmitterIsReportedByIdNotByAnEmptyName() {
        var d = new FutureIgnoredDetector();
        Thread vt = Thread.ofVirtual().unstarted(() -> { });
        assertEquals("", vt.getName(), "precondition: a default virtual thread has no name");
        d.recordSubmit(CompletableFuture.completedFuture(null), "backgroundTask", vt);
        String msg = d.analyze().violations.get(0);
        assertFalse(msg.contains("thread ''"), "the submitter must not print as '': " + msg);
        assertTrue(msg.contains("thread '#" + vt.threadId() + "'"),
                "the unnamed submitter must be named by its id: " + msg);
    }

    /** The detector releases a subject the code under test dropped (#918). */
    @Test
    void doesNotKeepARecordedSubjectAlive() throws InterruptedException {
        FutureIgnoredDetector d = new FutureIgnoredDetector();
        AbstractInstanceDetectorTest.assertNotRetained(Object::new, f -> d.recordSubmit(f, null, Thread.currentThread()));
    }

    /**
     * Recording a future a second time keeps what was learned about it: a put() here replaced the
     * record and reset "inspected", so an inspected future was reported as ignored (#918).
     */
    @Test
    void cancelledFutureIsNotReportedAsIgnoredEvenWithoutRecordInspect() {
        FutureIgnoredDetector d = new FutureIgnoredDetector();
        CompletableFuture<Void> future = new CompletableFuture<>();
        d.recordSubmit(future, "cancelled-task", Thread.currentThread());
        future.cancel(true);
        assertFalse(d.analyze().hasIssues(), d.analyze().toString());
    }

    @Test
    void completableFutureWithAttachedCompletionHandlerIsNotReportedAsIgnored() {
        FutureIgnoredDetector d = new FutureIgnoredDetector();
        CompletableFuture<String> future = new CompletableFuture<>();
        future.whenComplete((res, ex) -> { });
        d.recordSubmit(future, "handled-task", Thread.currentThread());
        assertFalse(d.analyze().hasIssues(), d.analyze().toString());
    }

    @Test
    void aRepeatedSubmitDoesNotForgetTheInspection() {
        FutureIgnoredDetector d = new FutureIgnoredDetector();
        Object future = new Object();
        d.recordSubmit(future, "task", Thread.currentThread());
        d.recordInspect(future, Thread.currentThread());
        d.recordSubmit(future, "task", Thread.currentThread());
        assertFalse(d.analyze().hasIssues(), d.analyze().toString());
    }

    @Test
    void aDiscardedFailureNamesTheCallThatReturnedIt() {
        FutureIgnoredDetector detector = new FutureIgnoredDetector();
        CompletableFuture<Void> failed = CompletableFuture.failedFuture(new IllegalStateException("lost"));
        detector.recordDiscarded(failed, Thread.currentThread(), "the call",
                "com.example.Orders#place(Orders.java:42)");
        CompletableFuture<Void> unplaced = CompletableFuture.failedFuture(new IllegalArgumentException("too"));
        detector.recordDiscarded(unplaced, Thread.currentThread(), "the call");

        var report = detector.analyze();
        String text = report.toString();
        assertTrue(text.contains("accessed at: submitted Orders.place(Orders.java:42)"), text);
        assertEquals(1, text.split("accessed at", -1).length - 1, "the other call gave no place: " + text);
        assertEquals(1, report.structuredViolations.stream().filter(v -> !v.sites().isEmpty()).count(), text);
    }

    @Test
    void aFailedPeriodicTaskNamesWhereItWasScheduled() {
        FutureIgnoredDetector detector = new FutureIgnoredDetector();
        detector.recordPeriodic(CompletableFuture.failedFuture(new IllegalStateException("lost")),
                Thread.currentThread(), "scheduleAtFixedRate", "com.example.Heart#beat(Heart.java:7)");

        String text = detector.analyze().toString();
        assertTrue(text.contains("accessed at: submitted Heart.beat(Heart.java:7)"), text);
    }

    @Test
    void twoEqualFailuresEachNameTheirOwnCall() {
        FutureIgnoredDetector detector = new FutureIgnoredDetector();
        for (int line : new int[] {42, 77}) {
            detector.recordDiscarded(CompletableFuture.failedFuture(new IllegalStateException("lost")),
                    Thread.currentThread(), "the call", "com.example.Orders#place(Orders.java:" + line + ")");
        }

        var report = detector.analyze();
        String text = report.toString();
        assertTrue(text.contains("(Orders.java:42)") && text.contains("(Orders.java:77)"), text);
        assertEquals(java.util.Set.of(42, 77), report.structuredViolations.stream()
                .flatMap(v -> v.sites().stream()).map(SiteCapture.Site::lineNumber)
                .collect(java.util.stream.Collectors.toSet()), text);
    }
}
