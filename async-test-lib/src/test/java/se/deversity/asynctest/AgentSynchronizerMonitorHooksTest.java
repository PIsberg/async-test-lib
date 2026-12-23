package se.deversity.asynctest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.report.Violation;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.concurrent.locks.StampedLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The hooks that feed {@code INTRINSIC_MONITOR_ON_SYNCHRONIZER} (#2231), called as woven code calls
 * them: a monitor entry, a wait or notify, and each way a lock or condition is used as intended.
 */
class AgentSynchronizerMonitorHooksTest {

    @BeforeEach
    void install() {
        AsyncTestContext.install(new AsyncTestContext(AsyncTestConfig.builder()
                .includes(new DetectorType[] {DetectorType.INTRINSIC_MONITOR_ON_SYNCHRONIZER}).build()));
    }

    @AfterEach
    void uninstall() {
        AsyncTestContext.uninstall();
    }

    private static List<Violation> findings() {
        return AsyncTestContext.intrinsicMonitorOnSynchronizerDetector().analyze().structuredViolations;
    }

    private static String onlyIssue() {
        List<Violation> found = findings();
        assertEquals(1, found.size(), found::toString);
        return (String) found.get(0).attributes().get("issue");
    }

    private static void enterMonitor(Object monitor) {
        TelemetryRegistry.monitorEntered(monitor);
        TelemetryRegistry.monitorExited(monitor);
    }

    @Test
    void aSynchronizedBlockOnALockTakenElsewhereIsBypassed() {
        ReentrantLock lock = new ReentrantLock();
        AgentLockHooks.lock(lock);
        AgentLockHooks.unlock(lock);
        enterMonitor(lock);

        assertEquals("bypassedLock", onlyIssue());
    }

    @Test
    void theMonitorFieldHookFeedsItToo() {
        ReentrantLock lock = new ReentrantLock();
        AgentMonitorHooks.monitorFieldEntered(lock, this, "Stock.lock");

        assertEquals("monitorOnSynchronizer", onlyIssue());
    }

    @Test
    void aReadWriteLockIsKnownThroughItsView() {
        ReentrantReadWriteLock owner = new ReentrantReadWriteLock();
        Lock write = AgentLockHooks.writeLock(owner);
        AgentLockHooks.lock(write);
        AgentLockHooks.unlock(write);
        enterMonitor(owner);

        assertEquals("bypassedLock", onlyIssue());
    }

    @Test
    void aStampedLockIsKnownByItsStamps() {
        StampedLock lock = new StampedLock();
        AgentLockHooks.unlockRead(lock, AgentLockHooks.readLock(lock));
        enterMonitor(lock);

        assertEquals("bypassedLock", onlyIssue());
    }

    @Test
    void waitOnAConditionWithoutItsMonitorIsReportedAndStillThrows() {
        Condition ready = new ReentrantLock().newCondition();

        assertThrows(IllegalMonitorStateException.class, () -> AgentMonitorHooks.monitorWait(ready));
        assertThrows(IllegalMonitorStateException.class, () -> AgentMonitorHooks.monitorWait(ready, 1L));
        assertThrows(IllegalMonitorStateException.class, () -> AgentMonitorHooks.monitorWait(ready, 1L, 1));
        assertEquals("unheldMonitorCall", onlyIssue());
        assertEquals("wait", findings().get(0).attributes().get("operations"));
    }

    @Test
    void notifyOnAConditionThatIsAlsoSignalledIsBypassed() {
        ReentrantLock lock = new ReentrantLock();
        Condition ready = lock.newCondition();
        lock.lock();
        try {
            AgentMonitorHooks.conditionSignal(ready);
            AgentMonitorHooks.conditionSignalAll(ready);
        } finally {
            lock.unlock();
        }
        synchronized (ready) {
            AgentMonitorHooks.monitorNotify(ready);
            AgentMonitorHooks.monitorNotifyAll(ready);
        }

        assertEquals("bypassedLock", onlyIssue());
        assertEquals("notify/notifyAll", findings().get(0).attributes().get("operations"));
    }

    @Test
    void anAwaitCountsAsTheConditionsOwnApi() throws InterruptedException {
        ReentrantLock lock = new ReentrantLock();
        Condition ready = lock.newCondition();
        lock.lock();
        try {
            AgentMonitorHooks.conditionAwait(ready, 1, TimeUnit.MILLISECONDS);
        } finally {
            lock.unlock();
        }
        enterMonitor(ready);

        assertEquals("bypassedLock", onlyIssue());
    }

    @Test
    void ordinaryMonitorsAndOrdinaryLockUseAreSilent() {
        enterMonitor(new Object());
        AgentMonitorHooks.synchronizerMonitorEntered(null);
        ReentrantLock lock = new ReentrantLock();
        AgentLockHooks.lock(lock);
        AgentLockHooks.unlock(lock);
        synchronized (this) {
            AgentMonitorHooks.monitorNotifyAll(this);
        }

        assertTrue(findings().isEmpty(), findings()::toString);
    }
}
