package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import se.deversity.asynctest.IsolatedJvm;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Unit tests for DeadlockDetector.
 *
 * <p>Ordered: the pristine-JVM assertions run first because the baseline tests at the
 * end intentionally leak permanently deadlocked (daemon) threads. {@link IsolatedJvm}
 * gives this class its own JVM under Maven and Gradle; pitest runs all test classes in one
 * process, where another class may have leaked a deadlock already, so JVM-wide assertions are
 * assumption-guarded.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@IsolatedJvm("asserts that a JVM without a deadlock reports none, then leaves threads deadlocked for good")
public class DeadlockDetectorTest {

    @Test
    @Order(1)
    void noDeadlockReturnsNoIssues() {
        // Baselining at construction excludes deadlocks leaked by earlier tests,
        // so this holds even in a contaminated shared JVM.
        DeadlockDetector detector = new DeadlockDetector();

        DeadlockDetector.DeadlockReport report = detector.analyze();

        assertNotNull(report);
        assertFalse(report.hasIssues(), "No new threads deadlocked — report should have no issues");
    }

    @Test
    @Order(2)
    void hasDeadlockReturnsFalseWithNoDeadlock() {
        // hasDeadlock() is JVM-wide by design; only meaningful in a pristine JVM.
        assumeTrue(ManagementFactory.getThreadMXBean().findDeadlockedThreads() == null,
                "JVM already has deadlocked threads (shared-JVM run) — skipping JVM-wide assertion");

        boolean result = DeadlockDetector.hasDeadlock();

        assertFalse(result, "hasDeadlock() should return false when no threads are deadlocked");
    }

    @Test
    void deadlockReportHasIssuesFalseByDefault() {
        DeadlockDetector.DeadlockReport report = new DeadlockDetector.DeadlockReport(false);

        assertFalse(report.hasIssues(), "Report constructed with false should report no issues");
    }

    @Test
    void deadlockReportHasIssuesTrueWhenDeadlocked() {
        DeadlockDetector.DeadlockReport report = new DeadlockDetector.DeadlockReport(true);

        assertTrue(report.hasIssues(), "Report constructed with true should report issues");
    }

    @Test
    void reportToStringContainsDeadlockInfo() {
        DeadlockDetector.DeadlockReport report = new DeadlockDetector.DeadlockReport(true);

        String text = report.toString();

        assertNotNull(text);
        assertTrue(text.contains("DEADLOCK"), "toString() should mention DEADLOCK when deadlocked");
    }

    @Test
    void reportToStringCleanWhenNoIssue() {
        DeadlockDetector.DeadlockReport report = new DeadlockDetector.DeadlockReport(false);

        String text = report.toString();

        assertNotNull(text);
        assertEquals("No deadlocks detected.", text,
                "toString() should return clean message when no deadlock");
    }

    @Test
    void getLockContentionSummaryNotNull() {
        String summary = DeadlockDetector.getLockContentionSummary();

        assertNotNull(summary, "getLockContentionSummary() must not return null");
        assertFalse(summary.isBlank(), "getLockContentionSummary() must not return a blank string");
    }

    // ---- Baseline semantics: only deadlocks formed after construction are reported ----

    @Test
    @Order(10)
    void analyzeReportsDeadlockCreatedAfterConstruction() throws InterruptedException {
        DeadlockDetector detector = new DeadlockDetector();

        createLeakedDeadlock();

        assertTrue(detector.analyze().hasIssues(),
                "A deadlock formed after construction must be reported");
    }

    @Test
    @Order(11)
    void analyzeExcludesDeadlocksPresentAtConstruction() throws InterruptedException {
        if (!DeadlockDetector.hasDeadlock()) {
            createLeakedDeadlock();
        }

        DeadlockDetector detector = new DeadlockDetector();

        assertFalse(detector.analyze().hasIssues(),
                "Deadlocks that predate the detector must be excluded from analyze()");
    }

    // ---- Run attribution (#1385): a cycle no thread of the run is in belongs to another run ----

    @Test
    @Order(12)
    void aCycleWithNoThreadOfTheRunIsNotReportedWhileAnotherRunOverlapped() throws InterruptedException {
        DeadlockDetector detector = new DeadlockDetector();
        detector.attributeTo(id -> false, () -> true);

        createLeakedDeadlock();

        assertFalse(detector.analyze().hasIssues(),
                "another run was in progress and none of this run's threads is in the cycle, so "
                        + "the deadlock is that run's, and reporting it here fails a clean test");
    }

    @Test
    @Order(13)
    void aCycleWithAThreadOfTheRunIsReportedWhateverElseRan() throws InterruptedException {
        DeadlockDetector detector = new DeadlockDetector();
        AtomicLong runThread = new AtomicLong(-1);
        detector.attributeTo(id -> id == runThread.get(), () -> true);

        runThread.set(createLeakedDeadlock()[0]);

        assertTrue(detector.analyze().hasIssues(),
                "one member is this run's thread, so the deadlock is this run's");
    }

