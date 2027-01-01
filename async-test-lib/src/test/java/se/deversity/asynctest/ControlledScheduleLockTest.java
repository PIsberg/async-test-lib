package se.deversity.asynctest;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import se.deversity.asynctest.runner.ConcurrencyRunner;
import se.deversity.asynctest.telemetry.ControlledSchedule;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A controlled schedule knows which worker holds which lock (#1022).
 *
 * <p>A worker paused at a point inside {@code synchronized} still holds the monitor. The schedule
 * used to hand the round to a peer whose next step was entering that monitor; the peer blocked, the
 * waiting workers marked it escaped, and the round lost its exact replay. Every body that contends
 * on a lock paid an escape.
 *
 * <p>These bodies make the calls the agent weaves around a lock, by hand:
 * {@code TelemetryRegistry.monitorEntered} just before entering a {@code synchronized} block and
 * {@code monitorExited} just before leaving it, and {@code AgentLockHooks.lock}/{@code unlock} in
 * place of {@code Lock.lock()}/{@code unlock()}. The agent module's
 * {@code ControlledScheduleLockWeavingTest} runs the same shapes through the real weaver.
 */
class ControlledScheduleLockTest {

    private ch.qos.logback.classic.Logger runnerLog;
    private ListAppender<ILoggingEvent> appender;
    private Level previousLevel;

    @BeforeEach
    void captureRunnerLog() {
        LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
        runnerLog = context.getLogger(ConcurrencyRunner.class);
        previousLevel = runnerLog.getLevel();
        runnerLog.setLevel(Level.DEBUG);
        appender = new ListAppender<>();
        appender.setContext(context);
        appender.start();
        runnerLog.addAppender(appender);
    }

    @AfterEach
    void restore() {
        runnerLog.detachAppender(appender);
        appender.stop();
        runnerLog.setLevel(previousLevel);
    }

    private List<String> rounds() {
        return appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                .filter(m -> m.startsWith("runner.schedule.round")).toList();
    }

    private static AsyncTestConfig.Builder controlled(int threads, long seed) {
        return AsyncTestConfig.builder().threads(threads).invocations(1).replaySeed(seed)
                .controlledSchedule(true).timeoutMs(60_000).licenseMockMode(true);
    }

    private void assertNoRoundEscaped(int expectedRounds) {
        List<String> rounds = rounds();
        assertEquals(expectedRounds, rounds.size(), "one event per controlled round: " + rounds);
        assertTrue(rounds.stream().allMatch(m -> m.contains("escapes=0")),
                "a worker paused while holding a lock its peers need must not cost an escape: the "
                        + "schedule should run someone who can proceed instead. Rounds: " + rounds);
        assertTrue(rounds.stream().anyMatch(m -> !m.contains("switches=0")),
                "no round ever changed hands, so the test exercised nothing: " + rounds);
    }

    @Test
    void aWorkerPausedInsideASynchronizedBlockCostsNoEscape() throws Throwable {
        Object lock = new Object();
        for (long seed = 1; seed <= 20; seed++) {
            AtomicInteger inside = new AtomicInteger();
            int[] count = new int[1];
            AsyncTestRunner.run(controlled(3, seed).build(), () -> {
                AsyncTestContext.schedulePoint();
                TelemetryRegistry.monitorEntered(lock);
                synchronized (lock) {
                    assertEquals(1, inside.incrementAndGet(), "two workers inside one monitor");
                    int seen = count[0];
                    AsyncTestContext.schedulePoint();   // paused here, still holding the monitor
                    count[0] = seen + 1;
                    inside.decrementAndGet();
                    TelemetryRegistry.monitorExited(lock);
                }
            });
            assertEquals(3, count[0], "seed " + seed + ": the monitor guards the count");
        }
        assertNoRoundEscaped(20);
    }

    @Test
    void aWorkerPausedHoldingAReentrantLockCostsNoEscape() throws Throwable {
        ReentrantLock lock = new ReentrantLock();
        for (long seed = 1; seed <= 20; seed++) {
            int[] count = new int[1];
            AsyncTestRunner.run(controlled(3, seed).build(), () -> {
                AsyncTestContext.schedulePoint();
                AgentLockHooks.lock(lock);
                try {
                    int seen = count[0];
                    AsyncTestContext.schedulePoint();   // paused here, still holding the lock
                    count[0] = seen + 1;
                } finally {
                    AgentLockHooks.unlock(lock);
                }
            });
            assertEquals(3, count[0], "seed " + seed + ": the lock guards the count");
        }
        assertNoRoundEscaped(20);
    }

    @Test
    void aReentrantAcquisitionOfAHeldMonitorIsNotWaitedOn() throws Throwable {
        Object lock = new Object();
        for (long seed = 1; seed <= 10; seed++) {
            AsyncTestRunner.run(controlled(2, seed).build(), () -> {
                TelemetryRegistry.monitorEntered(lock);
                synchronized (lock) {
                    AsyncTestContext.schedulePoint();
                    TelemetryRegistry.monitorEntered(lock);
                    synchronized (lock) {           // the holder enters again: never blocks
                        AsyncTestContext.schedulePoint();
                        TelemetryRegistry.monitorExited(lock);
                    }
                    TelemetryRegistry.monitorExited(lock);
                }
            });
        }
        List<String> rounds = rounds();
        assertEquals(10, rounds.size(), rounds.toString());
        assertTrue(rounds.stream().allMatch(m -> m.contains("escapes=0")), rounds.toString());
    }

    @Test
    void aRealDeadlockStillDeadlocks_andTheRoundEndsInsteadOfHanging() {
        // Every ready worker waits on a lock another holds. The round must end (the runner's round
        // timeout) with the workers deadlocked on each other's monitors, where ThreadMXBean and
        // DeadlockDetector can see the cycle, never with the scheduler waiting forever. This guards
        // against a hang; it does not tell the grant fallback apart from its absence, because the
        // round timeout interrupts withheld workers into the same deadlock. The wait/notify test
        // below is the one the fallback decides.
        Object first = new Object();
        Object second = new Object();
        ThreadMXBean threads = ManagementFactory.getThreadMXBean();
        AtomicBoolean sawWorkersDeadlocked = new AtomicBoolean();
        AtomicBoolean watching = new AtomicBoolean(true);
        Thread watcher = new Thread(() -> {
            while (watching.get() && !sawWorkersDeadlocked.get()) {
                long[] ids = threads.findDeadlockedThreads();
                if (ids != null) {
                    for (ThreadInfo info : threads.getThreadInfo(ids)) {
                        if (info != null && info.getThreadName().startsWith("async-test-worker")) {
                            sawWorkersDeadlocked.set(true);
                        }
                    }
                }
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "deadlock-watcher");
        watcher.setDaemon(true);
        watcher.start();
        assertTimeoutPreemptively(Duration.ofSeconds(60), () -> {
            for (long seed = 1; seed <= 6; seed++) {
                AtomicInteger slot = new AtomicInteger();
                try {
                    AsyncTestRunner.run(controlled(2, seed).timeoutMs(2_000).build(), () -> {
                        boolean forward = slot.getAndIncrement() % 2 == 0;
                        Object a = forward ? first : second;
                        Object b = forward ? second : first;
                        TelemetryRegistry.monitorEntered(a);
                        synchronized (a) {
                            AsyncTestContext.schedulePoint();
                            TelemetryRegistry.monitorEntered(b);
                            synchronized (b) {
                                TelemetryRegistry.monitorExited(b);
                            }
                            TelemetryRegistry.monitorExited(a);
                        }
                    });
                } catch (Throwable expected) { // NOPMD - a deadlocked round fails; finishing is the point
                    // the round timed out or reported the deadlock
                }
            }
        });
        watching.set(false);
        assertTrue(sawWorkersDeadlocked.get(),
                "no seed in 1..6 left the workers deadlocked on each other's monitors, so the "
                        + "deadlock in the code under test never happened");
    }

    @Test
    void aWaitInsideAHeldMonitorDoesNotStallTheRound() throws Throwable {
        // Object.wait releases the monitor. Since #1048 the woven wait tells the table so, but a wait
        // the agent did not weave still leaves the waiter listed as the holder. With the waiter
        // blocked and the notifier the only ready worker, waiting on that stale hold, the round must
        // still go to the notifier, or correct wait/notify code would end in a round timeout.
        for (long seed = 1; seed <= 10; seed++) {
            Object monitor = new Object();
            boolean[] ready = new boolean[1];
            AtomicInteger slot = new AtomicInteger();
            AsyncTestRunner.run(controlled(2, seed).timeoutMs(10_000).build(), () -> {
                boolean waiter = slot.getAndIncrement() == 0;
                TelemetryRegistry.monitorEntered(monitor);
                synchronized (monitor) {
                    if (waiter) {
                        while (!ready[0]) {
                            AgentMonitorHooks.monitorWait(monitor);
                        }
                    } else {
                        ready[0] = true;
                        AgentMonitorHooks.monitorNotifyAll(monitor);
                    }
                    TelemetryRegistry.monitorExited(monitor);
                }
            });
        }
    }

    /**
     * A stale hold falls back in every round where the holder let the lock go, so a regression shows
     * in most of the rounds. One round may fall back for a hold that was real: a worker blocked for
     * a moment while it held the lock, before it reached the wait (a class loaded for the first time
     * on a busy runner), is escaped by watch() still holding it, and the grant to the peer waiting
     * for that lock is a correct fallback. That is the signature of the one CI failure, seed 1, the
     * method's first round (steps=4 switches=1 escapes=1 fallbacks=1), reproduced by a worker that
     * sleeps before its wait (#2048).
     */
    private void assertNoRoundFellBack(int expectedRounds) {
        List<String> rounds = rounds();
        assertEquals(expectedRounds, rounds.size(), "one event per controlled round: " + rounds);
        assertTrue(rounds.stream().filter(m -> !m.contains("fallbacks=0")).count() <= 1,
                "a round went to a worker waiting on a lock nobody really held, because the schedule"
                        + " still listed a holder that had let it go (#1048). Rounds: " + rounds);
    }

    @Test
    void aWovenWaitLetsTheMonitorGo() throws Throwable {
        // The waiter blocks in wait() and escapes; the notifier then waits at its monitorEntered
        // point. The monitor is free, so the notifier can proceed and the grant is an ordinary one,
        // not the everyone-is-waiting fallback a stale hold by the waiter forced.
        int waits = 0;
        for (long seed = 1; seed <= 20; seed++) {
            Object monitor = new Object();
            boolean[] ready = new boolean[1];
            AtomicInteger waited = new AtomicInteger();
            AtomicInteger slot = new AtomicInteger();
            AsyncTestRunner.run(controlled(2, seed).timeoutMs(10_000).build(), () -> {
                boolean waiter = slot.getAndIncrement() == 0;
                AsyncTestContext.schedulePoint();
                TelemetryRegistry.monitorEntered(monitor);
                synchronized (monitor) {
                    if (waiter) {
                        while (!ready[0]) {
                            waited.incrementAndGet();
                            AgentMonitorHooks.monitorWait(monitor);
                        }
                    } else {
                        ready[0] = true;
                        AgentMonitorHooks.monitorNotifyAll(monitor);
                    }
                    TelemetryRegistry.monitorExited(monitor);
                }
            });
            waits += waited.get();
        }
        assertTrue(waits > 0, "no seed made the waiter wait, so nothing was exercised");
        assertNoRoundFellBack(20);
    }

    /**
     * With {@code fields=true} alone (#2218): while a third worker can always run, no fallback hands the
     * round to the notifier, so only the hold the waiter gave back does.
     */
    @Test
    void aScheduledWaitLetsTheMonitorGoAndTakesEveryHoldAgain() throws Throwable {
        for (long seed = 1; seed <= 10; seed++) {
            Object lock = new Object();
            AtomicBoolean ready = new AtomicBoolean();
            AtomicInteger roles = new AtomicInteger();
            AtomicInteger heldAfter = new AtomicInteger(-1);
            AsyncTestRunner.run(controlled(3, seed).timeoutMs(10_000).build(), () -> {
                switch (roles.getAndIncrement()) {
                    case 0 -> {
                        TelemetryRegistry.monitorEntered(lock);
                        synchronized (lock) {
                            TelemetryRegistry.monitorEntered(lock);
                            synchronized (lock) {
                                do {
                                    AgentMonitorHooks.scheduledWait(lock, 60_000);
                                } while (!ready.get());
                                heldAfter.set(ControlledSchedule.releasingForWait(lock));
                                ControlledSchedule.reacquiredAfterWait(lock, heldAfter.get());
                                TelemetryRegistry.monitorExited(lock);
                            }
                            TelemetryRegistry.monitorExited(lock);
                        }
                    }
                    case 1 -> {
                        while (!ready.get()) {
                            AsyncTestContext.schedulePoint();
                        }
                    }
                    default -> {
                        TelemetryRegistry.monitorEntered(lock);
                        synchronized (lock) {
                            ready.set(true);
                            lock.notifyAll();
                            TelemetryRegistry.monitorExited(lock);
                        }
                    }
                }
            });
            assertEquals(2, heldAfter.get(), "seed " + seed + ": the waiter held the monitor twice");
        }
    }

    @Test
    void aWovenAwaitLetsTheLockGo() throws Throwable {
        // Condition.await releases the ReentrantLock it belongs to, as Object.wait releases a
        // monitor; the woven await hands the waiter's hold back for the duration, so the signaller
        // waiting to take the lock gets an ordinary grant (#1048).
        int waits = 0;
        for (long seed = 1; seed <= 20; seed++) {
            ReentrantLock lock = new ReentrantLock();
            Condition changed = lock.newCondition();
            boolean[] ready = new boolean[1];
            AtomicInteger waited = new AtomicInteger();
            AtomicInteger slot = new AtomicInteger();
            AsyncTestRunner.run(controlled(2, seed).timeoutMs(10_000).build(), () -> {
                boolean waiter = slot.getAndIncrement() == 0;
                AsyncTestContext.schedulePoint();
                AgentLockHooks.lock(lock);
                try {
                    if (waiter) {
                        while (!ready[0]) {
                            waited.incrementAndGet();
                            AgentMonitorHooks.conditionAwait(changed);
                        }
                    } else {
                        ready[0] = true;
                        changed.signalAll();
                    }
                } finally {
                    AgentLockHooks.unlock(lock);
                }
            });
            waits += waited.get();
        }
        assertTrue(waits > 0, "no seed made the waiter wait, so nothing was exercised");
        assertNoRoundFellBack(20);
    }

    /**
     * A counter whose increment is a {@code synchronized} method, with the calls the agent weaves at
     * its entry and before its return made by hand. The JVM takes the monitor from the access flag
     * before the first of them runs, so a peer entering while a paused worker holds it blocks where
     * no point can hold it back (#2112).
     */
    static final class MethodCounter {
        private int count;

        synchronized void increment() {
            TelemetryRegistry.methodMonitorEntered(this);
            int seen = count;
            AsyncTestContext.schedulePoint();   // paused here, holding the method's monitor
            count = seen + 1;
            TelemetryRegistry.methodMonitorExited(this);
        }

        synchronized int count() {
            return count;
        }
    }

    @Test
    void aWorkerBlockedEnteringASynchronizedMethodCostsNoEscape() throws Throwable {
        for (long seed = 1; seed <= 20; seed++) {
            MethodCounter counter = new MethodCounter();
            AsyncTestRunner.run(controlled(2, seed).build(), () -> {
                AsyncTestContext.schedulePoint();
                counter.increment();
                AsyncTestContext.schedulePoint();
            });
            assertEquals(2, counter.count(), "seed " + seed + ": the method's monitor guards the count");
        }
        assertNoRoundEscaped(20);
    }

    @Test
    void anUnwovenBlockOnAMonitorAPausedPeerHoldsStillCostsAnEscape() throws Throwable {
        // One worker holds the monitor through the woven method and pauses inside it; the other
        // enters the same monitor through a block nobody wove, so it runs its body unseen once the
        // monitor is free. However the schedule learns of the wait, that run must count.
        long escapes = 0;
        for (long seed = 1; seed <= 20; seed++) {
            MethodCounter counter = new MethodCounter();
            AtomicInteger slot = new AtomicInteger();
            int[] unwoven = new int[1];
            AsyncTestRunner.run(controlled(2, seed).build(), () -> {
                boolean woven = slot.getAndIncrement() == 0;
                AsyncTestContext.schedulePoint();
                if (woven) {
                    counter.increment();
                } else {
                    synchronized (counter) {
                        unwoven[0]++;
                    }
                }
                AsyncTestContext.schedulePoint();
            });
            escapes += escapesOfLastRound();
        }
        assertTrue(escapes > 0, "a worker ran an unwoven critical section unseen and no round said so: "
                + rounds());
    }

    @Test
    void aWovenMethodEnteredFromAnUnwovenBlockStillCostsAnEscape() throws Throwable {
        // The waiter blocked in an unwoven block, not at the method's entry: the woven entry call it
        // makes later is a nested one, after unseen code ran, and must not pass for the wait's end.
        long escapes = 0;
        for (long seed = 1; seed <= 20; seed++) {
            MethodCounter counter = new MethodCounter();
            AtomicInteger slot = new AtomicInteger();
            AsyncTestRunner.run(controlled(2, seed).build(), () -> {
                boolean woven = slot.getAndIncrement() == 0;
                AsyncTestContext.schedulePoint();
                if (woven) {
                    counter.increment();
                } else {
                    synchronized (counter) {
                        counter.increment();
                    }
                }
            });
            escapes += escapesOfLastRound();
            assertEquals(2, counter.count(), "seed " + seed);
        }
        assertTrue(escapes > 0, "a worker ran an unwoven critical section unseen and no round said so: "
                + rounds());
    }

    /** A woven synchronized method with no point inside: only its entry and exit calls. */
    static final class Touch {
        private int count;

        synchronized void touch() {
            TelemetryRegistry.methodMonitorEntered(this);
            count++;
            TelemetryRegistry.methodMonitorExited(this);
        }
    }

    @Test
    void anotherMonitorTakenInsideAnUnwovenCriticalSectionStillCostsAnEscape() throws Throwable {
        // The waiter got the monitor in a block nobody wove; the first the schedule hears of it is
        // the woven entry and exit of another monitor inside that block. That code ran unseen, so the
        // round must count it there, not take the entry for the end of the recorded wait.
        long escapes = 0;
        for (long seed = 1; seed <= 20; seed++) {
            MethodCounter counter = new MethodCounter();
            Touch other = new Touch();
            AtomicInteger slot = new AtomicInteger();
            AsyncTestRunner.run(controlled(2, seed).build(), () -> {
                boolean woven = slot.getAndIncrement() == 0;
                AsyncTestContext.schedulePoint();
                if (woven) {
                    counter.increment();
                } else {
                    synchronized (counter) {
                        other.touch();
                    }
                }
                AsyncTestContext.schedulePoint();
            });
            escapes += escapesOfLastRound();
            assertEquals(1, counter.count(), "seed " + seed);
        }
        assertTrue(escapes > 0, "a worker ran an unwoven critical section unseen and no round said so: "
                + rounds());
    }

    /** Records the order workers run their critical sections in, inside a woven synchronized method. */
    static final class TracingCounter {
        private final List<Integer> order = new java.util.ArrayList<>();

        synchronized void enter(int worker) {
            TelemetryRegistry.methodMonitorEntered(this);
            order.add(worker);
            AsyncTestContext.schedulePoint();
            order.add(worker);
            TelemetryRegistry.methodMonitorExited(this);
        }

        synchronized List<Integer> order() {
            return List.copyOf(order);
        }
    }

    @Test
    void aRoundWithNoEscapeReplaysTheSameOrderOfCriticalSections() throws Throwable {
        // Two entries per body, an unwoven spin between them: the worker that let the monitor
        // go may enter again before the waiter it was handed to wakes. Which comes first is the
        // JVM's choice, not the seed's, so a round where that race decided must count an escape.
        int compared = 0;
        for (long seed = 1; seed <= 20; seed++) {
            List<Integer> first = null;
            for (int run = 0; run < 3; run++) {
                TracingCounter counter = new TracingCounter();
                AtomicInteger slot = new AtomicInteger();
                // No pause in the first run, so the releasing worker tends to enter again first; a
                // pause in the others, so the waiter tends to wake first.
                long pauseNanos = run == 0 ? 0 : 2_000_000;
                AsyncTestRunner.run(controlled(2, seed).build(), () -> {
                    int me = slot.getAndIncrement();
                    AsyncTestContext.schedulePoint();
                    counter.enter(me);
                    long until = System.nanoTime() + pauseNanos;
                    while (System.nanoTime() < until) {
                        Thread.onSpinWait();
                    }
                    counter.enter(me);
                });
                if (escapesOfLastRound() > 0) {
                    continue;
                }
                List<Integer> order = counter.order();
                if (first == null) {
                    first = order;
                } else {
                    compared++;
                    assertEquals(first, order, "seed " + seed + " replayed with no escape, in another order");
                }
            }
        }
        assertTrue(compared > 0, "no seed replayed twice with no escape, so nothing was compared: " + rounds());
    }

    @Test
    void aRoundOfThreeWithNoEscapeReplaysTheSameOrderOfCriticalSections() throws Throwable {
        // With three workers two can be blocked on the monitor when its holder lets it go, and the
        // JVM, not the hand-over, picks which one gets it: such a round must count an escape, and
        // every round that counts none must replay.
        int compared = 0;
        for (long seed = 1; seed <= 20; seed++) {
            List<Integer> first = null;
            for (int run = 0; run < 3; run++) {
                TracingCounter counter = new TracingCounter();
                AtomicInteger slot = new AtomicInteger();
                AsyncTestRunner.run(controlled(3, seed).build(), () -> {
                    int me = slot.getAndIncrement();
                    AsyncTestContext.schedulePoint();
                    counter.enter(me);
                });
                if (escapesOfLastRound() > 0) {
                    continue;
                }
                List<Integer> order = counter.order();
                if (first == null) {
                    first = order;
                } else {
                    compared++;
                    assertEquals(first, order, "seed " + seed + " replayed with no escape, in another order");
                }
            }
        }
        assertTrue(compared > 0, "no seed replayed twice with no escape, so nothing was compared: " + rounds());
    }

    /** Entries per body in the test below: each is another chance to enter ahead of the waiter. */
    private static final int ENTRIES = 6;

    @Test
    void aWaiterTheReleasingWorkerEntersAheadOfIsNotLeftHoldingTheRound() throws Throwable {
        // The releasing worker enters the same method again at once, usually before the waiter the
        // monitor was handed to wakes: the JVM lets it. The waiter, granted the round while still
        // blocked, used to hold it for the whole stall bound before it was counted escaped, 500 ms
        // per contended round; the entry ahead of it must be counted when it happens.
        AsyncTestRunner.run(controlled(2, 0).build(), () -> new TracingCounter().enter(0)); // warm-up
        int slowRounds = 0;
        StringBuilder slow = new StringBuilder();
        for (long seed = 1; seed <= 40; seed++) {
            TracingCounter counter = new TracingCounter();
            AtomicInteger slot = new AtomicInteger();
            long started = System.nanoTime();
            AsyncTestRunner.run(controlled(2, seed).build(), () -> {
                int me = slot.getAndIncrement();
                AsyncTestContext.schedulePoint();
                for (int entry = 0; entry < ENTRIES; entry++) {
                    counter.enter(me);
                }
            });
            long millis = (System.nanoTime() - started) / 1_000_000;
            if (millis >= 400) {
                slowRounds++;
                slow.append(" seed ").append(seed).append(": ").append(millis).append(" ms");
            }
        }
        // Without the fix 11 of these 40 rounds took 510 ms or more on 16 cores; three slow rounds
        // are left to a busy runner.
        assertTrue(slowRounds <= 3, "rounds held up by a waiter granted while still blocked:" + slow);
    }

    @Test
    void aRoundTheJvmDecidedNamesTheAgentOptionThatLeavesItToTheSeed() throws Throwable {
        // Four workers entering one synchronized method back to back: two blocked at once, or one that
        // enters ahead of the waiter, comes up within a few runs (#2113). On seeds the runner draws: for
        // one the test names, a run that completes prints no line about it.
        java.io.PrintStream stderr = System.err;
        java.io.ByteArrayOutputStream said = new java.io.ByteArrayOutputStream();
        String hint = "where the JVM chose who enters a synchronized method, which the agent option synchronizedMethods=true";
        System.setErr(new java.io.PrintStream(said, true, java.nio.charset.StandardCharsets.UTF_8));
        try {
            for (int run = 0; run < 40 && !said.toString(java.nio.charset.StandardCharsets.UTF_8).contains(hint); run++) {
                TracingCounter counter = new TracingCounter();
                AtomicInteger slot = new AtomicInteger();
                AsyncTestRunner.run(AsyncTestConfig.builder().threads(4).invocations(1).controlledSchedule(true)
                        .timeoutMs(60_000).licenseMockMode(true).build(), () -> {
                    int me = slot.getAndIncrement();
                    for (int entry = 0; entry < ENTRIES; entry++) {
                        counter.enter(me);
                    }
                });
            }
        } finally {
            System.setErr(stderr);
        }
        assertTrue(said.toString(java.nio.charset.StandardCharsets.UTF_8).contains(hint),
                "rounds: " + rounds() + "\nsaid: " + said.toString(java.nio.charset.StandardCharsets.UTF_8));
    }

    /** Records its entry like {@link TracingCounter}, then leaves by an exception: no woven exit. */
    static final class ThrowingTracingCounter {
        private final List<Integer> order = new java.util.ArrayList<>();

        synchronized void enterThenThrow(int worker) {
            TelemetryRegistry.methodMonitorEntered(this);
            order.add(worker);
            AsyncTestContext.schedulePoint();   // paused here, holding the monitor
            order.add(worker);
            throw new IllegalStateException("leaves the monitor by an exception");
        }

        synchronized void enter(int worker) {
            TelemetryRegistry.methodMonitorEntered(this);
            order.add(worker);
            TelemetryRegistry.methodMonitorExited(this);
        }

        synchronized List<Integer> order() {
            return List.copyOf(order);
        }
    }

    @Test
    void aMonitorLeftByAnExceptionToARecordedWaiterIsCountedWhoeverGetsItNext() throws Throwable {
        // The throw frees the monitor at once, with no woven exit, while a peer is recorded waiting
        // on it. The thrower enters again after its catch, with no point between: which of the two
        // gets the monitor first is the JVM's choice, so it must count as an escape either way.
        int compared = 0;
        for (long seed = 1; seed <= 40; seed++) {
            List<Integer> first = null;
            for (int run = 0; run < 3; run++) {
                ThrowingTracingCounter counter = new ThrowingTracingCounter();
                AtomicInteger slot = new AtomicInteger();
                long pauseNanos = run == 0 ? 0 : 2_000_000;
                AsyncTestRunner.run(controlled(2, seed).build(), () -> {
                    int me = slot.getAndIncrement();
                    AsyncTestContext.schedulePoint();
                    try {
                        counter.enterThenThrow(me);
                    } catch (IllegalStateException expected) { // NOPMD - the throw is the scenario
                        // the monitor is free, unseen by the table
                    }
                    long until = System.nanoTime() + pauseNanos;
                    while (System.nanoTime() < until) {
                        Thread.onSpinWait();
                    }
                    counter.enter(me);
                });
                List<Integer> order = counter.order();
                // The thrower enters again with no point in between, so a peer entering in that gap
                // was already blocked on the monitor and won the JVM's race for it.
                if (!order.get(2).equals(order.get(0))) {
                    assertTrue(escapesOfLastRound() > 0, "seed " + seed + ": the waiter got the monitor the"
                            + " throw let go, ahead of the thrower, and no escape was counted: " + order);
                }
                if (escapesOfLastRound() > 0) {
                    continue;
                }
                if (first == null) {
                    first = order;
                } else {
                    compared++;
                    assertEquals(first, order, "seed " + seed + " replayed with no escape, in another order");
                }
            }
        }
        assertTrue(compared > 0, "no seed replayed twice with no escape, so nothing was compared: " + rounds());
    }

    @Test
    void aWaiterThatWaitsInUnwovenCodeDoesNotStallTheRound() {
        // The waiter gets the monitor in a block nobody wove and waits in it for a notify only its
        // peer, which needs a turn first, will send. Granted while it waits, it must not keep the turn.
        assertTimeoutPreemptively(Duration.ofSeconds(120), () -> {
            for (long seed = 1; seed <= 20; seed++) {
                MethodCounter counter = new MethodCounter();
                AtomicInteger slot = new AtomicInteger();
                boolean[] ready = new boolean[1];
                AsyncTestRunner.run(controlled(2, seed).timeoutMs(10_000).build(), () -> {
                    boolean woven = slot.getAndIncrement() == 0;
                    AsyncTestContext.schedulePoint();
                    if (woven) {
                        counter.increment();
                        AsyncTestContext.schedulePoint();
                        synchronized (counter) {
                            ready[0] = true;
                            counter.notifyAll();
                        }
                    } else {
                        synchronized (counter) {
                            while (!ready[0]) {
                                try {
                                    counter.wait();
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                    return;
                                }
                            }
                        }
                    }
                });
            }
        });
    }

    @Test
    void anUnwovenBlockThatEndsTheBodyStillCostsAnEscape() throws Throwable {
        // As above, with no point after the block: the worker's leave() is the first the schedule
        // hears of it again, and it ran its critical section unseen.
        long escapes = 0;
        for (long seed = 1; seed <= 20; seed++) {
            MethodCounter counter = new MethodCounter();
            AtomicInteger slot = new AtomicInteger();
            int[] unwoven = new int[1];
            AsyncTestRunner.run(controlled(2, seed).build(), () -> {
                boolean woven = slot.getAndIncrement() == 0;
                AsyncTestContext.schedulePoint();
                if (woven) {
                    counter.increment();
                } else {
                    synchronized (counter) {
                        unwoven[0]++;
                    }
                }
            });
            escapes += escapesOfLastRound();
        }
        assertTrue(escapes > 0, "a worker ran an unwoven critical section unseen and no round said so: "
                + rounds());
    }

    private long escapesOfLastRound() {
        List<String> rounds = rounds();
        String last = rounds.get(rounds.size() - 1);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("escapes=(\\d+)").matcher(last);
        assertTrue(m.find(), last);
        return Long.parseLong(m.group(1));
    }

    /** A synchronized method that throws: no return instruction, so no woven monitor exit. */
    static final class Throwing {
        synchronized void boom() {
            TelemetryRegistry.methodMonitorEntered(this);
            throw new IllegalStateException("leaves the monitor by an exception");
        }
    }

    @Test
    void aMonitorLeftByAnExceptionIsNotHeldForTheSchedule() throws Throwable {
        // The method's exit is never woven, so the table keeps the hold. Each worker re-confirms its
        // own holds at its next point, on its own thread, and the peer waiting to enter the same
        // monitor gets an ordinary grant instead of the fallback.
        for (long seed = 1; seed <= 20; seed++) {
            Throwing throwing = new Throwing();
            int[] count = new int[1];
            AsyncTestRunner.run(controlled(2, seed).build(), () -> {
                AsyncTestContext.schedulePoint();
                try {
                    throwing.boom();
                } catch (IllegalStateException expected) { // NOPMD - the throw is the scenario
                    // the monitor is released by the exception, unseen by the table
                }
                AsyncTestContext.schedulePoint();
                TelemetryRegistry.monitorEntered(throwing);
                synchronized (throwing) {
                    count[0]++;
                    TelemetryRegistry.monitorExited(throwing);
                }
            });
            assertEquals(2, count[0], "seed " + seed);
        }
        assertNoRoundFellBack(20);
    }
}
