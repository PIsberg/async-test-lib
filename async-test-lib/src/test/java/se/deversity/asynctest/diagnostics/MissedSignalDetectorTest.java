package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link MissedSignalDetector}. Recordings here run on one thread; the
 * multi-thread cases, with real monitors, are in {@link MissedSignalDetectorAccuracyTest}.
 */
public class MissedSignalDetectorTest {

    @Test
    void testNotifyWithWaiterNoMissedSignal() {
        MissedSignalDetector detector = new MissedSignalDetector();

        detector.recordWait("dataReady");      // thread enters wait
        detector.recordNotify("dataReady");    // signal while waiter is present
        detector.recordWakeup("dataReady");    // thread wakes up

        MissedSignalDetector.MissedSignalReport report = detector.analyze();

        assertNotNull(report);
        assertFalse(report.hasIssues(), "notify() with a waiting thread should not report missed signal");
    }

    @Test
    void testNotifyWithNoWaiterAndNoLaterWaitIsNotAFinding() {
        MissedSignalDetector detector = new MissedSignalDetector();

        // Nobody waits, before or after: a predicate-guarded waiter that saw the flag. Nothing lost.
        detector.recordNotify("dataReady");
        detector.recordNotifyAll("workReady");

        assertFalse(detector.analyze().hasIssues(),
                "a notify with no waiter is also the correct flag-then-notify handshake (#586)");
    }

    @Test
    void testNotifyWithNoWaiterThenUnsignalledWaitIsMissedSignal() {
        MissedSignalDetector detector = new MissedSignalDetector();

        detector.recordNotify("dataReady");   // nobody waiting: discarded
        detector.recordWait("dataReady");     // a wait begins afterwards
        detector.recordWakeup("dataReady");   // and ends with no notify in between

        MissedSignalDetector.MissedSignalReport report = detector.analyze();

        assertTrue(report.hasIssues(), "a wait that followed a lost notify and got none should be flagged");
        assertTrue(report.missedConditions.get(0).contains("dataReady"));
        assertTrue(report.missedConditions.get(0).contains("1 ended unsignalled, 0 still waiting"),
                report.missedConditions.get(0));
    }

    @Test
    void testNotifyAllWithNoWaiterThenWaitStillOpenIsMissedSignal() {
        MissedSignalDetector detector = new MissedSignalDetector();

        detector.recordNotifyAll("workReady");
        detector.recordWait("workReady");     // never woken

        MissedSignalDetector.MissedSignalReport report = detector.analyze();

        assertTrue(report.hasIssues(), "a waiter still blocked after a lost notifyAll() should be flagged");
        assertTrue(report.missedConditions.get(0).contains("0 ended unsignalled, 1 still waiting"),
                report.missedConditions.get(0));
    }

    @Test
    void testWaitBeforeAnyNotifyIsNotAFinding() {
        MissedSignalDetector detector = new MissedSignalDetector();

        detector.recordWait("cond");
        detector.recordWakeup("cond");    // timed out: no notify was ever sent, so none was lost
        detector.recordNotify("cond");    // nobody waits after it

        assertFalse(detector.analyze().hasIssues(),
                "no notify preceded the wait, so the wait cannot have missed one");
    }

    @Test
    void testMultipleWaitersOnlyOneLeaves() {
        MissedSignalDetector detector = new MissedSignalDetector();

        detector.recordWait("q");
        detector.recordWait("q");   // 2 waiters

        detector.recordWakeup("q"); // 1 waiter remains

        detector.recordNotify("q"); // still 1 waiter → NOT lost

        MissedSignalDetector.MissedSignalReport report = detector.analyze();

        assertFalse(report.hasIssues(), "notify() when one waiter remains should not be flagged");
    }

    @Test
    void testUnmatchedWakeupIsIgnored() {
        MissedSignalDetector detector = new MissedSignalDetector();

        detector.recordWakeup("q");  // no wait recorded
        detector.recordWakeup("q");
        detector.recordNotify("q");  // lost, but nobody waits afterwards

        assertFalse(detector.analyze().hasIssues());
    }

    @Test
    void testMultipleConditionsTrackedIndependently() {
        MissedSignalDetector detector = new MissedSignalDetector();

        // condA: a lost notify, but the later wait is signalled
        detector.recordNotify("condA");
        detector.recordWait("condA");
        detector.recordNotify("condA");
        detector.recordWakeup("condA");

        // condB: missed signal
        detector.recordNotify("condB");
        detector.recordWait("condB");
        detector.recordWakeup("condB");

        MissedSignalDetector.MissedSignalReport report = detector.analyze();

        assertTrue(report.hasIssues(), "condB should flag a missed signal");
        assertTrue(report.missedConditions.stream().anyMatch(s -> s.contains("condB")));
        assertFalse(report.missedConditions.stream().anyMatch(s -> s.contains("condA")),
                "condA's wait received a notify and should not be flagged");
    }

    @Test
    void testDistinctMonitorsNeverShareHistory() {
        MissedSignalDetector detector = new MissedSignalDetector();
        Object first = new Object();
        Object second = new Object();

        detector.recordNotify(first);   // lost on the first monitor
        detector.recordWait(second);    // an unsignalled wait on a different monitor
        detector.recordWakeup(second);

        assertFalse(detector.analyze().hasIssues(),
                "the lost notify was on another monitor; keyed by name both would read as one condition");

        detector.recordWait(first);
        detector.recordWakeup(first);

        MissedSignalDetector.MissedSignalReport report = detector.analyze();
        assertEquals(1, report.missedConditions.size(), report.toString());
        assertTrue(report.missedConditions.get(0).startsWith("Object@"), report.toString());
    }

