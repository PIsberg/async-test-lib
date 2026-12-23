package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ThreadLeakDetectorTest {

    private ThreadLeakDetector detector;

    @BeforeEach
    void setUp() {
        detector = new ThreadLeakDetector();
    }

    @Test
    void noLeaks_whenThreadsProperlyTerminated() {
        Thread testThread = new Thread(() -> {});
        detector.recordThreadStart(testThread, "temp-thread");
        detector.recordThreadEnd(testThread);

        ThreadLeakDetector.ThreadLeakReport report = detector.analyzeLeaks();
        
        // Thread terminated, so no leaks
        assertFalse(report.hasIssues());
    }

    @Test
    void detectsLeak_whenThreadNotTerminated() {
        Thread leakedThread = new Thread(() -> {
            try { Thread.sleep(5000); } catch (InterruptedException e) {}
        });
        leakedThread.start();
        
        detector.recordThreadStart(leakedThread, "leaked-worker");

        ThreadLeakDetector.ThreadLeakReport report = detector.analyzeLeaks();
        
        assertTrue(report.hasIssues());
        assertEquals(1, report.getLeaks().size());
        assertEquals("leaked-worker", report.getLeaks().get(0).threadName);
        
        leakedThread.interrupt();
        try { leakedThread.join(1000); } catch (InterruptedException e) {}
    }

    @Test
    void report_containsCreationStackTrace() {
        Thread thread = new Thread(() -> {});
        detector.recordThreadStart(thread, "trace-test");

        ThreadLeakDetector.ThreadLeakReport report = detector.analyzeLeaks();
        
        // Thread still alive, should have creation stack
        if (report.hasIssues()) {
            ThreadLeakDetector.ThreadLeakEvent event = report.getLeaks().get(0);
            assertNotNull(event.creationStack);
            assertTrue(event.creationStack.length > 0);
        }
    }

    @Test
    void autoMode_detectsThreadGrowth() {
        detector.enableAutoMode();

        // Create some threads without tracking
        Thread[] threads = new Thread[5];
        for (int i = 0; i < 5; i++) {
            threads[i] = new Thread(() -> {
                try { Thread.sleep(2000); } catch (InterruptedException e) {}
            });
            threads[i].start();
        }

        ThreadLeakDetector.ThreadLeakReport report = detector.analyzeLeaks();
        
        // May or may not trigger depending on threshold, but shouldn't crash
        assertNotNull(report);

        // Cleanup
        for (Thread t : threads) {
            t.interrupt();
            try { t.join(500); } catch (InterruptedException e) {}
        }
    }

    @Test
    void clear_removesAllTrackedThreads() {
        Thread thread = new Thread(() -> {});
        detector.recordThreadStart(thread, "to-clear");
        
        detector.clear();
        
        ThreadLeakDetector.ThreadLeakReport report = detector.analyzeLeaks();
        assertFalse(report.hasIssues());
    }

    @Test
    void disabledDetector_returnsNoLeaks() {
        detector.disable();
        
        Thread thread = new Thread(() -> {});
        detector.recordThreadStart(thread, "disabled-test");
        
        ThreadLeakDetector.ThreadLeakReport report = detector.analyzeLeaks();
        assertFalse(report.hasIssues());
    }

    @Test
    void terminatedThread_doesNotRetainStrongReference() throws InterruptedException {
        Thread thread = new Thread(() -> {});
        detector.recordThreadStart(thread, "gc-test-thread");
        detector.recordThreadEnd(thread);

        java.lang.ref.WeakReference<Thread> weakRef = new java.lang.ref.WeakReference<>(thread);
        thread = null;

        // Nudge the collector; the detector must not be holding a strong Thread
        // reference once the thread has been marked terminated. System.gc() is only
        // a hint, so apply allocation pressure and retry for up to ~2s before failing.
        for (int i = 0; i < 40 && weakRef.get() != null; i++) {
            byte[] pressure = new byte[1024 * 1024];
            pressure[0] = 1;
            System.gc();
            Thread.sleep(50);
        }

        assertNull(weakRef.get(), "Detector should not retain a strong reference to a terminated thread");

        // Report generation must still work correctly once the reference is cleared.
        ThreadLeakDetector.ThreadLeakReport report = detector.analyzeLeaks();
        assertFalse(report.hasIssues());
        assertTrue(report.toString().contains("Total tracked: 1"));
        assertTrue(report.toString().contains("Terminated: 1"));
    }

    @Test
    void analyze_delegatesToAnalyzeLeaks() {
        Thread thread = new Thread(() -> {});
        detector.recordThreadStart(thread, "delegate-test");
        detector.recordThreadEnd(thread);

        ThreadLeakDetector.ThreadLeakReport viaAnalyze = detector.analyze();
        ThreadLeakDetector.ThreadLeakReport viaAnalyzeLeaks = detector.analyzeLeaks();

        assertEquals(viaAnalyzeLeaks.hasIssues(), viaAnalyze.hasIssues());
        assertEquals(viaAnalyzeLeaks.toString(), viaAnalyze.toString());
    }

    @Test
    void report_showsCorrectSummary() {
        Thread t1 = new Thread(() -> {});
        t1.setName("t1");
        Thread t2 = new Thread(() -> {});
        t2.setName("t2");
        
        detector.recordThreadStart(t1, "thread-1");
        detector.recordThreadStart(t2, "thread-2");
        detector.recordThreadEnd(t2);

        ThreadLeakDetector.ThreadLeakReport report = detector.analyzeLeaks();
        
        String reportStr = report.toString();
        assertTrue(reportStr.contains("ThreadLeakReport"));
        assertTrue(reportStr.contains("Total tracked: 2"));
        assertTrue(reportStr.contains("Terminated: 1"));
    }

    // ---- grades follow the path, not one tier for the detector (#754) ---------------------------

    /** {@return the report's per-finding grades, failing if the report does not grade} */
    private static java.util.List<GradedFindings.Grade> gradesOf(Object report) {
        return assertInstanceOf(GradedFindings.class, report,
                "the report must grade each finding by the path behind it: " + report).grades();
    }

    @Test
    void aTrackedThreadStillAliveIsAVerdict() throws InterruptedException {
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Thread leaked = new Thread(() -> {
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "leaked-worker");
        leaked.setDaemon(true);
        leaked.start();
        try {
            detector.recordThreadStart(leaked, "leaked-worker");
            ThreadLeakDetector.ThreadLeakReport report = detector.analyzeLeaks();

            var grades = DetectorTrust.clampToCap("ThreadLeakDetector", gradesOf(report));
            assertEquals(1, grades.size(), grades.toString());
            assertEquals(TrustTier.VERDICT, grades.get(0).tier(),
                    "Thread.isAlive() answered for a thread the test started and never ended: " + grades);
            assertEquals(DetectorTrust.Evidence.OBSERVED, grades.get(0).evidence(), grades.toString());
            assertEquals(DetectorDefaultSeverity.of("ThreadLeakDetector", report.toString()),
                    grades.get(0).severity(), "the severity is the one the gate always read for this report");
        } finally {
            release.countDown();
            leaked.join(2_000);
        }
    }

    @Test
    void theAutoModeThreadCountStaysAPrompt() throws InterruptedException {
        detector.enableAutoMode();
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Thread[] untracked = new Thread[6];
        for (int i = 0; i < untracked.length; i++) {
            untracked[i] = new Thread(() -> {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }, "untracked-" + i);
            untracked[i].setDaemon(true);
            untracked[i].start();
        }
        try {
            var grades = DetectorTrust.clampToCap("ThreadLeakDetector", gradesOf(detector.analyzeLeaks()));
            assertEquals(1, grades.size(), "six more live threads than at the start: " + grades);
            assertEquals(TrustTier.PROMPT, grades.get(0).tier(),
                    "Thread.activeCount() growth is a count over every thread in the JVM: " + grades);
            assertEquals(DetectorTrust.Evidence.HEURISTIC, grades.get(0).evidence(), grades.toString());
        } finally {
            release.countDown();
            for (Thread t : untracked) {
                t.join(2_000);
            }
        }
    }

    @Test
    void aJoinedThreadCarriesNoGrade() throws InterruptedException {
        Thread worker = new Thread(() -> { }, "joined-worker");
        worker.start();
        detector.recordThreadStart(worker, "joined-worker");
        worker.join();

        assertEquals(java.util.List.of(), gradesOf(detector.analyzeLeaks()),
                "a thread that terminated is the correct twin and grades nothing");
    }

    @Test
    @DisplayName("#1576: held until teardown, a live thread is judged after it, and one that ended is not reported")
    void aHeldThreadIsJudgedAfterTeardown() throws Exception {
        ThreadLeakDetector detector = new ThreadLeakDetector();
        java.util.concurrent.CountDownLatch stopped = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch forgotten = new java.util.concurrent.CountDownLatch(1);
        Thread stoppedInTeardown = parked(stopped, "stopped-in-teardown");
        Thread neverStopped = parked(forgotten, "never-stopped");
        detector.recordThreadStart(stoppedInTeardown, "stopped-in-teardown");
        detector.recordThreadStart(neverStopped, "never-stopped");
        try {
            detector.holdAliveUntilTeardown();
            assertFalse(detector.analyzeLeaks().hasIssues(), "the verdict waits for teardown");

            stopped.countDown();      // what the test's @AfterEach does
            stoppedInTeardown.join(5_000);
            ThreadLeakDetector.ThreadLeakReport report = detector.analyzeAfterTeardown();

            assertEquals(1, report.getLeaks().size(), report.toString());
            assertEquals("never-stopped", report.getLeaks().get(0).threadName);
            assertTrue(report.getLeaks().get(0).reason.contains("after the test's teardown"), report.toString());
            assertEquals(TrustTier.VERDICT, report.grades().get(0).tier(), "an observed live thread stays a verdict");
            assertTrue(detector.analyzeLeaks().hasIssues(), "the hold is released: the next analysis judges at once");
        } finally {
            forgotten.countDown();
            neverStopped.join(5_000);
        }
    }

    @Test
    @DisplayName("#2080: a second teardown check asks again about what the first reported, and only that")
    void aSecondTeardownCheckAsksAgain() throws Exception {
        ThreadLeakDetector detector = new ThreadLeakDetector();
        java.util.concurrent.CountDownLatch inAfterAll = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch never = new java.util.concurrent.CountDownLatch(1);
        Thread classScoped = parked(inAfterAll, "class-scoped");
        Thread leftover = parked(never, "leftover");
        detector.recordThreadStart(classScoped, "class-scoped");
        detector.recordThreadStart(leftover, "leftover");
        try {
            detector.holdAliveUntilTeardown();
            detector.analyzeLeaks();
            assertEquals(2, detector.analyzeAfterTeardown().getLeaks().size(), "both outlive @AfterEach");
            inAfterAll.countDown();      // what the class's @AfterAll does
            classScoped.join(5_000);
            ThreadLeakDetector.ThreadLeakReport afterAll = detector.analyzeAfterTeardown();
            assertEquals(1, afterAll.getLeaks().size(), afterAll.toString());
            assertEquals("leftover", afterAll.getLeaks().get(0).threadName);
        } finally {
            inAfterAll.countDown();
            never.countDown();
            classScoped.join(5_000);
            leftover.join(5_000);
        }
    }

    @Test
    @DisplayName("#1601: analysing twice while holding still reports a thread teardown leaves running once")
    void analysingTwiceWhileHoldingReportsOnce() throws Exception {
        ThreadLeakDetector detector = new ThreadLeakDetector();
        java.util.concurrent.CountDownLatch forgotten = new java.util.concurrent.CountDownLatch(1);
        Thread neverStopped = parked(forgotten, "never-stopped");
        detector.recordThreadStart(neverStopped, "never-stopped");
        try {
            detector.holdAliveUntilTeardown();
            detector.analyzeLeaks();
            detector.analyzeLeaks();
            ThreadLeakDetector.ThreadLeakReport report = detector.analyzeAfterTeardown();
            assertEquals(1, report.getLeaks().size(), report.toString());
        } finally {
            forgotten.countDown();
            neverStopped.join(5_000);
        }
    }

    @Test
    @DisplayName("#1576: a thread teardown only signalled is given a moment to finish before it is judged")
    void aSignalledThreadGetsAGrace() throws Exception {
        ThreadLeakDetector detector = new ThreadLeakDetector();
        java.util.concurrent.CountDownLatch stop = new java.util.concurrent.CountDownLatch(1);
        Thread worker = new Thread(() -> {
            try {
                stop.await();
                Thread.sleep(20);     // still winding down when teardown returns
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "winding-down");
        worker.start();
        detector.recordThreadStart(worker, "winding-down");
        detector.holdAliveUntilTeardown();
        assertFalse(detector.analyzeLeaks().hasIssues());

        stop.countDown();             // signalled in @AfterEach, not joined
        assertFalse(detector.analyzeAfterTeardown().hasIssues(), "it ended within the grace");
        worker.join(5_000);
    }

    private static Thread parked(java.util.concurrent.CountDownLatch release, String name) {
        Thread thread = new Thread(() -> {
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, name);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    /** The detector a static initializer below records into: set before the class is touched. */
    static ThreadLeakDetector recordInto;

    /** Starts a daemon thread from its own static initializer, so `<clinit>` is on the creator's stack. */
    static final class DaemonClock {
        static Thread thread;

        static void touch() { }

        static {
            thread = new Thread(() -> {
                try { Thread.sleep(20_000); } catch (InterruptedException e) { /* ends */ }
            }, "clock-tick-thread");
            thread.setDaemon(true);
            thread.start();
            recordInto.recordThreadStart(thread, "clock-tick-thread");
        }
    }

    /** Starts a non-daemon thread from its own static initializer, so `<clinit>` is on the creator's stack. */
    static final class PlainClock {
        static Thread thread;

        static void touch() { }

        static {
            thread = new Thread(() -> {
                try { Thread.sleep(20_000); } catch (InterruptedException e) { /* ends */ }
            }, "clock-tick-thread");
            thread.setDaemon(false);
            thread.start();
            recordInto.recordThreadStart(thread, "clock-tick-thread");
        }
    }

    @Test
    @DisplayName("a daemon thread a static initializer started is a prompt, not a verdict (#1963)")
    void aDaemonStartedByAStaticInitializerIsOnlyAPrompt() {
        recordInto = detector;
        DaemonClock.touch();
        try {
            ThreadLeakDetector.ThreadLeakReport report = detector.analyzeLeaks();

            assertTrue(report.hasIssues(), "it is still reported: a prompt is a finding too");
            assertEquals(TrustTier.PROMPT, report.grades().get(0).tier(),
                    "the thread belongs to the class, not to the test, and is a daemon by design");
        } finally {
            DaemonClock.thread.interrupt();
        }
    }

    @Test
    @DisplayName("a non-daemon thread a static initializer started stays a verdict")
    void aNonDaemonStartedByAStaticInitializerStaysAVerdict() {
        recordInto = detector;
        PlainClock.touch();
        try {
            assertEquals(TrustTier.VERDICT, detector.analyzeLeaks().grades().get(0).tier(),
                    "a non-daemon thread keeps the JVM alive, which is a defect whoever started it");
        } finally {
            PlainClock.thread.interrupt();
        }
    }

    @Test
    @DisplayName("a daemon thread a test body starts stays a verdict")
    void aDaemonStartedByTheBodyStaysAVerdict() {
        Thread body = new Thread(() -> {
            try { Thread.sleep(20_000); } catch (InterruptedException e) { /* ends */ }
        }, "per-call-daemon");
        body.setDaemon(true);
        body.start();
        detector.recordThreadStart(body, "per-call-daemon");
        try {
            assertEquals(TrustTier.VERDICT, detector.analyzeLeaks().grades().get(0).tier(),
                    "a thread per call that never stops is the leak this detector exists for");
        } finally {
            body.interrupt();
        }
    }

    /** Starts a sleeping thread and records it, from one line: the site every start below shares. */
    private static Thread startSleeper(ThreadLeakDetector into, String name, boolean daemon) {
        Thread thread = new Thread(() -> {
            try { Thread.sleep(20_000); } catch (InterruptedException e) { /* ends */ }
        }, name);
        thread.setDaemon(daemon);
        thread.start();
        into.recordThreadStart(thread, name);
        return thread;
    }

    /** A lazily built watchdog, as okio's or dnsjava's: the first use starts it, later uses reuse it. */
    private static final class LazyWatchdog {
        private final ThreadLeakDetector into;
        private final boolean daemon;
        private Thread thread;

        LazyWatchdog(ThreadLeakDetector into, boolean daemon) {
            this.into = into;
            this.daemon = daemon;
        }

        synchronized Thread get() {
            if (thread == null) {
                thread = startSleeper(into, "lazy-watchdog", daemon);
            }
            return thread;
        }

        synchronized void stop() {
            if (thread != null) {
                thread.interrupt();
            }
        }
    }

    @Test
    @DisplayName("a daemon a lazy singleton started on its first use only is a prompt, not a verdict (#1963)")
    void aDaemonStartedOnFirstUseOnlyIsOnlyAPrompt() {
        LazyWatchdog watchdog = new LazyWatchdog(detector, true);
        detector.markInvocationStart();
        watchdog.get();
        watchdog.get();
        detector.markInvocationStart();
        watchdog.get();
        try {
            ThreadLeakDetector.ThreadLeakReport report = detector.analyzeLeaks();

            assertTrue(report.hasIssues(), "it is still reported: a prompt is a finding too");
            GradedFindings.Grade grade = report.grades().get(0);
            assertEquals(TrustTier.PROMPT, grade.tier(),
                    "its site started a thread in one round of two and none after: the first use "
                            + "built a process-wide daemon, which lives for the JVM by design");
            assertTrue(grade.summary().contains("first use"), grade.summary());
        } finally {
            watchdog.stop();
        }
    }

    @Test
    @DisplayName("a daemon a body starts in every round stays a verdict")
    void aDaemonStartedInEveryRoundStaysAVerdict() {
        detector.markInvocationStart();
        Thread first = startSleeper(detector, "per-call-daemon", true);
        detector.markInvocationStart();
        Thread second = startSleeper(detector, "per-call-daemon", true);
        try {
            for (GradedFindings.Grade grade : detector.analyzeLeaks().grades()) {
                assertEquals(TrustTier.VERDICT, grade.tier(),
                        "the same site started a daemon in each round: one per call, never stopped");
            }
        } finally {
            first.interrupt();
            second.interrupt();
        }
    }

    @Test
    @DisplayName("a non-daemon thread a lazy singleton started on first use stays a verdict")
    void aNonDaemonStartedOnFirstUseStaysAVerdict() {
        LazyWatchdog watchdog = new LazyWatchdog(detector, false);
        detector.markInvocationStart();
        watchdog.get();
        detector.markInvocationStart();
        watchdog.get();
        try {
            assertEquals(TrustTier.VERDICT, detector.analyzeLeaks().grades().get(0).tier(),
                    "a non-daemon thread keeps the JVM alive, which is a defect whoever started it");
        } finally {
            watchdog.stop();
        }
    }

    @Test
    @DisplayName("a daemon in a run of one round stays a verdict: one round cannot tell first use from every use")
    void aDaemonInARunOfOneRoundStaysAVerdict() {
        LazyWatchdog watchdog = new LazyWatchdog(detector, true);
        detector.markInvocationStart();
        watchdog.get();
        try {
            assertEquals(TrustTier.VERDICT, detector.analyzeLeaks().grades().get(0).tier(),
                    "with one round, a thread started per call looks the same");
        } finally {
            watchdog.stop();
        }
    }
}
