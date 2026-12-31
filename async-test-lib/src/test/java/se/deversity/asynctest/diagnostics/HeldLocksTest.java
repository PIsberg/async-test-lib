package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.concurrent.locks.StampedLock;

import se.deversity.asynctest.IsolatedJvm;
import se.deversity.asynctest.telemetry.WovenCode;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The lock bookkeeping every lock-aware detector reads.
 *
 * <p>These are the failure modes that would be invisible at the detector level: a set that keeps
 * a lock after release silences real findings, one that drops a lock too early resurrects the
 * false positives this whole mechanism exists to remove, and one that leaks across threads or
 * invocations does both in ways that depend on scheduling.
 */
@DisplayName("HeldLocks: the per-thread set detectors ask about")
@IsolatedJvm("measures allocation or used heap, which the classes that ran before it change")
class HeldLocksTest {

    @AfterEach
    void clearAfterEachTest() {
        HeldLocks.clear();
    }

    @Test
    void aKeptSetSaysItWasClearedAndHoldsNothing() {
        Object leaked = new Object();
        HeldLocks.OfThread kept = HeldLocks.ofThread();
        assertFalse(HeldLocks.mayHold());
        HeldLocks.acquired(leaked);
        assertTrue(HeldLocks.mayHold());
        assertEquals(HeldLocks.lockFingerprint(false), kept.lockFingerprint(false));

        HeldLocks.clear();

        assertTrue(kept.cleared(), "whoever kept it has to ask again");
        assertEquals(0L, kept.lockFingerprint(false), "a leaked lock must not guard the next round, nor stay reachable");
        assertFalse(HeldLocks.ofThread().cleared());
    }

    /** Takes the agent's code out and puts it back, as the runner does around uninstrumentedRounds. */
    private static void whileTheCodeIsOut(Runnable unseen) {
        WovenCode.switchedBy(out -> 1);
        try {
            WovenCode.takeOut();
            unseen.run();
            WovenCode.putBack();
        } finally {
            WovenCode.switchedBy(null);
        }
    }

    @Test
    @DisplayName("a lock released while the agent's code was out has left the set (#2348)")
    void aReleaseNobodySawEndsTheHold() {
        ReentrantLock released = new ReentrantLock();
        ReentrantReadWriteLock readReleased = new ReentrantReadWriteLock();
        Object leftMonitor = new Object();
        StampedLock cannotSay = new StampedLock();
        released.lock();
        readReleased.readLock().lock();
        HeldLocks.acquired(released);
        HeldLocks.acquired(readReleased, true);
        HeldLocks.acquired(leftMonitor);
        HeldLocks.acquired(cannotSay);

        whileTheCodeIsOut(() -> {
            released.unlock();
            readReleased.readLock().unlock();
        });

        assertFalse(HeldLocks.anyHeld(), "each would guard what this thread does in the next run");
        assertEquals(0L, HeldLocks.lockFingerprint(true));
    }

    @Test
    @DisplayName("a lock the thread still holds after the agent's code was out stays in the set (#2348)")
    void aHoldThatWentOnStays() {
        ReentrantLock held = new ReentrantLock();
        ReentrantReadWriteLock written = new ReentrantReadWriteLock();
        Object monitor = new Object();
        held.lock();
        written.writeLock().lock();
        try {
            synchronized (monitor) {
                HeldLocks.acquired(held);
                HeldLocks.acquired(written);
                HeldLocks.acquired(monitor);

                whileTheCodeIsOut(() -> { });

                assertTrue(HeldLocks.holds(held) && HeldLocks.holds(written) && HeldLocks.holds(monitor));
            }
        } finally {
            written.writeLock().unlock();
            held.unlock();
        }
    }

    @Test
    @DisplayName("a lock taken since the agent's code is back is not asked, though the thread's set is older (#2348)")
    void aLockTakenAfterwardsIsKept() {
        StampedLock before = new StampedLock();
        StampedLock after = new StampedLock();
        HeldLocks.acquired(before);

        whileTheCodeIsOut(() -> { });
        HeldLocks.acquired(after);

        assertFalse(HeldLocks.holds(before));
        assertTrue(HeldLocks.holds(after), "its acquisition was seen, so nothing has to be asked");
    }