    @Test
    void testMonitorAndSameNamedStringAreDistinctConditions() {
        MissedSignalDetector detector = new MissedSignalDetector();
        Object monitor = new Object();

        detector.recordNotify("ready");
        detector.recordWait(monitor);
        detector.recordWakeup(monitor);

        assertFalse(detector.analyze().hasIssues());
    }

    @Test
    void testCountsInTheFinding() {
        MissedSignalDetector detector = new MissedSignalDetector();

        detector.recordWait("event");
        detector.recordNotify("event"); // delivered
        detector.recordWakeup("event");

        detector.recordNotify("event"); // lost
        detector.recordNotify("event"); // lost
        detector.recordWait("event");   // unsignalled
        detector.recordWakeup("event");

        MissedSignalDetector.MissedSignalReport report = detector.analyze();

        assertTrue(report.hasIssues());
        String entry = report.missedConditions.get(0);
        assertTrue(entry.contains("2 of 3"), "Should report 2 notifies with no waiter out of 3 total: " + entry);
    }

    @Test
    void testNullConditionNameIsIgnored() {
        MissedSignalDetector detector = new MissedSignalDetector();

        assertDoesNotThrow(() -> {
            detector.recordWait((String) null);
            detector.recordNotify((String) null);
            detector.recordWakeup((String) null);
            detector.recordNotifyAll((String) null);
            detector.recordWait((Object) null);
            detector.recordNotify((Object) null);
            detector.recordWakeup((Object) null);
            detector.recordNotifyAll((Object) null);
        });

        assertFalse(detector.analyze().hasIssues());
    }

    @Test
    void testReportToStringContainsKeywords() {
        MissedSignalDetector detector = new MissedSignalDetector();
        detector.recordNotify("lostSignal");
        detector.recordWait("lostSignal");

        String text = detector.analyze().toString();

        assertNotNull(text);
        assertTrue(text.contains("MISSED SIGNAL"), "Should contain header");
        assertTrue(text.contains("lostSignal"), "Should name the condition");
        assertTrue(text.contains("Fix:"), "Should suggest a fix");
        assertTrue(text.contains("wait()"), "Should mention wait()");
    }

    // #1727: a lost signal is fixed at the wait, so the report says where that wait is.
    @Test
    void aLostSignalSaysWhereTheWaitWas() {
        MissedSignalDetector detector = new MissedSignalDetector();
        detector.recordNotify("dataReady");
        waitHere(detector);
        detector.recordWakeup("dataReady");

        MissedSignalDetector.MissedSignalReport report = detector.analyze();
        assertTrue(report.toString().contains("      " + SiteCapture.REPORT_LINE
                        + "waited MissedSignalDetectorTest.waitHere(MissedSignalDetectorTest.java:"),
                "was:\n" + report);
        assertEquals(java.util.List.of("waitHere"), report.structuredViolations.get(0).sites().stream()
                .map(SiteCapture.Site::methodName).toList());
        assertFalse(report.missedConditions.get(0).contains(SiteCapture.REPORT_LINE),
                "the finding's own line must not change, or recorded baselines stop matching");
    }

    @Test
    void aWaitThatMissedNothingPrintsNoPlace() {
        MissedSignalDetector detector = new MissedSignalDetector();
        waitHere(detector);
        detector.recordNotify("dataReady");
        detector.recordWakeup("dataReady");

        assertFalse(detector.analyze().toString().contains(SiteCapture.REPORT_LINE), "nothing was lost");
    }

    private static void waitHere(MissedSignalDetector detector) {
        detector.recordWait("dataReady");
    }

    // ---- #2046: a stop flag overwritten before anyone saw it ----------------------------------

    /** A server whose run loop clears the stop flag on entry, as Thrift's preServe and Angus Mail's select do. */
    static final class Server {
        volatile boolean stopped;
        volatile boolean wakeup;
        volatile boolean running;
        volatile int level;
    }

    private static final String STOPPED = Server.class.getName() + ".stopped";
    private static final String LEVEL = Server.class.getName() + ".level";
    private static final String WAKEUP = Server.class.getName() + ".wakeup";
    private static final String RUNNING = Server.class.getName() + ".running";

    /** Runs {@code body} on a fresh thread named {@code name} and waits for it, failures propagated. */
    private static void on(String name, Runnable body) throws InterruptedException {
        java.util.concurrent.atomic.AtomicReference<Throwable> failure = new java.util.concurrent.atomic.AtomicReference<>();
        Thread t = new Thread(() -> {
            try {
                body.run();
            } catch (Throwable e) {
                failure.set(e);
            }
        }, name);
        t.start();
        t.join();
        if (failure.get() != null) {
            throw new AssertionError(failure.get());
        }
    }

    @Test
    void aStopOverwrittenBeforeAnyoneSawItIsReported() throws InterruptedException {
        MissedSignalDetector detector = new MissedSignalDetector();
        Server server = new Server();
        on("stopper", () -> detector.agentFlagStored(server, true, STOPPED));
        on("serve", () -> {
            detector.agentFlagStored(server, false, STOPPED); // preServe: stopped_ = false
            detector.agentFlagLoaded(server, false, STOPPED); // while (!stopped_)
            detector.agentFlagLoaded(server, false, STOPPED);
        });

        MissedSignalDetector.MissedSignalReport report = detector.analyze();
        assertTrue(report.hasIssues(), report.toString());
        String text = report.toString();
        assertTrue(text.contains("Server.stopped") && text.contains("'stopper'") && text.contains("'serve'"), text);
        assertTrue(text.contains("overwritten " + MissedSignalDetectorTest.class.getSimpleName() + "."),
                "the user's line, not the library's (#2263): " + text);
        assertEquals(1, report.structuredViolations.size(), report.structuredViolations::toString);
    }

