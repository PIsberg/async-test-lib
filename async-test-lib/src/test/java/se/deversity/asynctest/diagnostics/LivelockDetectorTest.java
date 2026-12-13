package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for LivelockDetector.
 */
public class LivelockDetectorTest {

    @Test
    void emptySnapshotsReturnNoIssues() {
        LivelockDetector detector = new LivelockDetector();

        LivelockDetector.LivelockReport report = detector.analyzeLivelocks();

        assertNotNull(report);
        assertFalse(report.hasIssues(), "No snapshots captured — should report no issues");
    }

    @Test
    void captureSnapshotRunsWithoutError() {
        LivelockDetector detector = new LivelockDetector();

        // captureSnapshot() must not throw under normal JVM conditions
        assertDoesNotThrow(detector::captureSnapshot);
    }

    @Test
    void reportHasIssuesFalseWhenEmpty() {
        LivelockDetector.LivelockReport report = new LivelockDetector.LivelockReport();

        assertFalse(report.hasIssues(),
                "Empty report (no starved, livelock, or no-progress threads) must not have issues");
    }

    @Test
    void reportToStringNoIssuesMessage() {
        LivelockDetector.LivelockReport report = new LivelockDetector.LivelockReport();

        String text = report.toString();
        assertNotNull(text);
        assertEquals("No livelock or starvation issues detected.", text,
                "Empty report toString() should return the clean no-issue message");
    }

    @Test
    void reportToStringWithIssuesContainsDetails() {
        LivelockDetector.LivelockReport report = new LivelockDetector.LivelockReport();
        report.starvedThreads.add("worker-1");
        report.livelockCandidates.add("worker-2");
        report.noProgressThreads.add("worker-3");

        String text = report.toString();

        assertNotNull(text);
        assertTrue(text.contains("LIVELOCK"), "Should mention LIVELOCK / STARVATION in header");
        assertTrue(text.contains("worker-1"), "Should list starved thread");
        assertTrue(text.contains("worker-2"), "Should list livelock candidate");
        assertTrue(text.contains("worker-3"), "Should list no-progress thread");
        assertTrue(report.hasIssues(), "Populated report must report hasIssues() == true");
    }

    @Test
    void resetClearsState() {
        LivelockDetector detector = new LivelockDetector();

        // Capture some snapshots
        detector.captureSnapshot();
        detector.captureSnapshot();

        detector.reset();

        // After reset the history should be empty — no issues can be detected
        LivelockDetector.LivelockReport report = detector.analyzeLivelocks();
        assertFalse(report.hasIssues(), "After reset() no issues should be detectable");
    }

    @Test
    void analyzeAfterCaptureReturnsReport() {
        LivelockDetector detector = new LivelockDetector();

        detector.captureSnapshot();
        LivelockDetector.LivelockReport report = detector.analyzeLivelocks();

        assertNotNull(report, "analyzeLivelocks() must return a non-null report");
        // A single snapshot cannot produce starvation/livelock findings (requires >=2 snapshots)
        assertFalse(report.hasIssues(),
                "Single snapshot is insufficient for livelock/starvation detection");
    }

    /**
     * The limit the catalog used to describe backwards: a busy spin is not reported.
     *
     * <p>{@code madeProgress} returns true for any RUNNABLE thread, on purpose, because a busy
     * worker's measured CPU time can look flat when several snapshots land inside one clock tick
     * and reporting those produced findings against healthy JVMs. The consequence is that a
     * spin-retry loop burning attempts without completing work - which is what the word livelock
     * usually means - is not something this detector reports. {@code examples/07-livelock} was
     * retired over exactly this in #362, and the catalog claimed the opposite until #373.
     *
     * <p>Pinned rather than written down, so the prose cannot drift back.
     */
    @Test
    void aBusyRunnableThreadIsNotReported() throws Exception {
        LivelockDetector detector = new LivelockDetector();

        Thread spinner = new Thread(() -> {
            long sink = 0;
            for (int i = 0; i < 40; i++) {
                for (int j = 0; j < 50_000; j++) {
                    sink += j;                      // genuinely on the CPU between snapshots
                }
                if (sink == Long.MIN_VALUE) {
                    throw new IllegalStateException("unreachable");
                }
                detector.captureSnapshot();
            }
        }, "busy-spinner");
        spinner.start();
        spinner.join(30_000);

        LivelockDetector.LivelockReport report = detector.analyzeLivelocks();
        assertFalse(report.hasIssues(),
                "forty snapshots of a thread that was RUNNABLE throughout. This detector reports "
                        + "starvation and rapid state cycling, not a busy spin, and a finding here "
                        + "would be a false positive on a thread that was doing work the whole "
                        + "time. Report: " + report);
    }