    /** What a pool thread does in every task: the lock answers "held" here, for the hold that starts now. */
    @Test
    @DisplayName("a lock released while the agent's code was out and then taken again is held once (#2354)")
    void theSameLockTakenAgainIsHeldOnce() {
        ReentrantLock lock = new ReentrantLock();
        ReentrantReadWriteLock readWrite = new ReentrantReadWriteLock();
        lock.lock();
        HeldLocks.acquired(lock);
        whileTheCodeIsOut(lock::unlock);
        lock.lock();
        HeldLocks.acquired(lock);
        lock.unlock();
        HeldLocks.released(lock);
        assertFalse(HeldLocks.anyHeld(), "a ReentrantLock let go of as often as it was taken");

        readWrite.readLock().lock();
        HeldLocks.acquired(readWrite, true);
        whileTheCodeIsOut(readWrite.readLock()::unlock);
        readWrite.readLock().lock();
        HeldLocks.acquired(readWrite, true);
        readWrite.readLock().unlock();
        HeldLocks.released(readWrite, true);
        assertFalse(HeldLocks.anyHeld(), "a read lock let go of as often as it was taken");
    }

    @Test
    @DisplayName("a lock taken twice and let go of once while the agent's code was out is held once (#2354)")
    void oneOfTwoHoldsLetGoOfUnseen() {
        ReentrantLock lock = new ReentrantLock();
        lock.lock();
        lock.lock();
        HeldLocks.acquired(lock);
        HeldLocks.acquired(lock);
        whileTheCodeIsOut(lock::unlock);
        assertTrue(HeldLocks.holds(lock), "one hold goes on");
        lock.unlock();
        HeldLocks.released(lock);
        assertFalse(HeldLocks.anyHeld(), "a ReentrantLock");

        Object monitor = new Object();
        synchronized (monitor) {
            HeldLocks.acquired(monitor);
            HeldLocks.acquired(monitor); // the inner block, which ended unseen
            whileTheCodeIsOut(() -> { });
            assertTrue(HeldLocks.holds(monitor), "the outer block goes on");
        }
        HeldLocks.released(monitor);
        assertFalse(HeldLocks.anyHeld(), "a monitor");
    }

    @Test
    @DisplayName("a writer that kept only its read lock while the agent's code was out holds no write lock (#2354)")
    void aDowngradeNobodySawIsAReadHold() {
        ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
        lock.writeLock().lock();
        lock.readLock().lock();
        HeldLocks.acquired(lock, false);
        HeldLocks.acquired(lock, true);
        whileTheCodeIsOut(lock.writeLock()::unlock);

        assertTrue(HeldLocks.holds(lock));
        assertEquals(0L, HeldLocks.lockFingerprint(true), "a read lock guards no write");
        lock.readLock().unlock();
        HeldLocks.released(lock, true);
        assertFalse(HeldLocks.anyHeld());
    }

    @Test
    @DisplayName("entering a monitor again keeps the hold of the block around it (#2354)")
    void aMonitorEnteredAgainKeepsTheOuterHold() {
        Object monitor = new Object();
        synchronized (monitor) {
            HeldLocks.acquired(monitor);
            whileTheCodeIsOut(() -> { });
            HeldLocks.acquired(monitor); // the hook runs before the monitor is entered
            synchronized (monitor) {
                HeldLocks.released(monitor);
            }
            assertTrue(HeldLocks.holds(monitor), "the outer block goes on");
        }
        HeldLocks.released(monitor);
        assertFalse(HeldLocks.anyHeld());
    }

    @Test
    @DisplayName("both holds of a lock taken twice stay when neither ended (#2354)")
    void twoHoldsThatWentOnAreTwo() {
        ReentrantLock lock = new ReentrantLock();
        lock.lock();
        lock.lock();
        HeldLocks.acquired(lock);
        HeldLocks.acquired(lock);
        whileTheCodeIsOut(() -> { });
        lock.lock();
        HeldLocks.acquired(lock);
        for (int left = 2; left >= 0; left--) {
            assertTrue(HeldLocks.holds(lock), left + 1 + " holds left");
            lock.unlock();
            HeldLocks.released(lock);
        }
        assertFalse(HeldLocks.anyHeld());
    }