    @Test
    @Order(14)
    void aCycleWithNoKnownMemberIsReportedWhenNoOtherRunOverlapped() throws InterruptedException {
        DeadlockDetector detector = new DeadlockDetector();
        detector.attributeTo(id -> false, () -> false);

        createLeakedDeadlock();

        assertTrue(detector.analyze().hasIssues(),
                "no other run was in progress, so the threads can only be this run's, for example "
                        + "two threads the body started with the agent off");
    }

    /**
     * Parks two daemon threads in a classic lock-ordering deadlock and returns once the
     * JVM's ThreadMXBean reports both as deadlocked. The threads are leaked for the JVM's
     * lifetime — exactly the contamination scenario the baseline logic exists for.
     */
    private static long[] createLeakedDeadlock() throws InterruptedException {
        Object lockA = new Object();
        Object lockB = new Object();
        CountDownLatch bothHold = new CountDownLatch(2);
        Runnable grabAThenB = () -> {
            synchronized (lockA) {
                bothHold.countDown();
                awaitQuietly(bothHold);
                synchronized (lockB) { /* never reached */ }
            }
        };
        Runnable grabBThenA = () -> {
            synchronized (lockB) {
                bothHold.countDown();
                awaitQuietly(bothHold);
                synchronized (lockA) { /* never reached */ }
            }
        };
        Thread t1 = new Thread(grabAThenB, "deadlock-detector-test-leak-1");
        Thread t2 = new Thread(grabBThenA, "deadlock-detector-test-leak-2");
        t1.setDaemon(true);
        t2.setDaemon(true);
        t1.start();
        t2.start();

        ThreadMXBean mx = ManagementFactory.getThreadMXBean();
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadlineNanos) {
            long[] ids = mx.findDeadlockedThreads();
            if (ids != null && contains(ids, t1.threadId()) && contains(ids, t2.threadId())) {
                return new long[] {t1.threadId(), t2.threadId()};
            }
            Thread.sleep(10);
        }
        return fail("Deadlock did not register with ThreadMXBean within 10 seconds");
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static boolean contains(long[] ids, long id) {
        for (long candidate : ids) {
            if (candidate == id) {
                return true;
            }
        }
        return false;
    }

    // ---- Thread dumps (#1682): each one costs milliseconds per @AsyncTest method ----

    @Test
    void turningOnTheVirtualScanTakesNoThreadDump() {
        DeadlockDetector.canSeeVirtualThreadDeadlocks(); // the one dump per JVM, cached

        long before = VirtualThreadLockGraph.dumpsTaken();
        new DeadlockDetector().enableVirtualThreadScan();

        assertEquals(0, VirtualThreadLockGraph.dumpsTaken() - before,
                "every @AsyncTest method turns the scan on, so a dump here is paid by every method, "
                        + "about 3 ms with 20 threads and 6 ms with 200, even with every other detector off");
    }

    @Test
    void constructingTheStaticInitDetectorTakesNoThreadDump() {
        long before = VirtualThreadLockGraph.dumpsTaken();
        new StaticInitDeadlockDetector();

        assertEquals(0, VirtualThreadLockGraph.dumpsTaken() - before,
                "every @AsyncTest method with STATIC_INIT_DEADLOCK on builds one, so a dump here costs "
                        + "every such method 3 to 6 ms before its body has run (#1830)");
    }

    @Test
    void oneSweepReadsOneDumpForBothDetectors() {
        boolean canSee = DeadlockDetector.canSeeVirtualThreadDeadlocks(); // the one dump per JVM, cached
        DeadlockDetector deadlocks = new DeadlockDetector();
        deadlocks.enableVirtualThreadScan();
        StaticInitDeadlockDetector inits = new StaticInitDeadlockDetector();

        long before = VirtualThreadLockGraph.dumpsTaken();
        try (ThreadDumpSweep ignored = ThreadDumpSweep.open()) {
            deadlocks.analyze();
            inits.analyze();
            VirtualThreadLockGraph.threadsWithState();
            assertEquals(1, VirtualThreadLockGraph.dumpsTaken() - before, "every read of the sweep shared it");
            VirtualThreadLockGraph.threadsWithStateNow();
            VirtualThreadLockGraph.threadsWithState();
            assertEquals(2, VirtualThreadLockGraph.dumpsTaken() - before,
                    "a second sample must be later than the first, so it takes its own, which later "
                            + "reads then share; a shared one would confirm threads merely initializing");
        }
        assertEquals(2, VirtualThreadLockGraph.dumpsTaken() - before,
                "the end-of-run reads of one sweep share one dump, the later sample its own (#1830); canSee=" + canSee);

        DeadlockDetector alone = new DeadlockDetector();
        alone.enableVirtualThreadScan();
        before = VirtualThreadLockGraph.dumpsTaken();
        alone.analyze();
        new StaticInitDeadlockDetector().analyze();
        assertEquals(canSee ? 2 : 1, VirtualThreadLockGraph.dumpsTaken() - before,
                "outside a sweep each read takes its own, so a later sweep never sees a stale dump");
    }

