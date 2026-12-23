package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for LockLeakDetector.
 */
public class LockLeakDetectorTest {

    @Test
    void testNormalLockUsage() {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock lock = new ReentrantLock();
        
        detector.registerLock(lock, "normal-lock");
        
        lock.lock();
        detector.recordLockAcquired(lock, "normal-lock");
        try {
            // critical section
        } finally {
            lock.unlock();
            detector.recordLockReleased(lock, "normal-lock");
        }
        
        LockLeakDetector.LockLeakReport report = detector.analyze();
        
        assertNotNull(report);
        assertFalse(report.hasIssues(), "Normal usage should not report issues");
    }

    @Test
    void testLockLeakDetection() {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock lock = new ReentrantLock();
        
        detector.registerLock(lock, "leaky-lock");
        
        lock.lock();
        detector.recordLockAcquired(lock, "leaky-lock");
        // Bug: never releasing the lock!
        
        LockLeakDetector.LockLeakReport report = detector.analyze();
        
        assertNotNull(report);
        assertTrue(report.hasIssues(), "Should detect lock leak");
        assertFalse(report.lockLeaks.isEmpty(), "Should report lock leaks");
    }

    @Test
    void testHeldLockDetection() throws InterruptedException {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock lock = new ReentrantLock();
        
        detector.registerLock(lock, "held-lock");
        
        lock.lock();
        detector.recordLockAcquired(lock, "held-lock");
        
        // Wait a bit to ensure the lock appears held
        Thread.sleep(50);
        
        LockLeakDetector.LockLeakReport report = detector.analyze();
        
        assertNotNull(report);
        assertTrue(report.hasIssues(), "Should detect held lock");
        assertFalse(report.heldLocks.isEmpty(), "Should report held locks");
        
        lock.unlock();
    }

    @Test
    void testExcessiveHoldTimeDetection() throws InterruptedException {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock lock = new ReentrantLock();
        
        detector.registerLock(lock, "slow-lock");
        
        lock.lock();
        detector.recordLockAcquired(lock, "slow-lock");
        
        // Hold for more than 5 seconds threshold
        Thread.sleep(100); // Use shorter time for test, detector uses 5000ms threshold
        
        lock.unlock();
        detector.recordLockReleased(lock, "slow-lock");
        
        LockLeakDetector.LockLeakReport report = detector.analyze();
        
        assertNotNull(report);
        // Hold time was only 100ms, should not trigger excessive hold time
        assertTrue(report.excessiveHoldTimes.isEmpty(), "Should not report excessive hold for short hold");
    }