    /**
     * Two threads handing a value back and forth through {@link SynchronousQueue}s, each sampling
     * after its own step, is correct code that finishes: every hand-off is progress. By the rule
     * alone each thread alternates between RUNNABLE, when it samples, and WAITING, when its peer does,
     * which is exactly the "rapid state cycling" a livelock was read from (#1180).
     */
    @Test
    void aCorrectPingPongSampledByItsOwnThreadsIsNotALivelock() throws Exception {
        LivelockDetector detector = new LivelockDetector();
        SynchronousQueue<Integer> ping = new SynchronousQueue<>();
        SynchronousQueue<Integer> pong = new SynchronousQueue<>();
        int rounds = 40;
        AtomicReference<Throwable> failure = new AtomicReference<>();

        Thread server = new Thread(() -> {
            try {
                for (int i = 0; i < rounds; i++) {
                    int v = ping.take();
                    detector.captureSnapshot();
                    pong.put(v + 1);
                }
            } catch (Throwable t) {
                failure.set(t);
            }
        }, "pong-server");
        Thread client = new Thread(() -> {
            try {
                for (int i = 0; i < rounds; i++) {
                    ping.put(i);
                    detector.captureSnapshot();
                    if (pong.take() != i + 1) {
                        throw new AssertionError("hand-off " + i + " returned the wrong value");
                    }
                }
            } catch (Throwable t) {
                failure.set(t);
            }
        }, "ping-client");
        server.start();
        client.start();
        client.join(30_000);
        server.join(30_000);
        assertNull(failure.get(), "the ping-pong itself failed: " + failure.get());
        assertFalse(client.isAlive() || server.isAlive(), "the ping-pong did not finish");

        LivelockDetector.LivelockReport report = detector.analyzeLivelocks();
        assertTrue(report.livelockCandidates.isEmpty(),
                "forty completed hand-offs between two threads are progress, not a livelock. Report: "
                        + report);
    }

    /**
     * The same correct hand-off, sampled the way the javadoc offers {@code captureSnapshot()}: by a
     * thread watching its peers. Each worker does a little work per step and waits for the other in
     * between, so a sampler sees each one swing between RUNNABLE and WAITING while every step
     * completes (#1180).
     */
    @Test
    void aCorrectPingPongSampledByAWatcherIsNotALivelock() throws Exception {
        // The cycling rule this pins as gone fired in 12 of 50 single runs, so one run would let it
        // back in three times out of four. Ten independent trials miss it about once in sixteen.
        for (int trial = 0; trial < 10; trial++) {
            pingPongSampledByAWatcher(trial);
        }
    }

    private static void pingPongSampledByAWatcher(int trial) throws Exception {
        LivelockDetector detector = new LivelockDetector();
        SynchronousQueue<Integer> ping = new SynchronousQueue<>();
        SynchronousQueue<Integer> pong = new SynchronousQueue<>();
        int rounds = 200;
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch registered = new CountDownLatch(2);

        Thread server = new Thread(() -> {
            try {
                detector.captureSnapshot();
                registered.countDown();
                for (int i = 0; i < rounds; i++) {
                    int v = ping.take();
                    pong.put(v + busyWork());
                }
            } catch (Throwable t) {
                failure.set(t);
            }
        }, "pong-server");
        Thread client = new Thread(() -> {
            try {
                detector.captureSnapshot();
                registered.countDown();
                registered.await();
                for (int i = 0; i < rounds; i++) {
                    ping.put(i + busyWork());
                    pong.take();
                }
            } catch (Throwable t) {
                failure.set(t);
            }
        }, "ping-client");
        server.start();
        client.start();
        registered.await();
        while (client.isAlive()) {
            detector.captureSnapshot();
            LockSupport.parkNanos(500_000);
        }
        client.join(30_000);
        server.join(30_000);
        assertNull(failure.get(), "the ping-pong itself failed: " + failure.get());

        LivelockDetector.LivelockReport report = detector.analyzeLivelocks();
        assertTrue(report.livelockCandidates.isEmpty(),
                "trial " + trial + ": two hundred completed hand-offs are progress, not a livelock. Report: " + report);
    }

