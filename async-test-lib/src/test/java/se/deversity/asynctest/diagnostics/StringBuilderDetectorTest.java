package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link StringBuilderDetector}.
 */
public class StringBuilderDetectorTest {

    /** Runs {@code body} on a second thread and waits for it, so two threads touch the subject. */
    private static void onAnotherThread(Runnable body) {
        Thread other = new Thread(body, "second-user");
        other.start();
        try {
            other.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    // #1727: without a location nobody can tell which object a finding is about.
    @Test
    void aFindingSaysWhereTheObjectWasUsed() {
        StringBuilderDetector detector = new StringBuilderDetector();
        StringBuilder shared = new StringBuilder();
        onAnotherThread(() -> useFromOnePlace(detector, shared));
        onAnotherThread(() -> useFromOnePlace(detector, shared));
        onAnotherThread(() -> useFromAnotherPlace(detector, shared));

        var report = detector.analyze();
        assertTrue(report.toString().contains("accessed at: write StringBuilderDetectorTest.useFromOnePlace(StringBuilderDetectorTest.java:"),
                "was:\n" + report);
        assertTrue(report.toString().contains("; read StringBuilderDetectorTest.useFromAnotherPlace(StringBuilderDetectorTest.java:"),
                "the other thread's use is the other half of the race; was:\n" + report);
        assertEquals(java.util.List.of("useFromOnePlace", "useFromAnotherPlace"),
                report.structuredViolations.get(0).sites().stream().map(SiteCapture.Site::methodName).toList());
        assertFalse(report.grades().get(0).summary().contains("accessed at"),
                "the finding's own line must not change, or recorded baselines stop matching");
    }

    @Test
    void aGuardedObjectCapturesNoLocation() {
        StringBuilderDetector detector = new StringBuilderDetector();
        StringBuilder guarded = new StringBuilder();
        for (int i = 0; i < 3; i++) {
            onAnotherThread(() -> {
                synchronized (guarded) {
                    useFromOnePlace(detector, guarded);
                }
            });
        }
        assertFalse(detector.analyze().toString().contains("accessed at"), "nothing to locate");
    }

    private static void useFromOnePlace(StringBuilderDetector detector, StringBuilder shared) {
        detector.recordAppend(shared, "shared");
    }

    private static void useFromAnotherPlace(StringBuilderDetector detector, StringBuilder shared) {
        detector.recordRead(shared, "shared");
    }

    @Test
    void anExceptionOnOneThreadIsNotBlamedOnConcurrentAccess() {
        StringBuilderDetector detector = new StringBuilderDetector();
        StringBuilder builder = new StringBuilder();
        detector.registerBuilder(builder, "single");

        detector.recordAppend(builder, "single");
        // One thread, one exception out of its own indexing. Nothing concurrent happened.
        detector.recordError(builder, "single", "StringIndexOutOfBoundsException");

        assertTrue(detector.analyze().builderErrors.isEmpty(),
            "one thread cannot race with itself, so this exception is not evidence of concurrent "
                + "access: " + detector.analyze().builderErrors);
    }

    @Test
    void testSingleThreadUsageNoIssues() {
        StringBuilderDetector detector = new StringBuilderDetector();
        StringBuilder sb = new StringBuilder();

        detector.registerBuilder(sb, "single-thread-builder");
        sb.append("hello");
        detector.recordAppend(sb, "single-thread-builder");
        sb.append(" world");
        detector.recordAppend(sb, "single-thread-builder");
        detector.recordRead(sb, "single-thread-builder");

        StringBuilderDetector.StringBuilderReport report = detector.analyze();

        assertNotNull(report);
        assertFalse(report.hasIssues(), "Single-thread usage should not report issues");
    }

    @Test
    void testSharedAppendDetected() throws InterruptedException {
        StringBuilderDetector detector = new StringBuilderDetector();
        StringBuilder sb = new StringBuilder();

        detector.registerBuilder(sb, "shared-builder");

        Thread t1 = new Thread(() -> {
            for (int i = 0; i < 5; i++) {
                sb.append("a");
                detector.recordAppend(sb, "shared-builder");
            }
        });

        Thread t2 = new Thread(() -> {
            for (int i = 0; i < 5; i++) {
                sb.append("b");
                detector.recordAppend(sb, "shared-builder");
            }
        });

        t1.start(); t2.start();
        t1.join();  t2.join();

        StringBuilderDetector.StringBuilderReport report = detector.analyze();

        assertNotNull(report);
        assertTrue(report.hasIssues(), "Shared append should be detected");
        assertFalse(report.sharedBuilderViolations.isEmpty(), "Should report shared builder");
    }

    @Test
    void testInsertRecording() {
        StringBuilderDetector detector = new StringBuilderDetector();
        StringBuilder sb = new StringBuilder("world");

        detector.registerBuilder(sb, "insert-builder");
        sb.insert(0, "hello ");
        detector.recordInsert(sb, "insert-builder");

        StringBuilderDetector.StringBuilderReport report = detector.analyze();

        assertNotNull(report);
        assertFalse(report.hasIssues(), "Single-thread insert should not report issues");
    }

    @Test
    void testDeleteRecording() {
        StringBuilderDetector detector = new StringBuilderDetector();
        StringBuilder sb = new StringBuilder("hello world");

        detector.registerBuilder(sb, "delete-builder");
        sb.delete(5, 11);
        detector.recordDelete(sb, "delete-builder");

        StringBuilderDetector.StringBuilderReport report = detector.analyze();

        assertNotNull(report);
        assertFalse(report.hasIssues(), "Single-thread delete should not report issues");
    }

    @Test
    void testReplaceRecording() {
        StringBuilderDetector detector = new StringBuilderDetector();
        StringBuilder sb = new StringBuilder("hello world");

        detector.registerBuilder(sb, "replace-builder");
        sb.replace(6, 11, "java");
        detector.recordReplace(sb, "replace-builder");

        StringBuilderDetector.StringBuilderReport report = detector.analyze();

        assertNotNull(report);
        assertFalse(report.hasIssues(), "Single-thread replace should not report issues");
    }

    @Test
    void testErrorTracking() {
        StringBuilderDetector detector = new StringBuilderDetector();
        StringBuilder sb = new StringBuilder();

        detector.registerBuilder(sb, "error-builder");
        detector.recordAppend(sb, "error-builder");
        // Two threads sharing one StringBuilder: the shape in which the exception is evidence of
        // a race rather than of the caller's own indexing (#501).
        onAnotherThread(() ->
                detector.recordError(sb, "error-builder", "StringIndexOutOfBoundsException"));

        StringBuilderDetector.StringBuilderReport report = detector.analyze();

        assertNotNull(report);
        assertFalse(report.builderErrors.isEmpty(), "Should track errors");
    }

    @Test
    void testNullSafety() {
        StringBuilderDetector detector = new StringBuilderDetector();

        assertDoesNotThrow(() -> {
            detector.registerBuilder(null, "null-builder");
            detector.recordAppend(null, "null");
            detector.recordInsert(null, "null");
            detector.recordDelete(null, "null");
            detector.recordReplace(null, "null");
            detector.recordRead(null, "null");
            detector.recordError(null, "null", "error");
        });

        StringBuilderDetector.StringBuilderReport report = detector.analyze();
        assertNotNull(report);
    }

    @Test
    void testAutoRegistrationOnFirstAccess() {
        StringBuilderDetector detector = new StringBuilderDetector();
        StringBuilder sb = new StringBuilder();

        // Access without explicit registration
        detector.recordAppend(sb, "auto-builder");

        StringBuilderDetector.StringBuilderReport report = detector.analyze();
        assertNotNull(report);
        assertTrue(report.builderActivity.stream().anyMatch(a -> a.startsWith("auto-builder: ")), "Should auto-register on first access");
    }

    @Test
    void testReportToString() throws InterruptedException {
        StringBuilderDetector detector = new StringBuilderDetector();
        StringBuilder sb = new StringBuilder();

        detector.registerBuilder(sb, "report-builder");

        Thread t1 = new Thread(() -> detector.recordAppend(sb, "report-builder"));
        Thread t2 = new Thread(() -> detector.recordAppend(sb, "report-builder"));
        t1.start(); t2.start();
        t1.join();  t2.join();

        StringBuilderDetector.StringBuilderReport report = detector.analyze();
        String text = report.toString();

        assertNotNull(text);
        assertTrue(text.contains("STRING BUILDER ISSUES DETECTED"), "Should contain header");
        assertTrue(text.contains("Shared StringBuilder Mutations"), "Should describe mutation issue");
        assertTrue(text.contains("ThreadLocal"), "Should suggest ThreadLocal fix");
    }

    @Test
    void testActivityCountsAllOperations() {
        StringBuilderDetector detector = new StringBuilderDetector();
        StringBuilder sb = new StringBuilder();

        detector.registerBuilder(sb, "all-ops-builder");
        detector.recordAppend(sb, "all-ops-builder");
        detector.recordAppend(sb, "all-ops-builder");
        detector.recordInsert(sb, "all-ops-builder");
        detector.recordDelete(sb, "all-ops-builder");
        detector.recordReplace(sb, "all-ops-builder");
        detector.recordRead(sb, "all-ops-builder");

        StringBuilderDetector.StringBuilderReport report = detector.analyze();
        String activity = report.builderActivity.stream().filter(a -> a.startsWith("all-ops-builder: ")).findFirst().orElse("");

        assertNotNull(activity);
        // writes = 5 (2 appends + 1 insert + 1 delete + 1 replace)
        assertTrue(activity.contains("writes: 5"), "Should count all write operations");
        assertTrue(activity.contains("reads: 1"), "Should count read operations");
    }

    @Test
    void aBuilderGuardedByItsOwnMonitorIsNotReported() throws InterruptedException {
        StringBuilderDetector detector = new StringBuilderDetector();
        StringBuilder sb = new StringBuilder();
        Runnable body = () -> {
            for (int i = 0; i < 5; i++) {
                synchronized (sb) {
                    sb.append(i);
                    detector.recordAppend(sb, "guarded-builder");
                }
            }
        };
        Thread t1 = new Thread(body);
        Thread t2 = new Thread(body);
        t1.start(); t2.start(); t1.join(); t2.join();
        assertFalse(detector.analyze().hasIssues(),
            "every mutation held the builder's monitor; the synchronized twin must stay silent: "
                + detector.analyze());
    }

    // ---- Writers are counted within one round (#748) -------------------------------------------
    //
    // The runner finishes one round before it starts the next, and with virtual threads every body
    // execution is a fresh thread. A writer count kept across the run grows with the number of
    // rounds, so one writer per round satisfied "mutated by more than one thread" as soon as any
    // round raced at all, and the report printed the run-wide count.

    /**
     * Starts the next round of {@code scope} and runs each body on a fresh thread with the scope
     * bound, released together so their accesses overlap, as a run's workers are.
     */
    private static void round(SelfGuard.Scope scope, Runnable... bodies) throws InterruptedException {
        scope.markInvocationStart();
        java.util.concurrent.CyclicBarrier start = new java.util.concurrent.CyclicBarrier(bodies.length);
        Thread[] workers = new Thread[bodies.length];
        for (int i = 0; i < bodies.length; i++) {
            Runnable body = bodies[i];
            workers[i] = new Thread(() -> {
                SelfGuard.Scope.bind(scope);
                try {
                    start.await();
                    body.run();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                } finally {
                    SelfGuard.Scope.unbind();
                }
            }, "round-worker-" + i);
            workers[i].start();
        }
        for (Thread worker : workers) {
            worker.join();
        }
    }

    @Test
    void oneWriterPerRoundIsNotSharedMutationEvenWhenARoundRaced() throws InterruptedException {
        StringBuilderDetector detector = new StringBuilderDetector();
        StringBuilder sb = new StringBuilder();
        SelfGuard.Scope scope = new SelfGuard.Scope();

        // Round one races, unguarded: one writer and one reader overlap. Only one of them writes.
        round(scope, () -> detector.recordAppend(sb, "log"), () -> detector.recordRead(sb, "log"));
        // Round two: a different thread writes, alone.
        round(scope, () -> detector.recordAppend(sb, "log"));

        assertTrue(detector.analyze().sharedBuilderViolations.isEmpty(),
            "no round had two writers; two writers in different rounds never overlapped: "
                + detector.analyze().sharedBuilderViolations);
    }

    @Test
    void twoWritersInOneRoundStillFireAndTheReportCountsThatRound() throws InterruptedException {
        StringBuilderDetector detector = new StringBuilderDetector();
        StringBuilder sb = new StringBuilder();
        SelfGuard.Scope scope = new SelfGuard.Scope();

        round(scope, () -> detector.recordAppend(sb, "log"), () -> detector.recordAppend(sb, "log"));
        round(scope, () -> detector.recordAppend(sb, "log"));
        round(scope, () -> detector.recordAppend(sb, "log"));

        var violations = detector.analyze().sharedBuilderViolations;
        assertEquals(1, violations.size(), "two writers raced in round one: " + violations);
        assertTrue(violations.get(0).contains("mutated by 2 threads"),
            "the finding is round one's two writers, not the four threads of the whole run: "
                + violations.get(0));
    }

    // ---- The exception finding counts one round's threads too (#783) ---------------------------

    @Test
    void oneThreadPerRoundHittingAnExceptionIsNotBlamedOnConcurrentAccess() throws InterruptedException {
        StringBuilderDetector detector = new StringBuilderDetector();
        StringBuilder sb = new StringBuilder();
        SelfGuard.Scope scope = new SelfGuard.Scope();
        Runnable appendThenFail = () -> {
            detector.recordAppend(sb, "log");
            detector.recordError(sb, "log", "StringIndexOutOfBoundsException");
        };

        // Three rounds, one fresh thread each: no two of them ever ran at the same time.
        round(scope, appendThenFail);
        round(scope, appendThenFail);
        round(scope, appendThenFail);

        assertTrue(detector.analyze().builderErrors.isEmpty(),
            "each exception came from a thread alone in its round, so none is evidence of "
                + "concurrent access: " + detector.analyze().builderErrors);
    }

    @Test
    void exceptionsInARoundTwoThreadsSharedCountThatRoundsThreads() throws InterruptedException {
        StringBuilderDetector detector = new StringBuilderDetector();
        StringBuilder sb = new StringBuilder();
        SelfGuard.Scope scope = new SelfGuard.Scope();
        Runnable appendThenFail = () -> {
            detector.recordAppend(sb, "log");
            detector.recordError(sb, "log", "StringIndexOutOfBoundsException");
        };

        round(scope, appendThenFail, appendThenFail);
        round(scope, () -> detector.recordAppend(sb, "log"));
        round(scope, appendThenFail);

        var errors = detector.analyze().builderErrors;
        assertEquals(1, errors.size(), "two threads shared the builder in round one: " + errors);
        assertTrue(errors.get(0).contains("3 exception(s) while 2 threads used it"),
            "the thread count is round one's two users, not the four threads of the whole run: "
                + errors.get(0));
    }

    // ---- Both conditions of the shared-mutation finding hold in one round (#782) ---------------
    //
    // "More than one writer" and "unguarded sharing" were each judged per round, but not in the
    // same round, so a round that raced with one writer and a round with two guarded writers
    // combined into a finding neither round supports.

    @Test
    void aRacingRoundWithOneWriterAndAGuardedRoundWithTwoDoNotCombine() throws InterruptedException {
        StringBuilderDetector detector = new StringBuilderDetector();
        StringBuilder sb = new StringBuilder();
        SelfGuard.Scope scope = new SelfGuard.Scope();
        Runnable guardedAppend = () -> {
            synchronized (sb) {
                detector.recordAppend(sb, "log");
            }
        };

        // Round one races, unguarded, but only one thread writes: on its own no finding.
        round(scope, () -> detector.recordAppend(sb, "log"), () -> detector.recordRead(sb, "log"));
        // Round two has two writers, and they hold a common lock: on its own no finding either.
        round(scope, guardedAppend, guardedAppend);

        assertTrue(detector.analyze().sharedBuilderViolations.isEmpty(),
            "no single round had both two writers and unguarded sharing: "
                + detector.analyze().sharedBuilderViolations);
    }

    @Test
    void aLaterRoundThatMeetsBothConditionsIsTheOneReported() throws InterruptedException {
        StringBuilderDetector detector = new StringBuilderDetector();
        StringBuilder sb = new StringBuilder();
        SelfGuard.Scope scope = new SelfGuard.Scope();
        Runnable guardedAppend = () -> {
            synchronized (sb) {
                detector.recordAppend(sb, "log");
            }
        };

        round(scope, () -> detector.recordAppend(sb, "log"), () -> detector.recordRead(sb, "log"));
        round(scope, guardedAppend, guardedAppend);
        // Round three: two writers, unguarded. This is the round the finding stands on.
        round(scope, () -> detector.recordAppend(sb, "log"), () -> detector.recordAppend(sb, "log"));
        // Round four: three writers, all guarded, so it must not lend its count to the finding.
        round(scope, guardedAppend, guardedAppend, guardedAppend);

        var violations = detector.analyze().sharedBuilderViolations;
        assertEquals(1, violations.size(), "two unguarded writers raced in round three: " + violations);
        assertTrue(violations.get(0).contains("mutated by 2 threads"),
            "the count is round three's two writers, not a guarded round's three: " + violations.get(0));
    }

    @Test
    void roundsOfGuardedWritersAndReadersStaySilent() throws InterruptedException {
        StringBuilderDetector detector = new StringBuilderDetector();
        StringBuilder sb = new StringBuilder();
        SelfGuard.Scope scope = new SelfGuard.Scope();
        Runnable guardedAppend = () -> {
            synchronized (sb) {
                detector.recordAppend(sb, "log");
            }
        };
        Runnable guardedRead = () -> {
            synchronized (sb) {
                detector.recordRead(sb, "log");
            }
        };

        round(scope, guardedAppend, guardedAppend, guardedRead);
        round(scope, guardedAppend, guardedRead, guardedAppend);

        assertFalse(detector.analyze().hasIssues(),
            "every access of every round held the builder's monitor: " + detector.analyze());
    }

    @Test
    void oneThreadPerRoundWritingAndReadingStaysSilent() throws InterruptedException {
        StringBuilderDetector detector = new StringBuilderDetector();
        StringBuilder sb = new StringBuilder();
        SelfGuard.Scope scope = new SelfGuard.Scope();
        Runnable writeTwiceThenRead = () -> {
            detector.recordAppend(sb, "log");
            detector.recordAppend(sb, "log");
            detector.recordRead(sb, "log");
        };

        round(scope, writeTwiceThenRead);
        round(scope, writeTwiceThenRead);
        round(scope, writeTwiceThenRead);

        assertFalse(detector.analyze().hasIssues(),
            "one thread per round never raced with anything: " + detector.analyze());
    }

    @Test
    void theExceptionFindingCountsAnErrorRoundThatGrewAfterItsError() throws InterruptedException {
        StringBuilderDetector detector = new StringBuilderDetector();
        StringBuilder sb = new StringBuilder();
        SelfGuard.Scope scope = new SelfGuard.Scope();
        Runnable appendThenFail = () -> {
            detector.recordAppend(sb, "log");
            detector.recordError(sb, "log", "StringIndexOutOfBoundsException");
        };
        java.util.concurrent.CountDownLatch failed = new java.util.concurrent.CountDownLatch(1);
        Runnable failFirst = () -> {
            appendThenFail.run();
            failed.countDown();
        };
        Runnable appendAfterTheFailure = () -> {
            try {
                failed.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            detector.recordAppend(sb, "log");
        };

        round(scope, appendThenFail, appendThenFail);
        // Round two's exception is recorded while its thread is still the round's only user; the
        // other three use the builder in the same round right after.
        round(scope, failFirst, appendAfterTheFailure, appendAfterTheFailure, appendAfterTheFailure);

        var errors = detector.analyze().builderErrors;
        assertEquals(1, errors.size(), "two rounds had exceptions among several users: " + errors);
        assertTrue(errors.get(0).contains("3 exception(s) while 4 threads used it"),
            "round two ended with four users, more than round one's two: " + errors.get(0));
    }

    /**
     * Two builders may share a name. Each keeps its own activity line; filed under the name, the
     * second builder's line overwrote the first's (#789).
     */
    @Test
    void twoBuildersWithTheSameNameEachKeepTheirActivity() {
        StringBuilderDetector detector = new StringBuilderDetector();
        StringBuilder written = new StringBuilder();
        StringBuilder read = new StringBuilder();
        detector.registerBuilder(written, "out");
        detector.registerBuilder(read, "out");
        detector.recordAppend(written, "out");
        detector.recordRead(read, "out");

        String report = detector.analyze().toString();
        assertTrue(report.contains("out: writes: 1 from 1 thread(s), reads: 0, errors: 0"),
                "the written builder's line survives beside the read one's: " + report);
        assertTrue(report.contains("out: writes: 0 from 0 thread(s), reads: 1, errors: 0"),
                "the read builder's line survives beside the written one's: " + report);
    }

    // ---- grades follow the path, not one tier for the detector (#754) ---------------------------

    /** {@return the report's per-finding grades, failing if the report does not grade} */
    private static java.util.List<GradedFindings.Grade> gradesOf(Object report) {
        return assertInstanceOf(GradedFindings.class, report,
                "the report must grade each finding by the path behind it: " + report).grades();
    }

    @Test
    void unguardedWritersInOneRoundAreAVerdictAndTheirErrorsAPrompt() throws InterruptedException {
        StringBuilderDetector detector = new StringBuilderDetector();
        StringBuilder sb = new StringBuilder();
        SelfGuard.Scope scope = new SelfGuard.Scope();
        Runnable appendThenFail = () -> {
            detector.recordAppend(sb, "log");
            detector.recordError(sb, "log", "StringIndexOutOfBoundsException");
        };
        round(scope, appendThenFail, appendThenFail);

        StringBuilderDetector.StringBuilderReport report = detector.analyze();
        var grades = DetectorTrust.clampToCap("StringBuilderDetector", gradesOf(report));
        assertEquals(java.util.List.of(TrustTier.VERDICT, TrustTier.PROMPT),
                grades.stream().map(GradedFindings.Grade::tier).toList(),
                "the shared builder first, then its exceptions: " + grades);
        assertEquals(java.util.List.of(DetectorTrust.Evidence.CONTEXTUAL, DetectorTrust.Evidence.CONTEXT_FREE),
                grades.stream().map(GradedFindings.Grade::evidence).toList(),
                "two writers are judged against the round's lockset; the exceptions are blamed on "
                        + "sharing because several threads used the builder, whatever they held: " + grades);
        assertTrue(grades.stream().allMatch(g -> g.severity()
                        == DetectorDefaultSeverity.of("StringBuilderDetector", report.toString())),
                "the severity is the one the gate always read for this report: " + grades);
    }

    @Test
    void theSynchronizedTwinCarriesNoGrade() throws InterruptedException {
        StringBuilderDetector detector = new StringBuilderDetector();
        StringBuilder sb = new StringBuilder();
        SelfGuard.Scope scope = new SelfGuard.Scope();
        Runnable guarded = () -> {
            synchronized (sb) {
                sb.append('x');
                detector.recordAppend(sb, "log");
            }
        };
        round(scope, guarded, guarded);

        assertEquals(java.util.List.of(), gradesOf(detector.analyze()),
                "the same writers under the builder's own monitor grade nothing");
    }

    /** The detector releases a subject the code under test dropped (#918). */
    @Test
    void doesNotKeepARecordedSubjectAlive() throws InterruptedException {
        StringBuilderDetector d = new StringBuilderDetector();
        AbstractInstanceDetectorTest.assertNotRetained(StringBuilder::new, b -> d.recordAppend(b, null));
    }

    // ---- #1595: retained state for builders that never left their thread ----

    @Test
    @org.junit.jupiter.api.DisplayName("#1595: inside a run, a dropped builder is not kept alive")
    void aDroppedBuilderInsideARunIsNotRetained() throws Exception {
        StringBuilderDetector d = new StringBuilderDetector();
        SelfGuard.Scope scope = new SelfGuard.Scope();
        AbstractInstanceDetectorTest.assertNotRetained(StringBuilder::new, b -> {
            SelfGuard.Scope.bind(scope);
            try {
                d.recordAppend(b, null);
            } finally {
                SelfGuard.Scope.unbind();
            }
        });
        java.lang.ref.Reference.reachabilityFence(scope);
    }

    @Test
    @org.junit.jupiter.api.DisplayName("#1595: builders one thread used and dropped leave no state behind, and are still counted")
    void confinedDroppedBuildersLeaveNoState() throws Exception {
        StringBuilderDetector d = new StringBuilderDetector();
        SelfGuard.Scope scope = new SelfGuard.Scope();
        java.lang.ref.WeakReference<StringBuilder> last = recordConfined(d, scope, 500);
        for (int i = 0; i < 50 && (last.get() != null || d.states().size() > 2); i++) {
            System.gc();
            Thread.sleep(20);
            recordConfined(d, scope, 1); // a first sighting is when collected states are let go
        }
        assertNull(last.get(), "the builders were not collected");
        assertTrue(d.states().size() <= 2, "states kept for builders no other thread touched: " + d.states().size());
        StringBuilderDetector.StringBuilderReport report = d.analyze();
        assertFalse(report.hasIssues(), report.toString());
        assertTrue(report.toString().contains("used by one thread each"), report.toString());
        java.lang.ref.Reference.reachabilityFence(scope);
    }

    @Test
    @org.junit.jupiter.api.DisplayName("#1595: a builder two threads wrote in one round keeps its finding after it dies")
    void aSharedBuilderKeepsItsFindingAfterItDies() throws Exception {
        StringBuilderDetector d = new StringBuilderDetector();
        SelfGuard.Scope scope = new SelfGuard.Scope();
        java.lang.ref.WeakReference<StringBuilder> shared = sharedBetweenTwoThreads(d, scope);
        for (int i = 0; i < 50 && shared.get() != null; i++) {
            System.gc();
            Thread.sleep(20);
        }
        assertNull(shared.get(), "the builder was not collected");
        recordConfined(d, scope, 1);
        assertEquals(1, d.analyze().sharedBuilderViolations.size(), "the evidence must outlive the builder");
        java.lang.ref.Reference.reachabilityFence(scope);
    }

    /** Records {@code n} builders on one fresh thread, each dropped, and {@return a weak reference to the last} */
    private static java.lang.ref.WeakReference<StringBuilder> recordConfined(StringBuilderDetector d,
            SelfGuard.Scope scope, int n) throws InterruptedException {
        @SuppressWarnings("unchecked")
        java.lang.ref.WeakReference<StringBuilder>[] last = new java.lang.ref.WeakReference[1];
        Thread t = new Thread(() -> {
            SelfGuard.Scope.bind(scope);
            try {
                for (int i = 0; i < n; i++) {
                    StringBuilder b = new StringBuilder();
                    d.recordAppend(b, null);
                    b.append(i);
                    d.recordRead(b, null);
                    last[0] = new java.lang.ref.WeakReference<>(b);
                }
            } finally {
                SelfGuard.Scope.unbind();
            }
        });
        t.start();
        t.join();
        return last[0];
    }

    /** Two threads append to one builder in one round, then drop it; {@return a weak reference to it} */
    private static java.lang.ref.WeakReference<StringBuilder> sharedBetweenTwoThreads(StringBuilderDetector d,
            SelfGuard.Scope scope) throws Exception {
        java.util.concurrent.atomic.AtomicReference<StringBuilder> holder =
                new java.util.concurrent.atomic.AtomicReference<>(new StringBuilder());
        java.lang.ref.WeakReference<StringBuilder> ref = new java.lang.ref.WeakReference<>(holder.get());
        java.util.concurrent.CyclicBarrier both = new java.util.concurrent.CyclicBarrier(2);
        Thread[] workers = new Thread[2];
        for (int i = 0; i < 2; i++) {
            workers[i] = new Thread(() -> {
                SelfGuard.Scope.bind(scope);
                try {
                    both.await();
                    d.recordAppend(holder.get(), "shared");
                    both.await();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                } finally {
                    SelfGuard.Scope.unbind();
                }
            });
            workers[i].start();
        }
        for (Thread w : workers) {
            w.join();
        }
        holder.set(null);
        return ref;
    }
}