    @Test
    void analyzeReadsTheDumpOnlyWhereTheDumpCanNameMonitors() {
        boolean canSee = DeadlockDetector.canSeeVirtualThreadDeadlocks();
        DeadlockDetector detector = new DeadlockDetector();
        detector.enableVirtualThreadScan();

        long before = VirtualThreadLockGraph.dumpsTaken();
        detector.analyze();

        assertEquals(canSee ? 1 : 0, VirtualThreadLockGraph.dumpsTaken() - before,
                "JDK 21 to 24 write a dump without monitors, which cannot show a virtual-thread "
                        + "cycle, so reading it there is time spent for nothing; canSee=" + canSee);
    }

    @Test
    void aVirtualThreadDeadlockFormedDuringTheRunIsReported() throws InterruptedException {
        assumeTrue(DeadlockDetector.canSeeVirtualThreadDeadlocks(),
                "this JDK's thread dump names no monitors, so no virtual-thread cycle is visible");
        DeadlockDetector detector = new DeadlockDetector();
        detector.enableVirtualThreadScan();

        createLeakedVirtualDeadlock("vdeadlock-during");

        assertTrue(detector.analyze().toString().contains("vdeadlock-during-1"),
                "two virtual threads started after the detector deadlocked: " + detector.analyze());
    }

    @Test
    void aVirtualThreadDeadlockLeakedBeforeTheRunIsNotReported() throws InterruptedException {
        assumeTrue(DeadlockDetector.canSeeVirtualThreadDeadlocks(),
                "this JDK's thread dump names no monitors, so no virtual-thread cycle is visible");
        createLeakedVirtualDeadlock("vdeadlock-before");

        DeadlockDetector detector = new DeadlockDetector();
        detector.enableVirtualThreadScan();

        assertFalse(detector.analyze().toString().contains("vdeadlock-before"),
                "the cycle was there before the detector, so an earlier test leaked it: "
                        + detector.analyze());
    }

    /**
     * Two virtual threads in a lock-ordering deadlock, returned once both are blocked. Leaked for
     * the JVM's lifetime, like {@link #createLeakedDeadlock()}'s; a virtual thread blocked on a
     * monitor releases its carrier on the JDKs the callers run on (24 and later).
     */
    private static void createLeakedVirtualDeadlock(String name) throws InterruptedException {
        Object lockA = new Object();
        Object lockB = new Object();
        CountDownLatch bothHold = new CountDownLatch(2);
        Thread t1 = Thread.ofVirtual().name(name + "-1").start(() -> {
            synchronized (lockA) {
                bothHold.countDown();
                awaitQuietly(bothHold);
                synchronized (lockB) { /* never reached */ }
            }
        });
        Thread t2 = Thread.ofVirtual().name(name + "-2").start(() -> {
            synchronized (lockB) {
                bothHold.countDown();
                awaitQuietly(bothHold);
                synchronized (lockA) { /* never reached */ }
            }
        });
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (t1.getState() != Thread.State.BLOCKED || t2.getState() != Thread.State.BLOCKED) {
            if (System.nanoTime() > deadlineNanos) {
                fail("the two virtual threads did not both block within 10 seconds");
            }
            Thread.sleep(10);
        }
    }

    /**
     * #1503: the virtual-thread cycles present when the scan was enabled were remembered by their
     * members' names. Unnamed virtual threads are all named "", so one leaked deadlock between two
     * of them made every later deadlock between two others look preexisting, and the new one went
     * unreported. Ids tell them apart (#1682). Driven on the cycle records the scan produces,
     * because a live virtual-thread deadlock is visible only on JDKs whose dump names lock owners.
     */
    @Test
    void aCycleBetweenOtherUnnamedThreadsIsNotTheLeakedOne() {
        VirtualThreadLockGraph.Cycle earlier = new VirtualThreadLockGraph.Cycle(
                java.util.List.of("", ""), java.util.List.of("41", "42"), java.util.List.of("a", "b"));
        VirtualThreadLockGraph.Cycle later = new VirtualThreadLockGraph.Cycle(
                java.util.List.of("", ""), java.util.List.of("57", "58"), java.util.List.of("c", "d"));
        VirtualThreadLockGraph.Cycle withAnOldThread = new VirtualThreadLockGraph.Cycle(
                java.util.List.of("", ""), java.util.List.of("41", "57"), java.util.List.of("e", "f"));
        VirtualThreadLockGraph.Cycle withNoIds = new VirtualThreadLockGraph.Cycle(
                java.util.List.of("", ""), java.util.List.of("", ""), java.util.List.of("g", "h"));
        long scanEnabledAt = 50;

        assertFalse(DeadlockDetector.formedAfter(earlier, scanEnabledAt), "the leaked cycle is old");
        assertTrue(DeadlockDetector.formedAfter(later, scanEnabledAt),
                "two other unnamed threads deadlocked later: a new cycle, not the leaked one");
        assertTrue(DeadlockDetector.formedAfter(withAnOldThread, scanEnabledAt),
                "a thread started during the run is in it, so it formed during the run");
        assertFalse(DeadlockDetector.formedAfter(withNoIds, scanEnabledAt),
                "with no ids nothing shows the cycle is new, and a leaked one must stay quiet");
    }
}
