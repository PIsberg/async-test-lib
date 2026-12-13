package se.deversity.asynctest.agent;

import com.example.agentfixture.WaitHoldingMonitorBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.diagnostics.LockOrderValidator;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Pins that a thread blocked entering a {@code synchronized} block whose monitor a waiter holds
 * through its wait is reported (#2099), as a thread blocked on a {@code ReentrantLock} is since
 * #1972 ({@link WaitHoldingLockTest}). A monitor has no {@code hasQueuedThread}, so the finding
 * stands only when the JVM's lock info names the monitor as what the thread is blocked on when the
 * wait ends. With {@code fields=true}, the mode that calls a hook before every
 * {@code MONITORENTER}, and {@code collections=true}, which weaves {@code Object.wait}.
 *
 * <p>Nothing here depends on timing: the waiter waits up to 10 s, the signaller starts once the
 * waiter is parked, and the test ends the wait itself once the signaller is blocked.
 */
@Tag("e2e")
class WaitHoldingMonitorTest {

    private static final long WAIT_MILLIS = 10_000;
    private static final long DEADLINE_NANOS = 10_000_000_000L;

    @BeforeAll
    static void attachWithFieldWeaving() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported,
                "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");

        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,fields=true,collections=true");
    }

    private static void until(BooleanSupplier condition, String what) {
        long deadline = System.nanoTime() + DEADLINE_NANOS;
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "never happened: " + what);
            Thread.onSpinWait();
        }
    }

    private static Thread start(AsyncTestContext context, String name, Consumer<WaitHoldingMonitorBean> side,
                                WaitHoldingMonitorBean bean, AtomicReference<Throwable> failure) {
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

    private static LockOrderValidator.LockOrderReport analyse(AsyncTestContext context) {
        AsyncTestContext.install(context);
        try {
            return AsyncTestContext.lockOrderValidator().validateLockOrder();
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a signaller blocked entering a monitor its waiter holds through Object.wait is reported")
    void aMonitorHeldThroughAWaitIsReported() throws InterruptedException {
        WaitHoldingMonitorBean bean = new WaitHoldingMonitorBean();
        AsyncTestContext context = new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build());
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread waiting = start(context, "waiter", b -> {
            try {
                b.waitHoldingOuter(WAIT_MILLIS);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }, bean, failure);
        until(() -> waiting.getState() == Thread.State.TIMED_WAITING, "the waiter parks in its wait");
        Thread signalling = start(context, "signaller", WaitHoldingMonitorBean::notifyThroughOuter, bean, failure);
        until(() -> signalling.getState() == Thread.State.BLOCKED, "the signaller blocks entering outer");
        bean.notifySignal();
        waiting.join();
        signalling.join();
        assertTrue(failure.get() == null, () -> "a side failed: " + failure.get());

        String report = analyse(context).toString();
        assertTrue(report.contains("held by thread 'waiter' through a wait on Object")
                        && report.contains("thread 'signaller' blocked on it for "),
                "The waiter held outer through its wait while the signaller was blocked entering "
                        + "outer. Report: " + report);
    }

    @Test
    @DisplayName("a waiter that leaves the monitor before it waits is silent")
    void aWaiterThatLeavesTheMonitorFirstIsSilent() throws InterruptedException {
        WaitHoldingMonitorBean bean = new WaitHoldingMonitorBean();
        AsyncTestContext context = new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build());
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread waiting = start(context, "waiter", b -> {
            try {
                assertTrue(b.waitAfterLeavingOuter(WAIT_MILLIS),
                        "the signaller found outer free and notified the wait");
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }, bean, failure);
        until(() -> waiting.getState() == Thread.State.TIMED_WAITING, "the waiter parks in its wait");
        Thread signalling = start(context, "signaller", WaitHoldingMonitorBean::notifyThroughOuter, bean, failure);
        waiting.join();
        signalling.join();
        assertTrue(failure.get() == null, () -> "a side failed: " + failure.get());
        LockOrderValidator.LockOrderReport report = analyse(context);
        assertFalse(report.toString().contains("through a wait"), "outer was free while the waiter waited: " + report);
    }
}