    /** {@return zero, after some CPU work the JIT cannot drop} */
    private static int busyWork() {
        long sink = 0;
        for (int j = 0; j < 20_000; j++) {
            sink += j ^ (sink >>> 3);
        }
        return sink == Long.MIN_VALUE ? 1 : 0;
    }

    @Test
    void analyze_delegatesToAnalyzeLivelocks() {
        LivelockDetector detector = new LivelockDetector();
        detector.captureSnapshot();

        LivelockDetector.LivelockReport viaAnalyze = detector.analyze();
        LivelockDetector.LivelockReport viaAnalyzeLivelocks = detector.analyzeLivelocks();

        assertEquals(viaAnalyzeLivelocks.hasIssues(), viaAnalyze.hasIssues());
        assertEquals(viaAnalyzeLivelocks.toString(), viaAnalyze.toString());
    }

    // ---- A thread in a deadlock cycle is the deadlock's finding, not starvation (#1387) ----

    @Test
    void aThreadInADeadlockCycleIsLeftToTheDeadlockDetector() throws InterruptedException {
        DeadlockDetector deadlocks = new DeadlockDetector();
        Thread[] pair = deadlockedPair("livelock-1387-a");
        LivelockDetector detector = new LivelockDetector();
        detector.deferDeadlockedThreadsTo(deadlocks);
        for (Thread worker : pair) {
            detector.workerEnteredBody(worker);
        }

        detector.roundTimedOut();

        assertTrue(detector.analyze().starvedThreads.isEmpty(),
                "both workers are in a cycle the deadlock detector reports; calling them starved "
                        + "counts one defect twice and advises a fair lock for a lock-order bug");
        assertTrue(deadlocks.analyze().hasIssues(), "precondition: the deadlock detector reports the cycle");
    }

    @Test
    void withoutADeadlockDetectorTheBlockedWorkersStayStarved() throws InterruptedException {
        Thread[] pair = deadlockedPair("livelock-1387-b");
        LivelockDetector detector = new LivelockDetector();
        for (Thread worker : pair) {
            detector.workerEnteredBody(worker);
        }

        detector.roundTimedOut();

        assertEquals(2, detector.analyze().starvedThreads.size(),
                "with deadlock detection off the starvation entry is the only signal, so it stays");
    }