    @Test
    void testThreadActivityTracking() {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock lock = new ReentrantLock();
        
        detector.registerLock(lock, "multi-thread-lock");
        
        // Simulate multiple threads acquiring and releasing
        Thread t1 = new Thread(() -> {
            lock.lock();
            detector.recordLockAcquired(lock, "multi-thread-lock");
            lock.unlock();
            detector.recordLockReleased(lock, "multi-thread-lock");
        });
        
        Thread t2 = new Thread(() -> {
            lock.lock();
            detector.recordLockAcquired(lock, "multi-thread-lock");
            lock.unlock();
            detector.recordLockReleased(lock, "multi-thread-lock");
        });
        
        t1.start();
        t2.start();
        
        try {
            t1.join();
            t2.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        
        LockLeakDetector.LockLeakReport report = detector.analyze();
        
        assertNotNull(report);
        assertFalse(report.threadActivity.isEmpty(), "Should track thread activity");
        assertTrue(report.threadActivity.stream().filter(a -> a.startsWith("multi-thread-lock: ")).findFirst().orElse("").contains("2 threads"),
                   "Should report 2 threads participated");
    }

    @Test
    void testRecordLockAcquiredAutoRegisters() {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock lock = new ReentrantLock();

        // Note: no registerLock() call - recordLockAcquired must auto-register
        lock.lock();
        detector.recordLockAcquired(lock, "auto-registered-lock");
        // Bug: never releasing the lock!

        LockLeakDetector.LockLeakReport report = detector.analyze();

        assertTrue(report.hasIssues(), "Auto-registered lock leak should be detected");
        assertFalse(report.lockLeaks.isEmpty(), "Should report lock leak for auto-registered lock");
    }

    @Test
    void testRecordLockReleasedAutoRegisters() {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock lock = new ReentrantLock();

        // Note: no registerLock() call anywhere in this test. recordLockReleased is
        // exercised first (on a lock the detector has never seen) so it must auto-register
        // rather than silently drop the event; the state it creates is then verified by
        // running a full acquire/release cycle and confirming it lands on that same state
        // (tracked, balanced, no leak).
        lock.lock();
        lock.unlock();
        detector.recordLockReleased(lock, "release-first-lock");

        lock.lock();
        detector.recordLockAcquired(lock, "release-first-lock");
        lock.unlock();
        detector.recordLockReleased(lock, "release-first-lock");

        LockLeakDetector.LockLeakReport report = detector.analyze();

        assertNotNull(report);
        assertFalse(report.threadActivity.isEmpty(), "Auto-registered lock should be tracked");
        assertTrue(report.lockLeaks.isEmpty(), "Balanced acquire/release should not report a leak");
    }

    @Test
    void testNullSafety() {
        LockLeakDetector detector = new LockLeakDetector();
        
        // Should not throw on null inputs
        detector.registerLock(null, "null-lock");
        detector.recordLockAcquired(null, "null");
        detector.recordLockReleased(null, "null");
        
        LockLeakDetector.LockLeakReport report = detector.analyze();
        assertNotNull(report);
    }

    @Test
    void testReportToString() {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock lock = new ReentrantLock();
        
        detector.registerLock(lock, "test-lock");
        
        lock.lock();
        detector.recordLockAcquired(lock, "test-lock");
        // Leak the lock
        
        LockLeakDetector.LockLeakReport report = detector.analyze();
        
        String reportStr = report.toString();
        assertNotNull(reportStr);
        assertTrue(reportStr.contains("LOCK LEAK ISSUES DETECTED"), "Report should have header");
        assertTrue(reportStr.contains("Lock Leaks"), "Report should mention lock leaks");
    }

    @Test
    void testMultipleAcquireRelease() {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock lock = new ReentrantLock();
        
        detector.registerLock(lock, "reentrant-lock");
        
        // Multiple acquire/release cycles
        for (int i = 0; i < 5; i++) {
            lock.lock();
            detector.recordLockAcquired(lock, "reentrant-lock");
            lock.unlock();
            detector.recordLockReleased(lock, "reentrant-lock");
        }
        
        LockLeakDetector.LockLeakReport report = detector.analyze();
        
        assertNotNull(report);
        assertFalse(report.hasIssues(), "Should not report issues for balanced acquire/release");
    }

    /**
     * Two locks may share a name. Each keeps its own thread-activity line; filed under the name,
     * the second lock's line overwrote the first's (#789).
     */
    @Test
    void twoLocksWithTheSameNameEachKeepTheirThreadActivity() {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock released = new ReentrantLock();
        ReentrantLock kept = new ReentrantLock();
        detector.registerLock(released, "db");
        detector.registerLock(kept, "db");
        detector.recordLockAcquired(released, "db");
        detector.recordLockReleased(released, "db");
        detector.recordLockAcquired(kept, "db");

        String report = detector.analyze().toString();
        assertTrue(report.contains("db: 1 threads acquired, 1 threads released"),
                "the released lock's line survives beside the kept lock's: " + report);
        assertTrue(report.contains("db: 1 threads acquired, 0 threads released"),
                "the kept lock's line survives beside the released lock's: " + report);
    }

    // ---- grades follow the path, not one tier for the detector (#754) ---------------------------

    /** {@return the report's per-finding grades, failing if the report does not grade} */
    private static List<GradedFindings.Grade> gradesOf(Object report) {
        return assertInstanceOf(GradedFindings.class, report,
                "the report must grade each finding by the path behind it: " + report).grades();
    }

    @Test
    void anUnbalancedAcquireAndALockLeftHeldAreFacts() {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock lock = new ReentrantLock();
        detector.registerLock(lock, "leaky");
        detector.recordLockAcquired(lock, "leaky");
        detector.recordLockAcquired(lock, "leaky");
        detector.recordLockReleased(lock, "leaky");
        detector.recordLockAcquired(lock, "leaky");

        LockLeakDetector.LockLeakReport report = detector.analyze();
        List<GradedFindings.Grade> grades = DetectorTrust.clampToCap("LockLeakDetector", gradesOf(report));
        assertEquals(2, grades.size(), "the imbalance and the lock still held: " + grades);
        for (GradedFindings.Grade grade : grades) {
            assertEquals(TrustTier.FACT, grade.tier(),
                    "the counts are the acquires and releases the test recorded, true as recorded: " + grade);
            assertEquals(DetectorTrust.Evidence.ASSERTED, grade.evidence(), grade.toString());
            assertEquals(DetectorDefaultSeverity.of("LockLeakDetector", report.toString()), grade.severity(),
                    "the severity is the one the gate always read for this report: " + grade);
        }
    }

    @Test
    void aHoldOverTheThresholdStaysAPrompt() {
        LockLeakDetector.LockLeakReport report = new LockLeakDetector.LockLeakReport();
        // Five seconds of real hold time is too slow for a unit test; the finding is the line.
        report.excessiveHoldTimes.add("slow: lock held for up to 6000ms (potential deadlock precursor)");

        List<GradedFindings.Grade> grades = DetectorTrust.clampToCap("LockLeakDetector", gradesOf(report));
        assertEquals(1, grades.size(), grades.toString());
        assertEquals(TrustTier.PROMPT, grades.get(0).tier(),
                "a hold time over 5 s is a threshold, and a slow critical section is not a leak: " + grades);
        assertEquals(DetectorTrust.Evidence.HEURISTIC, grades.get(0).evidence(), grades.toString());
    }

    @Test
    void aBalancedLockCarriesNoGrade() {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock lock = new ReentrantLock();
        lock.lock();
        detector.recordLockAcquired(lock, "balanced");
        lock.unlock();
        detector.recordLockReleased(lock, "balanced");

        assertEquals(List.of(), gradesOf(detector.analyze()), "the correct twin grades nothing");
    }

    // ---- the lock itself confirms the leak (#837) ------------------------------------------------

    /** Takes {@code lock} on a thread of its own, records it and ends without unlocking. */
    private static void leakOnAThreadThatEnds(LockLeakDetector detector, java.util.concurrent.locks.Lock lock,
                                              String name) throws InterruptedException {
        Thread leaker = new Thread(() -> {
            lock.lock();
            detector.recordLockAcquired(lock, name);
        }, name + "-leaker");
        leaker.start();
        leaker.join();
    }

    @Test
    void aLeakTheLockStillHoldsForAThreadThatEndedIsAVerdict() throws InterruptedException {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock lock = new ReentrantLock();
        leakOnAThreadThatEnds(detector, lock, "orphaned");
        assertTrue(lock.isLocked(), "precondition: a ReentrantLock outlives the thread that holds it");

        LockLeakDetector.LockLeakReport report = detector.analyze();
        List<GradedFindings.Grade> grades = DetectorTrust.clampToCap("LockLeakDetector", gradesOf(report));
        assertEquals(2, grades.size(), "the imbalance and the lock still held: " + grades);
        for (GradedFindings.Grade grade : grades) {
            assertEquals(TrustTier.VERDICT, grade.tier(),
                    "ReentrantLock.isLocked() says the hold outlived its holder, which is the JVM's "
                            + "answer and not the recording's: " + grade);
            assertEquals(DetectorTrust.Evidence.OBSERVED, grade.evidence(), grade.toString());
        }
        assertTrue(report.toString().contains("isLocked()"), "the report names what confirmed it: " + report);
    }

    @Test
    void aPoolWorkerLeftIdleWithTheLockIsAVerdict() throws Exception {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock lock = new ReentrantLock();
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            Thread worker = pool.submit(() -> {
                lock.lock();
                detector.recordLockAcquired(lock, "pooled");
                return Thread.currentThread();
            }).get();
            waitUntilIdle(worker);

            List<GradedFindings.Grade> grades = gradesOf(detector.analyze());
            assertFalse(grades.isEmpty(), "the leak is reported");
            assertTrue(grades.stream().allMatch(g -> g.tier() == TrustTier.VERDICT),
                    "the task ended and its worker waits for the next one, holding the lock: " + grades);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void aHolderStillWorkingStaysAFact() throws InterruptedException {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock lock = new ReentrantLock();
        java.util.concurrent.CountDownLatch holding = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Thread holder = new Thread(() -> {
            lock.lock();
            try {
                detector.recordLockAcquired(lock, "busy");
                holding.countDown();
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                lock.unlock();
            }
        }, "busy-holder");
        holder.start();
        try {
            holding.await();
            List<GradedFindings.Grade> grades = gradesOf(detector.analyze());
            assertFalse(grades.isEmpty(), "the recorded imbalance is still reported");
            for (GradedFindings.Grade grade : grades) {
                assertEquals(TrustTier.FACT, grade.tier(),
                        "a holder that is still running may yet release the lock: " + grade);
                assertEquals(DetectorTrust.Evidence.ASSERTED, grade.evidence(), grade.toString());
            }
        } finally {
            release.countDown();
            holder.join();
        }
    }

    @Test
    void theAnalysingThreadsOwnHoldIsNotConfirmed() {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock lock = new ReentrantLock();
        lock.lock();
        try {
            detector.recordLockAcquired(lock, "mine");
            List<GradedFindings.Grade> grades = gradesOf(detector.analyze());
            assertFalse(grades.isEmpty(), grades.toString());
            assertTrue(grades.stream().allMatch(g -> g.tier() == TrustTier.FACT),
                    "the thread analysing is not done with its own hold: " + grades);
        } finally {
            lock.unlock();
        }
    }

    @Test
    void aLeakOnALockThatCannotBeAskedStaysAFact() throws InterruptedException {
        LockLeakDetector detector = new LockLeakDetector();
        java.util.concurrent.locks.Lock writeLock = new java.util.concurrent.locks.ReentrantReadWriteLock().writeLock();
        leakOnAThreadThatEnds(detector, writeLock, "rw");

        List<GradedFindings.Grade> grades = gradesOf(detector.analyze());
        assertFalse(grades.isEmpty(), grades.toString());
        assertTrue(grades.stream().allMatch(g -> g.tier() == TrustTier.FACT),
                "only a ReentrantLock is asked whether it is still held: " + grades);
    }

    @Test
    void aReleaseOnAThreadThatEndedCarriesNoGrade() throws InterruptedException {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock lock = new ReentrantLock();
        Thread worker = new Thread(() -> {
            lock.lock();
            try {
                detector.recordLockAcquired(lock, "tidy");
            } finally {
                lock.unlock();
                detector.recordLockReleased(lock, "tidy");
            }
        }, "tidy-worker");
        worker.start();
        worker.join();

        assertEquals(List.of(), gradesOf(detector.analyze()), "unlock in finally is the correct twin");
    }

    // ---- the lock names its holder only by name (#843) -------------------------------------------

    /**
     * Records an acquire on a thread from {@code recorder} while it holds {@code lock}, then releases
     * the lock without recording the release, so the counts show a leak and the lock is free.
     */
    private static void recordAnAcquireAndReleaseUnseen(LockLeakDetector detector, ReentrantLock lock,
                                                        Thread.Builder recorder) throws InterruptedException {
        Thread thread = recorder.start(() -> {
            lock.lock();
            detector.recordLockAcquired(lock, "shared");
            lock.unlock();
        });
        thread.join();
    }

    /**
     * Runs {@code check} while a thread from {@code holder}, which records nothing, holds
     * {@code lock} and is still running.
     */
    private static void whileAnUnrecordedThreadHolds(ReentrantLock lock, Thread.Builder holder,
                                                     Runnable check) throws InterruptedException {
        whileAnUnrecordedThreadHolds(lock, holder, () -> { }, check);
    }

    /**
     * As {@link #whileAnUnrecordedThreadHolds(ReentrantLock, Thread.Builder, Runnable)}, with the
     * holder running {@code first} before it takes the lock, such as registering the lock the way a
     * test body does. Nothing it runs may record an acquisition.
     */
    private static void whileAnUnrecordedThreadHolds(ReentrantLock lock, Thread.Builder holder, Runnable first,
                                                     Runnable check) throws InterruptedException {
        java.util.concurrent.CountDownLatch holding = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Thread thread = holder.start(() -> {
            first.run();
            lock.lock();
            try {
                holding.countDown();
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                lock.unlock();
            }
        });
        try {
            holding.await();
            check.run();
        } finally {
            release.countDown();
            thread.join();
        }
    }

    private static void assertEveryGradeIsARecordedFact(LockLeakDetector detector, String why) {
        List<GradedFindings.Grade> grades = DetectorTrust.clampToCap("LockLeakDetector", gradesOf(detector.analyze()));
        assertFalse(grades.isEmpty(), "the recorded imbalance is still reported");
        for (GradedFindings.Grade grade : grades) {
            assertEquals(TrustTier.FACT, grade.tier(), why + ": " + grade);
            assertEquals(DetectorTrust.Evidence.ASSERTED, grade.evidence(), grade.toString());
        }
    }

    /**
     * The blind spot #837 left open. Every unnamed virtual thread is named {@code ""}, so the lock
     * says only "held by ''". The one the detector recorded has ended, but the holder is another
     * unnamed virtual thread that is still running and may yet release, and no probe of the lock or
     * of the live threads can tell the two apart. A verdict here would be a guess.
     */
    @Test
    void anUnnamedVirtualHolderTheDetectorNeverSawStaysAFact() throws InterruptedException {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock lock = new ReentrantLock();
        recordAnAcquireAndReleaseUnseen(detector, lock, Thread.ofVirtual());
        whileAnUnrecordedThreadHolds(lock, Thread.ofVirtual(), () -> {
            assertEquals("", ReentrantLockDetector.holderNameOf(lock), "precondition: the lock names no one");
            assertEveryGradeIsARecordedFact(detector,
                    "an unnamed virtual thread still holding the lock cannot be told from the ended one that recorded");
        });
    }

    /**
     * The same name from the other side: the unnamed virtual thread that recorded really did end
     * holding the lock. It stays a fact because, from analysis, it looks exactly like the case above.
     */
    @Test
    void anUnnamedVirtualThreadThatEndedHoldingTheLockStaysAFact() throws InterruptedException {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock lock = new ReentrantLock();
        Thread leaker = Thread.ofVirtual().start(() -> {
            lock.lock();
            detector.recordLockAcquired(lock, "unnamed");
        });
        leaker.join();
        assertTrue(lock.isLocked(), "precondition: the ended thread still holds the lock");

        assertEveryGradeIsARecordedFact(detector,
                "an empty holder name identifies no thread, so the lock cannot confirm which one ended");
    }

    /**
     * A virtual holder the detector never recorded, with a name of its own. The live platform
     * threads cannot list it, so finding none of that name is no evidence that it ended.
     */
    @Test
    void aNamedVirtualHolderTheDetectorNeverSawStaysAFact() throws InterruptedException {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock lock = new ReentrantLock();
        recordAnAcquireAndReleaseUnseen(detector, lock, Thread.ofPlatform().name("recorder"));
        whileAnUnrecordedThreadHolds(lock, Thread.ofVirtual().name("unseen-holder"), () ->
                assertEveryGradeIsARecordedFact(detector,
                        "a virtual thread is not among the platform threads a scan can find, alive or not"));
    }

    /**
     * The recorded thread ended, and a live thread of the same name, which never recorded, holds
     * the lock. The name the lock gives is that live thread's as much as the recorded one's.
     */
    @Test
    void aHolderWhoseNameAnotherLiveThreadSharesStaysAFact() throws InterruptedException {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock lock = new ReentrantLock();
        recordAnAcquireAndReleaseUnseen(detector, lock, Thread.ofPlatform().name("pooled"));
        whileAnUnrecordedThreadHolds(lock, Thread.ofPlatform().name("pooled"), () ->
                assertEveryGradeIsARecordedFact(detector,
                        "two threads carry the name the lock gives, and the live one may still release"));
    }

    /**
     * The same from a virtual thread factory with a fixed name (#855): the live thread sharing the
     * recorded one's name is virtual, so no platform scan finds it, but it registered the lock, so
     * the detector saw it. Before #855 the recorded thread's end was taken for the holder's.
     */
    @Test
    void aHolderWhoseNameALiveRecordedVirtualThreadSharesStaysAFact() throws InterruptedException {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock lock = new ReentrantLock();
        Thread.Builder pooled = Thread.ofVirtual().name("pooled");
        recordAnAcquireAndReleaseUnseen(detector, lock, pooled);
        whileAnUnrecordedThreadHolds(lock, pooled, () -> detector.registerLock(lock, "shared"), () ->
                assertEveryGradeIsARecordedFact(detector,
                        "a live thread that recorded against the lock carries the name the lock gives"));
    }

    /**
     * The runner's own arrangement: its virtual workers are named with a counter, so a named virtual
     * thread that recorded and ended holding the lock is still a verdict.
     */
    @Test
    void aNamedVirtualThreadThatEndedHoldingTheLockIsAVerdict() throws InterruptedException {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock lock = new ReentrantLock();
        Thread leaker = Thread.ofVirtual().name("named-virtual-leaker").start(() -> {
            lock.lock();
            detector.recordLockAcquired(lock, "named");
        });
        leaker.join();

        List<GradedFindings.Grade> grades = DetectorTrust.clampToCap("LockLeakDetector", gradesOf(detector.analyze()));
        assertEquals(2, grades.size(), "the imbalance and the lock still held: " + grades);
        assertTrue(grades.stream().allMatch(g -> g.tier() == TrustTier.VERDICT),
                "the lock names the thread that recorded, and that thread has ended: " + grades);
    }

    /** Waits until {@code worker} is parked waiting for its pool's next task. */
    private static void waitUntilIdle(Thread worker) throws InterruptedException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (ReentrantLockDetector.idleInAPool(worker)) {
                return;
            }
            Thread.sleep(5);
        }
        fail("the pool worker never went idle");
    }

