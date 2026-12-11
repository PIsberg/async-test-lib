package se.deversity.asynctest.agent;

import com.example.agentfixture.WaitHoldingLockBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.diagnostics.LockOrderValidator;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Pins that a thread blocked on a lock whose holder is waiting is reported (#1972): the lock was
 * held through the wait, so a signaller that needs it first cannot reach the waiter, and a timed
 * wait ends in a timeout instead of a hang that a thread dump would show. sshj's SFTP reader held
 * a stream lock through a 30 s key-exchange wait that the thread blocked on that lock had to
 * finish.
 *
 * <p>Nothing here depends on timing: each waiter waits up to 10 s, the signaller starts once the
 * waiter is parked, and the test ends the wait itself once the lock reports the signaller queued.
 */
@Tag("e2e")
class WaitHoldingLockTest {

    private static final long WAIT_MILLIS = 10_000;
    private static final long DEADLINE_NANOS = 10_000_000_000L;

    @BeforeAll
    static void attachWithLockWeaving() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported,
                "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");

        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,collections=true");
    }

    private static void until(BooleanSupplier condition, String what) {
        long deadline = System.nanoTime() + DEADLINE_NANOS;
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "never happened: " + what);
            Thread.onSpinWait();
        }
    }

    /** Starts a thread running {@code side}, inside {@code context} unless it is {@code null}. */
    private static Thread start(AsyncTestContext context, String name, Consumer<WaitHoldingLockBean> side,
                                WaitHoldingLockBean bean, AtomicReference<Throwable> failure) {
        Thread thread = new Thread(() -> {
            if (context != null) {
                AsyncTestContext.install(context);
            }
            try {
                side.accept(bean);
            } catch (Throwable t) { // NOPMD - handed to the test thread
                failure.set(t);
            } finally {
                if (context != null) {
                    AsyncTestContext.uninstall();
                }
            }
        }, name);
        thread.start();
        return thread;
    }

    private static LockOrderValidator.LockOrderReport analyse(AsyncTestContext context) {
        AsyncTestContext.install(context);
        try {
            return AsyncTestContext.lockOrderValidator().validateLockOrder();
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    /**
     * Runs the waiter in a run's context and, once it is parked, the signaller (in the same run, or
     * in none); once the lock has the signaller queued, {@code end} ends the wait. Returns the report.
     */
    private static LockOrderValidator.LockOrderReport run(Consumer<WaitHoldingLockBean> waiter,
                                                         Consumer<WaitHoldingLockBean> signaller,
                                                         boolean signallerInTheRun,
                                                         BiConsumer<WaitHoldingLockBean, Thread> end)
            throws InterruptedException {
        WaitHoldingLockBean bean = new WaitHoldingLockBean();
        AsyncTestContext context =
                new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build());
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread waiting = start(context, "waiter", waiter, bean, failure);
        until(() -> waiting.getState() == Thread.State.TIMED_WAITING, "the waiter parks in its wait");
        Thread signalling = start(signallerInTheRun ? context : null, "signaller", signaller, bean, failure);
        until(() -> bean.outerHasQueued(signalling), "the signaller queues on outer");
        end.accept(bean, waiting);
        waiting.join();
        signalling.join();
        assertTrue(failure.get() == null, () -> "a side failed: " + failure.get());
        return analyse(context);
    }

    private static Consumer<WaitHoldingLockBean> awaitHolding() {
        return bean -> {
            try {
                bean.awaitHoldingOuter(WAIT_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); // a wait ended by interrupt is still a wait
            }
        };
    }

    private static boolean reportsTheWait(LockOrderValidator.LockOrderReport report, String waiter,
                                          String waitedOn, String blocked) {
        String text = report.toString();
        return text.contains("held by thread '" + waiter + "' through a wait on " + waitedOn)
                && text.contains("thread '" + blocked + "' blocked on it for ");
    }

    @Test
    @DisplayName("a signaller blocked on a lock its waiter holds through a Condition await is reported")
    void aLockHeldThroughAnAwaitIsReported() throws InterruptedException {
        LockOrderValidator.LockOrderReport report = run(awaitHolding(), WaitHoldingLockBean::signalThroughOuter,
                true, (bean, waiter) -> bean.signalReady());
        assertTrue(reportsTheWait(report, "waiter", "ConditionObject", "signaller"),
                "The waiter held outer through its await while the signaller was queued on outer. "
                        + "Report: " + report);
        assertTrue(report.structuredViolations.stream()
                        .anyMatch(v -> v.message().contains("through a wait")),
                "the finding must reach the structured report too: " + report.structuredViolations);
    }

    @Test
    @DisplayName("a signaller blocked on a lock its waiter holds through Object.wait is reported")
    void aLockHeldThroughAMonitorWaitIsReported() throws InterruptedException {
        LockOrderValidator.LockOrderReport report = run(bean -> {
            try {
                bean.waitOnMonitorHoldingOuter(WAIT_MILLIS);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }, WaitHoldingLockBean::notifyThroughOuter, true, (bean, waiter) -> bean.notifyMonitor());
        assertTrue(reportsTheWait(report, "waiter", "Object", "signaller"), "Report: " + report);
    }

    @Test
    @DisplayName("a wait ended by an interrupt, with the signaller queued, is reported")
    void aWaitEndedByAnInterruptIsReported() throws InterruptedException {
        LockOrderValidator.LockOrderReport report = run(awaitHolding(), WaitHoldingLockBean::signalThroughOuter,
                true, (bean, waiter) -> waiter.interrupt());
        assertTrue(reportsTheWait(report, "waiter", "ConditionObject", "signaller"),
                "the hook ends the wait in its finally, so an await that throws is judged too: " + report);
    }

    @Test
    @DisplayName("a thread no run owns, blocked behind the run's waiter, is reported to the waiter's run")
    void aStrangerBlockedBehindTheRunsWaiterIsReported() throws InterruptedException {
        // sshj's transport reader is started by connect(), before any round: it works for no run.
        LockOrderValidator.LockOrderReport report = run(awaitHolding(), WaitHoldingLockBean::signalThroughOuter,
                false, (bean, waiter) -> bean.signalReady());
        assertTrue(reportsTheWait(report, "waiter", "ConditionObject", "signaller"),
                "The run's waiter held outer through its await; the thread blocked on outer works for "
                        + "no run and must not need to. Report: " + report);
    }

    @Test
    @DisplayName("the same wait on threads the run's code started, as sshj's readers are, is reported")
    void aLockHeldThroughAWaitOnThreadsTheRunStartedIsReported() throws InterruptedException {
        WaitHoldingLockBean bean = new WaitHoldingLockBean();
        AsyncTestContext context =
                new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build());
        AtomicReference<Throwable> failure = new AtomicReference<>();
        start(context, "worker", b -> {
            try {
                b.onThreadsOfItsOwn();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }, bean, failure).join();
        assertTrue(failure.get() == null, () -> "the worker failed: " + failure.get());
        LockOrderValidator.LockOrderReport report = analyse(context);
        assertTrue(reportsTheWait(report, "own-waiter", "ConditionObject", "own-signaller"),
                "Neither thread is a worker; both work for the run through the woven Thread.start, "
                        + "and their lock holds are known to HeldLocks only. Report: " + report);
    }

    @Test
    @DisplayName("a waiter that lets the lock go before it awaits is silent")
    void aWaiterThatReleasesTheLockFirstIsSilent() throws InterruptedException {
        WaitHoldingLockBean bean = new WaitHoldingLockBean();
        AsyncTestContext context =
                new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build());
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread waiting = start(context, "waiter", b -> {
            try {
                assertTrue(b.awaitAfterReleasingOuter(WAIT_MILLIS),
                        "the signaller found outer free and signalled the await");
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }, bean, failure);
        until(() -> waiting.getState() == Thread.State.TIMED_WAITING, "the waiter parks in its wait");
        Thread signalling = start(context, "signaller", WaitHoldingLockBean::signalThroughOuter, bean, failure);
        waiting.join();
        signalling.join();
        assertTrue(failure.get() == null, () -> "a side failed: " + failure.get());
        LockOrderValidator.LockOrderReport report = analyse(context);
        assertFalse(report.hasIssues(), "outer was free while the waiter waited: " + report);
    }
}