    @Test
    @DisplayName("a thread of no run past the depth cap keeps the first 64 holds and does not throw (#2065)")
    void anOverflowOnAThreadOfNoRunIsDroppedQuietly() {
        Object[] locks = new Object[HeldLocks.MAX_DEPTH + 1];
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new Object();
            HeldLocks.acquired(locks[i]); // the last one overflows, with no run to count it against
        }
        assertTrue(HeldLocks.holds(locks[0]) && HeldLocks.holds(locks[HeldLocks.MAX_DEPTH - 1]),
                "the first 64 stay held");
        assertFalse(HeldLocks.holds(locks[HeldLocks.MAX_DEPTH]), "the 65th was dropped");
    }

    @Test
    @DisplayName("a lock added after the fact matches a thread that held it (#740)")
    void withLockEqualsTheFingerprintOfAThreadHoldingBoth() {
        Object monitor = new Object();
        Object stamped = new Object();
        long monitorOnly;
        long both;
        try (var held = HeldLocks.holding(monitor)) {
            monitorOnly = HeldLocks.lockFingerprint(false);
            try (var shared = HeldLocks.holding(stamped)) {
                both = HeldLocks.lockFingerprint(false);
            }
        }
        long added = HeldLocks.withLock(monitorOnly, System.identityHashCode(stamped));
        assertEquals(both, added,
                "adding a lock on the drain side must give the value a thread holding both computes, "
                        + "or reads confirmed by validate() would not intersect with the writes");
        assertEquals(2, HeldLocks.members(added).length, "and its members must be recoverable");
        assertEquals(HeldLocks.withLock(0L, System.identityHashCode(stamped)),
                HeldLocks.withLock(HeldLocks.withLock(0L, System.identityHashCode(stamped)),
                        System.identityHashCode(stamped)),
                "a lock the set already holds is not counted twice");
    }

    @Test
    @DisplayName("a lock its owner's close() releases leaves the set (#2097)")
    void closingTheOwnerReleasesItsLock() {
        ClosingOwner owner = new ClosingOwner();
        HeldLocks.acquired(owner.lock);
        assertTrue(HeldLocks.holds(owner.lock), "the lock was taken");

        HeldLocks.ownerClosed(owner);

        assertFalse(HeldLocks.holds(owner.lock),
                "the owner's close released the lock without unlock(); a hold kept after it makes "
                        + "every later access on this thread look guarded by a lock nobody holds");
        assertEquals(0L, HeldLocks.lockFingerprint(), "and nothing else is held");
    }

    @Test
    @DisplayName("a subclass of the owner closing releases the lock too (#2097)")
    void closingASubclassOfTheOwnerReleasesItsLock() {
        ClosingOwner owner = new ClosingOwner.Subclass();
        HeldLocks.acquired(owner.lock);

        HeldLocks.ownerClosed(owner);

        assertFalse(HeldLocks.holds(owner.lock), "the inherited close() is the owner's close()");
    }

    @Test
    @DisplayName("a close leaves monitors, JDK locks and other owners' locks held (#2097)")
    void closingKeepsWhatItCannotRelease() {
        ClosingOwner owner = new ClosingOwner();
        ClosingOwner.Unrelated other = new ClosingOwner.Unrelated();
        Object monitor = new Object();
        ReentrantLock jdk = new ReentrantLock();
        HeldLocks.acquired(monitor);
        HeldLocks.acquired(jdk);
        HeldLocks.acquired(other.lock);
        HeldLocks.acquired(owner.lock);

        HeldLocks.ownerClosed(owner);
        HeldLocks.ownerClosed(new Object());
        HeldLocks.ownerClosed(null);

        assertFalse(HeldLocks.holds(owner.lock), "only the owner's own lock goes");
        assertTrue(HeldLocks.holds(other.lock), "a lock declared in another class is not the owner's");
        assertTrue(HeldLocks.holds(jdk), "a JDK lock is released by unlock(), which is seen");
        assertTrue(HeldLocks.holds(monitor), "a monitor is released by its own block's exit");
    }

    @Test
    @DisplayName("a close leaves a monitor of the owner's nested class and a JDK read-write subclass held (#2097)")
    void closingKeepsANestedMonitorAndAJdkReadWriteLock() {
        ClosingOwner owner = new ClosingOwner();
        ClosingOwner.Token token = owner.new Token();
        ClosingOwner.OwnedReadWrite readWrite = new ClosingOwner.OwnedReadWrite();
        HeldLocks.acquired(token);
        HeldLocks.acquired(readWrite, true);

        HeldLocks.ownerClosed(owner);

        assertTrue(HeldLocks.holds(token), "a monitor is no lock a close releases, whatever class declares it");
        assertTrue(HeldLocks.holds(readWrite), "a ReentrantReadWriteLock's unlock() is seen, so a close is not its release");
    }

    @Test
    @DisplayName("a lock, or the read-write lock behind a view, released by closing itself leaves the set (#2097)")
    void closingTheLockItselfReleasesIt() {
        ClosingOwner.SelfClosingLock self = new ClosingOwner.SelfClosingLock();
        ClosingOwner.ClosingReadWrite readWrite = new ClosingOwner.ClosingReadWrite();
        HeldLocks.acquired(self);
        HeldLocks.acquired(readWrite, false);

        HeldLocks.ownerClosed(self);
        HeldLocks.ownerClosed(new ClosingOwner.ClosingReadWrite());

        assertFalse(HeldLocks.holds(self), "the lock closed itself");
        assertFalse(HeldLocks.holds(readWrite),
                "the views' owner is a closeable of the class closed, as LockLeakDetector matches the views");
    }

    @Test
    @DisplayName("a declared lock is held until the guard closes")
    void holdingTracksTheLockForTheScope() {
        Object lock = new Object();
        assertFalse(HeldLocks.holds(lock), "nothing declared yet");

        try (var held = HeldLocks.holding(lock)) {
            assertTrue(HeldLocks.holds(lock), "inside the scope the lock is held");
        }

        assertFalse(HeldLocks.holds(lock),
                "The guard must release on close. A lock that outlives its scope is worse than "
                        + "no tracking at all: it makes later unguarded accesses look protected");
    }

    @Test
    @DisplayName("closing a guard twice does not release somebody else's acquisition")
    void guardIsIdempotent() {
        Object lock = new Object();
        HeldLocks.acquired(lock);
        var held = HeldLocks.holding(lock);
        held.close();
        held.close();

        assertTrue(HeldLocks.holds(lock),
                "The outer acquire is still outstanding. A guard that popped on every close "
                        + "would release a lock it never took, which is how try-with-resources "
                        + "nested inside a manual acquire would silently lose the outer one");
        HeldLocks.released(lock);
        assertFalse(HeldLocks.holds(lock), "and the outer release ends it");
    }

    /** A lock whose hold the test flips, standing in for a spinlock whose flag was swapped back. */
    private static final class FlagLock implements HeldLocks.Revocable {
        private volatile boolean held = true;

        @Override
        public boolean stillHeld() {
            return held;
        }
    }

    /** A revocable lock that counts how often it is asked, and always says it is held. */
    private static final class CountingLock implements HeldLocks.Revocable {
        private int asked;

        @Override
        public boolean stillHeld() {
            asked++;
            return true;
        }
    }

    @Test
    @DisplayName("a guarded load or store confirms a revocable lock once, however many locks are held (#2056)")
    void aGuardedHandOffConfirmsARevocableLockOncePerCall() {
        // With fields=true every plain reference load under a lock reaches acquireGuarded. Each read
        // of the held set re-confirmed every revocable lock, twice per held lock, which was most of
        // an Armeria run's time; the answer cannot change within one call on the holding thread.
        CountingLock spinLock = new CountingLock();
        Object outer = new Object();
        Object inner = new Object();
        HeldLocks.acquired(outer);
        HeldLocks.acquired(spinLock);
        HeldLocks.acquired(inner);
        Object owner = new Object();
        Object value = new Object();

        spinLock.asked = 0;
        HappensBefore.acquireGuarded(owner, "com.example.Pool.slot", value);
        assertEquals(1, spinLock.asked, "one load, one confirmation of the spinlock");

        spinLock.asked = 0;
        HappensBefore.releaseGuarded(owner, "com.example.Pool.slot", value);
        assertEquals(1, spinLock.asked, "one store, one confirmation of the spinlock");

        HeldLocks.released(inner);
        HeldLocks.released(spinLock);
        HeldLocks.released(outer);
    }

    @Test
    @DisplayName("a revocable lock released where nothing reports it leaves the set on the next read (#558)")
    void revocableLockLeavesTheSetWhenItNoLongerHolds() {
        FlagLock spinLock = new FlagLock();
        Object monitor = new Object();
        HeldLocks.acquired(monitor);
        HeldLocks.acquired(spinLock);
        long bothHeld = HeldLocks.lockFingerprint(true);
        assertTrue(HeldLocks.holds(spinLock), "held while its flag says so");

        spinLock.held = false;

        assertFalse(HeldLocks.holds(spinLock),
                "The release happened where no released() call reported it. Keeping the lock would "
                        + "make every later access on this thread look guarded by it");
        assertTrue(HeldLocks.holds(monitor), "a lock that is not revocable is untouched");
        assertTrue(HeldLocks.lockFingerprint(true) != bothHeld,
                "the fingerprint an access records must no longer include the revoked lock");
        HeldLocks.released(spinLock);
        assertTrue(HeldLocks.holds(monitor),
                "a late release of the already-revoked lock must not pop anything else");
        HeldLocks.released(monitor);
    }

    @Test
    @DisplayName("a synchronized method's monitor is held until its return, or until the thread lets go (#822)")
    void methodMonitorIsConfirmedAgainstTheMonitorItself() {
        Object monitor = new Object();
        synchronized (monitor) {
            HeldLocks.methodMonitorAcquired(monitor);
            assertTrue(HeldLocks.holds(monitor), "held while the method runs");
            HeldLocks.methodMonitorReleased(monitor);
            assertFalse(HeldLocks.holds(monitor), "the return released it");

            HeldLocks.methodMonitorAcquired(monitor);
        }
        assertFalse(HeldLocks.holds(monitor),
                "An exception left the method, so no return released the entry. The thread no "
                        + "longer holds the monitor, and keeping the entry would make every later "
                        + "access on this thread look guarded by it");
        assertFalse(HeldLocks.anyHeld(), "and nothing else is left behind");
    }

    @Test
    @DisplayName("a block and a method on one monitor each release their own entry (#822)")
    void methodMonitorAndBlockEntryAreReleasedApart() {
        Object monitor = new Object();
        synchronized (monitor) {
            HeldLocks.acquired(monitor);
            HeldLocks.methodMonitorAcquired(monitor);
            // The method threw: no methodMonitorReleased. The block's release follows.
            HeldLocks.released(monitor);
            assertTrue(HeldLocks.holds(monitor), "the thread still holds the monitor here");
        }
        assertFalse(HeldLocks.holds(monitor),
                "The block's release took the block's entry, which nothing re-confirms, and the "
                        + "method's lost entry went once the monitor was let go. Had the block "
                        + "released the method's entry, its own would have stayed for good");

        HeldLocks.acquired(monitor);
        HeldLocks.methodMonitorReleased(monitor);
        assertTrue(HeldLocks.holds(monitor), "a method's release never takes a block's entry");
        HeldLocks.released(monitor);
    }

    @Test
    @DisplayName("entering, reading under and leaving a synchronized method allocates nothing (#822)")
    void methodMonitorPathIsAllocationFree() {
        se.deversity.asynctest.AllocationBudgets.assumeMeasurable();
        var mx = java.lang.management.ManagementFactory.getThreadMXBean();
        org.junit.jupiter.api.Assumptions.assumeTrue(mx instanceof com.sun.management.ThreadMXBean,
                "needs the HotSpot ThreadMXBean for per-thread allocation counters");
        var bean = (com.sun.management.ThreadMXBean) mx;
        org.junit.jupiter.api.Assumptions.assumeTrue(bean.isThreadAllocatedMemorySupported()
                        && bean.isThreadAllocatedMemoryEnabled(),
                "thread allocation accounting is off on this JVM");
        Object monitor = new Object();
        Object outer = new Object();
        long id = Thread.currentThread().threadId();
        long sink = enterReadAndLeave(monitor, outer, 20_000);
        long before = bean.getThreadAllocatedBytes(id);
        sink += enterReadAndLeave(monitor, outer, 100_000);
        long allocated = bean.getThreadAllocatedBytes(id) - before;

        assertTrue(allocated < 100_000L,
                "100,000 synchronized-method entries, each with a fingerprint read that re-confirms "
                        + "both method monitors and a return, allocated " + allocated + " bytes "
                        + "(sink " + sink + "). The smallest object per entry would be 1,600,000: "
                        + "the woven entry, the read and the return run on every synchronized "
                        + "method call in woven code and must stay allocation-free");
    }

    /** Enters {@code outer} and then {@code monitor} as synchronized methods, reads, and leaves. */
    private static long enterReadAndLeave(Object monitor, Object outer, int times) {
        long sink = 0L;
        for (int i = 0; i < times; i++) {
            synchronized (outer) {
                HeldLocks.methodMonitorAcquired(outer);
                synchronized (monitor) {
                    HeldLocks.methodMonitorAcquired(monitor);
                    sink += HeldLocks.lockFingerprint(true);
                    HeldLocks.methodMonitorReleased(monitor);
                }
                HeldLocks.methodMonitorReleased(outer);
            }
        }
        return sink;
    }

    @Test
    @DisplayName("a revocable lock that throws when asked counts as released (#558)")
    void revocableLockThatCannotAnswerIsDropped() {
        HeldLocks.Revocable broken = () -> {
            throw new IllegalStateException("flag unreadable");
        };
        HeldLocks.acquired(broken);

        assertFalse(HeldLocks.anyHeld(),
                "A lock that cannot confirm its hold must leave the set: keeping it is the direction "
                        + "that hides a race, and the question must never fail the user's test");
    }

    @Test
    @DisplayName("reentrant acquisition needs matching releases")
    void reentrantAcquisitionIsCounted() {
        Object lock = new Object();
        HeldLocks.acquired(lock);
        HeldLocks.acquired(lock);
        HeldLocks.released(lock);

        assertTrue(HeldLocks.holds(lock),
                "Two acquires and one release still leaves the lock held - that is what "
                        + "reentrancy means, and treating the set as a set of distinct objects "
                        + "rather than a stack would drop it here");

        HeldLocks.released(lock);
        assertFalse(HeldLocks.holds(lock), "the second release ends it");
    }

    @Test
    @DisplayName("locks released out of order still leave the right set behind")
    void nonLifoReleaseKeepsTheRemainingLocks() {
        Object outer = new Object();
        Object inner = new Object();
        HeldLocks.acquired(outer);
        HeldLocks.acquired(inner);

        // j.u.c. locks have no nesting requirement, so this is legal and must not corrupt.
        HeldLocks.released(outer);

        assertFalse(HeldLocks.holds(outer), "the outer one is gone");
        assertTrue(HeldLocks.holds(inner),
                "and the inner one is not. Popping blindly from the top would have discarded "
                        + "the wrong entry and left a released lock in the set");
    }

    @Test
    @DisplayName("an unmatched release is ignored rather than thrown")
    void unmatchedReleaseIsIgnored() {
        HeldLocks.released(new Object());
        HeldLocks.released(null);
        HeldLocks.acquired(null);

        assertFalse(HeldLocks.holds(new Object()),
                "Bookkeeping mistakes in a test must never be the reason that test fails: this "
                        + "is diagnostic state, not a correctness contract on the user's code");
    }

    @Test
    @DisplayName("the set is per thread, and not inherited by threads started inside it")
    void locksDoNotLeakToOtherThreads() throws InterruptedException {
        ReentrantLock lock = new ReentrantLock();
        boolean[] seenByChild = new boolean[1];
        CountDownLatch done = new CountDownLatch(1);

        try (var held = HeldLocks.holding(lock)) {
            Thread child = new Thread(() -> {
                seenByChild[0] = HeldLocks.holds(lock);
                done.countDown();
            });
            child.start();
            done.await();
            child.join();
        }

        assertFalse(seenByChild[0],
                "A lock held by the thread that started a worker is not held by the worker. An "
                        + "InheritableThreadLocal here would hand every child a guard it never "
                        + "took and silence exactly the cross-thread races being looked for");
    }

    @Test
    @DisplayName("clear() drops everything, which is what uninstall relies on")
    void clearDropsTheWholeSet() {
        Object first = new Object();
        Object second = new Object();
        HeldLocks.acquired(first);
        HeldLocks.acquired(second);

        HeldLocks.clear();

        assertFalse(HeldLocks.holds(first), "first is gone");
        assertFalse(HeldLocks.holds(second),
                "and so is second. AsyncTestContext.uninstall() calls this so one invocation's "
                        + "declarations cannot be intersected into the next invocation's "
                        + "locksets, where they would silence real findings");
    }

    @Test
    @DisplayName("the intersection is the locks common to every access, not the union")
    void intersectionShrinksToWhatEveryAccessHeld() {
        Object instance = new Object();
        Object shared = new Object();
        Object onlyMine = new Object();

        HeldLocks.acquired(shared);
        HeldLocks.acquired(onlyMine);
        int[] first = HeldLocks.intersect(null, instance);
        assertEquals(2, first.length, "the first access seeds the set with everything held");

        HeldLocks.released(onlyMine);
        int[] second = HeldLocks.intersect(first, instance);
        assertEquals(1, second.length,
                "the second access held only one of them, so the other cannot be what protects "
                        + "the instance");

        HeldLocks.released(shared);
        int[] third = HeldLocks.intersect(second, instance);
        assertEquals(0, third.length,
                "and an access holding nothing empties it, which is the reportable state");
    }

    @Test
    @DisplayName("intersect returns the same array rather than reallocating when nothing dropped")
    void intersectSignalsNoChange() {
        Object instance = new Object();
        Object lock = new Object();

        HeldLocks.acquired(lock);
        int[] seeded = HeldLocks.intersect(null, instance);
        assertEquals(1, seeded.length, "seeded with the one declared lock");

        assertSame(seeded, HeldLocks.intersect(seeded, instance),
                "Still holding the same lock, so there is nothing to drop and the very same "
                        + "array comes back. That identity is what keeps a consistently guarded "
                        + "instance allocation-free on its hot path instead of copying an "
                        + "identical array on every access");
    }

    @Test
    @DisplayName("the instance's own monitor counts without being declared")
    void ownMonitorJoinsTheSetForFree() {
        Object instance = new Object();

        synchronized (instance) {
            int[] seeded = HeldLocks.intersect(null, instance);
            assertEquals(1, seeded.length,
                    "synchronized(instance) is the idiom that needs no declaration - "
                            + "Thread.holdsLock can answer for the tracked instance itself, which "
                            + "is the one lock a detector can always name");
        }

        int[] afterRelease = HeldLocks.intersect(new int[] {System.identityHashCode(instance)},
                instance);
        assertEquals(0, afterRelease.length,
                "and outside the block it is no longer held, so the set empties");
    }

    @Test
    @DisplayName("counting only the locks held since a mark leaves out one released and taken again")
    void aLockTakenAgainSinceTheMarkIsNotCounted() {
        Object instance = new Object();
        Object across = new Object();
        Object retaken = new Object();
        HeldLocks.acquired(across);
        HeldLocks.acquired(retaken);
        long mark = HeldLocks.acquisitionMark();
        HeldLocks.released(retaken);
        HeldLocks.acquired(retaken);

        long previous = HeldLocks.countOnlyHeldSince(mark);
        int[] sinceMark;
        try {
            sinceMark = HeldLocks.intersect(null, instance);
        } finally {
            HeldLocks.countOnlyHeldSince(previous);
        }
        assertArrayEquals(new int[] {System.identityHashCode(across)}, sinceMark,
                "only the lock held without a break since the mark counts: the other one was "
                        + "free in between, whatever it holds now");
        assertEquals(2, HeldLocks.intersect(null, instance).length,
                "restoring the setting counts every held lock again");
    }

    @Test
    @DisplayName("a monitor held unseen at the mark counts across a woven re-entry after it (#835)")
    void aMonitorHeldUnseenAtTheMarkCountsAcrossAWovenReentry() {
        Object instance = new Object();
        synchronized (instance) { // unwoven: no entry
            assertTrue(HeldLocks.heldUnseen(instance), "held, and this set has no entry for it");
            long mark = HeldLocks.acquisitionMark();
            try (var woven = HeldLocks.holding(instance)) {
                assertFalse(HeldLocks.heldUnseen(instance), "the woven re-entry is an entry");

                long previous = HeldLocks.countOnlyHeldSince(mark, false);
                int[] entryOnly;
                try {
                    entryOnly = HeldLocks.intersect(null, instance);
                } finally {
                    HeldLocks.countOnlyHeldSince(previous);
                }
                assertEquals(0, entryOnly.length,
                        "judged by its entries alone, the monitor was taken after the mark");

                previous = HeldLocks.countOnlyHeldSince(mark, true);
                int[] unseenAtMark;
                try {
                    unseenAtMark = HeldLocks.intersect(null, instance);
                } finally {
                    HeldLocks.countOnlyHeldSince(previous);
                }
                assertArrayEquals(new int[] {System.identityHashCode(instance)}, unseenAtMark,
                        "the hold nothing saw taken at the mark is still held, and counts");
            }
        }
        assertFalse(HeldLocks.heldUnseen(instance), "not held at all");
    }

    @Test
    @DisplayName("a monitor a call names counts while it is held, also across a woven re-entry (#2269)")
    void aCalledMonitorCountsAcrossAWovenReentry() {
        Object map = new Object();
        HeldLocks.callLocking(map);
        assertEquals(0L, HeldLocks.lockFingerprint(true), "the call has not taken it yet");
        synchronized (map) { // the JDK's, not woven
            long inTheCall = HeldLocks.lockFingerprint(true);
            assertTrue(inTheCall != 0L);
            try (var woven = HeldLocks.holding(map)) {
                for (int i = 0; i < 40; i++) {
                    assertEquals(inTheCall, HeldLocks.lockFingerprint(true), "one monitor, counted once");
                }
                assertEquals(1, HeldLocks.intersect(null, new Object()).length);
            }
            assertEquals(inTheCall, HeldLocks.lockFingerprint(true), "the call goes on after the inner block");
        }
        assertEquals(0L, HeldLocks.lockFingerprint(true), "the call is over");
    }

    @Test
    @DisplayName("a monitor many reads did not find held is forgotten until a call names it again (#2269)")
    void aCalledMonitorIsForgotten() {
        Object map = new Object();
        HeldLocks.callLocking(map);
        for (int i = 0; i < 17; i++) {
            assertEquals(0L, HeldLocks.lockFingerprint(true));
        }
        synchronized (map) {
            assertEquals(0L, HeldLocks.lockFingerprint(true), "forgotten");
            HeldLocks.callLocking(map);
            assertTrue(HeldLocks.lockFingerprint(true) != 0L, "named again");
        }
    }

    @Test
    @DisplayName("a second call that takes the same monitor is a new hold, not one kept since the first (#2269)")
    void aSecondCallIsANewHold() {
        Object map = new Object();
        HeldLocks.callLocking(map);
        long mark;
        synchronized (map) {
            assertTrue(HeldLocks.lockFingerprint(true) != 0L);
            mark = HeldLocks.acquisitionMark();
            assertEquals(1, heldSince(mark), "held at the mark and since");
        }
        HeldLocks.callLocking(map); // nothing read the lockset between the two calls
        synchronized (map) {
            assertEquals(0, heldSince(mark), "free in between");
        }
    }

    @Test
    @DisplayName("a woven block that takes the monitor again is a new hold too, though a call in it names the monitor (#2269)")
    void aSecondWovenBlockIsANewHold() {
        Object table = new Object();
        long mark;
        synchronized (table) {
            try (var woven = HeldLocks.holding(table)) {
                HeldLocks.callLocking(table);
                assertTrue(HeldLocks.lockFingerprint(true) != 0L);
                mark = HeldLocks.acquisitionMark();
            }
        }
        assertEquals(0, heldSinceIn(table, mark), "free between the two blocks");
        HeldLocks.callLocking(table);
        synchronized (table) { // a call that takes it itself
            assertTrue(HeldLocks.lockFingerprint(true) != 0L);
            mark = HeldLocks.acquisitionMark();
        }
        assertEquals(0, heldSinceIn(table, mark), "free after the call");
    }

    /** What is held since {@code mark} in a woven block on {@code table}, which is free before it. */
    private static int heldSinceIn(Object table, long mark) {
        var woven = HeldLocks.holding(table);
        synchronized (table) {
            try {
                HeldLocks.callLocking(table);
                return heldSince(mark);
            } finally {
                woven.close();
            }
        }
    }

    private static int heldSince(long mark) {
        long previous = HeldLocks.countOnlyHeldSince(mark, false);
        try {
            return HeldLocks.intersect(null, new Object()).length;
        } finally {
            HeldLocks.countOnlyHeldSince(previous);
        }
    }

    @Test
    @DisplayName("locks declared and never released stop at the depth a set keeps")
    void unseenLocksAreBounded() {
        HeldLocks.clear();
        int[] asked = new int[1];
        for (int i = 0; i < 1000; i++) {
            int identity = -1 - i;
            HeldLocks.mayHoldUnseen(new HeldLocks.UnseenLock() {
                @Override
                public int identity() {
                    return identity;
                }

                @Override
                public boolean heldNow() {
                    asked[0]++;
                    return true;
                }
            });
        }
        try {
            HeldLocks.lockFingerprint(true);
            assertTrue(asked[0] >= 1 && asked[0] <= HeldLocks.MAX_DEPTH, "asked " + asked[0]);
        } finally {
            HeldLocks.clear();
        }
    }
}