    // ---- what analyze() hands on: helper holds (#1339) and the structured findings (#801) --------

    /** Takes {@code lock} on a helper thread, records it as the run's helper, and maybe releases it. */
    private static void holdOnAHelperThatEnds(LockLeakDetector detector, ReentrantLock lock, boolean release)
            throws InterruptedException {
        Thread helper = new Thread(() -> {
            lock.lock();
            detector.recordHelperAcquired(lock, "helper-lock");
            if (release) {
                lock.unlock();
                detector.recordHelperReleased(lock);
            }
        }, "helper-lock-holder");
        helper.start();
        helper.join();
    }

    @Test
    void aHelperThatEndedHoldingTheLockIsALeakTheLockConfirms() throws InterruptedException {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock lock = new ReentrantLock();
        holdOnAHelperThatEnds(detector, lock, false);

        LockLeakDetector.LockLeakReport report = detector.analyze();
        assertEquals(List.of("helper-lock: acquired by a thread the test started and never released"
                        + " - ReentrantLock.isLocked() confirms it: held by 'helper-lock-holder', which has finished"),
                report.lockLeaks, report.toString());
        assertTrue(report.heldLocks.isEmpty(), "a helper's hold is not a worker's lock left held: " + report);
        List<GradedFindings.Grade> grades = DetectorTrust.clampToCap("LockLeakDetector", gradesOf(report));
        assertEquals(1, grades.size(), grades.toString());
        assertEquals(TrustTier.VERDICT, grades.get(0).tier(), "the lock confirmed it: " + grades);
    }

