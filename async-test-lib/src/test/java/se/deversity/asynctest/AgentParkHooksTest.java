package se.deversity.asynctest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.HeldLocks;
import se.deversity.asynctest.report.Violation;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The hooks that feed {@code LOCK_SUPPORT_MISUSE} (#2331): each parks as the program asked, and is heard. */
class AgentParkHooksTest {

    private final ReentrantLock lock = new ReentrantLock();

    /** Each hook, by the name its finding should carry. All return: they are given a permit first. */
    private final Map<String, Runnable> hooks = new TreeMap<>(Map.of(
            "LockSupport.park 1", AgentSleepHooks::park,
            "LockSupport.park 2", () -> AgentSleepHooks.park(this),
            "LockSupport.parkNanos 1", () -> AgentSleepHooks.parkNanos(TimeUnit.SECONDS.toNanos(30)),
            "LockSupport.parkNanos 2", () -> AgentSleepHooks.parkNanos(this, TimeUnit.SECONDS.toNanos(30)),
            "LockSupport.parkUntil 1", () -> AgentSleepHooks.parkUntil(System.currentTimeMillis() + 30_000),
            "LockSupport.parkUntil 2", () -> AgentSleepHooks.parkUntil(this, System.currentTimeMillis() + 30_000)));

    @BeforeEach
    void install() {
        AsyncTestContext.install(new AsyncTestContext(AsyncTestConfig.builder()
                .includes(new DetectorType[] {DetectorType.LOCK_SUPPORT_MISUSE}).build()));
    }

    @AfterEach
    void uninstall() {
        Thread.interrupted();
        AsyncTestContext.uninstall();
    }

    private static List<Violation> findings() {
        return AsyncTestContext.lockSupportMisuseDetector().analyze().structuredViolations;
    }

    private void inside(Runnable call) {
        lock.lock();
        HeldLocks.acquired(lock);
        try {
            call.run();
        } finally {
            HeldLocks.released(lock);
            lock.unlock();
        }
    }

    @Test
    void eachUsesUpThePermitItWasGivenAndIsReportedUnderALock() {
        long began = System.nanoTime();
        hooks.values().forEach(hook -> {
            LockSupport.unpark(Thread.currentThread());
            inside(hook);
        });

        assertTrue(System.nanoTime() - began < TimeUnit.SECONDS.toNanos(20), "no hook took the program's permit");
        List<String> operations = findings().stream().map(v -> String.valueOf(v.attributes().get("operation"))).sorted().toList();
        assertEquals(hooks.keySet().stream().map(name -> name.substring(0, name.indexOf(' '))).toList(), operations);
    }

    @Test
    void noneIsReportedWithoutALock() {
        hooks.values().forEach(hook -> {
            LockSupport.unpark(Thread.currentThread());
            hook.run();
        });

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void eachReturnsAtOnceWhileTheInterruptIsSetAndLeavesItSet() {
        hooks.values().forEach(hook -> {
            Thread.currentThread().interrupt();
            for (int i = 0; i < 4; i++) {
                hook.run();
            }
            assertTrue(Thread.interrupted(), "the program has to see it");
        });

        assertEquals(6, findings().size(), findings()::toString);
        assertTrue(findings().stream().allMatch(v -> "interruptedSpin".equals(v.attributes().get("issue"))), findings()::toString);
    }

    @Test
    void theBlockerIsShown() throws InterruptedException {
        Thread parked = new Thread(() -> AgentSleepHooks.parkNanos(this, TimeUnit.SECONDS.toNanos(30)));
        parked.start();
        while (parked.getState() != Thread.State.TIMED_WAITING) {
            Thread.sleep(1);
        }

        assertSame(this, LockSupport.getBlocker(parked));
        LockSupport.unpark(parked);
        parked.join();
    }
}