    @Test
    void aStopTheLoopReadBeforeClearingItIsNotLost() throws InterruptedException {
        MissedSignalDetector detector = new MissedSignalDetector();
        Server server = new Server();
        on("stopper", () -> detector.agentFlagStored(server, true, STOPPED));
        on("serve", () -> {
            detector.agentFlagLoaded(server, true, STOPPED);
            detector.agentFlagStored(server, false, STOPPED);
            detector.agentFlagLoaded(server, false, STOPPED);
            detector.agentFlagLoaded(server, false, STOPPED);
        });

        assertFalse(detector.analyze().hasIssues(), "the loop saw the stop before it cleared the flag");
    }

    @Test
    void aThreadClearingItsOwnFlagLosesNothing() throws InterruptedException {
        MissedSignalDetector detector = new MissedSignalDetector();
        Server server = new Server();
        on("toggler", () -> {
            detector.agentFlagStored(server, true, STOPPED);
            detector.agentFlagStored(server, false, STOPPED);
            detector.agentFlagLoaded(server, false, STOPPED);
            detector.agentFlagLoaded(server, false, STOPPED);
        });

        assertFalse(detector.analyze().hasIssues());
    }

    @Test
    void aResetOrderedAfterTheStopIsARestartNotALostStop() throws InterruptedException {
        MissedSignalDetector detector = new MissedSignalDetector();
        Server server = new Server();
        Object handOff = new Object();
        on("stopper", () -> {
            detector.agentFlagStored(server, true, STOPPED);
            HappensBefore.release(handOff);
        });
        on("restart", () -> {
            HappensBefore.acquire(handOff); // e.g. started or joined after the stopper, or a latch it counted down
            detector.agentFlagStored(server, false, STOPPED);
            detector.agentFlagLoaded(server, false, STOPPED);
            detector.agentFlagLoaded(server, false, STOPPED);
        });

        assertFalse(detector.analyze().hasIssues(), "the reset knows of the stop: a deliberate restart");
    }

    @Test
    void anIntFieldMovedFromOneToZeroIsNoFlag() throws InterruptedException {
        MissedSignalDetector detector = new MissedSignalDetector();
        Server server = new Server();
        on("raise", () -> detector.agentFlagStored(server, true, LEVEL));
        on("lower", () -> {
            detector.agentFlagStored(server, false, LEVEL);
            detector.agentFlagLoaded(server, false, LEVEL);
            detector.agentFlagLoaded(server, false, LEVEL);
        });

        assertFalse(detector.analyze().hasIssues(), "only a boolean field is a flag");
    }

    @Test
    void aStopFromAnEarlierRoundIsForgotten() throws InterruptedException {
        MissedSignalDetector detector = new MissedSignalDetector();
        Server server = new Server();
        on("stopper", () -> detector.agentFlagStored(server, true, STOPPED));
        detector.markInvocationStart(); // the harness orders rounds
        on("serve", () -> {
            detector.agentFlagStored(server, false, STOPPED);
            detector.agentFlagLoaded(server, false, STOPPED);
            detector.agentFlagLoaded(server, false, STOPPED);
        });

        assertFalse(detector.analyze().hasIssues());
    }

    @Test
    void aStopClearingTheRunningFlagTheLoopSetForItselfIsNotLost() throws InterruptedException {
        MissedSignalDetector detector = new MissedSignalDetector();
        Server server = new Server();
        // run() { stopped = true ... } read as "running": the loop thread sets the flag and tests it itself
        on("loop", () -> {
            detector.agentFlagStored(server, true, STOPPED);
            detector.agentFlagLoaded(server, true, STOPPED);
        });
        on("stop", () -> detector.agentFlagStored(server, false, STOPPED)); // stop() { running = false; }

        assertFalse(detector.analyze().hasIssues(), "the clearing thread never reads the flag: nothing waits on it");
    }

    @Test
    void aStopperCheckingTheFlagOnceAfterClearingItIsNotPolling() throws InterruptedException {
        MissedSignalDetector detector = new MissedSignalDetector();
        Server server = new Server();
        on("start", () -> detector.agentFlagStored(server, true, STOPPED)); // start() { running = true; }
        on("stop", () -> {
            detector.agentFlagStored(server, false, STOPPED); // stop() { running = false; } before the loop read it
            detector.agentFlagLoaded(server, false, STOPPED); // assertFalse(isRunning())
        });

        assertFalse(detector.analyze().hasIssues(), "one check after a stop is not a loop waiting for the flag");
    }

    /** A thread that keeps its identity across steps, as a run loop's does. */
    private static final class Role implements AutoCloseable {
        private final java.util.concurrent.ExecutorService thread;

        Role(String name) {
            thread = java.util.concurrent.Executors.newSingleThreadExecutor(r -> new Thread(r, name));
        }

        void run(Runnable step) throws Exception {
            thread.submit(step).get();
        }

        @Override
        public void close() {
            thread.shutdownNow();
        }
    }

    @Test
    void aFlusherClearingAFlagItSawSetAgainLosesNothing() throws Exception {
        MissedSignalDetector detector = new MissedSignalDetector();
        Server server = new Server();
        try (Role writer = new Role("writer"); Role flusher = new Role("flusher")) {
            writer.run(() -> detector.agentFlagStored(server, true, STOPPED)); // dirty = true
            flusher.run(() -> detector.agentFlagLoaded(server, true, STOPPED)); // if (dirty)
            writer.run(() -> detector.agentFlagStored(server, true, STOPPED)); // dirty = true, again
            flusher.run(() -> {
                detector.agentFlagStored(server, false, STOPPED); // dirty = false; flush();
                detector.agentFlagLoaded(server, false, STOPPED); // idle polls
                detector.agentFlagLoaded(server, false, STOPPED);
            });
        }

        assertFalse(detector.analyze().hasIssues(), "the flush drains what both sets signalled");
    }