    @Test
    void aHelperThatReleasedTheLockLeavesNoFinding() throws InterruptedException {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock lock = new ReentrantLock();
        holdOnAHelperThatEnds(detector, lock, true);

        LockLeakDetector.LockLeakReport report = detector.analyze();
        assertFalse(report.hasIssues(), report.toString());
        assertTrue(report.structuredViolations.isEmpty(), report.structuredViolations.toString());
    }

    @Test
    void everyFindingButThreadActivityBecomesOneStructuredViolationInReportOrder() throws InterruptedException {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock orphaned = new ReentrantLock();
        leakOnAThreadThatEnds(detector, orphaned, "orphaned");
        ReentrantLock balanced = new ReentrantLock();
        balanced.lock();
        detector.recordLockAcquired(balanced, "balanced");
        balanced.unlock();
        detector.recordLockReleased(balanced, "balanced");

        LockLeakDetector.LockLeakReport report = detector.analyze();
        assertEquals(2, report.threadActivity.size(), "both locks show their activity: " + report);
        List<String> expected = new java.util.ArrayList<>(report.lockLeaks);
        expected.addAll(report.heldLocks);
        expected.addAll(report.excessiveHoldTimes);
        assertEquals(2, expected.size(), "the leak and the lock still held: " + report);
        assertEquals(expected, report.structuredViolations.stream()
                .map(se.deversity.asynctest.report.Violation::message).toList());
        for (se.deversity.asynctest.report.Violation violation : report.structuredViolations) {
            assertEquals("LockLeaks", violation.detector(), violation.toString());
            assertEquals(IssueSeverity.HIGH, violation.severity(), violation.toString());
        }
    }

