package se.deversity.asynctest;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The hooks behind a woven {@code Object.wait}, {@code notify} and {@code notifyAll} (#694).
 *
 * <p>Two things are asserted directly rather than through a woven fixture. A hook must make the
 * call it replaced, exceptions included, because it runs in place of the caller's own instruction.
 * And what it records must be enough for the detector to separate an {@code if} wait from a loop's
 * with nothing else said, which is the sequence the agent module's {@code MissedSignalWeavingTest}
 * and its twin then produce from real bytecode.
 */
class AgentMonitorHooksTest {

    /** Long enough that a dropped delegation cannot be mistaken for a coarse clock. */
    private static final long WAIT_MILLIS = 50L;

    /** The floor asserted against, below the requested time only to absorb clock granularity. */
    private static final long FLOOR_MILLIS = 30L;

    private final Object monitor = new Object();

    @Test
    @DisplayName("the timed wait hooks wait for at least the time they were asked for")
    void timedWaitHooksWait() throws InterruptedException {
        long start = System.nanoTime();
        synchronized (monitor) {
            AgentMonitorHooks.monitorWait(monitor, WAIT_MILLIS);
        }
        long first = (System.nanoTime() - start) / 1_000_000L;

        start = System.nanoTime();
        synchronized (monitor) {
            AgentMonitorHooks.monitorWait(monitor, WAIT_MILLIS, 0);
        }
        long second = (System.nanoTime() - start) / 1_000_000L;

        assertTrue(first >= FLOOR_MILLIS, "wait(long) returned after " + first + "ms");
        assertTrue(second >= FLOOR_MILLIS, "wait(long, int) returned after " + second + "ms");
    }

    @Test
    @DisplayName("the notify hooks wake a thread waiting through the wait hook")
    void notifyHooksWakeAWaiter() throws InterruptedException {
        for (boolean all : new boolean[] {false, true}) {
            CountDownLatch woken = new CountDownLatch(1);
            Thread waiter = new Thread(() -> {
                synchronized (monitor) {
                    try {
                        AgentMonitorHooks.monitorWait(monitor);
                        woken.countDown();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            });
            waiter.start();
            while (waiter.getState() != Thread.State.WAITING) {
                Thread.onSpinWait();
            }
            synchronized (monitor) {
                if (all) {
                    AgentMonitorHooks.monitorNotifyAll(monitor);
                } else {
                    AgentMonitorHooks.monitorNotify(monitor);
                }
            }
            assertTrue(woken.await(10, TimeUnit.SECONDS),
                    (all ? "monitorNotifyAll" : "monitorNotify") + " must make the call it replaced");
            waiter.join();
        }
    }

    @Test
    @DisplayName("a call made without the monitor throws what the original call throws")
    void withoutTheMonitorTheHooksThrow() {
        assertThrows(IllegalMonitorStateException.class, () -> AgentMonitorHooks.monitorWait(monitor));
        assertThrows(IllegalMonitorStateException.class,
                () -> AgentMonitorHooks.monitorWait(monitor, 1L));
        assertThrows(IllegalMonitorStateException.class,
                () -> AgentMonitorHooks.monitorWait(monitor, 1L, 0));
        assertThrows(IllegalMonitorStateException.class, () -> AgentMonitorHooks.scheduledWait(monitor));
        assertThrows(IllegalMonitorStateException.class, () -> AgentMonitorHooks.scheduledWait(monitor, 1L));
        assertThrows(IllegalMonitorStateException.class, () -> AgentMonitorHooks.scheduledWait(monitor, 1L, 0));
        assertThrows(IllegalMonitorStateException.class,
                () -> AgentMonitorHooks.monitorNotify(monitor));
        assertThrows(IllegalMonitorStateException.class,
                () -> AgentMonitorHooks.monitorNotifyAll(monitor));
    }

    @Test
    @DisplayName("a wait with no back-edge after a lost notify is reported, and a loop's is not")
    void theRecordedSequenceSeparatesAnIfFromALoop() throws InterruptedException {
        assertTrue(missedSignalAfter(false), "if (!ready) wait() after a notify nobody heard");
        assertFalse(missedSignalAfter(true), "while (!ready) wait(): the back-edge confirms the loop");
    }

    /** Runs notify, then a timed wait, then optionally the back-edge, and {@return whether it is a finding}. */
    private boolean missedSignalAfter(boolean loop) throws InterruptedException {
        AsyncTestContext context =
                new AsyncTestContext(AsyncTestConfig.builder().detectMissedSignals(true).build());
        // Round start, then install, as the runner does: a thread with the context installed is a
        // body's, and the round lifecycle refuses a body (#947).
        context.markInvocationStart();
        AsyncTestContext.install(context);
        try {
            synchronized (monitor) {
                AgentMonitorHooks.monitorNotifyAll(monitor);
            }
            synchronized (monitor) {
                AgentMonitorHooks.monitorWait(monitor, 1L);
                if (loop) {
                    AgentMonitorHooks.loopBackEdge();
                }
            }
            return AsyncTestContext.missedSignalDetector().analyze().hasIssues();
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a wait its thread leaves with no back-edge is a spurious wakeup hazard, a loop's is not (#1255)")
    void anIfGuardedWaitIsASpuriousWakeupHazard() throws InterruptedException {
        // Only SPURIOUS_WAKEUP_HAZARD: the back-edge must reach it with MISSED_SIGNAL off.
        AsyncTestContext context = spuriousOnlyContext();
        AsyncTestContext.install(context);
        try {
            synchronized (monitor) {
                AgentMonitorHooks.monitorWait(monitor, 1L);
                AgentMonitorHooks.loopBackEdge(); // while (!ready) wait(1)
                AgentMonitorHooks.monitorWait(monitor, 1L);
                AgentMonitorHooks.loopBackEdge();
            }
            assertFalse(AsyncTestContext.spuriousWakeupHazardDetector().analyze().hasIssues(),
                    "a wait whose thread reached the loop's back-edge after waking is a loop's");

            synchronized (monitor) {
                AgentMonitorHooks.monitorWait(monitor, 1L); // if (!ready) wait(1)
            }
            assertTrue(AsyncTestContext.spuriousWakeupHazardDetector().analyze().hasIssues(),
                    "a wait its thread left with no back-edge is an if's");
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a back-edge in the next round does not excuse an if-guarded wait from this one (#1255)")
    void aRoundEndSettlesTheWait() throws InterruptedException {
        AsyncTestContext context = spuriousOnlyContext();
        AsyncTestContext.install(context);
        try {
            synchronized (monitor) {
                AgentMonitorHooks.monitorWait(monitor, 1L);
            }
            // The runner starts a round from its own thread, with no context installed.
            AsyncTestContext.uninstall();
            context.markInvocationStart();
            AsyncTestContext.install(context);
            AgentMonitorHooks.loopBackEdge();
            assertTrue(AsyncTestContext.spuriousWakeupHazardDetector().analyze().hasIssues(),
                    "the round that made the wait ended with no back-edge behind it");
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a wait that ends in InterruptedException is not judged (#1255)")
    void anInterruptedWaitIsNotJudged() {
        AsyncTestContext context = spuriousOnlyContext();
        AsyncTestContext.install(context);
        try {
            Thread.currentThread().interrupt();
            synchronized (monitor) {
                // A loop that leaves on interrupt never reaches its back-edge, and is no if.
                assertThrows(InterruptedException.class,
                        () -> AgentMonitorHooks.monitorWait(monitor, 1_000L));
            }
            assertFalse(AsyncTestContext.spuriousWakeupHazardDetector().analyze().hasIssues(),
                    "the wait never returned, so there was no wakeup to proceed on");
        } finally {
            Thread.interrupted();
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("an await behind an if after a signal nobody heard is a lost signal, a loop's is not (#1255)")
    void anIfGuardedAwaitAfterALostSignalIsReported() throws InterruptedException {
        assertTrue(lostConditionSignalAfter(false), "if (!ready) await(1ms) after a lost signalAll");
        assertFalse(lostConditionSignalAfter(true), "while (!ready) await(1ms): the back-edge confirms the loop");
    }

    @Test
    @DisplayName("an await whose timeout the caller handles at once is a loop's, an ignored one is not (#1501)")
    void aHandledAwaitTimeoutIsALoopsExit() throws InterruptedException {
        assertFalse(lostConditionSignalThen(Exit.TIMEOUT_TESTED),
                "while (!done) { if (!ready.await(1ms)) return; }: the caller ended its own loop");
        assertTrue(lostConditionSignalThen(Exit.TIMEOUT_IGNORED),
                "if (!done) ready.await(1ms); pops the result and stays the finding");
        assertTrue(AgentMonitorHooks.conditionAwaitResultTested(true),
                "with nothing pending, the hook hands the boolean back for the jump");
    }

    @Test
    @DisplayName("an await or a wait that ends in InterruptedException is not a lost signal (#1501)")
    void anInterruptedAwaitOrWaitIsNotALostSignal() throws InterruptedException {
        assertFalse(lostConditionSignalThen(Exit.INTERRUPTED),
                "while (!done) ready.await() cancelled by an interrupt never reaches its back-edge");

        AsyncTestContext context = new AsyncTestContext(
                AsyncTestConfig.builder().detectMissedSignals(true).build());
        AsyncTestContext.install(context);
        try {
            synchronized (monitor) {
                AgentMonitorHooks.monitorNotifyAll(monitor);      // nobody waits: lost
                for (int variant = 0; variant < 3; variant++) {
                    Thread.currentThread().interrupt();
                    int v = variant;
                    assertThrows(InterruptedException.class, () -> {
                        if (v == 0) {
                            AgentMonitorHooks.monitorWait(monitor);
                        } else if (v == 1) {
                            AgentMonitorHooks.monitorWait(monitor, 1_000L);
                        } else {
                            AgentMonitorHooks.monitorWait(monitor, 1_000L, 0);
                        }
                    });
                }
            }
            assertFalse(AsyncTestContext.missedSignalDetector().analyze().hasIssues(),
                    "each wait was cancelled, not woken");
        } finally {
            Thread.interrupted();
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("the call after a wait a marked loop encloses confirms it as the back-edge would (#1555)")
    void aReturnedEnclosedWaitIsConfirmedLikeABackEdge() throws InterruptedException {
        AsyncTestContext context = new AsyncTestContext(
                AsyncTestConfig.builder().detectMissedSignals(true).build());
        AsyncTestContext.install(context);
        try {
            synchronized (monitor) {
                AgentMonitorHooks.monitorNotifyAll(monitor);   // nobody waits: lost
                AgentMonitorHooks.monitorWait(monitor, 1L);    // while (!done) { wait(1); if (late) return; ... }
                AgentMonitorHooks.loopWaitReturned();          // what the weaver emits right after it
            }
            assertFalse(AsyncTestContext.missedSignalDetector().analyze().hasIssues(),
                    "the loop encloses the wait, so leaving past its goto is no if");
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    /** How the await after a lost signal ends. */
    private enum Exit { TIMEOUT_TESTED, TIMEOUT_IGNORED, INTERRUPTED }

    /** Signals, then awaits and leaves as {@code exit} says; {@return whether it is a finding} */
    private static boolean lostConditionSignalThen(Exit exit) throws InterruptedException {
        AsyncTestContext context = conditionOnlyContext();
        ReentrantLock lock = new ReentrantLock();
        Condition ready = lock.newCondition();
        AsyncTestContext.install(context);
        try {
            lock.lock();
            try {
                AgentMonitorHooks.conditionSignalAll(ready);
                switch (exit) {
                    case TIMEOUT_TESTED -> assertFalse(AgentMonitorHooks.conditionAwaitResultTested(
                            AgentMonitorHooks.conditionAwaitUntil(ready,
                                    new java.util.Date(System.currentTimeMillis() + 1))));
                    case TIMEOUT_IGNORED -> AgentMonitorHooks.conditionAwait(ready, 1L, TimeUnit.MILLISECONDS);
                    case INTERRUPTED -> {
                        Thread.currentThread().interrupt();
                        assertThrows(InterruptedException.class, () -> AgentMonitorHooks.conditionAwait(ready));
                        Thread.currentThread().interrupt();
                        assertThrows(InterruptedException.class,
                                () -> AgentMonitorHooks.conditionAwaitNanos(ready, 1_000_000L));
                    }
                }
            } finally {
                lock.unlock();
            }
            return AsyncTestContext.conditionVariableDetector().analyze().hasIssues();
        } finally {
            Thread.interrupted();
            AsyncTestContext.uninstall();
        }
    }

    /** Signals, then a timed await that runs out, then optionally the back-edge; {@return whether it is a finding} */
    private static boolean lostConditionSignalAfter(boolean loop) throws InterruptedException {
        AsyncTestContext context = conditionOnlyContext();
        ReentrantLock lock = new ReentrantLock();
        Condition ready = lock.newCondition();
        AsyncTestContext.install(context);
        try {
            lock.lock();
            try {
                AgentMonitorHooks.conditionSignalAll(ready);
                assertFalse(AgentMonitorHooks.conditionAwait(ready, 1L, TimeUnit.MILLISECONDS),
                        "nothing signals during the wait, so it must run out");
                if (loop) {
                    AgentMonitorHooks.loopBackEdge();
                }
            } finally {
                lock.unlock();
            }
            return AsyncTestContext.conditionVariableDetector().analyze().hasIssues();
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("an await behind an if that receives a signal of its own is not a lost signal (#1255)")
    void anAwaitThatIsSignalledIsNotReported() throws InterruptedException {
        AsyncTestContext context = conditionOnlyContext();
        ReentrantLock lock = new ReentrantLock();
        Condition ready = lock.newCondition();
        CountDownLatch woken = new CountDownLatch(1);
        Thread waiter = new Thread(() -> {
            AsyncTestContext.install(context);
            lock.lock();
            try {
                AgentMonitorHooks.conditionAwait(ready); // if (!ready) await(), with no lost signal before it
                woken.countDown();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                lock.unlock();
                AsyncTestContext.uninstall();
            }
        });
        waiter.start();
        AsyncTestContext.install(context);
        try {
            while (true) {
                lock.lock();
                try {
                    if (lock.hasWaiters(ready)) {
                        AgentMonitorHooks.conditionSignal(ready);
                        break;
                    }
                } finally {
                    lock.unlock();
                }
                Thread.onSpinWait();
            }
            assertTrue(woken.await(10, TimeUnit.SECONDS), "conditionSignal must make the call it replaced");
            waiter.join();
            assertFalse(AsyncTestContext.conditionVariableDetector().analyze().hasIssues(),
                    "the await received the signal it waited for");
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    /** {@return a context with only the condition variable detector, after its first round start} */
    private static AsyncTestContext conditionOnlyContext() {
        AsyncTestContext context = new AsyncTestContext(
                AsyncTestConfig.builder().detectConditionVariableIssues(true).build());
        context.markInvocationStart();
        return context;
    }

    /** {@return a context with only the spurious wakeup detector, after its first round start} */
    private static AsyncTestContext spuriousOnlyContext() {
        AsyncTestContext context = new AsyncTestContext(
                AsyncTestConfig.builder().detectSpuriousWakeupHazard(true).build());
        context.markInvocationStart();
        return context;
    }

    @Test
    @DisplayName("with no context installed the back-edge hook does nothing")
    void backEdgeWithoutAContextIsANoOp() {
        AgentMonitorHooks.loopBackEdge();
    }
}