    @Test
    void aClearTheClearingThreadSetsAgainIsNoLostStop() throws Exception {
        MissedSignalDetector detector = new MissedSignalDetector();
        Server server = new Server();
        try (Role a = new Role("a"); Role b = new Role("b")) {
            a.run(() -> detector.agentFlagStored(server, true, STOPPED)); // valid = true
            b.run(() -> {
                detector.agentFlagStored(server, false, STOPPED); // invalidate(): valid = false
                detector.agentFlagLoaded(server, false, STOPPED); // get(): if (!valid)
                detector.agentFlagLoaded(server, false, STOPPED); // synchronized: if (!valid)
                detector.agentFlagStored(server, true, STOPPED); // valid = true
            });
        }

        assertFalse(detector.analyze().hasIssues(), "a cache invalidated and recomputed lost nothing");
    }

    @Test
    void aClearingThreadThatLaterReadsTheFlagSetWasReachedAfterAll() throws Exception {
        MissedSignalDetector detector = new MissedSignalDetector();
        Server server = new Server();
        try (Role stopper = new Role("stopper"); Role serve = new Role("serve")) {
            stopper.run(() -> detector.agentFlagStored(server, true, STOPPED));
            serve.run(() -> {
                detector.agentFlagStored(server, false, STOPPED);
                detector.agentFlagLoaded(server, false, STOPPED);
                detector.agentFlagLoaded(server, false, STOPPED);
                detector.agentFlagLoaded(server, true, STOPPED); // the stop's store landed after its hook
                detector.agentFlagLoaded(server, false, STOPPED); // whatever it reads after: it was reached
                detector.agentFlagLoaded(server, false, STOPPED);
            });
        }

        assertFalse(detector.analyze().hasIssues(), "the loop saw a stop in the end");
    }

    @Test
    void aLostStopIsSettledWhenItsRoundEnds() throws Exception {
        MissedSignalDetector detector = new MissedSignalDetector();
        Server server = new Server();
        try (Role stopper = new Role("stopper"); Role serve = new Role("serve")) {
            stopper.run(() -> detector.agentFlagStored(server, true, STOPPED));
            serve.run(() -> {
                detector.agentFlagStored(server, false, STOPPED);
                detector.agentFlagLoaded(server, false, STOPPED);
                detector.agentFlagLoaded(server, false, STOPPED);
            });
        }
        detector.markInvocationStart(); // the next round forgets the flags, not the finding

        assertTrue(detector.analyze().hasIssues());
    }

    @Test
    void anOwnerPastTheCapIsNotFollowed() throws InterruptedException {
        MissedSignalDetector detector = new MissedSignalDetector();
        for (int i = 0; i < LostStopFlags.MAX_FLAG_OWNERS; i++) {
            detector.agentFlagStored(new Server(), true, STOPPED);
        }
        Server late = new Server();
        on("stopper", () -> detector.agentFlagStored(late, true, STOPPED));
        on("serve", () -> {
            detector.agentFlagStored(late, false, STOPPED);
            detector.agentFlagLoaded(late, false, STOPPED);
            detector.agentFlagLoaded(late, false, STOPPED);
        });

        assertFalse(detector.analyze().hasIssues(), "memory is bounded: the 1,025th object is not followed");
    }

    @Test
    void aFieldWhoseTypeCannotBeLoadedIsNoFlagAndThrowsNothing() {
        MissedSignalDetector detector = new MissedSignalDetector();
        // No such field: the lookup fails, the hook must still return normally.
        assertDoesNotThrow(() -> detector.agentFlagStored(new Server(), true, Server.class.getName() + ".absent"));
        assertDoesNotThrow(() -> detector.agentFlagStored(new Server(), true, "noDot"));
    }

    // ---- #2261: a loop that tests its stop flag once and then blocks -------------------------

    @Test
    void aLoopThatReadsOnceThenBlocksInsideTheClearingMethodIsReported() throws InterruptedException {
        MissedSignalDetector detector = new MissedSignalDetector();
        Server server = new Server();
        on("stopper", () -> detector.agentFlagStored(server, true, STOPPED));
        java.util.concurrent.CountDownLatch cleared = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Thread serve = new Thread(() -> serveOnceThenBlock(detector, server, cleared, release), "serve");
        serve.start();
        assertTrue(cleared.await(10, java.util.concurrent.TimeUnit.SECONDS));
        try {
            detector.markInvocationStart(); // the round ends with serve blocked in its accept()
        } finally {
            release.countDown();
            serve.join();
        }

        String text = detector.analyze().toString();
        assertTrue(text.contains("Server.stopped") && text.contains("serveOnceThenBlock"), text);
    }

    @Test
    void aClearingThreadBlockedOutsideTheMethodThatClearedIsNotReported() throws InterruptedException {
        MissedSignalDetector detector = new MissedSignalDetector();
        Server server = new Server();
        on("stopper", () -> detector.agentFlagStored(server, true, STOPPED));
        java.util.concurrent.CountDownLatch cleared = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Thread other = new Thread(() -> {
            clearAndReadOnce(detector, server); // returned: whatever it waits on next is not that loop
            cleared.countDown();
            awaitQuietly(release);
        }, "other");
        other.start();
        assertTrue(cleared.await(10, java.util.concurrent.TimeUnit.SECONDS));
        try {
            detector.markInvocationStart();
        } finally {
            release.countDown();
            other.join();
        }

        assertFalse(detector.analyze().hasIssues(), "the method that cleared the flag had returned");
    }