    @Test
    void aReenteredHoldIsTimedFromTheOuterAcquireToTheOuterRelease() throws InterruptedException {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock lock = new ReentrantLock();
        lock.lock();
        detector.recordLockAcquired(lock, "reentered");
        Thread.sleep(300);
        lock.lock();
        detector.recordLockAcquired(lock, "reentered");
        lock.unlock();
        detector.recordLockReleased(lock, "reentered");
        lock.unlock();
        detector.recordLockReleased(lock, "reentered");

        // #1505: the inner acquire overwrote the outer one's start and the inner release consumed
        // it, so the 300 ms the lock was held read as the inner section's 0 ms.
        String activity = detector.analyze().threadActivity.get(0);
        java.util.regex.Matcher maxHold = java.util.regex.Pattern.compile("max hold: (\\d+)ms").matcher(activity);
        assertTrue(maxHold.find(), activity);
        assertTrue(Long.parseLong(maxHold.group(1)) >= 300, "the outer hold is the one timed: " + activity);
    }

    @Test
    void aHoldAfterAnUnrecordedReleaseIsStillTimed() throws InterruptedException {
        // One acquire whose release was never recorded left the thread at depth 1 for good, so its
        // later holds were nested in a hold that never ended and none was timed (#1511). The lock
        // knows better: a hold count of 1 at an acquire is an outermost hold.
        LockLeakDetector detector = new LockLeakDetector();
        java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();
        lock.lock();
        detector.recordLockAcquired(lock, "ledger");
        lock.unlock(); // released, but the release is not recorded

        lock.lock();
        detector.recordLockAcquired(lock, "ledger");
        Thread.sleep(300);
        detector.recordLockReleased(lock, "ledger");
        lock.unlock();

        String activity = String.join("\n", detector.analyze().threadActivity);
        java.util.regex.Matcher max = java.util.regex.Pattern.compile("max hold: (\\d+)ms").matcher(activity);
        assertTrue(max.find(), activity);
        assertTrue(Integer.parseInt(max.group(1)) >= 290,
                "the second hold, 300 ms, is timed from its own acquire: " + activity);
    }

    @Test
    void aReallyNestedHoldIsStillTimedAsOne() throws InterruptedException {
        // The reset must not split a genuine re-entry: held twice, the lock says 2, and the hold runs
        // from the outer acquire to the outer release.
        LockLeakDetector detector = new LockLeakDetector();
        java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();
        lock.lock();
        detector.recordLockAcquired(lock, "ledger");
        Thread.sleep(200);
        lock.lock();
        detector.recordLockAcquired(lock, "ledger");
        detector.recordLockReleased(lock, "ledger");
        lock.unlock();
        detector.recordLockReleased(lock, "ledger");
        lock.unlock();

        String activity = String.join("\n", detector.analyze().threadActivity);
        java.util.regex.Matcher max = java.util.regex.Pattern.compile("max hold: (\\d+)ms").matcher(activity);
        assertTrue(max.find(), activity);
        assertTrue(Integer.parseInt(max.group(1)) >= 190, "the outer hold spans the inner one: " + activity);
    }

