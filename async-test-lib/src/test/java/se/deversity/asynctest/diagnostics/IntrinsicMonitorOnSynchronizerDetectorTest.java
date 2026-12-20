package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.report.Violation;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Exchanger;
import java.util.concurrent.Phaser;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.concurrent.locks.StampedLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IntrinsicMonitorOnSynchronizerDetectorTest {

    private final IntrinsicMonitorOnSynchronizerDetector detector = new IntrinsicMonitorOnSynchronizerDetector();

    private void enter(Object monitor, String name) {
        synchronized (monitor) {
            detector.recordMonitorEnter(monitor, name);
        }
    }

    private Violation only() {
        List<Violation> found = detector.analyze().structuredViolations;
        assertEquals(1, found.size(), () -> "one finding expected: " + found);
        return found.get(0);
    }

    @Test
    void aLockBothSynchronizedOnAndLockedIsBypassed() {
        ReentrantLock lock = new ReentrantLock();
        enter(lock, "orders");
        lock.lock();
        try {
            detector.recordApiUse(lock, "orders");
        } finally {
            lock.unlock();
        }

        Violation v = only();
        assertEquals("bypassedLock", v.attributes().get("issue"));
        assertEquals(IssueSeverity.HIGH, v.severity());
        assertTrue(v.message().contains("orders"), v::message);
        assertTrue(detector.analyze().toString().contains("lock()"), "the report names the fix");
    }

    @Test
    void theOrderOfTheTwoUsesDoesNotMatter() {
        StampedLock lock = new StampedLock();
        detector.recordApiUse(lock, "cache");
        enter(lock, "cache");

        assertEquals("bypassedLock", only().attributes().get("issue"));
    }

    private static List<Object> synchronizers() {
        ReentrantLock lock = new ReentrantLock();
        ReentrantReadWriteLock rw = new ReentrantReadWriteLock();
        return List.of(lock, lock.newCondition(), rw, rw.readLock(), rw.writeLock(), new StampedLock(),
                new StampedLock().asWriteLock(), new Semaphore(1), new CountDownLatch(1), new CyclicBarrier(2),
                new Phaser(), new Exchanger<String>());
    }

    @Test
    void synchronizingOnASynchronizerAloneIsMedium() {
        List<Object> all = synchronizers();
        for (Object synchronizer : all) {
            enter(synchronizer, synchronizer.getClass().getName());
        }

        List<Violation> found = detector.analyze().structuredViolations;
        for (Object synchronizer : all) {
            assertTrue(found.stream().anyMatch(v -> synchronizer.getClass().getName().equals(v.attributes().get("synchronizer"))),
                    () -> "not reported: " + synchronizer.getClass());
        }
        assertEquals(all.size(), found.size());
        for (Violation v : found) {
            assertEquals("monitorOnSynchronizer", v.attributes().get("issue"));
            assertEquals(IssueSeverity.MEDIUM, v.severity());
        }
    }

    /** A semaphore's API excludes nobody by itself, so the two uses side by side prove no lost exclusion. */
    @Test
    void aSemaphoreUsedBothWaysStaysMedium() {
        Semaphore permits = new Semaphore(1);
        enter(permits, "permits");
        detector.recordApiUse(permits, "permits");

        assertEquals(IssueSeverity.MEDIUM, only().severity());
    }

    @Test
    void waitOnAConditionWithoutItsMonitorThrowsAndIsHigh() {
        Condition ready = new ReentrantLock().newCondition();
        detector.recordMonitorCall(ready, "ready", "wait");

        Violation v = only();
        assertEquals("unheldMonitorCall", v.attributes().get("issue"));
        assertEquals(IssueSeverity.HIGH, v.severity());
        assertTrue(v.message().contains("IllegalMonitorStateException"), v::message);
        assertTrue(v.message().contains("wait"), v::message);
    }

    @Test
    void notifyOnAConditionOthersAwaitIsBypassed() {
        Condition ready = new ReentrantLock().newCondition();
        detector.recordApiUse(ready, "ready");
        synchronized (ready) {
            detector.recordMonitorCall(ready, "ready", "notifyAll");
        }

        Violation v = only();
        assertEquals("bypassedLock", v.attributes().get("issue"));
        assertTrue(v.message().contains("notifyAll"), v::message);
    }

    @Test
    void usingTheApiAloneIsSilent() {
        ReentrantLock lock = new ReentrantLock();
        detector.recordApiUse(lock, "orders");
        detector.recordApiUse(lock.newCondition(), "ready");

        assertFalse(detector.analyze().hasIssues());
        assertTrue(detector.analyze().toString().contains("clean"));
    }

    @Test
    void aPlainMonitorIsSilent() {
        Object monitor = new Object();
        enter(monitor, "lock");
        synchronized (monitor) {
            detector.recordMonitorCall(monitor, "lock", "notifyAll");
        }
        // Without the monitor, on an ordinary object, is NOTIFY_WITHOUT_MONITOR's finding.
        detector.recordMonitorCall(monitor, "lock", "notify");

        assertFalse(detector.analyze().hasIssues());
    }

    /** {@code synchronized (done) { while (!done.get()) done.wait(); }} is correct code. */
    @Test
    void anAtomicUsedAsAMonitorIsSilent() {
        AtomicBoolean done = new AtomicBoolean();
        enter(done, "done");
        detector.recordApiUse(done, "done");
        synchronized (done) {
            detector.recordMonitorCall(done, "done", "wait");
        }

        assertFalse(detector.analyze().hasIssues());
    }

    /** A class that implements a lock on its own monitor is how locks are written. */
    @Test
    void aClassOfTheUsersOwnGuardingItselfIsSilent() {
        ReentrantLock own = new ReentrantLock() {
            private static final long serialVersionUID = 1L;
        };
        enter(own, "own");
        detector.recordApiUse(own, "own");

        assertFalse(detector.analyze().hasIssues());
    }

    /** The JVM is asked: a recording made outside the block claims a monitor the thread does not hold. */
    @Test
    void aRecordedEntryWithoutTheMonitorIsNotBelieved() {
        detector.recordMonitorEnter(new ReentrantLock(), "orders");

        assertFalse(detector.analyze().hasIssues());
    }

    /** The agent records before the MONITORENTER, when the monitor is not held yet. */
    @Test
    void aWovenEntryNeedsNoHold() {
        detector.recordObservedMonitorEnter(new ReentrantLock());

        assertEquals("monitorOnSynchronizer", only().attributes().get("issue"));
    }

    @Test
    void nullsAreIgnored() {
        detector.recordMonitorEnter(null, "x");
        detector.recordObservedMonitorEnter(null);
        detector.recordMonitorCall(null, "x", "wait");
        detector.recordApiUse(null, "x");

        assertFalse(detector.analyze().hasIssues());
    }

    @Test
    void analysisIsRepeatableAndNamesTheThreads() {
        ReentrantLock lock = new ReentrantLock();
        enter(lock, "orders");

        assertEquals(detector.analyze().violations, detector.analyze().violations);
        assertTrue(only().message().contains(Thread.currentThread().getName()), () -> only().message());
    }

    @Test
    void theSynchronizerIsNotKeptAlive() throws InterruptedException {
        AbstractInstanceDetectorTest.assertNotRetained(ReentrantLock::new, lock -> enter(lock, null));
    }
}