    @Test
    void thriftsPreServeClearingAndExecuteBlockingIsReported() throws InterruptedException {
        MissedSignalDetector detector = new MissedSignalDetector();
        Server server = new Server();
        on("stopper", () -> detector.agentFlagStored(server, true, STOPPED));
        java.util.concurrent.CountDownLatch tested = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Thread serve = new Thread(() -> {
            preServe(detector, server); // TThreadPoolServer 0.13+: the clear is in a helper that returns
            execute(detector, server, tested, release);
        }, "serve");
        serve.start();
        assertTrue(tested.await(10, java.util.concurrent.TimeUnit.SECONDS));
        try {
            detector.markInvocationStart();
        } finally {
            release.countDown();
            serve.join();
        }

        String text = detector.analyze().toString();
        assertTrue(text.contains("read it false in MissedSignalDetectorTest.execute"), text);
    }

    @Test
    void aWakeupFlagClearedTestedOnceAndBlockedOnIsNotAStop() throws InterruptedException {
        MissedSignalDetector detector = new MissedSignalDetector();
        Server server = new Server();
        // for (;;) { wakeup = false; runTasks(); if (!wakeup) select(); } after a submit set it
        on("submitter", () -> detector.agentFlagStored(server, true, WAKEUP));
        java.util.concurrent.CountDownLatch tested = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Thread loop = new Thread(() -> clearTestOnceAndBlock(detector, server, WAKEUP, 1, tested, release), "loop");
        loop.start();
        assertTrue(tested.await(10, java.util.concurrent.TimeUnit.SECONDS));
        try {
            detector.markInvocationStart();
        } finally {
            release.countDown();
            loop.join();
        }

        assertFalse(detector.analyze().hasIssues(), "the drain handled what the set signalled; one read is no proof");
    }

    @Test
    void aClearingThreadBlockedBeforeReadingTheFlagIsNotReported() throws InterruptedException {
        MissedSignalDetector detector = new MissedSignalDetector();
        Server server = new Server();
        on("stopper", () -> detector.agentFlagStored(server, true, STOPPED));
        java.util.concurrent.CountDownLatch tested = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Thread serve = new Thread(() -> clearTestOnceAndBlock(detector, server, STOPPED, 0, tested, release), "serve");
        serve.start();
        assertTrue(tested.await(10, java.util.concurrent.TimeUnit.SECONDS));
        try {
            detector.markInvocationStart();
        } finally {
            release.countDown();
            serve.join();
        }

        assertFalse(detector.analyze().hasIssues(), "it never tested the flag: nothing says it loops on it");
    }

    @Test
    void aStopInAClassNamedLikeAMonitorIsJudgedByItsOwnFrame() throws InterruptedException {
        MissedSignalDetector detector = new MissedSignalDetector();
        Server server = new Server();
        on("stopper", () -> detector.agentFlagStored(server, true, STOPPED));
        java.util.concurrent.CountDownLatch tested = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Thread supervisor = new Thread(() -> supervise(detector, server, tested, release), "supervisor");
        supervisor.start();
        assertTrue(tested.await(10, java.util.concurrent.TimeUnit.SECONDS));
        try {
            detector.markInvocationStart();
        } finally {
            release.countDown();
            supervisor.join();
        }

        assertFalse(detector.analyze().hasIssues(),
                "HealthMonitor.stop() returned; a site that skipped it would name supervise(), still running");
    }

    /** A long-lived caller of a stop() that checks once, then blocks on other work. */
    private static void supervise(MissedSignalDetector detector, Server server,
                                  java.util.concurrent.CountDownLatch tested,
                                  java.util.concurrent.CountDownLatch release) {
        HealthMonitor.stop(detector, server);
        tested.countDown();
        awaitQuietly(release);
    }

    /** Named like a monitor, which SiteCapture skips as library code. */
    static final class HealthMonitor {
        static void stop(MissedSignalDetector detector, Server server) {
            detector.agentFlagStored(server, false, STOPPED); // running = false
            detector.agentFlagLoaded(server, false, STOPPED); // assert !isRunning()
        }
    }

    private static void preServe(MissedSignalDetector detector, Server server) {
        detector.agentFlagStored(server, false, STOPPED);
    }

    private static void execute(MissedSignalDetector detector, Server server,
                                java.util.concurrent.CountDownLatch tested,
                                java.util.concurrent.CountDownLatch release) {
        detector.agentFlagLoaded(server, false, STOPPED); // while (!stopped_)
        tested.countDown();
        awaitQuietly(release); // accept()
    }

    private static void clearTestOnceAndBlock(MissedSignalDetector detector, Server server, String field, int reads,
                                              java.util.concurrent.CountDownLatch tested,
                                              java.util.concurrent.CountDownLatch release) {
        detector.agentFlagStored(server, false, field);
        for (int i = 0; i < reads; i++) {
            detector.agentFlagLoaded(server, false, field);
        }
        tested.countDown();
        awaitQuietly(release);
    }

    /** Thrift's serve(): stopped_ = false, one test of it, then a blocking accept(). */
    private static void serveOnceThenBlock(MissedSignalDetector detector, Server server,
                                           java.util.concurrent.CountDownLatch cleared,
                                           java.util.concurrent.CountDownLatch release) {
        detector.agentFlagStored(server, false, STOPPED);
        detector.agentFlagLoaded(server, false, STOPPED);
        cleared.countDown();
        awaitQuietly(release); // accept()
    }