    /** A lock from a library: its owner's close() releases it, which no recording sees (#1986). */
    private static final class OwnerReleasedLock implements java.util.concurrent.locks.Lock {
        public void lock() { }
        public void lockInterruptibly() { }
        public boolean tryLock() { return true; }
        public boolean tryLock(long time, java.util.concurrent.TimeUnit unit) { return true; }
        public void unlock() { }
        public java.util.concurrent.locks.Condition newCondition() { throw new UnsupportedOperationException(); }
    }

    @Test
    @org.junit.jupiter.api.DisplayName("an acquire of a foreign lock class with no release seen is a prompt, not a fact (#1986)")
    void aForeignLockWithNoRecordedReleaseIsOnlyAPrompt() {
        LockLeakDetector detector = new LockLeakDetector();
        OwnerReleasedLock lock = new OwnerReleasedLock();
        detector.registerLock(lock, "entry-lock");
        detector.recordLockAcquired(lock, "entry-lock");

        List<GradedFindings.Grade> grades = detector.analyze().grades();

        assertFalse(grades.isEmpty(), "it is still reported");
        assertTrue(grades.stream().allMatch(g -> g.tier() == TrustTier.PROMPT),
                "its release may be made by closing its owner, which nothing here sees: " + grades);
    }

    @Test
    @org.junit.jupiter.api.DisplayName("the same leak on a JDK lock stays a fact")
    void aJdkLockWithNoRecordedReleaseStaysAFact() {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock lock = new ReentrantLock();
        detector.registerLock(lock, "jdk-lock");
        detector.recordLockAcquired(lock, "jdk-lock");

        assertTrue(detector.analyze().grades().stream().allMatch(g -> g.tier() == TrustTier.FACT));
    }

    /** Chronicle Map's query context shape (#1986): its close() releases the lock it declares. */
    private static class QueryContext implements AutoCloseable {
        final EntryLock lock = new EntryLock();

        @Override
        public void close() { }

        final class EntryLock implements java.util.concurrent.locks.Lock {
            public void lock() { }
            public void lockInterruptibly() { }
            public boolean tryLock() { return true; }
            public boolean tryLock(long time, java.util.concurrent.TimeUnit unit) { return true; }
            public void unlock() { }
            public java.util.concurrent.locks.Condition newCondition() { throw new UnsupportedOperationException(); }
        }
    }

    /** A context subclass, as a library may hand out: its close() is still the owner's. */
    private static final class CompiledQueryContext extends QueryContext { }

    @Test
    @org.junit.jupiter.api.DisplayName("closing the object a lock is declared in ends the closing thread's holds, re-entered ones too (#1986)")
    void closingTheLocksOwnerEndsTheHold() {
        LockLeakDetector detector = new LockLeakDetector();
        QueryContext ctx = new CompiledQueryContext();
        detector.recordLockAcquired(ctx.lock, "entry-lock");
        detector.recordLockAcquired(ctx.lock, "entry-lock");

        detector.recordOwnerClosed(ctx);

        LockLeakDetector.LockLeakReport report = detector.analyze();
        assertFalse(report.hasIssues(), report.toString());
    }

    @Test
    @org.junit.jupiter.api.DisplayName("closing anything else leaves the leak reported")
    void closingAnUnrelatedObjectLeavesTheLeak() {
        LockLeakDetector detector = new LockLeakDetector();
        QueryContext ctx = new QueryContext();
        detector.recordLockAcquired(ctx.lock, "entry-lock");

        detector.recordOwnerClosed(new java.io.StringReader(""));
        detector.recordOwnerClosed(new Object());

        assertFalse(detector.analyze().lockLeaks.isEmpty());
    }

    @Test
    @org.junit.jupiter.api.DisplayName("another thread closing the owner does not end this thread's hold")
    void anotherThreadsCloseLeavesThisThreadsHold() throws InterruptedException {
        LockLeakDetector detector = new LockLeakDetector();
        QueryContext ctx = new QueryContext();
        detector.recordLockAcquired(ctx.lock, "entry-lock");

        Thread closer = new Thread(() -> detector.recordOwnerClosed(ctx));
        closer.start();
        closer.join();

        assertFalse(detector.analyze().lockLeaks.isEmpty());
    }

    @Test
    @org.junit.jupiter.api.DisplayName("a JDK lock nested in its owner is never released by closing the owner")
    void aJdkLockIsNotReleasedByAClose() {
        LockLeakDetector detector = new LockLeakDetector();
        java.util.concurrent.locks.ReentrantReadWriteLock readWrite = new java.util.concurrent.locks.ReentrantReadWriteLock();
        java.util.concurrent.locks.ReentrantReadWriteLock.WriteLock write = readWrite.writeLock();
        detector.recordLockAcquired(new QueryContext().lock, "entry-lock");
        detector.recordLockAcquired(write, "jdk-lock");

        detector.recordOwnerClosed(readWrite);

        assertTrue(detector.analyze().lockLeaks.stream().anyMatch(l -> l.startsWith("jdk-lock")),
                "WriteLock is declared in ReentrantReadWriteLock, but a JDK lock is told its release "
                        + "by unlock() alone");
    }

    @Test
    @org.junit.jupiter.api.DisplayName("an unlock() after the owner's close is the same release, not a second one")
    void anUnlockAfterTheCloseCountsOnce() {
        LockLeakDetector detector = new LockLeakDetector();
        QueryContext ctx = new QueryContext();
        detector.recordLockAcquired(ctx.lock, "entry-lock");
        detector.recordOwnerClosed(ctx);
        detector.recordLockReleased(ctx.lock, "entry-lock");
        detector.recordLockAcquired(ctx.lock, "entry-lock");

        assertTrue(detector.analyze().lockLeaks.stream().anyMatch(l -> l.contains("acquired 2 times but released only 1")),
                "the second acquire is never released; a surplus release from the close would hide it");
    }

    /** A {@code ReentrantLock} the context declares: the lock itself says whether it is held. */
    private static final class ReentrantContext implements AutoCloseable {
        final OwnedLock lock = new OwnedLock();

