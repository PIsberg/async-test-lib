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
 * <p>The waiter runs first; the signaller starts once the waiter has reached its wait, so the
 * signaller really blocks on {@code outer} in the buggy shape, and in the twin finds it free.
 */
@Tag("e2e")
class WaitHoldingLockTest {

    private static final long WAIT_MILLIS = 300;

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

    /** Starts a thread running {@code side} inside {@code context}. */
    private static Thread inContext(AsyncTestContext context, String name, Consumer<WaitHoldingLockBean> side,
                                    WaitHoldingLockBean bean, AtomicReference<Throwable> failure) {
        Thread thread = new Thread(() -> {
            AsyncTestContext.install(context);
            try {
                side.accept(bean);
            } catch (Throwable t) { // NOPMD - handed to the test thread
                failure.set(t);
            } finally {
                AsyncTestContext.uninstall();
            }
        }, name);
        thread.start();
        return thread;
    }

    /** Runs the waiter, then the signaller once the waiter waits, and returns the report. */
    private static LockOrderValidator.LockOrderReport run(Consumer<WaitHoldingLockBean> waiter,
                                                         Consumer<WaitHoldingLockBean> signaller)
            throws InterruptedException {
        WaitHoldingLockBean bean = new WaitHoldingLockBean();
        AsyncTestContext context =
                new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build());
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread waiting = inContext(context, "waiter", waiter, bean, failure);
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (!bean.waiting() && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        Thread.sleep(20); // the flag is set just before the wait: let the wait begin
        Thread signalling = inContext(context, "signaller", signaller, bean, failure);
        waiting.join();
        signalling.join();
        assertTrue(failure.get() == null, () -> "a side failed: " + failure.get());
        AsyncTestContext.install(context);
        try {
            return AsyncTestContext.lockOrderValidator().validateLockOrder();
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    private static Consumer<WaitHoldingLockBean> awaitHolding() {
        return bean -> {
            try {
                bean.awaitHoldingOuter(WAIT_MILLIS);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        };
    }

    private static boolean reportsTheWait(LockOrderValidator.LockOrderReport report, String waitedOn) {
        String text = report.toString();
        return text.contains("held by thread 'waiter' through a wait on " + waitedOn)
                && text.contains("thread 'signaller' blocked on it");
    }

    @Test
    @DisplayName("a signaller blocked on a lock its waiter holds through a Condition await is reported")
    void aLockHeldThroughAnAwaitIsReported() throws InterruptedException {
        LockOrderValidator.LockOrderReport report = run(awaitHolding(), WaitHoldingLockBean::signalThroughOuter);
        assertTrue(reportsTheWait(report, "ConditionObject"),
                "The waiter held outer through its await and the signaller blocked on outer until "
                        + "the await timed out. Report: " + report);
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
        }, WaitHoldingLockBean::notifyThroughOuter);
        assertTrue(reportsTheWait(report, "Object"), "Report: " + report);
    }

    @Test
    @DisplayName("the same wait on threads the run's code started, as sshj's readers are, is reported")
    void aLockHeldThroughAWaitOnThreadsTheRunStartedIsReported() throws InterruptedException {
        WaitHoldingLockBean bean = new WaitHoldingLockBean();
        AsyncTestContext context =
                new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build());
        AtomicReference<Throwable> failure = new AtomicReference<>();
        inContext(context, "worker", b -> {
            try {
                b.onThreadsOfItsOwn(WAIT_MILLIS);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }, bean, failure).join();
        assertTrue(failure.get() == null, () -> "the worker failed: " + failure.get());
        AsyncTestContext.install(context);
        LockOrderValidator.LockOrderReport report;
        try {
            report = AsyncTestContext.lockOrderValidator().validateLockOrder();
        } finally {
            AsyncTestContext.uninstall();
        }
        String text = report.toString();
        assertTrue(text.contains("held by thread 'own-waiter' through a wait on ConditionObject")
                        && text.contains("thread 'own-signaller' blocked on it"),
                "Neither thread is a worker; both work for the run through the woven Thread.start, "
                        + "and their lock holds are known to HeldLocks only. Report: " + report);
    }

    @Test
    @DisplayName("a thread no run owns, blocked behind the run's waiter, is reported to the waiter's run")
    void aStrangerBlockedBehindTheRunsWaiterIsReported() throws InterruptedException {
        WaitHoldingLockBean bean = new WaitHoldingLockBean();
        AsyncTestContext context =
                new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build());
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread waiting = inContext(context, "waiter", awaitHolding(), bean, failure);
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (!bean.waiting() && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        Thread.sleep(20);
        // sshj's transport reader is started by connect(), before any round: it works for no run.
        Thread stranger = new Thread(bean::signalThroughOuter, "stranger");
        stranger.start();
        waiting.join();
        stranger.join();
        assertTrue(failure.get() == null, () -> "the waiter failed: " + failure.get());
        AsyncTestContext.install(context);
        LockOrderValidator.LockOrderReport report;
        try {
            report = AsyncTestContext.lockOrderValidator().validateLockOrder();
        } finally {
            AsyncTestContext.uninstall();
        }
        assertTrue(report.toString().contains("held by thread 'waiter' through a wait on ConditionObject, "
                        + "and thread 'stranger' blocked on it"),
                "The run's waiter held outer through its await; the thread blocked on outer works for "
                        + "no run and must not need to. Report: " + report);
    }

    @Test
    @DisplayName("a waiter that lets the lock go before it awaits is silent")
    void aWaiterThatReleasesTheLockFirstIsSilent() throws InterruptedException {
        LockOrderValidator.LockOrderReport report = run(bean -> {
            try {
                assertTrue(bean.awaitAfterReleasingOuter(5_000),
                        "the signaller found outer free and signalled the await");
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }, WaitHoldingLockBean::signalThroughOuter);
        assertFalse(report.hasIssues(), "outer was free while the waiter waited: " + report);
    }
}