    private static void clearAndReadOnce(MissedSignalDetector detector, Server server) {
        detector.agentFlagStored(server, false, STOPPED);
        detector.agentFlagLoaded(server, false, STOPPED);
    }

    // ---- #2262: a loop that sets running = true over a stop's false ------------------------------

    /**
     * Launches a loop thread the model orders after the calling thread, has {@code beforeTheLoop} run on
     * the calling thread once it is launched, then runs {@code loop} on it and waits for it.
     */
    private static void launchThen(Runnable beforeTheLoop, Runnable loop) throws InterruptedException {
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        Thread thread = new Thread(() -> {
            awaitQuietly(go); // nothing the model knows of: the program orders nothing here
            loop.run();
        }, "loop");
        HappensBefore.fork(thread);
        thread.start();
        beforeTheLoop.run();
        go.countDown();
        thread.join();
    }

    /** A detector whose flag gate an unrelated set opened, as any earlier loop start of the JVM does. */
    private static MissedSignalDetector following() {
        MissedSignalDetector detector = new MissedSignalDetector();
        detector.agentFlagStored(new Server(), true, STOPPED);
        return detector;
    }

    /** {@code void stop() { running = false; }}; the method name is what marks the store as a request. */
    private static void stop(MissedSignalDetector detector, Server server, String field) {
        detector.agentFlagStored(server, false, field);
    }

    /** {@code run() { running = true; while (running) ... }}, two passes. */
    private static void runLoop(MissedSignalDetector detector, Server server, String field) {
        detector.agentFlagStored(server, true, field);
        detector.agentFlagLoaded(server, true, field);
        detector.agentFlagLoaded(server, true, field);
    }

    @Test
    void aStopTheLoopSetsItsRunningFlagOverIsReported() throws InterruptedException {
        MissedSignalDetector detector = following();
        Server server = new Server();
        launchThen(() -> stop(detector, server, RUNNING), () -> runLoop(detector, server, RUNNING));

        MissedSignalDetector.MissedSignalReport report = detector.analyze();
        String text = report.toString();
        assertTrue(text.contains("Server.running set false by thread '" + Thread.currentThread().getName() + "'")
                && text.contains("set true by thread 'loop'") && text.contains("kept reading it true"), text);
        assertEquals(1, report.structuredViolations.size(), report.structuredViolations::toString);
        assertEquals("runLoop", report.structuredViolations.get(0).sites().get(0).methodName());
    }

    @Test
    void aLoopBlockedAfterOneTestOfItsRunningFlagIsReported() throws InterruptedException {
        MissedSignalDetector detector = following();
        Server server = new Server();
        java.util.concurrent.CountDownLatch tested = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        Thread loop = new Thread(() -> {
            awaitQuietly(go);
            acceptOnce(detector, server, tested, release);
        }, "loop");
        HappensBefore.fork(loop);
        loop.start();
        try {
            stop(detector, server, RUNNING);
            go.countDown();
            tested.await();
            String text = detector.analyze().toString();
            assertTrue(text.contains("Server.running") && text.contains("read it true in")
                    && text.contains("acceptOnce and was still inside it"), text);
        } finally {
            release.countDown();
            loop.join();
        }
    }

    private static void acceptOnce(MissedSignalDetector detector, Server server,
                                   java.util.concurrent.CountDownLatch tested,
                                   java.util.concurrent.CountDownLatch release) {
        detector.agentFlagStored(server, true, RUNNING);
        detector.agentFlagLoaded(server, true, RUNNING); // while (running)
        tested.countDown();
        awaitQuietly(release); // accept()
    }

    @Test
    void aStopBeforeTheLoopIsLaunchedIsARestart() throws InterruptedException {
        MissedSignalDetector detector = following();
        Server server = new Server();
        stop(detector, server, RUNNING); // close() of the last life, then start()
        launchThen(() -> { }, () -> runLoop(detector, server, RUNNING));

        assertFalse(detector.analyze().hasIssues(), "the launch orders the loop after the stop");
    }

    @Test
    void aStopByAThreadThatNeverSawTheLaunchIsNotJudged() throws InterruptedException {
        MissedSignalDetector detector = following();
        Server server = new Server();
        // synchronized stop() on one thread, then synchronized start() on another: the lock orders
        // them, and the model has no lock edges, so only a stop known to follow the launch counts.
        on("other", () -> stop(detector, server, RUNNING));
        launchThen(() -> { }, () -> runLoop(detector, server, RUNNING));

        assertFalse(detector.analyze().hasIssues(), detector.analyze()::toString);
    }

    private static void initialise(MissedSignalDetector detector, Server server) {
        detector.agentFlagStored(server, false, RUNNING);
    }

    @Test
    void anInitialisationToFalseIsNoStop() throws InterruptedException {
        MissedSignalDetector detector = following();
        Server server = new Server();
        // a server built after its loop thread was launched and handed over under a lock
        launchThen(() -> initialise(detector, server), () -> runLoop(detector, server, RUNNING));

        assertFalse(detector.analyze().hasIssues(), "the storing method is not named like a stop");
    }

    @Test
    void aStopThatComesAgainReachesTheRunningLoop() throws InterruptedException {
        MissedSignalDetector detector = following();
        Server server = new Server();
        launchThen(() -> stop(detector, server, RUNNING), () -> runLoop(detector, server, RUNNING));
        stop(detector, server, RUNNING);

        assertFalse(detector.analyze().hasIssues(), "the second stop is not overwritten");
    }