        @Override
        public void close() { }

        final class OwnedLock extends ReentrantLock {
            private static final long serialVersionUID = 1L;
        }
    }

    @Test
    @org.junit.jupiter.api.DisplayName("a ReentrantLock subclass is not released by its owner's close: analysis asks the lock")
    void aReentrantLockSubclassIsNotReleasedByAClose() {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantContext ctx = new ReentrantContext();
        ctx.lock.lock();
        try {
            detector.recordLockAcquired(ctx.lock, "reentrant");
            detector.recordOwnerClosed(ctx);

            assertFalse(detector.analyze().lockLeaks.isEmpty());
        } finally {
            ctx.lock.unlock();
        }
    }

    /** Starts a thread that takes {@code lock}, records it, and holds it until {@code release}. */
    private static Thread holdLock(LockLeakDetector detector, ReentrantLock lock,
                                   java.util.concurrent.CountDownLatch taken,
                                   java.util.concurrent.CountDownLatch release) {
        Thread holder = new Thread(() -> {
            lock.lock();
            detector.recordLockAcquired(lock, "stuck-lock");
            try {
                taken.countDown();
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                lock.unlock();
                detector.recordLockReleased(lock, "stuck-lock");
            }
        });
        holder.start();
        return holder;
    }

    @Test
    @org.junit.jupiter.api.DisplayName("after a timeout, a lock a still-running worker holds is not a leak, and is still shown as held (#1849)")
    void aLockHeldByAStuckWorkerIsNotALeakAfterATimeout() throws Exception {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock lock = new ReentrantLock();
        java.util.concurrent.CountDownLatch taken = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Thread holder = holdLock(detector, lock, taken, release);
        try {
            taken.await();
            detector.markRoundTimedOut();

            LockLeakDetector.LockLeakReport report = detector.analyze();

            assertTrue(report.lockLeaks.isEmpty(), "the worker is still inside its try, holding a lock it "
                    + "would release in finally; the round was stopped, so nothing has leaked: " + report);
            assertFalse(report.heldLocks.isEmpty(), "that the lock is held is still context on a stuck run: "
                    + report);
        } finally {
            release.countDown();
            holder.join();
        }
    }

    @Test
    @org.junit.jupiter.api.DisplayName("without a timeout, a lock a running thread holds is a potential leak as before")
    void withoutATimeoutAHeldLockIsAPotentialLeak() throws Exception {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock lock = new ReentrantLock();
        java.util.concurrent.CountDownLatch taken = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Thread holder = holdLock(detector, lock, taken, release);
        try {
            taken.await();

            assertFalse(detector.analyze().lockLeaks.isEmpty(), "a run that did not time out is judged as before");
        } finally {
            release.countDown();
            holder.join();
        }
    }

    @Test
    @org.junit.jupiter.api.DisplayName("after a timeout, a thread that ended holding a lock still leaked it")
    void aThreadThatEndedHoldingALockStillLeaksAfterATimeout() throws Exception {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock lock = new ReentrantLock();
        Thread leaker = new Thread(() -> {
            lock.lock();
            detector.recordLockAcquired(lock, "leaked-lock");
        });
        leaker.start();
        leaker.join();
        detector.markRoundTimedOut();

        LockLeakDetector.LockLeakReport report = detector.analyze();

        assertTrue(report.lockLeaks.stream().anyMatch(l -> l.contains("acquired 1 times but released only 0 times")),
                "the thread ended without its unlock, timeout or not: " + report);
    }

