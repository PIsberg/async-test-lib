package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.report.Violation;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A park with a lock held, and one in a loop that nobody cleared the interrupt in (#2331). */
class LockSupportMisuseDetectorTest {

    private final LockSupportMisuseDetector detector = new LockSupportMisuseDetector();
    private final ReentrantLock lock = new ReentrantLock();

    @AfterEach
    void clear() {
        Thread.interrupted();
        HeldLocks.clear();
    }

    private List<Violation> findings() {
        return detector.analyze().structuredViolations;
    }

    private Violation theFinding(String issue) {
        assertEquals(1, findings().size(), findings()::toString);
        assertEquals(issue, findings().get(0).attributes().get("issue"));
        return findings().get(0);
    }

    /** A park that was given its permit first, so it returns. */
    private void park(Object held) {
        LockSupport.unpark(Thread.currentThread());
        detector.recordPark(held);
        LockSupport.park();
        detector.recordParkReturned();
    }

    /** What the woven call does, for a thread whose locks the agent saw. */
    private void wovenParkNanos() {
        detector.parks("LockSupport.parkNanos", true);
        LockSupport.parkNanos(1);
        detector.returned();
    }

    @Test
    void aParkWithALockHeldIsReported() {
        lock.lock();
        try {
            park(lock);
            park(lock);
        } finally {
            lock.unlock();
        }

        Violation v = theFinding("parkUnderLock");
        assertEquals(IssueSeverity.MEDIUM, v.severity());
        assertEquals("a ReentrantLock", v.attributes().get("lock"));
        assertEquals(2L, v.attributes().get("times"));
        assertTrue(v.message().contains("LockSupport.park at LockSupportMisuseDetectorTest.park("), v::message);
        assertTrue(detector.analyze().toString().contains("Condition.await()"), "the report names the fix");
    }

    @Test
    void soIsOneInsideAMonitor() {
        Object monitor = new Object();
        synchronized (monitor) {
            park(monitor);
        }

        assertEquals("the monitor of a Object", theFinding("parkUnderLock").attributes().get("lock"));
    }

    @Test
    void oneThatHoldsNothingIsSilent() {
        park(null);
        park(lock); // named, and not held
        lock.lock();
        lock.unlock();
        park(lock);

        assertTrue(findings().isEmpty(), findings()::toString);
        assertFalse(detector.analyze().toString().isBlank());
    }

    @Test
    void theInnermostLockTheThreadReallyHoldsIsNamed() {
        HeldLocks.acquired(lock);
        HeldLocks.acquired(new Object()); // a stale entry: nobody is inside it
        lock.lock();
        try {
            wovenParkNanos();
        } finally {
            lock.unlock();
        }

        Violation v = theFinding("parkUnderLock");
        assertEquals("a ReentrantLock", v.attributes().get("lock"));
        assertEquals("LockSupport.parkNanos", v.attributes().get("operation"));
    }

    @Test
    void aThreadThatIsStillParkedWithItIsReportedAsSuch() throws InterruptedException {
        Thread stuck = new Thread(() -> {
            lock.lock();
            try {
                detector.recordPark(lock);
                while (!Thread.currentThread().isInterrupted()) {
                    LockSupport.park();
                }
                detector.recordParkReturned();
            } finally {
                lock.unlock();
            }
        });
        stuck.start();
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (stuck.getState() != Thread.State.WAITING && System.nanoTime() < end) {
            Thread.sleep(1);
        }

        Violation v = theFinding("stillParkedUnderLock");
        assertEquals(IssueSeverity.HIGH, v.severity());
        assertTrue(v.message().contains("has not returned, with a ReentrantLock held (1 thread)"), v::message);
        assertTrue(v.message().contains("at LockSupportMisuseDetectorTest."), v::message);
        stuck.interrupt();
        stuck.join();
    }

    @Test
    void aLoopThatNeverClearsTheInterruptIsReported() {
        Thread.currentThread().interrupt();
        for (int i = 0; i < 10; i++) {
            wovenParkNanos();
        }

        Violation v = theFinding("interruptedSpin");
        assertEquals(IssueSeverity.HIGH, v.severity());
        assertEquals(10L, v.attributes().get("times"));
    }

    @Test
    void oneThatClearsItIsSilent() {
        boolean interrupted = false;
        for (int i = 0; i < 10; i++) {
            Thread.currentThread().interrupt();
            detector.recordPark(null);
            LockSupport.park();
            detector.recordParkReturned();
            detector.recordPark(null);
            LockSupport.unpark(Thread.currentThread());
            interrupted |= Thread.interrupted();
            detector.recordParkReturned();
            wovenParkNanos();
        }

        assertTrue(interrupted);
        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void threeParksAtThreePlacesAreNoLoop() {
        Thread.currentThread().interrupt();
        detector.recordPark(null);
        detector.recordParkReturned();
        detector.recordPark(null);
        detector.recordParkReturned();
        detector.recordPark(null);
        detector.recordParkReturned();

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void aParkThatWaitedInBetweenBeginsTheRowAnew() {
        for (int i = 0; i < 6; i++) {
            if (i % 3 == 2) {
                Thread.interrupted();
            } else {
                Thread.currentThread().interrupt();
            }
            wovenParkNanos();
        }

        assertTrue(findings().isEmpty(), "never three in a row: " + findings());
    }

    @Test
    void anInterruptedParkKeepsNobodyWaiting() {
        Thread.currentThread().interrupt();
        lock.lock();
        try {
            park(lock);
        } finally {
            lock.unlock();
        }

        assertTrue(findings().isEmpty(), findings()::toString);
    }
}