    @Test
    void aLoopThatReadsItsStopAfterAllLostNothing() throws InterruptedException {
        MissedSignalDetector detector = following();
        Server server = new Server();
        launchThen(() -> stop(detector, server, RUNNING), () -> {
            runLoop(detector, server, RUNNING);
            detector.agentFlagLoaded(server, false, RUNNING); // the stop's store landed after its hook
            detector.agentFlagLoaded(server, true, RUNNING);
            detector.agentFlagLoaded(server, true, RUNNING);
        });

        assertFalse(detector.analyze().hasIssues(), "the loop saw the stop");
    }

    @Test
    void aStopTheStarterOverwritesBeforeItLaunchesTheNextLoopIsARestart() throws InterruptedException {
        MissedSignalDetector detector = following();
        Server server = new Server();
        launchThen(() -> {
            stop(detector, server, RUNNING);
            detector.agentFlagStored(server, true, RUNNING); // start() { running = true; ... }
        }, () -> {
            detector.agentFlagLoaded(server, true, RUNNING);
            detector.agentFlagLoaded(server, true, RUNNING);
        });

        assertFalse(detector.analyze().hasIssues(), "one thread stopped and started it, in that order");
    }

    @Test
    void aFlagNotNamedLikeARunningLoopIsNotJudged() throws InterruptedException {
        MissedSignalDetector detector = following();
        Server server = new Server();
        launchThen(() -> stop(detector, server, WAKEUP), () -> runLoop(detector, server, WAKEUP));

        assertFalse(detector.analyze().hasIssues(), "wakeup = true is a signal, not a loop that starts");
    }

    @Test
    void aTaskThatHasEndedLaunchesNothing() throws Exception {
        MissedSignalDetector detector = following();
        Server server = new Server();
        try (Role worker = new Role("worker")) {
            HappensBefore.Stamp submitted = HappensBefore.taskSubmitted();
            worker.run(() -> HappensBefore.taskEnding(HappensBefore.taskStarting(submitted)));
            stop(detector, server, RUNNING); // knows that task's launch, not the next one's
            worker.run(() -> runLoop(detector, server, RUNNING)); // a task handed over by unwoven code
        }

        assertFalse(detector.analyze().hasIssues(), "the loop's own launch is unknown");
    }

    @Test
    void aTaskHandedToAPoolIsLaunchedWhereItWasSubmitted() throws Exception {
        MissedSignalDetector detector = following();
        Server server = new Server();
        try (Role worker = new Role("worker")) {
            HappensBefore.Stamp submitted = HappensBefore.taskSubmitted();
            stop(detector, server, RUNNING);
            worker.run(() -> {
                HappensBefore.Stamp outer = HappensBefore.taskStarting(submitted);
                runLoop(detector, server, RUNNING);
                HappensBefore.taskEnding(outer);
            });
        }

        assertTrue(detector.analyze().toString().contains("Server.running"), "submitted, stopped, then started");
    }

    @Test
    void aTaskRunInsideAnotherLeavesTheOuterLaunchKnown() throws Exception {
        MissedSignalDetector detector = following();
        Server server = new Server();
        try (Role worker = new Role("worker")) {
            HappensBefore.Stamp submitted = HappensBefore.taskSubmitted();
            stop(detector, server, RUNNING);
            worker.run(() -> {
                HappensBefore.Stamp outer = HappensBefore.taskStarting(submitted);
                HappensBefore.Stamp inline = HappensBefore.taskSubmitted(); // a direct executor
                HappensBefore.taskEnding(HappensBefore.taskStarting(inline));
                runLoop(detector, server, RUNNING);
                HappensBefore.taskEnding(outer);
            });
        }

        assertTrue(detector.analyze().toString().contains("Server.running"), "still the outer task's launch");
    }

    @Test
    void aStopByAThreadStartedJustBeforeTheLoopIsNotJudged() throws InterruptedException {
        MissedSignalDetector detector = following();
        Server server = new Server();
        // stopper.start(); loop.start(): the stopper knows its own launch and nothing of the loop's
        Thread stopper = new Thread(() -> stop(detector, server, RUNNING), "stopper");
        HappensBefore.fork(stopper);
        launchThen(() -> {
            stopper.start();
            joinQuietly(stopper); // unknown to the model
        }, () -> runLoop(detector, server, RUNNING));

        assertFalse(detector.analyze().hasIssues(), detector.analyze()::toString);
    }

    @Test
    void aStartThatOnlySetsItsFlagRunsNoLoop() throws InterruptedException {
        MissedSignalDetector detector = following();
        Server server = new Server();
        launchThen(() -> stop(detector, server, RUNNING), () -> {
            open(detector, server); // open(); send(); send(): legal after a close()
            detector.agentFlagLoaded(server, true, RUNNING);
            detector.agentFlagLoaded(server, true, RUNNING);
        });

        assertFalse(detector.analyze().hasIssues(), detector.analyze()::toString);
    }

    /** {@code void open() { running = true; }}, which returns. */
    private static void open(MissedSignalDetector detector, Server server) {
        detector.agentFlagStored(server, true, RUNNING);
    }

    @Test
    void aStopBetweenTwoJobsOfOneWorkerIsNotTheSecondOnes() throws InterruptedException {
        MissedSignalDetector detector = following();
        Server server = new Server();
        java.util.concurrent.CountDownLatch firstDone = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch stopped = new java.util.concurrent.CountDownLatch(1);
        Thread worker = new Thread(() -> {
            runLoop(detector, server, RUNNING);
            initialise(detector, server); // the first job ends by itself
            firstDone.countDown();
            awaitQuietly(stopped);
            runLoop(detector, server, RUNNING);
        }, "worker");
        HappensBefore.fork(worker);
        worker.start();
        firstDone.await();
        stop(detector, server, RUNNING); // too late for the first job, which is over
        stopped.countDown();
        worker.join();

        assertFalse(detector.analyze().hasIssues(), detector.analyze()::toString);
    }