    @Test
    @org.junit.jupiter.api.DisplayName("after a timeout, only the stuck worker's hold is excused, not another thread's leak")
    void aStuckWorkerExcusesOnlyItsOwnHold() throws Exception {
        LockLeakDetector detector = new LockLeakDetector();
        java.util.concurrent.locks.Lock lock = new java.util.concurrent.locks.Lock() {
            // Counts only: a lock two threads can each hold, so both holds are recorded.
            @Override public void lock() { }
            @Override public void lockInterruptibly() { }
            @Override public boolean tryLock() { return true; }
            @Override public boolean tryLock(long time, java.util.concurrent.TimeUnit unit) { return true; }
            @Override public void unlock() { }
            @Override public java.util.concurrent.locks.Condition newCondition() {
                throw new UnsupportedOperationException();
            }
        };
        Thread leaker = new Thread(() -> detector.recordLockAcquired(lock, "shared"));
        leaker.start();
        leaker.join();
        java.util.concurrent.CountDownLatch taken = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Thread stuck = new Thread(() -> {
            detector.recordLockAcquired(lock, "shared");
            taken.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        stuck.start();
        try {
            taken.await();
            detector.markRoundTimedOut();

            LockLeakDetector.LockLeakReport report = detector.analyze();

            assertTrue(report.lockLeaks.stream().anyMatch(l -> l.contains("(1 potential leaks")),
                    "two acquires, no release: the ended thread's is a leak, the stuck one's is not: " + report);
        } finally {
            release.countDown();
            stuck.join();
        }
    }

    @Test
    @org.junit.jupiter.api.DisplayName("after a timeout, a hold a live thread opened in an earlier, completed round is still a leak")
    void aHoldLeakedInAnEarlierRoundIsStillALeakAfterATimeout() throws Exception {
        LockLeakDetector detector = new LockLeakDetector();
        java.util.concurrent.locks.Lock lock = new java.util.concurrent.locks.Lock() {
            // Counts only: a lock that never blocks, so the leaker can go on to a later round.
            @Override public void lock() { }
            @Override public void lockInterruptibly() { }
            @Override public boolean tryLock() { return true; }
            @Override public boolean tryLock(long time, java.util.concurrent.TimeUnit unit) { return true; }
            @Override public void unlock() { }
            @Override public java.util.concurrent.locks.Condition newCondition() {
                throw new UnsupportedOperationException();
            }
        };
        java.util.concurrent.CountDownLatch leaked = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        detector.markInvocationStart(); // round 1
        Thread worker = new Thread(() -> {
            detector.recordLockAcquired(lock, "pool-lock"); // round 1 completes without its unlock
            leaked.countDown();
            try {
                release.await(); // stuck in round 2, in code that has nothing to do with the lock
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        worker.start();
        try {
            leaked.await();
            detector.markInvocationStart(); // round 2
            detector.markRoundTimedOut();

            LockLeakDetector.LockLeakReport report = detector.analyze();

            assertTrue(report.lockLeaks.stream().anyMatch(l -> l.contains("(1 potential leaks)")),
                    "the hold was opened in round 1, which ended without its release; that the "
                            + "worker is stuck in round 2 does not excuse it: " + report);
        } finally {
            release.countDown();
            worker.join();
        }
    }

    // ---- where the hold began, as the agent wove it (#1828) --------------------------------------

    private static final String TAKEN = "com.example.Orders#place(Orders.java:42)";
    private static final String TAKEN_AGAIN = "com.example.Orders#audit(Orders.java:77)";

    @Test
    void aLeakNamesWhereItsOpenHoldBegan() {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock lock = new ReentrantLock();
        lock.lock();
        detector.recordLockAcquired(lock, "orders", TAKEN_AGAIN);
        detector.recordLockReleased(lock, "orders");
        detector.recordLockAcquired(lock, "orders", TAKEN);
        lock.lock();
        detector.recordLockAcquired(lock, "orders", TAKEN_AGAIN);
        lock.unlock();
        detector.recordLockReleased(lock, "orders");
        try {
            LockLeakDetector.LockLeakReport report = detector.analyze();
            String text = report.toString();
            assertTrue(text.contains("accessed at: held since Orders.place(Orders.java:42)"), text);
            assertFalse(text.contains("Orders.audit"),
                    "a hold that ended and the re-entry both name another line, and neither is where "
                            + "the open hold began: " + text);
            assertEquals(List.of(new SiteCapture.Site("com.example.Orders", "place", "Orders.java", 42)),
                    report.structuredViolations.get(0).sites());
        } finally {
            lock.unlock();
        }
    }

    @Test
    void aHoldRecordedByHandNamesNoPlace() {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock lock = new ReentrantLock();
        detector.recordLockAcquired(lock, "orders", TAKEN);
        detector.recordLockReleased(lock, "orders");
        detector.recordLockAcquired(lock, "orders");

        LockLeakDetector.LockLeakReport report = detector.analyze();
        assertTrue(report.hasIssues(), report.toString());
        assertFalse(report.toString().contains("accessed at"),
                "the released hold's place is not this hold's: " + report);
    }

    @Test
    void twoLeakedLocksOfOneClassEachNameTheirOwnPlace() {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock orders = new ReentrantLock();
        ReentrantLock audit = new ReentrantLock();
        // The agent has no name but the class, so both findings read the same.
        detector.recordLockAcquired(orders, ReentrantLock.class.getName(), TAKEN);
        detector.recordLockAcquired(audit, ReentrantLock.class.getName(), TAKEN_AGAIN);

        LockLeakDetector.LockLeakReport report = detector.analyze();
        String text = report.toString();
        assertTrue(text.contains("held since Orders.place(Orders.java:42)"), text);
        assertTrue(text.contains("held since Orders.audit(Orders.java:77)"), text);
        assertEquals(java.util.Set.of(42, 77), report.structuredViolations.stream()
                .flatMap(v -> v.sites().stream()).map(SiteCapture.Site::lineNumber)
                .collect(java.util.stream.Collectors.toSet()), text);
    }

    @Test
    void aHelperThatLeaksWithoutAPlaceDoesNotNameItsEarlierHold() throws InterruptedException {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock lock = new ReentrantLock();
        Thread helper = new Thread(() -> {
            lock.lock();
            detector.recordHelperAcquired(lock, "orders", TAKEN);
            lock.unlock();
            detector.recordHelperReleased(lock);
            lock.lock();
            detector.recordHelperAcquired(lock, "orders");
        });
        helper.start();
        helper.join();

        LockLeakDetector.LockLeakReport report = detector.analyze();
        assertTrue(report.hasIssues(), "premise: the helper ended holding the lock");
        assertFalse(report.toString().contains("accessed at"), report.toString());
    }

    @Test
    void aConfirmedLeakNamesOnlyTheHoldersPlace() throws InterruptedException {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock lock = new ReentrantLock();
        Thread releasedUnseen = new Thread(() -> {
            lock.lock();
            detector.recordLockAcquired(lock, "orders", TAKEN_AGAIN);
            lock.unlock(); // in code nothing recorded
        });
        releasedUnseen.start();
        releasedUnseen.join();
        Thread leaker = new Thread(() -> {
            lock.lock();
            detector.recordLockAcquired(lock, "orders", TAKEN);
        });
        leaker.start();
        leaker.join();

        String text = detector.analyze().toString();
        assertTrue(text.contains("isLocked() confirms it"), "premise: the lock named its holder: " + text);
        assertTrue(text.contains("held since Orders.place(Orders.java:42)"), text);
        assertFalse(text.contains("Orders.audit"), "that thread gave the lock back: " + text);
    }

    @Test
    void aHelpersLeakNamesWhereItTookTheLock() throws InterruptedException {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock lock = new ReentrantLock();
        Thread helper = new Thread(() -> {
            lock.lock();
            detector.recordHelperAcquired(lock, "orders", TAKEN);
        });
        helper.start();
        helper.join();

        String text = detector.analyze().toString();
        assertTrue(text.contains("accessed at: held since Orders.place(Orders.java:42)"), text);
    }
}
