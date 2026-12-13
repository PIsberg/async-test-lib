package se.deversity.asynctest.agent;

import com.example.agentfixture.WaitHoldingLockBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

@Tag("e2e")
/**
 * A lock held through a wait is still reported under {@code controlledSchedule = true} (#2099):
 * the signaller first waits for its turn inside the schedule, not in the lock's queue, and is then
 * handed the round (the waiter's timed await is an escape, or the held-lock fallback applies), so
 * it queues on the lock itself before the wait ends. Measured to settle the #2099 review comment
 * that a worker parked in the schedule would never be judged against the waiter.
 */
class WaitHoldingLockControlledScheduleTest {

    private static AsyncFindings findings;
    private static final WaitHoldingLockBean BEAN = new WaitHoldingLockBean();
    private static final AtomicInteger ARRIVED = new AtomicInteger();
    private static final AtomicReference<Thread> WAITER = new AtomicReference<>();

    @BeforeAll
    static void attach() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported, "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");
        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,collections=true");
        findings = AsyncFindings.collect();
    }

    @AsyncTest(threads = 2, invocations = 1, controlledSchedule = true, detectAll = true, timeoutMs = 30_000)
    void aLockHeldThroughAnAwaitUnderASchedule() throws InterruptedException {
        if (ARRIVED.getAndIncrement() % 2 == 0) {
            WAITER.set(Thread.currentThread());
            BEAN.awaitHoldingOuter(3_000);
        } else {
            long deadline = System.nanoTime() + 10_000_000_000L;
            while ((WAITER.get() == null || WAITER.get().getState() != Thread.State.TIMED_WAITING)
                    && System.nanoTime() < deadline) {
                Thread.sleep(1);
            }
            BEAN.signalThroughOuter();
        }
    }

    @AfterAll
    static void reported() {
        try {
            String all = String.valueOf(findings.violations());
            assertTrue(all.contains("through a wait"), "no held-through-wait finding under a controlled schedule: " + all);
        } finally {
            findings.close();
        }
    }
}