    @Test
    void initialisersTakeNoneOfTheRoundsRoom() throws InterruptedException {
        MissedSignalDetector detector = following();
        java.util.List<Server> built = new java.util.ArrayList<>(); // held, or their entries could be dropped
        for (int i = 0; i < 2 * LostStopFlags.MAX_FLAG_OWNERS; i++) {
            Server server = new Server();
            built.add(server);
            initialise(detector, server);
        }
        Server server = new Server();
        launchThen(() -> stop(detector, server, RUNNING), () -> runLoop(detector, server, RUNNING));

        assertTrue(detector.analyze().toString().contains("Server.running"), built.size() + " objects came first");
    }

    @Test
    void aLoopThatSetsItsFlagThroughItsOwnSetterIsReported() throws InterruptedException {
        MissedSignalDetector detector = following();
        SetterServer server = new SetterServer(detector);
        launchThen(server::stop, server::run);

        assertTrue(detector.analyze().toString().contains("SetterServer.running"), "the setter returned, its caller loops");
    }

    @Test
    void aStartThroughASetterRunsNoLoop() throws InterruptedException {
        MissedSignalDetector detector = following();
        SetterServer server = new SetterServer(detector);
        launchThen(server::stop, () -> {
            server.open(); // open() { setRunning(true); } has returned
            server.isRunning();
            server.isRunning();
        });

        assertFalse(detector.analyze().hasIssues(), detector.analyze()::toString);
    }

    @Test
    void aSetterCalledFromOutsideTheObjectRunsNoLoop() throws InterruptedException {
        MissedSignalDetector detector = following();
        SetterServer server = new SetterServer(detector);
        launchThen(server::stop, () -> {
            server.setRunning(true); // a caller that enables it, then uses it
            server.isRunning();
            server.isRunning();
        });

        assertFalse(detector.analyze().hasIssues(), detector.analyze()::toString);
    }

    @Test
    void aRestartThatStopsAgainFirstIsNotTheEarlierStopsLoss() throws InterruptedException {
        MissedSignalDetector detector = following();
        Server server = new Server();
        Object ticket = new Object();
        launchThen(() -> {
            stop(detector, server, RUNNING); // knows the launch
            Thread restarter = new Thread(() -> {
                stop(detector, server, RUNNING);
                HappensBefore.release(ticket); // hands the loop over
            }, "restarter");
            restarter.start();
            joinQuietly(restarter);
        }, () -> {
            HappensBefore.acquire(ticket);
            runLoop(detector, server, RUNNING);
        });

        assertFalse(detector.analyze().hasIssues(), detector.analyze()::toString);
    }

    @Test
    void enablingAnotherInstanceAndUsingItRunsNoLoop() throws InterruptedException {
        MissedSignalDetector detector = following();
        SetterServer server = new SetterServer(detector);
        launchThen(server::stop, () -> SetterServer.use(server));

        assertFalse(detector.analyze().hasIssues(), detector.analyze()::toString);
    }

    @Test
    void aStopThroughASetterNamedLikeOneIsReported() throws InterruptedException {
        MissedSignalDetector detector = following();
        SetterServer server = new SetterServer(detector);
        launchThen(server::onError, server::run);

        assertTrue(detector.analyze().toString().contains("SetterServer.running"), "setStopped() names the stop itself");
    }

    /** Sets and tests its running flag through its own accessors only. */
    static final class SetterServer {
        private static final String FIELD = SetterServer.class.getName() + ".running";
        volatile boolean running; // the detector follows only a boolean field the class declares
        private final MissedSignalDetector detector;

        SetterServer(MissedSignalDetector detector) {
            this.detector = detector;
        }

        void setRunning(boolean running) {
            detector.agentFlagStored(this, running, FIELD);
        }

        void isRunning() {
            detector.agentFlagLoaded(this, true, FIELD);
        }

        void stop() {
            setRunning(false);
        }

        void open() {
            setRunning(true);
        }

        void setStopped() {
            detector.agentFlagStored(this, false, FIELD);
        }

        void onError() {
            setStopped();
        }

        void send() {
            detector.agentFlagLoaded(this, true, FIELD); // if (!running) throw ...
        }

        static void use(SetterServer server) {
            server.setRunning(true);
            server.send();
            server.send();
        }

        void run() {
            setRunning(true);
            isRunning();
            isRunning();
        }
    }

    @Test
    void aStopFollowedByAnUnrelatedThreadsStopIsStillReported() throws InterruptedException {
        MissedSignalDetector detector = following();
        Server server = new Server();
        launchThen(() -> {
            stop(detector, server, RUNNING); // knows the launch
            Thread cleaner = new Thread(() -> stop(detector, server, RUNNING), "cleaner"); // knows nothing
            cleaner.start();
            joinQuietly(cleaner);
        }, () -> runLoop(detector, server, RUNNING));

        String text = detector.analyze().toString();
        assertTrue(text.contains("Server.running set false by thread '" + Thread.currentThread().getName() + "'"), text);
    }

    private static void joinQuietly(Thread thread) {
        try {
            thread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void onlyAWholeWordNamesARunningLoop() {
        for (String name : new String[] {"running", "run", "keepRunning", "running_", "is_running", "active"}) {
            assertTrue(LostStopFlags.namesARun("com.example.Server." + name), name);
        }
        for (String name : new String[] {"pruned", "truncated", "notRunning", "stopRunning", "ready", "inactive"}) {
            assertFalse(LostStopFlags.namesARun("com.example.Server." + name), name);
        }
    }

    private static void awaitQuietly(java.util.concurrent.CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