    @Test
    void aBlockedWorkerOutsideAnyCycleIsStillStarved() throws InterruptedException {
        DeadlockDetector deadlocks = new DeadlockDetector();
        CountDownLatch never = new CountDownLatch(1);
        Thread waiter = new Thread(() -> {
            try {
                never.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "livelock-1387-waiter");
        waiter.setDaemon(true);
        waiter.start();
        while (waiter.getState() != Thread.State.WAITING) {
            Thread.sleep(5);
        }
        LivelockDetector detector = new LivelockDetector();
        detector.deferDeadlockedThreadsTo(deadlocks);
        detector.workerEnteredBody(waiter);

        detector.roundTimedOut();

        assertTrue(detector.analyze().starvedThreads.contains("livelock-1387-waiter"),
                "a worker waiting on something no other thread will do is not in a lock cycle");
        never.countDown();
    }

    /** Two daemon threads deadlocked on two monitors, returned once the JVM reports both. */
    private static Thread[] deadlockedPair(String prefix) throws InterruptedException {
        Object a = new Object();
        Object b = new Object();
        CountDownLatch bothHold = new CountDownLatch(2);
        Thread first = new Thread(() -> lockBoth(a, b, bothHold), prefix + "-1");
        Thread second = new Thread(() -> lockBoth(b, a, bothHold), prefix + "-2");
        for (Thread t : new Thread[] {first, second}) {
            t.setDaemon(true);
            t.start();
        }
        ThreadMXBean mx = ManagementFactory.getThreadMXBean();
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (System.nanoTime() < deadline) {
            long[] ids = mx.findDeadlockedThreads();
            if (ids != null && Arrays.stream(ids).filter(id -> id == first.threadId()
                    || id == second.threadId()).count() == 2) {
                return new Thread[] {first, second};
            }
            Thread.sleep(10);
        }
        return fail("the pair never deadlocked");
    }

    private static void lockBoth(Object x, Object y, CountDownLatch bothHold) {
        synchronized (x) {
            bothHold.countDown();
            try {
                bothHold.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            synchronized (y) {
                bothHold.countDown();
            }
        }
    }

    // What a body's captureSnapshot() calls count as starvation (#1414): the latest five snapshots
    // of a worker still in its body, all BLOCKED or WAITING, with CPU time flat across those five.
    // A worker that has left its body is not sampled at all.

    private static final int SAMPLES = 6;

    @Test
    void aWorkerThatRanAndThenWaitedThroughTheLastFiveSamplesIsStarved() throws Exception {
        // CPU time was compared with the thread's first snapshot, not the first of the five, so
        // the work it did before it started waiting hid a wait that lasted every recent sample.
        LivelockDetector detector = new LivelockDetector();
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch parked = new CountDownLatch(1);
        Thread waiter = new Thread(() -> {
            detector.captureSnapshot();
            burnCpu(TimeUnit.MILLISECONDS.toNanos(200));
            parked.countDown();
            awaitQuietly(release);
        }, "livelock-1414-waiter");
        detector.workerEnteredBody(waiter);
        waiter.start();
        try {
            assertTrue(parked.await(10, TimeUnit.SECONDS));
            awaitWaiting(waiter);
            sampleFromAPeerInItsBody(detector);

            assertTrue(detector.analyze().starvedThreads.contains("livelock-1414-waiter"),
                    "WAITING with flat CPU time in each of the latest five snapshots is starvation");
        } finally {
            release.countDown();
            waiter.join(TimeUnit.SECONDS.toMillis(10));
        }
    }

    @Test
    void aWorkerThatLeftItsBodyAndIdlesInThePoolIsNotSampled() throws Exception {
        // A platform worker that finished its body parks in its pool until the next round. A peer
        // still in its body sampled it there, WAITING with flat CPU, and reported it starved.
        LivelockDetector detector = new LivelockDetector();
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        Thread finished = new Thread(() -> {
            detector.workerEnteredBody(Thread.currentThread());
            detector.captureSnapshot();
            detector.workerLeftBody(Thread.currentThread());
            done.countDown();
            awaitQuietly(release);
        }, "livelock-1414-idle");
        finished.start();
        try {
            assertTrue(done.await(10, TimeUnit.SECONDS));
            awaitWaiting(finished);
            sampleFromAPeerInItsBody(detector);

            assertFalse(detector.analyze().starvedThreads.contains("livelock-1414-idle"),
                    "a worker idle in its pool between bodies is not starved by the code under test");
        } finally {
            release.countDown();
            finished.join(TimeUnit.SECONDS.toMillis(10));
        }
    }

    /** A worker in its body taking {@value #SAMPLES} snapshots, as a body that samples its peers does. */
    private static void sampleFromAPeerInItsBody(LivelockDetector detector) throws InterruptedException {
        Thread peer = new Thread(() -> {
            for (int i = 0; i < SAMPLES; i++) {
                detector.captureSnapshot();
            }
        }, "livelock-1414-peer");
        detector.workerEnteredBody(peer);
        peer.start();
        peer.join(TimeUnit.SECONDS.toMillis(10));
        detector.workerLeftBody(peer);
    }

    private static void burnCpu(long nanos) {
        long end = System.nanoTime() + nanos;
        long sink = 0;
        while (System.nanoTime() < end) {
            sink += System.identityHashCode(new Object());
        }
        if (sink == 42) {
            Thread.yield();
        }
    }

    private static void awaitWaiting(Thread thread) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (thread.getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---- RUNNABLE is not burning CPU: a thread in a native select is no livelock (#1960) ----

    @Test
    void aWorkerBlockedInASelectorIsNotALivelockCandidate() throws Exception {
        java.nio.channels.Selector selector = java.nio.channels.Selector.open();
        Thread worker = new Thread(() -> {
            try {
                selector.select();
            } catch (java.io.IOException e) {
                // closed below
            }
        }, "livelock-1960-select");
        worker.setDaemon(true);
        worker.start();
        Thread.sleep(100); // let it enter the kernel wait
        LivelockDetector detector = new LivelockDetector();
        detector.workerEnteredBody(worker);

        try {
            detector.roundTimedOut();

            LivelockDetector.LivelockReport report = detector.analyze();
            assertFalse(report.livelockCandidates.contains("livelock-1960-select"), "the thread is RUNNABLE to Java but uses no CPU, so it is not spinning");
            assertTrue(report.noProgressThreads.contains("livelock-1960-select"), "still at the second look too: " + report);
        } finally {
            selector.close();
        }
    }

    @Test
    void aSpinningWorkerIsStillALivelockCandidate() throws Exception {
        assertSpinIsACandidate(new LivelockDetector(), "livelock-1960-spin");
    }

    /**
     * A spinner whose CPU clock reads still over the sampling window, as a coarse clock does for a
     * thread that got less than one tick on a loaded machine, and has moved by the second look, is a
     * candidate (#2145).
     */
    @Test
    void aSpinnerWhoseCpuClockStandsStillIsStillACandidate() throws Exception {
        assertSpinIsACandidate(new LivelockDetector(stillThenTicking()), "livelock-2145-coarse-clock", () -> { });
    }

    /** A spinner that backs off with Thread.yield sits in a native frame, but is not waiting (#2145). */
    @Test
    void aYieldingSpinnerUnderAStillClockIsStillACandidate() throws Exception {
        assertSpinIsACandidate(new LivelockDetector(stillThenTicking()), "livelock-2145-yield", Thread::yield);
    }

    /**
     * A spinner busy-polling a native call sits in a native frame in nearly every sample, but is not
     * waiting: no worker is excused on the sampling window alone (#2145 review).
     */
    @Test
    void aSpinnerPollingANativeCallUnderAStillClockIsStillACandidate() throws Exception {
        java.io.File absent = new java.io.File("livelock-2145-absent-file");
        assertSpinIsACandidate(new LivelockDetector(stillThenTicking()), "livelock-2145-native-poll", absent::exists);
    }

    /** A spinner whose CPU clock never moves, by the second look either, makes no progress (#2145 review). */
    @Test
    void aSpinnerWhoseClockNeverMovesMakesNoProgress() throws Exception {
        LivelockDetector.LivelockReport report = spinAndTimeOut(new LivelockDetector(thread -> 0L),
                "livelock-2145-never-moves", () -> { }, false);
        assertTrue(report.noProgressThreads.contains("livelock-2145-never-moves"), report.toString());
        assertFalse(report.livelockCandidates.contains("livelock-2145-never-moves"));
    }

    /**
     * A second look cut short by an interrupt cannot tell a still worker from a spinner, so the
     * worker stays a candidate (#2145 review).
     */
    @Test
    void aSecondLookCutShortByAnInterruptKeepsTheCandidate() throws Exception {
        LivelockDetector.LivelockReport report = spinAndTimeOut(new LivelockDetector(thread -> 0L),
                "livelock-2145-interrupted", () -> { }, true);
        assertTrue(report.livelockCandidates.contains("livelock-2145-interrupted"), report.toString());
    }

    /**
     * A worker waiting for another thread's class initialisation is RUNNABLE and uses no CPU: no
     * progress, not a livelock (#2145 review). Reached through reflection, its top frame is
     * {@code Unsafe.ensureClassInitialized0}; the rule reads no frames, so that does not matter. The class is defined afresh for each run, so
     * the test also holds where one JVM runs it twice (pitest).
     */
    @Test
    void aWorkerWaitingForAClassInitialisationMakesNoProgress() throws Exception {
        slowInitStarted = new java.util.concurrent.CountDownLatch(1);
        slowInitRelease = new java.util.concurrent.CountDownLatch(1);
        java.lang.reflect.Method touch = freshSlowInit().getDeclaredMethod("touch");
        Thread initialiser = new Thread(() -> invoke(touch), "livelock-2145-initialiser");
        initialiser.setDaemon(true);
        initialiser.start();
        java.util.concurrent.CountDownLatch touching = new java.util.concurrent.CountDownLatch(1);
        Thread waiter = new Thread(() -> {
            touching.countDown();
            invoke(touch);
        }, "livelock-2145-init-waiter");
        waiter.setDaemon(true);
        try {
            // The initialiser holds the class's initialisation first, so the waiter cannot run it.
            assertTrue(slowInitStarted.await(10, java.util.concurrent.TimeUnit.SECONDS));
            waiter.start();
            assertTrue(touching.await(10, java.util.concurrent.TimeUnit.SECONDS));
            Thread.sleep(50); // into the class-initialisation wait
            assertEquals(Thread.State.RUNNABLE, waiter.getState(), "a class-initialisation wait reads RUNNABLE");
            LivelockDetector detector = new LivelockDetector();
            detector.workerEnteredBody(waiter);

            detector.roundTimedOut();

            LivelockDetector.LivelockReport report = detector.analyze();
            assertFalse(report.livelockCandidates.contains("livelock-2145-init-waiter"),
                    "a thread waiting for a class initialisation spends no CPU");
            assertTrue(report.noProgressThreads.contains("livelock-2145-init-waiter"), report.toString());
        } finally {
            slowInitRelease.countDown();
        }
    }

    // Read by SlowInit's initialiser; set afresh by each run.
    static volatile java.util.concurrent.CountDownLatch slowInitStarted;
    static volatile java.util.concurrent.CountDownLatch slowInitRelease;

    /** {@return SlowInit defined afresh as a hidden nestmate, not yet initialised} */
    private static Class<?> freshSlowInit() throws Exception {
        byte[] bytes;
        try (java.io.InputStream in = LivelockDetectorTest.class.getResourceAsStream("LivelockDetectorTest$SlowInit.class")) {
            bytes = in.readAllBytes();
        }
        return java.lang.invoke.MethodHandles.lookup()
                .defineHiddenClass(bytes, false, java.lang.invoke.MethodHandles.Lookup.ClassOption.NESTMATE)
                .lookupClass();
    }

    private static void invoke(java.lang.reflect.Method touch) {
        try {
            touch.invoke(null);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A class whose initialisation waits until the test releases it; only ever used as a fresh hidden copy. */
    static final class SlowInit {
        static final boolean READY;

        static {
            slowInitStarted.countDown();
            try {
                slowInitRelease.await(30, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            READY = true;
        }

        static boolean touch() {
            return READY;
        }
    }

    /**
     * {@return a CPU clock that reads 0 for the first two reads, the window's start and end, and a
     * second after}: a coarse clock whose tick lands after the sampling window.
     */
    private static java.util.function.ToLongFunction<Thread> stillThenTicking() {
        return stillThenAt(1_000_000_000L);
    }

    /** {@return a CPU clock that reads 0 for the window's start and end, and {@code nanos} after} */
    private static java.util.function.ToLongFunction<Thread> stillThenAt(long nanos) {
        java.util.concurrent.atomic.AtomicInteger reads = new java.util.concurrent.atomic.AtomicInteger();
        return thread -> reads.incrementAndGet() <= 2 ? 0L : nanos;
    }

    /**
     * The second look asks whether the clock moved at all: one tick of a coarse clock, 15.6 ms, is a
     * move, and 1 ms, under the 2 ms bar, is not (#2145 review).
     */
    @Test
    void theSecondLookCountsOneTickAsAMove() throws Exception {
        LivelockDetector.LivelockReport tick = spinAndTimeOut(new LivelockDetector(stillThenAt(15_625_000L)),
                "livelock-2145-one-tick", () -> { }, false);
        assertTrue(tick.livelockCandidates.contains("livelock-2145-one-tick"), tick.toString());
        LivelockDetector.LivelockReport under = spinAndTimeOut(new LivelockDetector(stillThenAt(1_000_000L)),
                "livelock-2145-under-the-bar", () -> { }, false);
        assertTrue(under.noProgressThreads.contains("livelock-2145-under-the-bar"), under.toString());
        assertFalse(under.livelockCandidates.contains("livelock-2145-under-the-bar"), under.toString());
        LivelockDetector.LivelockReport atTheBar = spinAndTimeOut(new LivelockDetector(stillThenAt(2_000_000L)),
                "livelock-2145-at-the-bar", () -> { }, false);
        assertTrue(atTheBar.livelockCandidates.contains("livelock-2145-at-the-bar"),
                "2 ms by the second look is a move, however long the look: " + atTheBar);
    }

    /** A thread waiting in the kernel is excused under a still clock: still at the second look too (#1960, #2145). */
    @Test
    void aSelectingWorkerIsExcusedUnderAStillClock() throws Exception {
        java.nio.channels.Selector selector = java.nio.channels.Selector.open();
        Thread worker = new Thread(() -> {
            try {
                selector.select();
            } catch (java.io.IOException e) {
                // closed below
            }
        }, "livelock-2145-select");
        worker.setDaemon(true);
        worker.start();
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        while (!inNativeCode(worker) && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        LivelockDetector detector = new LivelockDetector(thread -> 0L);
        detector.workerEnteredBody(worker);
        try {
            detector.roundTimedOut();

            LivelockDetector.LivelockReport report = detector.analyze();
            assertFalse(report.livelockCandidates.contains("livelock-2145-select"), "the thread waits in the kernel, so it is not spinning");
            assertTrue(report.noProgressThreads.contains("livelock-2145-select"), "still at the second look too: " + report);
        } finally {
            selector.close();
        }
    }

    private static boolean inNativeCode(Thread thread) {
        StackTraceElement[] stack = thread.getStackTrace();
        return stack.length > 0 && stack[0].isNativeMethod();
    }

    /** Starts a spinner, waits until it is spinning, times a round out and asserts it is a candidate. */
    private static void assertSpinIsACandidate(LivelockDetector detector, String name) throws InterruptedException {
        assertSpinIsACandidate(detector, name, () -> { });
    }

    private static void assertSpinIsACandidate(LivelockDetector detector, String name, Runnable step)
            throws InterruptedException {
        LivelockDetector.LivelockReport report = spinAndTimeOut(detector, name, step, false);
        assertTrue(report.livelockCandidates.contains(name), report.toString());
    }

    /**
     * Starts a spinner that runs {@code step} each turn, waits until it spins, times a round out
     * (with the calling thread interrupted first when asked) and returns the report.
     */
    private static LivelockDetector.LivelockReport spinAndTimeOut(LivelockDetector detector, String name, Runnable step,
            boolean interruptCaller) throws InterruptedException {
        java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.CountDownLatch spinning = new java.util.concurrent.CountDownLatch(1);
        Thread worker = new Thread(() -> {
            spinning.countDown();
            long x = 0;
            while (!stop.get()) {
                x++;
                step.run();
            }
            if (x == 42) {
                System.out.print("");
            }
        }, name);
        worker.setDaemon(true);
        worker.start();
        // On a loaded machine the thread may not have run yet; the detector judges a body that is running.
        assertTrue(spinning.await(10, java.util.concurrent.TimeUnit.SECONDS));
        detector.workerEnteredBody(worker);
        try {
            if (interruptCaller) {
                Thread.currentThread().interrupt();
            }
            boolean flagKept;
            try {
                detector.roundTimedOut();
            } finally {
                flagKept = Thread.interrupted();
            }
            assertEquals(interruptCaller, flagKept, "roundTimedOut() hands the caller's interrupt back, and sets none");
            return detector.analyze();
        } finally {
            stop.set(true);
        }
    }
}
