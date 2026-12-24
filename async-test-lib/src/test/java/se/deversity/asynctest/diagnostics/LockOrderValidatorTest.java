package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;

import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.concurrent.locks.StampedLock;

import static org.junit.jupiter.api.Assertions.*;

class LockOrderValidatorTest {

    @Test
    void noRecordingsReturnNoIssues() {
        LockOrderValidator validator = new LockOrderValidator();
        LockOrderValidator.LockOrderReport report = validator.validateLockOrder();
        assertFalse(report.hasIssues());
    }

    @Test
    void consistentLockOrderNoIssues() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        Object lockA = new Object();
        Object lockB = new Object();

        Thread t1 = new Thread(() -> {
            validator.recordLockAcquisition(lockA);
            validator.recordLockAcquisition(lockB);
            validator.recordLockRelease(lockB);
            validator.recordLockRelease(lockA);
        });
        Thread t2 = new Thread(() -> {
            validator.recordLockAcquisition(lockA);
            validator.recordLockAcquisition(lockB);
            validator.recordLockRelease(lockB);
            validator.recordLockRelease(lockA);
        });

        t1.start();
        t1.join();
        t2.start();
        t2.join();

        LockOrderValidator.LockOrderReport report = validator.validateLockOrder();
        assertFalse(report.hasIssues());
    }

    @Test
    void inconsistentOrderDetected() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        Object lockA = new Object();
        Object lockB = new Object();

        Thread t1 = new Thread(() -> {
            validator.recordLockAcquisition(lockA);
            validator.recordLockAcquisition(lockB);
            validator.recordLockRelease(lockB);
            validator.recordLockRelease(lockA);
        });
        Thread t2 = new Thread(() -> {
            validator.recordLockAcquisition(lockB);
            validator.recordLockAcquisition(lockA);
            validator.recordLockRelease(lockA);
            validator.recordLockRelease(lockB);
        });

        t1.start();
        t1.join();
        t2.start();
        t2.join();

        LockOrderValidator.LockOrderReport report = validator.validateLockOrder();
        assertTrue(report.hasIssues());
        assertFalse(report.inconsistentOrderings.isEmpty());
    }

    @Test
    void nullLockHandled() {
        LockOrderValidator validator = new LockOrderValidator();
        assertDoesNotThrow(() -> validator.recordLockAcquisition(null));
        assertDoesNotThrow(() -> validator.recordLockRelease(null));
    }

    @Test
    void reportHasIssuesFalseWhenEmpty() {
        LockOrderValidator validator = new LockOrderValidator();
        LockOrderValidator.LockOrderReport report = validator.validateLockOrder();
        assertFalse(report.hasIssues());
        assertTrue(report.inconsistentOrderings.isEmpty());
        assertTrue(report.potentialDeadlockCycles.isEmpty());
    }

    @Test
    void reportToStringWithIssues() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        Object lockA = new Object();
        Object lockB = new Object();

        Thread t1 = new Thread(() -> {
            validator.recordLockAcquisition(lockA);
            validator.recordLockAcquisition(lockB);
            validator.recordLockRelease(lockB);
            validator.recordLockRelease(lockA);
        });
        Thread t2 = new Thread(() -> {
            validator.recordLockAcquisition(lockB);
            validator.recordLockAcquisition(lockA);
            validator.recordLockRelease(lockA);
            validator.recordLockRelease(lockB);
        });

        t1.start();
        t1.join();
        t2.start();
        t2.join();

        LockOrderValidator.LockOrderReport report = validator.validateLockOrder();
        String text = report.toString();
        assertNotNull(text);
        assertFalse(text.isBlank());
    }

    @Test
    void resetClearsState() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        Object lockA = new Object();
        Object lockB = new Object();

        Thread t1 = new Thread(() -> {
            validator.recordLockAcquisition(lockA);
            validator.recordLockAcquisition(lockB);
            validator.recordLockRelease(lockB);
            validator.recordLockRelease(lockA);
        });
        Thread t2 = new Thread(() -> {
            validator.recordLockAcquisition(lockB);
            validator.recordLockAcquisition(lockA);
            validator.recordLockRelease(lockA);
            validator.recordLockRelease(lockB);
        });

        t1.start();
        t1.join();
        t2.start();
        t2.join();

        assertTrue(validator.validateLockOrder().hasIssues());
        validator.reset();
        assertFalse(validator.validateLockOrder().hasIssues());
    }

    /**
     * Two locks whose identity hashes collide are still two locks. Keyed by class name plus
     * identity hash, one thread nesting {@code first} inside {@code a} and another nesting
     * {@code a} inside {@code second} read as one pair taken both ways round: a lock-order
     * inversion and a deadlock cycle that no two threads could ever form.
     */
    @Test
    void locksSharingAnIdentityHashAreNotMergedIntoAnInversion() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        java.util.List<Object> colliding = IdentityCollisions.pair(Object::new);
        Object first = colliding.get(0);
        Object second = colliding.get(1);
        Object a = new Object();

        Thread t1 = new Thread(() -> {
            validator.recordLockAcquisition(a);
            validator.recordLockAcquisition(first);
            validator.recordLockRelease(first);
            validator.recordLockRelease(a);
        });
        Thread t2 = new Thread(() -> {
            validator.recordLockAcquisition(second);
            validator.recordLockAcquisition(a);
            validator.recordLockRelease(a);
            validator.recordLockRelease(second);
        });
        t1.start();
        t1.join();
        t2.start();
        t2.join();

        LockOrderValidator.LockOrderReport report = validator.validateLockOrder();
        assertFalse(report.hasIssues(),
                "a -> first and second -> a involve three distinct locks and cannot deadlock: " + report);
    }

    /** Each colliding lock inverted against {@code a} is its own pair, printed on its own line. */
    @Test
    void twoInversionsOnLocksSharingAnIdentityHashPrintAsTwoLines() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        java.util.List<Object> colliding = IdentityCollisions.pair(Object::new);
        Object a = new Object();
        for (Object lock : colliding) {
            nestOnNewThread(validator, a, lock);
            nestOnNewThread(validator, lock, a);
        }

        LockOrderValidator.LockOrderReport report = validator.validateLockOrder();
        assertEquals(2, report.inconsistentOrderings.size(),
                "{a, first} and {a, second} are two inversions, even though first and second share "
                        + "an identity hash (#854): " + report);
        assertEquals(3, report.potentialDeadlockCycles.size(),
                "a, first and second are each on a cycle: " + report);
    }

    private static void nestOnNewThread(LockOrderValidator validator, Object outer, Object inner)
            throws InterruptedException {
        Thread thread = new Thread(() -> {
            validator.recordLockAcquisition(outer);
            validator.recordLockAcquisition(inner);
            validator.recordLockRelease(inner);
            validator.recordLockRelease(outer);
        });
        thread.start();
        thread.join();
    }

    /** The same shape on one lock is the real inversion, and still fires. */
    @Test
    void theSameLockTakenBothWaysRoundStillFires() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        Object shared = new Object();
        Object a = new Object();

        Thread t1 = new Thread(() -> {
            validator.recordLockAcquisition(a);
            validator.recordLockAcquisition(shared);
            validator.recordLockRelease(shared);
            validator.recordLockRelease(a);
        });
        Thread t2 = new Thread(() -> {
            validator.recordLockAcquisition(shared);
            validator.recordLockAcquisition(a);
            validator.recordLockRelease(a);
            validator.recordLockRelease(shared);
        });
        t1.start();
        t1.join();
        t2.start();
        t2.join();

        LockOrderValidator.LockOrderReport report = validator.validateLockOrder();
        assertEquals(1, report.inconsistentOrderings.size(), report.toString());
        assertFalse(report.potentialDeadlockCycles.isEmpty(), report.toString());
    }

    /** Runs {@code body} on a thread of its own and fails the test with what it threw. */
    private static void onNewThread(Runnable body) throws InterruptedException {
        Throwable[] failure = new Throwable[1];
        Thread thread = new Thread(() -> {
            try {
                body.run();
            } catch (Throwable t) { // NOPMD - handed to the test thread, which fails with it
                failure[0] = t;
            }
        });
        thread.start();
        thread.join();
        if (failure[0] != null) {
            fail("the body failed on its own thread", failure[0]);
        }
    }

    private static void nest(LockOrderValidator validator, Object... locks) {
        for (Object lock : locks) {
            validator.recordLockAcquisition(lock);
        }
        for (int i = locks.length - 1; i >= 0; i--) {
            validator.recordLockRelease(locks[i]);
        }
    }

    /**
     * A lock its owner's {@code close()} released nests nothing taken after the close (#2097):
     * the stale hold would invent the edge that, with the other thread's real nesting, reads as
     * an inversion of two locks never held together.
     */
    @Test
    void aLockItsOwnersCloseReleasedNestsNothingAfterIt() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        ClosingOwner owner = new ClosingOwner();
        Object other = new Object();
        onNewThread(() -> {
            validator.recordLockAcquisition(owner.lock);
            validator.recordOwnerClosed(owner);
            nest(validator, other);
        });
        onNewThread(() -> nest(validator, other, owner.lock));

        LockOrderValidator.LockOrderReport report = validator.validateLockOrder();
        assertFalse(report.hasIssues(), "the owner's close released its lock before the other was taken: " + report);
    }

    /** The twin: without the close, or with an unrelated object's close, the nesting is real. */
    @Test
    void aLockStillHeldAfterAnUnrelatedCloseStillNests() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        ClosingOwner owner = new ClosingOwner();
        Object other = new Object();
        onNewThread(() -> {
            validator.recordLockAcquisition(owner.lock);
            validator.recordOwnerClosed(new ClosingOwner.Unrelated());
            nest(validator, other);
        });
        onNewThread(() -> nest(validator, other, owner.lock));

        LockOrderValidator.LockOrderReport report = validator.validateLockOrder();
        assertFalse(report.inconsistentOrderings.isEmpty(), "the lock was still held: " + report);
    }

    /**
     * Both orders taken under one outer gate cannot deadlock: whoever holds the gate holds the
     * pair, so the two nestings are never in progress at once (#1242).
     */
    @Test
    void bothOrdersUnderOneGateAreSilent() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        Object gate = new Object();
        Object a = new Object();
        Object b = new Object();
        onNewThread(() -> nest(validator, gate, a, b));
        onNewThread(() -> nest(validator, gate, b, a));

        LockOrderValidator.LockOrderReport report = validator.validateLockOrder();
        assertFalse(report.hasIssues(), "a common gate lock orders the pair: " + report);
    }

    /** Two different gates do not order anything: the inversion is real and still fires. */
    @Test
    void bothOrdersUnderDifferentGatesStillFire() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        Object a = new Object();
        Object b = new Object();
        onNewThread(() -> nest(validator, new Object(), a, b));
        onNewThread(() -> nest(validator, new Object(), b, a));

        LockOrderValidator.LockOrderReport report = validator.validateLockOrder();
        assertEquals(1, report.inconsistentOrderings.size(), report.toString());
        assertFalse(report.potentialDeadlockCycles.isEmpty(), report.toString());
    }

    /** One thread taking both orders in turn cannot deadlock with itself (#1242). */
    @Test
    void oneThreadTakingBothOrdersIsSilent() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        Object a = new Object();
        Object b = new Object();
        onNewThread(() -> {
            nest(validator, a, b);
            nest(validator, b, a);
        });

        LockOrderValidator.LockOrderReport report = validator.validateLockOrder();
        assertFalse(report.hasIssues(), "both nestings came from one thread: " + report);
    }

    /**
     * The tryLock back-off (JCIP listing 13.3): an acquisition that cannot block never waits, so
     * it cannot be the waiting side of a cycle (#1242).
     */
    @Test
    void nonBlockingInnerAcquisitionsAreSilent() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        Object a = new Object();
        Object b = new Object();
        onNewThread(() -> {
            validator.recordLockAcquisition(a);
            validator.recordLockAcquisition(b, false);
            validator.recordLockRelease(b);
            validator.recordLockRelease(a);
        });
        onNewThread(() -> {
            validator.recordLockAcquisition(b);
            validator.recordLockAcquisition(a, false);
            validator.recordLockRelease(a);
            validator.recordLockRelease(b);
        });

        LockOrderValidator.LockOrderReport report = validator.validateLockOrder();
        assertFalse(report.hasIssues(), "neither inner acquisition could wait: " + report);
    }

    /**
     * A lock taken without blocking is still held: a blocking acquisition nested inside it is an
     * edge out of it, so the inversion against a thread that blocks the other way still fires.
     */
    @Test
    void aBlockingAcquisitionInsideATryLockedLockStillFires() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        Object a = new Object();
        Object b = new Object();
        onNewThread(() -> {
            validator.recordLockAcquisition(a, false);
            validator.recordLockAcquisition(b);
            validator.recordLockRelease(b);
            validator.recordLockRelease(a);
        });
        onNewThread(() -> nest(validator, b, a));

        LockOrderValidator.LockOrderReport report = validator.validateLockOrder();
        assertEquals(1, report.inconsistentOrderings.size(), report.toString());
    }

    /**
     * A reentrant hold released once is still held: the inversion behind it is as real as without
     * the reentrant hold (#1244).
     */
    @Test
    void anInversionBehindAReentrantHoldFires() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        Object a = new Object();
        Object b = new Object();
        onNewThread(() -> {
            validator.recordLockAcquisition(a);
            validator.recordLockAcquisition(a);
            validator.recordLockRelease(a); // a is still held once
            validator.recordLockAcquisition(b);
            validator.recordLockRelease(b);
            validator.recordLockRelease(a);
        });
        onNewThread(() -> nest(validator, b, a));

        LockOrderValidator.LockOrderReport report = validator.validateLockOrder();
        assertEquals(1, report.inconsistentOrderings.size(), report.toString());
    }

    /** A lock released before the next is taken imposes no order on it. */
    @Test
    void aReleasedLockRecordsNoEdge() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        Object a = new Object();
        Object b = new Object();
        onNewThread(() -> {
            validator.recordLockAcquisition(a);
            validator.recordLockRelease(a);
            validator.recordLockAcquisition(b);
            validator.recordLockRelease(b);
        });
        onNewThread(() -> nest(validator, b, a));

        assertFalse(validator.validateLockOrder().hasIssues());
    }

    /**
     * Re-entering a lock the thread already holds cannot block, so it is not nested inside the
     * locks taken since: {@code a, b, a} next to another thread's {@code a, b} is one order.
     */
    @Test
    void reenteringAHeldLockRecordsNoEdgeIntoIt() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        Object a = new Object();
        Object b = new Object();
        onNewThread(() -> nest(validator, a, b, a));
        onNewThread(() -> nest(validator, a, b));

        LockOrderValidator.LockOrderReport report = validator.validateLockOrder();
        assertFalse(report.hasIssues(), "re-entering a cannot wait for it: " + report);
    }

    /** Three threads closing a cycle through three locks is the dining-philosophers deadlock. */
    @Test
    void aThreeThreadCycleFires() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        Object a = new Object();
        Object b = new Object();
        Object c = new Object();
        onNewThread(() -> nest(validator, a, b));
        onNewThread(() -> nest(validator, b, c));
        onNewThread(() -> nest(validator, c, a));

        LockOrderValidator.LockOrderReport report = validator.validateLockOrder();
        assertTrue(report.inconsistentOrderings.isEmpty(), "no pair is inverted: " + report);
        assertEquals(3, report.potentialDeadlockCycles.size(), report.toString());
    }

    /** The same three edges from one thread, or under one gate, cannot deadlock. */
    @Test
    void aThreeLockCycleFromOneThreadOrUnderOneGateIsSilent() throws InterruptedException {
        LockOrderValidator oneThread = new LockOrderValidator();
        Object a = new Object();
        Object b = new Object();
        Object c = new Object();
        onNewThread(() -> {
            nest(oneThread, a, b);
            nest(oneThread, b, c);
            nest(oneThread, c, a);
        });
        assertFalse(oneThread.validateLockOrder().hasIssues());

        LockOrderValidator gated = new LockOrderValidator();
        Object gate = new Object();
        onNewThread(() -> nest(gated, gate, a, b));
        onNewThread(() -> nest(gated, gate, b, c));
        onNewThread(() -> nest(gated, gate, c, a));
        LockOrderValidator.LockOrderReport report = gated.validateLockOrder();
        assertFalse(report.hasIssues(), report.toString());
    }

    /**
     * A synchronized method's exit is not woven on an exception, so its hold can go stale. A hold
     * the thread no longer has must not nest what it takes next (#1243).
     */
    @Test
    void aStaleMethodMonitorHoldRecordsNoEdge() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        Object monitor = new Object();
        Object b = new Object();
        onNewThread(() -> {
            validator.recordMethodMonitorAcquisition(monitor); // never released, never really held
            nest(validator, b);
        });
        onNewThread(() -> nest(validator, b, monitor));

        LockOrderValidator.LockOrderReport report = validator.validateLockOrder();
        assertFalse(report.hasIssues(), "the monitor was not held when b was taken: " + report);
    }

    /** A method monitor the thread really holds nests what it takes, like any other lock. */
    @Test
    void aHeldMethodMonitorNestsWhatItTakes() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        Object monitor = new Object();
        Object b = new Object();
        onNewThread(() -> {
            synchronized (monitor) {
                validator.recordMethodMonitorAcquisition(monitor);
                nest(validator, b);
                validator.recordLockRelease(monitor);
            }
        });
        onNewThread(() -> nest(validator, b, monitor));

        LockOrderValidator.LockOrderReport report = validator.validateLockOrder();
        assertEquals(1, report.inconsistentOrderings.size(), report.toString());
    }

    /**
     * {@code Object.wait} lets every hold of the monitor go and takes them all back: after the
     * matching exits the monitor is free and nests nothing.
     */
    @Test
    void aWaitHandsBackEveryHoldAndTakesThemAgain() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        Object monitor = new Object();
        Object b = new Object();
        int[] holds = new int[1];
        onNewThread(() -> {
            validator.recordLockAcquisition(monitor);
            validator.recordLockAcquisition(monitor);
            holds[0] = validator.recordReleaseForWait(monitor);
            validator.recordReacquireAfterWait(monitor, holds[0]);
            validator.recordLockRelease(monitor);
            validator.recordLockRelease(monitor);
            nest(validator, b);
        });
        onNewThread(() -> nest(validator, b, monitor));

        assertEquals(2, holds[0]);
        assertFalse(validator.validateLockOrder().hasIssues());
    }

    /** The re-acquisition after a wait blocks, so it is nested inside whatever else is held. */
    @Test
    void theReacquisitionAfterAWaitIsNestedInsideOtherHolds() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        Object outer = new Object();
        Object monitor = new Object();
        onNewThread(() -> {
            validator.recordLockAcquisition(monitor);
            int holds = validator.recordReleaseForWait(monitor);
            validator.recordLockRelease(monitor); // not held while waiting: a no-op
            validator.recordLockAcquisition(outer);
            validator.recordReacquireAfterWait(monitor, holds);
            validator.recordLockRelease(monitor);
            validator.recordLockRelease(outer);
        });
        onNewThread(() -> nest(validator, monitor, outer));

        LockOrderValidator.LockOrderReport report = validator.validateLockOrder();
        assertEquals(1, report.inconsistentOrderings.size(), report.toString());
    }

    /** A condition's lock is found among the recorded holds, past a newer one it does not belong to (#1256). */
    @Test
    void aConditionsLockIsFoundAmongTheHolds() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        ReentrantLock outer = new ReentrantLock();
        ReentrantLock inner = new ReentrantLock();
        ReentrantReadWriteLock readWrite = new ReentrantReadWriteLock();
        Condition outerReady = outer.newCondition();
        Condition writeReady = readWrite.writeLock().newCondition();
        Condition unheld = new ReentrantLock().newCondition();
        Object[] found = new Object[3];
        onNewThread(() -> {
            outer.lock();
            inner.lock();
            readWrite.writeLock().lock();
            try {
                validator.recordLockAcquisition(outer);
                validator.recordLockAcquisition(inner);
                validator.recordLockAcquisition(readWrite); // the validator's identity for a view
                found[0] = validator.heldLockOf(outerReady);
                found[1] = validator.heldLockOf(writeReady);
                found[2] = validator.heldLockOf(unheld);
            } finally {
                readWrite.writeLock().unlock();
                inner.unlock();
                outer.unlock();
            }
        });

        assertSame(outer, found[0], "asked past inner and the read-write lock, which throw for it");
        assertSame(readWrite, found[1], "a write lock's condition belongs to its owner");
        assertNull(found[2], "a lock the thread does not hold is not its condition's lock here");
    }

    // ---- #1496: a Lock taken back after Condition.await() is still held ------------------------

    /** Takes {@code lock} as a condition wait does: released for the wait, taken back after it. */
    private static void waitOn(LockOrderValidator validator, Object lock) {
        int holds = validator.recordReleaseForWait(lock);
        validator.recordReacquireAfterWait(lock, holds);
    }

    @Test
    void aGateTakenBackAfterAConditionWaitStillGuardsWhatItNests() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        ReentrantLock gate = new ReentrantLock();
        Object a = new Object();
        Object b = new Object();
        onNewThread(() -> {
            gate.lock();
            try {
                validator.recordLockAcquisition(gate);
                waitOn(validator, gate);
                nest(validator, a, b);
                validator.recordLockRelease(gate);
            } finally {
                gate.unlock();
            }
        });
        onNewThread(() -> {
            gate.lock();
            try {
                nest(validator, gate, b, a);
            } finally {
                gate.unlock();
            }
        });

        LockOrderValidator.LockOrderReport report = validator.validateLockOrder();
        assertFalse(report.hasIssues(), "the first thread held the gate through its nesting; "
                + "Thread.holdsLock cannot see a ReentrantLock and must not drop it: " + report);
    }

    @Test
    void aLockTakenBackAfterAConditionWaitStillNestsTheNextLock() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        ReentrantLock outer = new ReentrantLock();
        Object inner = new Object();
        onNewThread(() -> {
            outer.lock();
            try {
                validator.recordLockAcquisition(outer);
                waitOn(validator, outer);
                validator.recordLockAcquisition(inner);
                validator.recordLockRelease(inner);
                validator.recordLockRelease(outer);
            } finally {
                outer.unlock();
            }
        });
        onNewThread(() -> nest(validator, inner, outer));

        LockOrderValidator.LockOrderReport report = validator.validateLockOrder();
        assertEquals(1, report.inconsistentOrderings.size(),
                "outer was held when inner was taken after the wait, so the two orders invert: " + report);
    }

    // ---- #1496: a read lock is shared, so it does not order two readers -------------------------

    @Test
    void twoReadersOfOneLockDoNotKeepEachOthersInversionApart() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        ReentrantReadWriteLock readWrite = new ReentrantReadWriteLock();
        Object a = new Object();
        Object b = new Object();
        onNewThread(() -> underReadWrite(validator, readWrite, true, a, b));
        onNewThread(() -> underReadWrite(validator, readWrite, true, b, a));

        LockOrderValidator.LockOrderReport report = validator.validateLockOrder();
        assertEquals(1, report.inconsistentOrderings.size(),
                "both threads can hold the read lock at once and deadlock on a and b: " + report);
    }

    @Test
    void aReaderAndAWriterOfOneLockDoKeepEachOtherOut() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        ReentrantReadWriteLock readWrite = new ReentrantReadWriteLock();
        Object a = new Object();
        Object b = new Object();
        onNewThread(() -> underReadWrite(validator, readWrite, true, a, b));
        onNewThread(() -> underReadWrite(validator, readWrite, false, b, a));

        LockOrderValidator.LockOrderReport report = validator.validateLockOrder();
        assertFalse(report.hasIssues(), "a writer excludes every reader, so the two orders never overlap: "
                + report);
    }

    @Test
    void aWriterThatDowngradedToReadingIsAReaderAgain() throws InterruptedException {
        // Write lock, then read lock, then the write lock released: the thread holds only the read
        // lock, which another reader holds at once, so the two inverted nestings can deadlock. The
        // hold stayed exclusive after the downgrade, which kept the inversion apart (#1510).
        LockOrderValidator validator = new LockOrderValidator();
        ReentrantReadWriteLock readWrite = new ReentrantReadWriteLock();
        Object a = new Object();
        Object b = new Object();
        onNewThread(() -> {
            validator.recordLockAcquisition(readWrite, true, false); // writeLock()
            validator.recordLockAcquisition(readWrite, true, true);  // readLock() while writing
            validator.recordLockRelease(readWrite, false);           // writeLock().unlock(): downgraded
            nest(validator, a, b);
            validator.recordLockRelease(readWrite, true);
        });
        onNewThread(() -> underReadWrite(validator, readWrite, true, b, a));

        LockOrderValidator.LockOrderReport report = validator.validateLockOrder();
        assertEquals(1, report.inconsistentOrderings.size(),
                "after the downgrade both threads read, so their nestings overlap: " + report);
    }

    @Test
    void aWriterThatAlsoReadsIsStillAWriter() throws InterruptedException {
        // The twin: the read lock released first leaves the write lock, which keeps the reader out.
        LockOrderValidator validator = new LockOrderValidator();
        ReentrantReadWriteLock readWrite = new ReentrantReadWriteLock();
        Object a = new Object();
        Object b = new Object();
        onNewThread(() -> {
            validator.recordLockAcquisition(readWrite, true, false);
            validator.recordLockAcquisition(readWrite, true, true);
            validator.recordLockRelease(readWrite, true);            // readLock().unlock(): still writing
            nest(validator, a, b);
            validator.recordLockRelease(readWrite, false);
        });
        onNewThread(() -> underReadWrite(validator, readWrite, true, b, a));

        assertFalse(validator.validateLockOrder().hasIssues(), "a writer excludes the reader");
    }

    /** Nests {@code locks} under {@code readWrite}, held for reading or for writing. */
    private static void underReadWrite(LockOrderValidator validator, ReentrantReadWriteLock readWrite,
                                       boolean reading, Object... locks) {
        validator.recordLockAcquisition(readWrite, true, reading); // the owner, as the agent passes it
        nest(validator, locks);
        validator.recordLockRelease(readWrite);
    }

    // ---- #1972: a lock held through a wait that another thread blocked on ----

    /** Records a wait on a monitor this thread holds, as a woven {@code Object.wait} does. */
    private static LockOrderValidator.HeldThroughWait waitOnAMonitor(LockOrderValidator validator) {
        Object monitor = new Object();
        synchronized (monitor) {
            return validator.recordWaitStarted(monitor);
        }
    }

    @Test
    void aMonitorWaitMadeWithoutTheMonitorRecordsNothing() {
        LockOrderValidator validator = new LockOrderValidator();
        ReentrantLock held = new ReentrantLock();
        held.lock();
        HeldLocks.acquired(held);
        try {
            assertNull(validator.recordWaitStarted(new Object()),
                    "Object.wait without the monitor throws and never waits");
        } finally {
            HeldLocks.released(held);
            held.unlock();
        }
    }

    /**
     * Holds {@code held} on this thread through a recorded wait while a thread named "blocked"
     * queues on it, ends the wait, and lets it go.
     *
     * @param queue whether the blocked thread really queues on the lock, or only looks and leaves
     */
    private static void blockBehindAWait(LockOrderValidator validator, ReentrantLock held, boolean queue)
            throws InterruptedException {
        held.lock();
        HeldLocks.acquired(held);
        Thread blocked;
        try {
            LockOrderValidator.HeldThroughWait wait = waitOnAMonitor(validator);
            assertNotNull(wait, "this thread holds a lock besides the monitor it waits on");
            blocked = new Thread(() -> {
                LockOrderValidator.blockingOn(held);
                if (queue) {
                    held.lock();
                    held.unlock();
                }
            }, "blocked");
            blocked.start();
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (queue ? !held.hasQueuedThread(blocked) : blocked.isAlive()) {
                assertTrue(System.nanoTime() < deadline, "the blocked thread never got where it was going");
                Thread.onSpinWait();
            }
            LockOrderValidator.recordWaitEnded(wait);
        } finally {
            HeldLocks.released(held);
            held.unlock();
        }
        blocked.join();
    }

    /** What the thread registered as about to enter the held monitor does next. */
    private enum Then { ENTER_IT, ENTER_ANOTHER, PARK }

    /**
     * Holds a monitor on this thread through a recorded wait while a thread named "blocked",
     * made by {@code builder}, registers as about to enter it and then does {@code then}; ends
     * the wait once that thread got there (#2099).
     */
    private static void blockBehindAMonitorWait(LockOrderValidator validator, Thread.Builder builder, Then then)
            throws InterruptedException {
        Object outer = new Object();
        Object another = new Object();
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger entered = new java.util.concurrent.atomic.AtomicInteger();
        Thread blocked;
        synchronized (outer) {
            synchronized (another) {
                HeldLocks.acquired(outer);
                try {
                    LockOrderValidator.HeldThroughWait wait = waitOnAMonitor(validator);
                    assertNotNull(wait, "this thread holds outer besides the monitor it waits on");
                    blocked = builder.name("blocked").start(() -> {
                        LockOrderValidator.blockingOn(outer);
                        switch (then) {
                            case ENTER_IT -> {
                                synchronized (outer) {
                                    entered.incrementAndGet();
                                }
                            }
                            case ENTER_ANOTHER -> {
                                synchronized (another) {
                                    entered.incrementAndGet();
                                }
                            }
                            case PARK -> {
                                try {
                                    release.await();
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                            }
                        }
                    });
                    Thread.State there = then == Then.PARK ? Thread.State.WAITING : Thread.State.BLOCKED;
                    long deadline = System.nanoTime() + 5_000_000_000L;
                    while (blocked.getState() != there) {
                        assertTrue(System.nanoTime() < deadline, "the blocked thread never got where it was going");
                        Thread.onSpinWait();
                    }
                    LockOrderValidator.recordWaitEnded(wait);
                } finally {
                    HeldLocks.released(outer);
                    release.countDown();
                }
            }
        }
        blocked.join();
    }

    @Test
    void aPlatformThreadBlockedEnteringAMonitorHeldThroughAWaitIsReported() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        blockBehindAMonitorWait(validator, Thread.ofPlatform(), Then.ENTER_IT);

        LockOrderValidator.LockOrderReport report = validator.validateLockOrder();
        assertEquals(1, report.locksHeldThroughWaits.size(), report.toString());
        assertTrue(report.locksHeldThroughWaits.iterator().next().contains("thread 'blocked' blocked on it for "),
                report.toString());
    }

    @Test
    void aVirtualThreadBlockedEnteringAMonitorHeldThroughAWaitIsReported() throws InterruptedException {
        // ThreadMXBean reports no virtual thread: the runner's default worker is confirmed by its
        // state, after a registration made right before entering the monitor the waiter holds.
        LockOrderValidator validator = new LockOrderValidator();
        blockBehindAMonitorWait(validator, Thread.ofVirtual(), Then.ENTER_IT);

        assertEquals(1, validator.validateLockOrder().locksHeldThroughWaits.size(),
                validator.validateLockOrder().toString());
    }

    @Test
    void aPlatformThreadBlockedOnAnotherMonitorIsSilent() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        blockBehindAMonitorWait(validator, Thread.ofPlatform(), Then.ENTER_ANOTHER);

        assertFalse(validator.validateLockOrder().hasIssues(), "its ThreadInfo names the other monitor");
    }

    @Test
    void aThreadThatRegisteredButIsNotBlockedIsSilent() throws InterruptedException {
        for (Thread.Builder builder : java.util.List.<Thread.Builder>of(Thread.ofPlatform(), Thread.ofVirtual())) {
            LockOrderValidator validator = new LockOrderValidator();
            blockBehindAMonitorWait(validator, builder, Then.PARK);

            assertFalse(validator.validateLockOrder().hasIssues(), builder.toString());
        }
    }

    @Test
    void aThreadQueuedOnALockHeldThroughAWaitWhenItEndsIsAPrompt() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        blockBehindAWait(validator, new ReentrantLock(), true);

        LockOrderValidator.LockOrderReport report = validator.validateLockOrder();
        assertEquals(1, report.locksHeldThroughWaits.size(), report.toString());
        String finding = report.locksHeldThroughWaits.iterator().next();
        assertTrue(finding.startsWith("ReentrantLock@1 was held by thread '" + Thread.currentThread().getName()
                + "' through a wait on Object, and thread 'blocked' blocked on it for "), finding);
        assertEquals(1, report.structuredViolations.size());
        assertEquals(java.util.List.of(TrustTier.PROMPT),
                report.grades().stream().map(GradedFindings.Grade::tier).toList(),
                "the blocking was observed; that the blocked thread would have signalled is not");
    }

    @Test
    void aThreadThatLookedButNeverQueuedIsSilent() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        // It looked the wait up and then took another path, as a thread that looks just before
        // the wait ends and then finds the lock free does: the lock never had it queued.
        blockBehindAWait(validator, new ReentrantLock(), false);

        assertFalse(validator.validateLockOrder().hasIssues());
    }

    @Test
    void aWaitHoldingOnlyTheLockItLetsGoRecordsNothing() {
        LockOrderValidator validator = new LockOrderValidator();
        ReentrantLock lock = new ReentrantLock();
        Condition condition = lock.newCondition();
        lock.lock();
        HeldLocks.acquired(lock);
        try {
            assertNull(validator.recordWaitStarted(condition), "the await lets the condition's own lock go");
        } finally {
            HeldLocks.released(lock);
            lock.unlock();
        }
    }

    @Test
    void aHoldTheLockDoesNotConfirmIsNotKept() {
        LockOrderValidator validator = new LockOrderValidator();
        ReentrantLock notHeld = new ReentrantLock();
        Object plain = new Object();
        HeldLocks.acquired(notHeld); // a record the lock itself contradicts
        HeldLocks.acquired(plain);   // a monitor Thread.holdsLock says this thread does not hold
        try {
            assertNull(waitOnAMonitor(validator));
        } finally {
            HeldLocks.released(plain);
            HeldLocks.released(notHeld);
        }
    }

    @Test
    void resetForgetsTheFinding() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        blockBehindAWait(validator, new ReentrantLock(), true);

        validator.reset();

        assertFalse(validator.validateLockOrder().hasIssues());
    }

    @Test
    void inversionsKeepTheirVerdictGrade() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        Object a = new Object();
        Object b = new Object();
        onNewThread(() -> nest(validator, a, b));
        onNewThread(() -> nest(validator, b, a));

        LockOrderValidator.LockOrderReport report = validator.validateLockOrder();
        assertFalse(report.grades().isEmpty(), report.toString());
        assertTrue(report.grades().stream().allMatch(g -> g.tier() == TrustTier.VERDICT), report.grades().toString());
    }

    /**
     * Holds {@code readWrite} (write or read) on this thread through a recorded wait while a writer
     * named "writer" queues on it, ends the wait, and lets it go.
     */
    private static void writerBehindAWait(LockOrderValidator validator, ReentrantReadWriteLock readWrite,
                                          boolean reading) throws InterruptedException {
        java.util.concurrent.locks.Lock held = reading ? readWrite.readLock() : readWrite.writeLock();
        held.lock();
        HeldLocks.acquired(readWrite, reading); // the owner, as the agent records a view's hold
        Thread writer;
        try {
            LockOrderValidator.HeldThroughWait wait = waitOnAMonitor(validator);
            assertNotNull(wait, "a " + (reading ? "read" : "write") + " hold the lock confirms is kept");
            writer = new Thread(() -> {
                LockOrderValidator.blockingOn(readWrite);
                readWrite.writeLock().lock();
                readWrite.writeLock().unlock();
            }, "writer");
            writer.start();
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (!readWrite.hasQueuedThread(writer)) {
                assertTrue(System.nanoTime() < deadline, "the writer never queued");
                Thread.onSpinWait();
            }
            LockOrderValidator.recordWaitEnded(wait);
        } finally {
            HeldLocks.released(readWrite, reading);
            held.unlock();
        }
        writer.join();
    }

    @Test
    void aWriterQueuedBehindAWriteLockHeldThroughAWaitIsReported() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        writerBehindAWait(validator, new ReentrantReadWriteLock(), false);
        assertEquals(1, validator.validateLockOrder().locksHeldThroughWaits.size());
    }

    @Test
    void aWriterQueuedBehindAReadLockHeldThroughAWaitIsReported() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        writerBehindAWait(validator, new ReentrantReadWriteLock(), true);
        assertEquals(1, validator.validateLockOrder().locksHeldThroughWaits.size());
    }

    @Test
    void aConditionTheLockCannotAnswerForIsNotTakenAsAnothersLock() {
        LockOrderValidator validator = new LockOrderValidator();
        ReentrantLock lock = new ReentrantLock();
        Condition own = lock.newCondition();
        // A wrapper around the lock's own condition: the await lets the lock go, yet hasWaiters
        // refuses it exactly as it refuses another lock's condition.
        Condition wrapper = (Condition) java.lang.reflect.Proxy.newProxyInstance(
                Condition.class.getClassLoader(), new Class<?>[] {Condition.class},
                (proxy, method, args) -> method.invoke(own, args));
        lock.lock();
        HeldLocks.acquired(lock);
        try {
            assertNull(validator.recordWaitStarted(wrapper),
                    "only an AQS condition is answered for; any other may belong to this lock");
        } finally {
            HeldLocks.released(lock);
            lock.unlock();
        }
    }

    @Test
    void aWaitStillGoingOnAtAnalysisIsJudgedThere() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        ReentrantLock held = new ReentrantLock();
        held.lock();
        HeldLocks.acquired(held);
        Thread blocked;
        LockOrderValidator.LockOrderReport report;
        try {
            assertNotNull(waitOnAMonitor(validator));
            blocked = new Thread(() -> {
                LockOrderValidator.blockingOn(held);
                held.lock();
                held.unlock();
            }, "blocked");
            blocked.start();
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (!held.hasQueuedThread(blocked)) {
                assertTrue(System.nanoTime() < deadline, "the blocked thread never queued");
                Thread.onSpinWait();
            }
            // An untimed wait that hangs never ends, so the run's analysis is the only judge.
            report = validator.validateLockOrder();
        } finally {
            HeldLocks.released(held);
            held.unlock();
        }
        blocked.join();
        assertEquals(1, report.locksHeldThroughWaits.size(), report.toString());
        assertTrue(report.locksHeldThroughWaits.iterator().next().contains("the wait still going on"),
                report.toString());
    }

    @Test
    void theFindingIsGradedHighNotCritical() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        blockBehindAWait(validator, new ReentrantLock(), true);
        LockOrderValidator.LockOrderReport report = validator.validateLockOrder();
        assertEquals(java.util.List.of(se.deversity.asynctest.diagnostics.IssueSeverity.HIGH),
                report.grades().stream().map(GradedFindings.Grade::severity).toList());
        assertEquals(se.deversity.asynctest.diagnostics.IssueSeverity.HIGH,
                report.structuredViolations.get(0).severity());
    }

    // --- threads the body started, and tasks it submitted ----------------------------------------

    /** Nests on a thread of its own that works for the run without being a worker. */
    private static void nestOnAStartedThread(LockOrderValidator validator, ReentrantLock... locks)
            throws InterruptedException {
        onNewThread(() -> nestHeld(validator.onStartedThread(), locks));
    }

    /** As {@link #nest}, really holding each lock: a hold on a started thread is asked about. */
    private static void nestHeld(LockOrderValidator validator, ReentrantLock... locks) {
        for (ReentrantLock lock : locks) {
            lock.lock();
            validator.recordLockAcquisition(lock);
        }
        for (int i = locks.length - 1; i >= 0; i--) {
            validator.recordLockRelease(locks[i]);
            locks[i].unlock();
        }
    }

    @Test
    void anInversionBetweenStartedThreadsIsAPrompt() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        ReentrantLock a = new ReentrantLock();
        ReentrantLock b = new ReentrantLock();
        nestOnAStartedThread(validator, a, b);
        nestOnAStartedThread(validator, b, a);

        LockOrderValidator.LockOrderReport report = validator.validateLockOrder();
        assertEquals(1, report.orderingsOnStartedThreads.size(), report.toString());
        assertTrue(report.inconsistentOrderings.isEmpty(), report.toString());
        assertTrue(report.potentialDeadlockCycles.isEmpty(), report.toString());
        assertEquals(1, report.grades().size(), report.toString());
        assertEquals(TrustTier.PROMPT, report.grades().get(0).tier());
        assertEquals(IssueSeverity.HIGH, report.grades().get(0).severity());
        assertTrue(report.toString().contains("on a thread the body started"), report.toString());
    }

    /** Two workers that take the pair both ways are a verdict, whatever a started thread does besides. */
    @Test
    void anInversionBetweenWorkersIsStillAVerdict() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        ReentrantLock a = new ReentrantLock();
        ReentrantLock b = new ReentrantLock();
        nestOnAStartedThread(validator, a, b);
        onNewThread(() -> nestHeld(validator, a, b));
        onNewThread(() -> nestHeld(validator, b, a));

        LockOrderValidator.LockOrderReport report = validator.validateLockOrder();
        assertEquals(1, report.inconsistentOrderings.size(), report.toString());
        assertTrue(report.orderingsOnStartedThreads.isEmpty(), report.toString());
        assertTrue(report.cyclesOnStartedThreads.isEmpty(), report.toString());
        assertEquals(TrustTier.VERDICT, report.grades().get(0).tier());
    }

    /** The runner ends every round before the next, so a started thread's nesting pairs within its round. */
    @Test
    void startedThreadsOfDifferentRoundsAreKeptApart() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        ReentrantLock a = new ReentrantLock();
        ReentrantLock b = new ReentrantLock();
        validator.markInvocationStart();
        nestOnAStartedThread(validator, a, b);
        validator.markInvocationStart();
        nestOnAStartedThread(validator, b, a);
        assertFalse(validator.validateLockOrder().hasIssues(), "rounds never overlap");

        nestOnAStartedThread(validator, a, b);
        assertEquals(1, validator.validateLockOrder().orderingsOnStartedThreads.size(), "one round holds both");
    }

    /** What the agent saw order the two keeps them apart, as far back as an edge remembers. */
    @Test
    void aStartedThreadsNestingsThatAreOrderedAreSilent() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        ReentrantLock a = new ReentrantLock();
        ReentrantLock b = new ReentrantLock();
        onNewThread(() -> {
            for (int i = 0; i < 3 * LockNestings.MAX_MOMENTS; i++) {
                nestHeld(validator, a, b);
                Thread child = new Thread(() -> nestHeld(validator.onStartedThread(), b, a));
                HappensBefore.fork(child);
                child.start();
                joined(child);
                HappensBefore.join(child);
            }
        });
        LockOrderValidator.LockOrderReport report = validator.validateLockOrder();
        assertFalse(report.hasIssues(), "each child ran between two nestings of its parent: " + report);
    }

    /** Nests both ways on two started threads, with {@code signals} signals under one lock handed over between them. */
    private static LockOrderValidator.LockOrderReport signalledBetween(int signals, boolean taken)
            throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        ReentrantLock a = new ReentrantLock();
        ReentrantLock b = new ReentrantLock();
        ReentrantLock gate = new ReentrantLock();
        validator.markInvocationStart();
        onNewThread(() -> {
            nestHeld(validator.onStartedThread(), a, b);
            gate.lock();
            validator.recordLockAcquisition(gate);
            validator.recordSignal(gate);
            validator.recordLockRelease(gate);
            gate.unlock();
        });
        onNewThread(() -> {
            validator.onStartedThread();
            if (taken) {
                gate.lock();
                validator.recordLockAcquisition(gate);
                validator.recordLockRelease(gate);
                gate.unlock();
            }
            nestHeld(validator, b, a);
        });
        for (int i = 1; i < signals; i++) {
            onNewThread(() -> {
                validator.onStartedThread().recordLockAcquisition(gate);
                validator.recordSignal(gate);
                validator.recordLockRelease(gate);
            });
        }
        return validator.validateLockOrder();
    }

    /** What a thread did before it signalled under a lock comes before what the lock's next holder does (#2278). */
    @Test
    void aSignalUnderALockOrdersItsNextHolder() throws InterruptedException {
        assertFalse(signalledBetween(1, true).hasIssues(), "the second thread took the lock after the signal");
        assertEquals(1, signalledBetween(1, false).orderingsOnStartedThreads.size(),
                "nothing says the second thread knows of the signal");
    }

    /** Each stage of a recursion that completes at once runs inside the one before it, under the same lock (#2279 review). */
    @Test
    void aChainOfStagesCarriesEachHoldOnce() {
        LockOrderValidator validator = new LockOrderValidator();
        ReentrantLock lock = new ReentrantLock();
        validator.markInvocationStart();
        lock.lock();
        validator.recordLockAcquisition(lock);
        CarriedLocks carried = validator.handingOver();
        for (int i = 0; i < 20; i++) {
            LockOrderValidator.stageStarting(validator, carried);
            carried = validator.handingOver();
        }
        LockOrderValidator.taskEnded(null);
        validator.recordLockRelease(lock);
        lock.unlock();
        assertEquals(1, carried == null ? 0 : carried.locks.length);
    }

    /** A function the thread runs only because it waits is not guarded by what its task came with; one after the wait is (#2289). */
    @Test
    void aStageStartedWhileItsThreadWaitsCarriesNothingOfTheTask() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        ReentrantLock lock = new ReentrantLock();
        lock.lock();
        validator.recordLockAcquisition(lock); // held throughout, by the submitter that waits for the task
        CarriedLocks carried = validator.handingOver();
        onNewThread(() -> {
            Object outer = LockOrderValidator.taskStarting(validator, carried);
            assertTrue(carriedByAStage(validator), "the task runs the function itself");
            Object waited = LockOrderValidator.waitStarting();
            assertFalse(carriedByAStage(validator), "the task waits, and another thread could have run it");
            Object inAStage = LockOrderValidator.stageStarting(validator, carried);
            assertTrue(carriedByAStage(validator), "a stage inside another carries what that one was registered under");
            LockOrderValidator.taskEnded(inAStage);
            LockOrderValidator.waitEnded(waited);
            assertTrue(carriedByAStage(validator), "the wait is over");
            LockOrderValidator.taskEnded(outer);

            LockOrderValidator.waitEnded(LockOrderValidator.waitStarting());
            assertNull(LockOrderValidator.stageStarting(null, null), "a thread that ran no task runs none now");
        });
        validator.recordLockRelease(lock);
        lock.unlock();
    }

    /** {@return whether a function registered under no lock and run here takes over a lock} */
    private static boolean carriedByAStage(LockOrderValidator validator) {
        Object before = LockOrderValidator.stageStarting(validator, null);
        try {
            return validator.handingOver() != null;
        } finally {
            LockOrderValidator.taskEnded(before);
        }
    }

    /** Past the hand-offs one round keeps, the round is not judged: a prompt that may be wrong is worse than none. */
    @Test
    void aRoundWithTooManySignalsIsNotJudged() throws InterruptedException {
        assertEquals(1, signalledBetween(3, false).orderingsOnStartedThreads.size(), "a few are kept");
        assertFalse(signalledBetween(SignalHandOffs.MAX_PER_ROUND + 2, false).hasIssues(), "too many to know the order");
    }

    private static void joined(Thread child) {
        try {
            child.join();
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    /** A pool thread outlives its tasks, so a release the agent did not see must not be a hold for good. */
    @Test
    void aStaleHoldOnAStartedThreadNestsNothing() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        ReentrantLock stale = new ReentrantLock();
        ReentrantLock b = new ReentrantLock();
        onNewThread(() -> {
            LockOrderValidator onHelper = validator.onStartedThread();
            onHelper.recordLockAcquisition(stale); // released where the agent does not see it
            nestHeld(onHelper, b);
        });
        nestOnAStartedThread(validator, b, stale);
        LockOrderValidator.LockOrderReport report = validator.validateLockOrder();
        assertFalse(report.hasIssues(), "the lock was not held when b was taken: " + report);
    }

    /** Whether a StampedLock is held by this thread cannot be asked: it may guard, and nests nothing. */
    @Test
    void aLockThatCannotBeAskedGuardsAndNestsNothingOnAStartedThread() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        StampedLock gate = new StampedLock();
        ReentrantLock a = new ReentrantLock();
        ReentrantLock b = new ReentrantLock();
        onNewThread(() -> {
            validator.onStartedThread().recordLockAcquisition(gate);
            nestHeld(validator, a, b);
            validator.recordLockRelease(gate);
        });
        onNewThread(() -> {
            validator.onStartedThread().recordLockAcquisition(gate);
            nestHeld(validator, b, a);
            validator.recordLockRelease(gate);
        });
        onNewThread(() -> {
            a.lock();
            validator.onStartedThread().recordLockAcquisition(a);
            validator.recordLockAcquisition(gate);
            validator.recordLockRelease(gate);
            validator.recordLockRelease(a);
            a.unlock();
        });
        LockOrderValidator.LockOrderReport report = validator.validateLockOrder();
        assertFalse(report.hasIssues(), "the gate holds both orders apart, and nests nothing: " + report);
    }

    /** Past the guard sets kept, a worker's edge counts as unguarded; a started thread's is not used. */
    @Test
    void aStartedThreadsEdgeUnderTooManyGuardsIsNotUsed() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        ReentrantLock a = new ReentrantLock();
        ReentrantLock b = new ReentrantLock();
        ReentrantLock[] gates = new ReentrantLock[LockNestings.MAX_GUARDS_PER_EDGE + 1];
        for (int i = 0; i < gates.length; i++) {
            gates[i] = new ReentrantLock();
        }
        onNewThread(() -> {
            LockOrderValidator onHelper = validator.onStartedThread();
            for (ReentrantLock gate : gates) {
                nestHeld(onHelper, gate, a, b);
            }
        });
        // Every gate at once, taken in the same order, so each of the edges above is kept apart.
        onNewThread(() -> {
            LockOrderValidator onHelper = validator.onStartedThread();
            ReentrantLock[] all = java.util.Arrays.copyOf(gates, gates.length + 2);
            all[gates.length] = b;
            all[gates.length + 1] = a;
            nestHeld(onHelper, all);
        });
        LockOrderValidator.LockOrderReport report = validator.validateLockOrder();
        assertFalse(report.hasIssues(), "every nesting of the first thread was under a gate of the second: " + report);
    }

    @Test
    void aLongerCycleThatNeedsAStartedThreadIsAPrompt() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        ReentrantLock a = new ReentrantLock();
        ReentrantLock b = new ReentrantLock();
        ReentrantLock c = new ReentrantLock();
        onNewThread(() -> nestHeld(validator, a, b));
        onNewThread(() -> nestHeld(validator, b, c));
        nestOnAStartedThread(validator, c, a);
        LockOrderValidator.LockOrderReport report = validator.validateLockOrder();
        assertEquals(3, report.cyclesOnStartedThreads.size(), report.toString());
        assertTrue(report.potentialDeadlockCycles.isEmpty(), report.toString());
        assertTrue(report.grades().stream().allMatch(grade -> grade.tier() == TrustTier.PROMPT), report.toString());
    }
}
