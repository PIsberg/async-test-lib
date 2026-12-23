package se.deversity.asynctest;

import java.lang.ref.WeakReference;
import java.util.Collections;
import java.util.Date;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.AbstractQueuedLongSynchronizer;
import java.util.concurrent.locks.AbstractQueuedSynchronizer;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.concurrent.locks.StampedLock;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;

import se.deversity.asynctest.diagnostics.BlockingCleanerActionDetector;
import se.deversity.asynctest.diagnostics.HeldLocks;
import se.deversity.asynctest.diagnostics.SynchronizerLocks;
import se.deversity.asynctest.diagnostics.LockLeakDetector;
import se.deversity.asynctest.diagnostics.LockUpgradeDeadlockDetector;
import se.deversity.asynctest.diagnostics.LockOrderValidator;
import se.deversity.asynctest.diagnostics.TryLockMisuseDetector;
import se.deversity.asynctest.telemetry.ControlledSchedule;
import se.deversity.asynctest.telemetry.TelemetryRegistry;
import se.deversity.vibetags.annotations.AIContract;

/**
 * Weave targets that make a {@link Lock} visible to the lock model, the way a monitor already is.
 *
 * <h2>Why locks needed their own hooks</h2>
 *
 * <p>A {@code synchronized} block compiles to {@code MONITORENTER}, which the agent weaves, so the
 * detectors can tell guarded code from racing code. A {@link ReentrantLock}
 * compiles to an ordinary method call and looks like nothing at all, so code guarded by one was
 * reported as unguarded. That is not a corner case: it is how most modern concurrent code guards
 * itself, and Guava's own cache is an example the corpus eval caught.
 *
 * <h2>Read-write locks</h2>
 *
 * <p>The two views of a {@link ReentrantReadWriteLock} are two objects, so a lockset that records
 * the view records a reader and a writer as holding different locks and can never see them agree.
 * The {@code readLock()} and {@code writeLock()} hooks remember which owner a view belongs to, and
 * the acquire hooks record the owner instead, in shared mode for the read view. A reader and a
 * writer then share a lockset, while a write made under the read view stays unguarded, because a
 * lock that admits other readers guards no write.
 *
 * <h2>StampedLock</h2>
 *
 * <p>{@link StampedLock} implements no locking interface, so its call sites get their own hooks:
 * the lock object is the lockset identity, exclusive for a write stamp, shared for a read stamp,
 * released by the {@code unlock*} and conversion hooks. An optimistic read holds nothing, so the
 * lockset records nothing for it; {@code tryOptimisticRead()} and {@code validate(long)} instead
 * tell the telemetry stream where a speculation starts and whether it held, and the drain side
 * counts the reads between them as taken under the lock in shared mode when it did and drops
 * them when it did not (#740). The {@code asReadLock()}/{@code asWriteLock()} views, and those of
 * {@code asReadWriteLock()} (#1498), resolve to the owning {@code StampedLock} the way read-write
 * views resolve to theirs. A {@code ReentrantReadWriteLock} view no woven call handed out keeps
 * its mode and, where the JDK package is open to the library, its owner (#1498).
 *
 * <h2>Ordering</h2>
 *
 * <p>Acquisition is recorded <em>after</em> the lock is taken and release <em>before</em> it is
 * given up, so the recorded interval is always contained by the real one. The opposite order would
 * declare a lock held while a thread is still blocked acquiring it, and an access by another thread
 * in that window would read as guarded when it was not. Under-claiming can only produce a finding
 * on correct code; over-claiming hides a real race, and between those two this library must always
 * take the first.
 *
 * <p>A failed {@link Lock#tryLock()} records nothing, because nothing was acquired. An exception
 * out of {@code lock()} likewise records nothing, since the hook never reaches the record call.
 *
 * @since 1.9.8
 */
@API(status = Status.INTERNAL)
@AIContract(reason = "Called from bytecode the agent rewrites: method names and erased signatures are matched by CollectionAccessWeaver.lockSubstitutions and cannot change independently of it. The acquire-after / release-before ordering is a safety property, not a style choice - recording a lock as held before it is actually held would make another thread's racing access read as guarded, which is the one error direction this library must never take. Every hook must perform the original operation and propagate its exceptions unchanged. The detector delivery inherits the same acquire-after / release-before ordering as the lockset and must keep it: LockOrderValidator builds its nesting edges from the order these calls arrive in, so delivering an acquisition early would invent a hold-and-wait edge that never existed. It resolves each detector through a null-returning AsyncTestContext accessor because a woven call site runs in code that does not know a test exists, so no context is the ordinary case and must cost a null check rather than an exception. DetectorFeeds lists these three as AGENT-fed and DetectorFeedCoverageTest reads this file to check the delivery is still here, so removing a call means reclassifying the detector in the same change.")
public final class AgentLockHooks {

    /**
     * Which lock a view belongs to, and whether it admits other holders. The owner is held weakly:
     * a lock holds its views, so a value naming it strongly kept its own key alive in
     * {@link #VIEWS}, and no woven lock was ever collected (#1498).
     */
    private record View(WeakReference<Object> ownerRef, boolean shared) {

        View(Object owner, boolean shared) {
            this(new WeakReference<>(owner), shared);
        }

        @org.jspecify.annotations.Nullable Object owner() {
            return ownerRef.get();
        }
    }

    /**
     * Every view handed out through a woven {@code readLock()} or {@code writeLock()} call,
     * keyed by identity and held weakly so a lock's lifetime stays its own.
     */
    private static final Map<Lock, View> VIEWS = Collections.synchronizedMap(new WeakHashMap<>());

    /**
     * The {@code ReentrantReadWriteLock} behind each {@code Sync} a woven view call has shown, so
     * a view obtained in unwoven code, which shares its owner's {@code Sync}, resolves to the
     * owner too (#1498). Weak both ways: the lock holds its {@code Sync}.
     */
    private static final Map<Object, WeakReference<ReentrantReadWriteLock>> SYNC_OWNERS =
            Collections.synchronizedMap(new WeakHashMap<>());

    /** Set once a view of a {@link ReadWriteLock} other than the JDK's is registered. */
    private static volatile boolean foreignViews;

    private AgentLockHooks() {
    }

    /**
     * Weaves {@code ReadWriteLock.readLock()}.
     *
     * @param receiver the lock
     * @return its read view
     */
    public static Lock readLock(ReadWriteLock receiver) {
        Lock view = receiver.readLock();
        remember(view, receiver, true);
        return view;
    }

    /**
     * Weaves {@code ReadWriteLock.writeLock()}.
     *
     * @param receiver the lock
     * @return its write view
     */
    public static Lock writeLock(ReadWriteLock receiver) {
        Lock view = receiver.writeLock();
        remember(view, receiver, false);
        return view;
    }

    /**
     * Weaves {@code ReentrantReadWriteLock.readLock()}, whose covariant return type is what a
     * call site compiled against the concrete class expects on the stack.
     *
     * @param receiver the lock
     * @return its read view
     */
    public static ReentrantReadWriteLock.ReadLock readLock(ReentrantReadWriteLock receiver) {
        ReentrantReadWriteLock.ReadLock view = receiver.readLock();
        remember(view, receiver, true);
        return view;
    }

    /**
     * Weaves {@code ReentrantReadWriteLock.writeLock()}, covariant return type included.
     *
     * @param receiver the lock
     * @return its write view
     */
    public static ReentrantReadWriteLock.WriteLock writeLock(ReentrantReadWriteLock receiver) {
        ReentrantReadWriteLock.WriteLock view = receiver.writeLock();
        remember(view, receiver, false);
        return view;
    }

    private static void remember(Lock view, Object owner, boolean shared) {
        if (view == null) {
            return;
        }
        if (!(owner instanceof ReentrantReadWriteLock)) {
            foreignViews = true;
        }
        if (VIEWS.putIfAbsent(view, new View(owner, shared)) == null
                && owner instanceof ReentrantReadWriteLock readWrite) {
            Object sync = ReadWriteSyncs.of(readWrite);
            if (sync != null) {
                SYNC_OWNERS.putIfAbsent(sync, new WeakReference<>(readWrite));
            }
        }
    }

    /** {@return the registered view behind {@code lock}, or {@code null} for an ordinary lock} */
    private static @org.jspecify.annotations.Nullable View viewOf(Lock lock) {
        // The instanceof checks keep every plain ReentrantLock off the map, whose one monitor
        // would otherwise be taken by every thread on every acquisition.
        boolean readWriteView = lock instanceof ReentrantReadWriteLock.ReadLock
                || lock instanceof ReentrantReadWriteLock.WriteLock;
        if (!readWriteView && !foreignViews) {
            return null;
        }
        View view = VIEWS.get(lock);
        if (view != null && view.owner() != null) {
            return view;
        }
        return readWriteView ? unwovenView(lock) : null;
    }

    /**
     * Resolves a {@code ReentrantReadWriteLock} view no woven call handed out: one obtained before
     * an attach, or in unwoven code (#1498). Its mode is its type. Its owner is the lock whose
     * {@code Sync} it shares, when a woven call has shown that lock, else the {@code Sync} itself,
     * which both views of one lock share; only when the {@code Sync} cannot be read (the JDK
     * package is not open to the library, as without the agent) is the view its own lock.
     * Remembered, so the next acquisition finds it.
     */
    private static View unwovenView(Lock lock) {
        boolean shared = lock instanceof ReentrantReadWriteLock.ReadLock;
        Object sync = ReadWriteSyncs.of(lock);
        Object owner = lock;
        if (sync != null) {
            WeakReference<ReentrantReadWriteLock> known = SYNC_OWNERS.get(sync);
            ReentrantReadWriteLock readWrite = known == null ? null : known.get();
            owner = readWrite == null ? sync : readWrite;
        }
        View view = new View(owner, shared);
        VIEWS.put(lock, view);
        return view;
    }

    /**
     * Reads the private {@code sync} field a {@code ReentrantReadWriteLock} and both its views
     * hold, through handles resolved once. Readable when {@code java.util.concurrent.locks} is
     * open to the library, which the agent's install arranges; otherwise every read answers
     * {@code null}.
     */
    private static final class ReadWriteSyncs {

        private static final java.lang.invoke.@org.jspecify.annotations.Nullable VarHandle OF_LOCK =
                handle(ReentrantReadWriteLock.class);
        private static final java.lang.invoke.@org.jspecify.annotations.Nullable VarHandle OF_READ =
                handle(ReentrantReadWriteLock.ReadLock.class);
        private static final java.lang.invoke.@org.jspecify.annotations.Nullable VarHandle OF_WRITE =
                handle(ReentrantReadWriteLock.WriteLock.class);

        private static java.lang.invoke.@org.jspecify.annotations.Nullable VarHandle handle(Class<?> owner) {
            try {
                java.lang.invoke.MethodHandles.Lookup lookup = java.lang.invoke.MethodHandles
                        .privateLookupIn(owner, java.lang.invoke.MethodHandles.lookup());
                Class<?> sync = Class.forName("java.util.concurrent.locks.ReentrantReadWriteLock$Sync");
                return lookup.findVarHandle(owner, "sync", sync);
            } catch (ReflectiveOperationException | RuntimeException notOpen) {
                return null;
            }
        }

        static @org.jspecify.annotations.Nullable Object of(Object lockOrView) {
            java.lang.invoke.VarHandle handle = lockOrView instanceof ReentrantReadWriteLock ? OF_LOCK
                    : lockOrView instanceof ReentrantReadWriteLock.ReadLock ? OF_READ
                    : lockOrView instanceof ReentrantReadWriteLock.WriteLock ? OF_WRITE
                    : null;
            if (handle == null) {
                return null;
            }
            try {
                return handle.get(lockOrView);
            } catch (RuntimeException unreadable) {
                return null;
            }
        }
    }

    /**
     * Whether a controlled schedule may treat {@code lock} as held by one worker at a time (#1022).
     * A read lock is shared: treating it as exclusive would keep a second reader out while the
     * first is paused inside, and hide exactly the overlap a read-side race needs. Any other
     * {@code Lock} implementation may be shared too, so only these two are named to the schedule;
     * the rest get a plain scheduling point.
     *
     * <p>None is named while only {@code fields=true} weaves the lock calls (#1869): {@code Condition.await}
     * is woven with {@code collections=true}, so without it the schedule would keep a lock its waiter has let
     * go, refuse the peer that is to signal, and stall the round. Such a call is then no scheduling point
     * either, as before those calls were woven there.
     */
    private static boolean exclusive(Lock lock) {
        return !AgentThreadHooks.locksWovenWithoutWaits()
                && (lock instanceof ReentrantLock || lock instanceof ReentrantReadWriteLock.WriteLock);
    }

    private static void point() {
        if (!AgentThreadHooks.locksWovenWithoutWaits()) {
            ControlledSchedule.point();
        }
    }

    private static void beforeBlockingAcquire(Lock lock) {
        if (exclusive(lock)) {
            ControlledSchedule.acquiring(lock);
        } else {
            point();
        }
    }

    /** {@return whether a thread other than this one holds {@code lock} in a way that keeps this one out} */
    private static boolean heldByAnother(Lock lock) {
        if (lock instanceof ReentrantLock plain) {
            return plain.isLocked() && !plain.isHeldByCurrentThread();
        }
        View view = viewOf(lock);
        if (view == null || !(view.owner() instanceof ReentrantReadWriteLock owner)) {
            return false;
        }
        return (owner.isWriteLocked() && !owner.isWriteLockedByCurrentThread())
                || (!view.shared() && owner.getReadLockCount() > owner.getReadHoldCount());
    }

    /**
     * @param blocking whether the acquisition could have waited: false for a successful
     *                 {@code tryLock}, which can never be the waiting side of a deadlock (#1242)
     * @param callSite where the call is, or {@code null} for a method reference (#1828)
     */
    private static void noteAcquired(Lock lock, boolean blocking,
                                     @org.jspecify.annotations.Nullable String callSite) {
        View view = viewOf(lock);
        // Read once: the owner is held weakly, and a second read could find it collected.
        Object owner = view == null ? null : view.owner();
        if (view == null || owner == null) {
            HeldLocks.acquired(lock);
            deliverAcquired(lock, lock, blocking, false, callSite);
        } else {
            HeldLocks.acquired(owner, view.shared());
            deliverAcquired(owner, lock, blocking, view.shared(), callSite);
        }
    }

    private static void noteReleased(Lock lock) {
        View view = viewOf(lock);
        Object owner = view == null ? null : view.owner();
        if (view == null || owner == null) {
            HeldLocks.released(lock);
            deliverReleased(lock, lock, false);
        } else {
            HeldLocks.released(owner, view.shared());
            deliverReleased(owner, lock, view.shared());
        }
    }

    /**
     * Woven before a {@code close()} call outside the JDK, with its receiver (#1986). A library may
     * release a lock in its owner's {@code close()} rather than through {@code unlock()}, as Chronicle
     * Map's query context does, so the calling thread's holds of the locks it owns end here: in
     * {@code LockLeakDetector}, in {@link HeldLocks}, whose kept hold made every later access look
     * guarded, and in {@code LockOrderValidator}, where it nested every later lock (#2097). Called
     * before the close, which keeps the release-before ordering. A JDK resource the close-race feed
     * follows arrives here when the call site types it {@code Closeable} or {@code AutoCloseable},
     * and its close is recorded too ({@link AgentCloseHooks#closing}, #2206).
     *
     * @param owner the object being closed
     * @since 1.15.2
     */
    public static void lockOwnerClosing(Object owner) {
        ownerClosing(owner);
        AgentCloseHooks.closing(owner); // a close the call site types as Closeable (#2206)
    }

    /**
     * The lock half of {@link #lockOwnerClosing}, for the {@code close()} of a user subclass of a type
     * another table substitutes: {@code ExecutorService}, {@code ZipFile}, {@code RandomAccessFile},
     * {@code Deflater} and {@code Inflater} (#2250). A call is substituted once, so the close weaver
     * never sees that call, and a lock the subclass releases in its {@code close()} stayed held. Those
     * hooks record the close for the close-race feed themselves, so only the lock half runs here, and
     * only for a receiver whose runtime class is outside the JDK. That is the receiver's class, not the
     * type the call site names, which is what the close weaver asks: a close typed
     * {@code ExecutorService} on a user pool is credited here, where the weaver would credit a close
     * typed to the pool's own class. Called before the close, as the weaver's call is, so a lock the
     * close takes is not nested inside the one it releases.
     *
     * @param owner the receiver of the substituted {@code close()}, or {@code null}, which the close
     *              itself then rejects
     */
    static void userOwnerClosing(@org.jspecify.annotations.Nullable Object owner) {
        if (owner != null && !isJdkClass(owner.getClass().getName())) {
            ownerClosing(owner);
        }
    }

    /** {@return whether {@code name} is a JDK class's, the owners the close weaver leaves alone} */
    private static boolean isJdkClass(String name) {
        return name.startsWith("java.") || name.startsWith("javax.") || name.startsWith("jdk.")
                || name.startsWith("sun.") || name.startsWith("com.sun.");
    }

    /** Ends the calling thread's holds of the locks {@code owner}'s close releases (#1986, #2097). */
    private static void ownerClosing(Object owner) {
        HeldLocks.ownerClosed(owner);
        LockOrderValidator order = AsyncTestContext.currentLockOrderValidator();
        if (order != null) {
            order.recordOwnerClosed(owner);
        }
        LockLeakDetector leak = AsyncTestContext.currentLockLeakDetector();
        if (leak != null) {
            leak.recordOwnerClosed(owner);
        }
    }

    /**
     * Hands an acquisition to the detectors whose whole input is the acquire/release stream.
     *
     * <p>Until this existed the stream stopped at {@link HeldLocks}, which answers only "is this
     * access guarded". {@code LockOrderValidator} and {@code LockLeakDetector} ask questions the
     * same events already answer, and both were reachable only by hand-written {@code record}
     * calls, so a user who attached the agent and wrote no instrumentation got silence from them
     * on code that was genuinely inverting its lock order.
     *
     * <p>The lockset identity is passed to the order validator rather than the lock object: a
     * {@code ReentrantReadWriteLock}'s two views are two objects, and an order built from views
     * sees a reader and a writer as different locks. The leak detector takes the {@code Lock} its
     * signature requires, so a view is its own subject there, which is also what a leak means for
     * one.
     *
     * <p>No allocation: the name is {@code Class.getName()}, which {@code Class} already holds,
     * the same choice {@link AgentCollectionHooks} documents for its label.
     *
     * <p>{@code TryLockMisuseDetector} is told too, so a failed {@code tryLock} that falls back to
     * a blocking acquire is not judged at the {@code unlock()} by the stale failure (#757).
     *
     * @param identity the lockset identity, the owner for a view
     * @param lock     the lock the call site actually named
     * @param blocking whether the acquisition could have waited, which decides whether
     *                 {@code LockOrderValidator} records an edge into it (#1242)
     * @param shared   whether the view is a read lock, which two threads hold at once, so it orders
     *                 nothing between two readers (#1496)
     * @param callSite where the call is, or {@code null} for a method reference (#1828)
     */
    private static void deliverAcquired(Object identity, Lock lock, boolean blocking, boolean shared,
                                        @org.jspecify.annotations.Nullable String callSite) {
        AgentMonitorHooks.synchronizerApiUse(lock);
        if (!(identity instanceof Lock)) { // a view's owner, which is a ReadWriteLock or StampedLock
            AgentMonitorHooks.synchronizerApiUse(identity);
        }
        LockOrderValidator order = AsyncTestContext.currentLockOrderValidator();
        if (order != null) {
            order.recordLockAcquisition(identity, blocking, shared);
        }
        LockLeakDetector leak = AsyncTestContext.currentLockLeakDetector();
        if (leak != null) {
            leak.recordLockAcquired(lock, lock.getClass().getName(), callSite);
        } else {
            // A thread the run handed work to (#1339): its hold is kept apart from the workers'.
            leak = AsyncTestContext.helperLockLeakDetector();
            if (leak != null) {
                leak.recordHelperAcquired(lock, lock.getClass().getName(), callSite);
            }
        }
        TryLockMisuseDetector tryLocks = AsyncTestContext.currentTryLockMisuseDetector();
        if (tryLocks != null) {
            tryLocks.recordLockAcquired(lock, Thread.currentThread());
        }
    }

    /**
     * The release half of {@link #deliverAcquired(Object, Lock, boolean, boolean, String)}.
     *
     * @param identity the lockset identity, the owner for a view
     * @param lock     the lock the call site actually named
     * @param shared   whether the view released is a read lock, so a writer that downgrades to its
     *                 read lock is a reader again in {@code LockOrderValidator} (#1510)
     */
    private static void deliverReleased(Object identity, Lock lock, boolean shared) {
        LockOrderValidator order = AsyncTestContext.currentLockOrderValidator();
        if (order != null) {
            order.recordLockRelease(identity, shared);
        }
        LockLeakDetector leak = AsyncTestContext.currentLockLeakDetector();
        if (leak != null) {
            leak.recordLockReleased(lock, lock.getClass().getName());
        } else {
            leak = AsyncTestContext.helperLockLeakDetector();
            if (leak != null) {
                leak.recordHelperReleased(lock);
            }
        }
    }

    /**
     * Hands a {@code tryLock} outcome to {@code TryLockMisuseDetector}, including the failures.
     *
     * <p>A failed {@code tryLock} records nothing to the lockset, correctly, because nothing was
     * acquired. It is exactly what this detector exists to see: the misuse it reports is a return
     * value that was ignored, which is invisible unless the failure itself is recorded.
     *
     * @param lock     the lock the call site named
     * @param acquired what {@code tryLock} returned
     */
    private static void deliverTryLock(Lock lock, boolean acquired) {
        TryLockMisuseDetector tryLocks = AsyncTestContext.currentTryLockMisuseDetector();
        if (tryLocks != null) {
            tryLocks.recordTryLockResult(lock, lock.getClass().getName(), acquired,
                    Thread.currentThread());
        }
    }

    /**
     * Tells {@link LockUpgradeDeadlockDetector} about a write acquire made while this thread holds
     * the same {@link ReentrantReadWriteLock}'s read lock and not its write lock (#1255). Such an
     * acquire never succeeds: a blocking one waits forever on the caller's own read hold, a
     * {@code tryLock} always returns {@code false}. Recorded before the call, because a blocking
     * one never returns. The lock answers for the calling thread, exactly and without taking
     * anything, so a write acquire with no read hold, the common case, costs one hold-count read.
     *
     * @param lock   the lock the call site named
     * @param trying whether the call is a {@code tryLock}, which fails instead of blocking
     */
    private static void noteWriteAttempt(Lock lock, boolean trying) {
        if (!(lock instanceof ReentrantReadWriteLock.WriteLock)) {
            return;
        }
        View view = viewOf(lock);
        if (view == null || !(view.owner() instanceof ReentrantReadWriteLock owner)
                || owner.getReadHoldCount() == 0 || owner.isWriteLockedByCurrentThread()) {
            return;
        }
        LockUpgradeDeadlockDetector upgrades = AsyncTestContext.currentLockUpgradeDeadlockDetector();
        if (upgrades == null) {
            return;
        }
        if (trying) {
            upgrades.recordWriteLockTryAttempt(owner, null, Thread.currentThread());
        } else {
            upgrades.recordWriteLockAcquisitionAttempt(owner, "ReentrantReadWriteLock",
                    Thread.currentThread());
        }
    }

    /**
     * Weaves {@code Lock.lock()}.
     *
     * @param receiver the lock
     */
    public static void lock(Lock receiver) {
        lock(receiver, null);
    }

    /**
     * Weaves {@code Lock.lock()} with the place of the call, for the report of a lock never released (#1828).
     *
     * @param receiver the lock
     * @param callSite where the call is, as the agent wove it
     * @since 1.17.0
     */
    public static void lock(Lock receiver, @org.jspecify.annotations.Nullable String callSite) {
        noteWriteAttempt(receiver, false);
        beforeBlockingAcquire(receiver);
        if (BlockingCleanerActionDetector.anyActionRuns() && heldByAnother(receiver)) {
            BlockingCleanerActionDetector.wovenBlocking("Lock.lock (held by another thread)");
        }
        if (LockOrderValidator.anyWaitHoldsALock()) {
            LockOrderValidator.blockingOn(orderIdentity(receiver));
        }
        receiver.lock();
        noteAcquired(receiver, true, callSite);
    }

    /**
     * {@return what the validator records {@code lock} under: a read-write view's owner, else the
     * lock} {@link LockOrderValidator#blockingOn} takes it before a blocking acquisition on any
     * thread (#1972).
     */
    private static Object orderIdentity(Lock lock) {
        View view = viewOf(lock);
        Object owner = view == null ? null : view.owner();
        return owner == null ? lock : owner;
    }

    /**
     * Weaves {@code Lock.lockInterruptibly()}.
     *
     * @param receiver the lock
     * @throws InterruptedException if interrupted while waiting
     */
    public static void lockInterruptibly(Lock receiver) throws InterruptedException {
        lockInterruptibly(receiver, null);
    }

    /**
     * Weaves {@code Lock.lockInterruptibly()} with the place of the call (#1828).
     *
     * @param receiver the lock
     * @param callSite where the call is, as the agent wove it
     * @throws InterruptedException if interrupted while waiting
     * @since 1.17.0
     */
    public static void lockInterruptibly(Lock receiver, @org.jspecify.annotations.Nullable String callSite)
            throws InterruptedException {
        noteWriteAttempt(receiver, false);
        beforeBlockingAcquire(receiver);
        if (BlockingCleanerActionDetector.anyActionRuns() && heldByAnother(receiver)) {
            BlockingCleanerActionDetector.wovenBlocking("Lock.lock (held by another thread)");
        }
        if (LockOrderValidator.anyWaitHoldsALock()) {
            LockOrderValidator.blockingOn(orderIdentity(receiver));
        }
        try {
            receiver.lockInterruptibly();
        } catch (InterruptedException e) {
            if (exclusive(receiver)) {
                // The hold the schedule's grant recorded, if it made one: a worker interrupted
                // while it waited for its turn was never granted (#1418).
                ControlledSchedule.acquireAbandoned(receiver);
            }
            throw e;
        }
        noteAcquired(receiver, true, callSite);
    }

    /**
     * Weaves {@code Lock.tryLock()}.
     *
     * @param receiver the lock
     * @return whether the lock was acquired
     */
    public static boolean tryLock(Lock receiver) {
        return tryLock(receiver, null);
    }

    /**
     * Weaves {@code Lock.tryLock()} with the place of the call (#1828).
     *
     * @param receiver the lock
     * @param callSite where the call is, as the agent wove it
     * @return whether the lock was acquired
     * @since 1.17.0
     */
    public static boolean tryLock(Lock receiver, @org.jspecify.annotations.Nullable String callSite) {
        noteWriteAttempt(receiver, true);
        point();
        boolean acquired = receiver.tryLock();
        if (acquired) {
            if (exclusive(receiver)) {
                ControlledSchedule.acquired(receiver);
            }
            noteAcquired(receiver, false, callSite);
        }
        deliverTryLock(receiver, acquired);
        return acquired;
    }

    /**
     * Weaves {@code Lock.tryLock(long, TimeUnit)}.
     *
     * @param receiver the lock
     * @param time     how long to wait
     * @param unit     the unit of {@code time}
     * @return whether the lock was acquired
     * @throws InterruptedException if interrupted while waiting
     */
    public static boolean tryLock(Lock receiver, long time, TimeUnit unit) throws InterruptedException {
        return tryLock(receiver, time, unit, null);
    }

    /**
     * Weaves {@code Lock.tryLock(long, TimeUnit)} with the place of the call (#1828).
     *
     * @param receiver the lock
     * @param time     how long to wait
     * @param unit     the unit of {@code time}
     * @param callSite where the call is, as the agent wove it
     * @return whether the lock was acquired
     * @throws InterruptedException if interrupted while waiting
     * @since 1.17.0
     */
    public static boolean tryLock(Lock receiver, long time, TimeUnit unit,
                                  @org.jspecify.annotations.Nullable String callSite) throws InterruptedException {
        noteWriteAttempt(receiver, true);
        point();
        boolean acquired = receiver.tryLock(time, unit);
        if (acquired) {
            if (exclusive(receiver)) {
                ControlledSchedule.acquired(receiver);
            }
            noteAcquired(receiver, false, callSite);
        }
        deliverTryLock(receiver, acquired);
        return acquired;
    }

    /**
     * {@return whether this thread does not hold {@code lock}, which the lock itself can say for
     * the JDK's reentrant kinds}: their {@code unlock} then throws, and recording a release first
     * stripped a hold the thread still has, the read hold of a read-write lock whose write view it
     * unlocked by mistake among them (#1418). Any other lock is taken to hold.
     */
    private static boolean notHeldByThisThread(Lock lock) {
        if (lock instanceof ReentrantLock reentrant) {
            return !reentrant.isHeldByCurrentThread();
        }
        if (lock instanceof ReentrantReadWriteLock.WriteLock write) {
            return !write.isHeldByCurrentThread();
        }
        if (lock instanceof ReentrantReadWriteLock.ReadLock) {
            View view = viewOf(lock);
            return view != null && view.owner() instanceof ReentrantReadWriteLock owner
                    && owner.getReadHoldCount() == 0;
        }
        return false;
    }

    /**
     * Weaves {@code Lock.unlock()}.
     *
     * @param receiver the lock
     */
    public static void unlock(Lock receiver) {
        // Released only what this thread holds; the unlock of a lock it does not hold still reaches
        // the try-lock detector, whose finding it is (#1418).
        if (!notHeldByThisThread(receiver)) {
            if (exclusive(receiver)) {
                ControlledSchedule.released(receiver);
            }
            noteReleased(receiver);
        }
        TryLockMisuseDetector tryLocks = AsyncTestContext.currentTryLockMisuseDetector();
        if (tryLocks != null) {
            tryLocks.recordUnlock(receiver, receiver.getClass().getName(), Thread.currentThread());
        }
        receiver.unlock();
    }

    // ------------------------------------------------------------------------------------------
    // Condition.await moved to AgentMonitorHooks with the weaver's entries (#1255), so an await
    // carries the loop back-edge. These stay for an agent jar older than this library, whose lock
    // table still names them: the agent resolves its hooks by name and refuses to install when one
    // is missing. Each makes the moved call, so that agent gets the same recording.
    // ------------------------------------------------------------------------------------------

    /**
     * Kept for an older agent: {@link AgentMonitorHooks#conditionAwait(Condition)}.
     *
     * @param receiver the condition
     * @throws InterruptedException if interrupted while waiting
     */
    public static void conditionAwait(Condition receiver) throws InterruptedException {
        AgentMonitorHooks.conditionAwait(receiver);
    }

    /**
     * Kept for an older agent: {@link AgentMonitorHooks#conditionAwait(Condition, long, TimeUnit)}.
     *
     * @param receiver the condition
     * @param time the maximum time to wait
     * @param unit its unit
     * @return false if the time elapsed first
     * @throws InterruptedException if interrupted while waiting
     */
    public static boolean conditionAwait(Condition receiver, long time, TimeUnit unit) throws InterruptedException {
        return AgentMonitorHooks.conditionAwait(receiver, time, unit);
    }

    /**
     * Kept for an older agent: {@link AgentMonitorHooks#conditionAwaitNanos(Condition, long)}.
     *
     * @param receiver the condition
     * @param nanosTimeout the maximum time to wait
     * @return the time left, as the condition reports it
     * @throws InterruptedException if interrupted while waiting
     */
    public static long conditionAwaitNanos(Condition receiver, long nanosTimeout) throws InterruptedException {
        return AgentMonitorHooks.conditionAwaitNanos(receiver, nanosTimeout);
    }

    /**
     * Kept for an older agent: {@link AgentMonitorHooks#conditionAwaitUninterruptibly(Condition)}.
     *
     * @param receiver the condition
     */
    public static void conditionAwaitUninterruptibly(Condition receiver) {
        AgentMonitorHooks.conditionAwaitUninterruptibly(receiver);
    }

    /**
     * Kept for an older agent: {@link AgentMonitorHooks#conditionAwaitUntil(Condition, Date)}.
     *
     * @param receiver the condition
     * @param deadline the absolute time to wait until
     * @return false if the deadline passed first
     * @throws InterruptedException if interrupted while waiting
     */
    public static boolean conditionAwaitUntil(Condition receiver, Date deadline) throws InterruptedException {
        return AgentMonitorHooks.conditionAwaitUntil(receiver, deadline);
    }

    // ------------------------------------------------------------------------------------------
    // StampedLock. It implements no locking interface: writeLock() hands back a long, so neither
    // the Lock entries nor the view entries above can see it, and code guarded by one read as
    // unguarded. The lock object itself is the lockset identity, exclusive for a write stamp and
    // shared for a read stamp; an optimistic read pushes nothing, because it holds nothing. Its
    // two ends are published instead, and the bridge decides what the reads between them were
    // once validate() has answered (#740).
    // StampedLock is not reentrant, so a thread holds at most one entry for it, which is what
    // makes the mode-blind unlock(long) and the conversions exact: whatever entry exists is the
    // one being released or converted.
    // ------------------------------------------------------------------------------------------

    /** A stamp was issued: the lockset holds the lock, and its own API was used on it (#2231). */
    private static void stampedAcquired(StampedLock lock, boolean shared) {
        HeldLocks.acquired(lock, shared);
        AgentMonitorHooks.synchronizerApiUse(lock);
    }

    /**
     * Weaves {@code StampedLock.writeLock()}.
     *
     * @param receiver the lock
     * @return the stamp
     */
    public static long writeLock(StampedLock receiver) {
        long stamp = receiver.writeLock();
        stampedAcquired(receiver, false);
        return stamp;
    }

    /**
     * Weaves {@code StampedLock.readLock()}.
     *
     * @param receiver the lock
     * @return the stamp
     */
    public static long readLock(StampedLock receiver) {
        long stamp = receiver.readLock();
        stampedAcquired(receiver, true);
        return stamp;
    }

    /**
     * Weaves {@code StampedLock.writeLockInterruptibly()}.
     *
     * @param receiver the lock
     * @return the stamp
     * @throws InterruptedException if interrupted while waiting
     */
    public static long writeLockInterruptibly(StampedLock receiver) throws InterruptedException {
        long stamp = receiver.writeLockInterruptibly();
        stampedAcquired(receiver, false);
        return stamp;
    }

    /**
     * Weaves {@code StampedLock.readLockInterruptibly()}.
     *
     * @param receiver the lock
     * @return the stamp
     * @throws InterruptedException if interrupted while waiting
     */
    public static long readLockInterruptibly(StampedLock receiver) throws InterruptedException {
        long stamp = receiver.readLockInterruptibly();
        stampedAcquired(receiver, true);
        return stamp;
    }

    /**
     * Weaves {@code StampedLock.tryWriteLock()}.
     *
     * @param receiver the lock
     * @return the stamp, 0 for none
     */
    public static long tryWriteLock(StampedLock receiver) {
        long stamp = receiver.tryWriteLock();
        if (stamp != 0L) {
            stampedAcquired(receiver, false);
        }
        return stamp;
    }

    /**
     * Weaves {@code StampedLock.tryReadLock()}.
     *
     * @param receiver the lock
     * @return the stamp, 0 for none
     */
    public static long tryReadLock(StampedLock receiver) {
        long stamp = receiver.tryReadLock();
        if (stamp != 0L) {
            stampedAcquired(receiver, true);
        }
        return stamp;
    }

    /**
     * Weaves {@code StampedLock.tryWriteLock(long, TimeUnit)}.
     *
     * @param receiver the lock
     * @param time     how long to wait
     * @param unit     the unit of {@code time}
     * @return the stamp, 0 for none
     * @throws InterruptedException if interrupted while waiting
     */
    public static long tryWriteLock(StampedLock receiver, long time, TimeUnit unit)
            throws InterruptedException {
        long stamp = receiver.tryWriteLock(time, unit);
        if (stamp != 0L) {
            stampedAcquired(receiver, false);
        }
        return stamp;
    }

    /**
     * Weaves {@code StampedLock.tryReadLock(long, TimeUnit)}.
     *
     * @param receiver the lock
     * @param time     how long to wait
     * @param unit     the unit of {@code time}
     * @return the stamp, 0 for none
     * @throws InterruptedException if interrupted while waiting
     */
    public static long tryReadLock(StampedLock receiver, long time, TimeUnit unit)
            throws InterruptedException {
        long stamp = receiver.tryReadLock(time, unit);
        if (stamp != 0L) {
            stampedAcquired(receiver, true);
        }
        return stamp;
    }

    /**
     * Weaves {@code StampedLock.unlockWrite(long)}.
     *
     * @param receiver the lock
     * @param stamp the write stamp being released, as the acquire returned it
     */
    public static void unlockWrite(StampedLock receiver, long stamp) {
        // A stamp of another mode, or one no longer valid, makes the call throw (#1418).
        if (StampedLock.isWriteLockStamp(stamp) && receiver.validate(stamp)) {
            HeldLocks.released(receiver, false);
        }
        receiver.unlockWrite(stamp);
    }

    /**
     * Weaves {@code StampedLock.unlockRead(long)}.
     *
     * @param receiver the lock
     * @param stamp the read stamp being released, as the acquire returned it
     */
    public static void unlockRead(StampedLock receiver, long stamp) {
        if (StampedLock.isReadLockStamp(stamp) && receiver.validate(stamp)) { // as unlockWrite (#1418)
            HeldLocks.released(receiver, true);
        }
        receiver.unlockRead(stamp);
    }

    /**
     * Weaves {@code StampedLock.unlock(long)}, whose stamp does not say which mode it releases.
     * The release falls back to whatever entry the thread holds for this lock, which is exact
     * because the lock is not reentrant.
     *
     * @param receiver the lock
     * @param stamp    the stamp being released, whichever mode acquired it
     */
    public static void unlock(StampedLock receiver, long stamp) {
        if (StampedLock.isLockStamp(stamp) && receiver.validate(stamp)) { // as unlockWrite (#1418)
            HeldLocks.released(receiver, false);
        }
        receiver.unlock(stamp);
    }

    /**
     * Weaves {@code StampedLock.tryConvertToWriteLock(long)}. On success the thread's entry for
     * this lock, whatever mode it was in (or none, for an optimistic stamp), becomes exclusive.
     * Converting an optimistic stamp answers its speculation as a {@code validate} would: it
     * succeeds only while the stamp still validates (#1498).
     *
     * @param receiver the lock
     * @param stamp    the stamp to convert
     * @return the write stamp, 0 for failure
     */
    public static long tryConvertToWriteLock(StampedLock receiver, long stamp) {
        boolean wasOptimistic = StampedLock.isOptimisticReadStamp(stamp);
        long converted = receiver.tryConvertToWriteLock(stamp);
        if (wasOptimistic) {
            TelemetryRegistry.optimisticReadValidated(receiver, converted != 0L);
        }
        if (converted != 0L) {
            HeldLocks.released(receiver, false);
            stampedAcquired(receiver, false);
        }
        return converted;
    }

    /**
     * Weaves {@code StampedLock.tryConvertToReadLock(long)}. Converting an optimistic stamp
     * answers its speculation, as {@link #tryConvertToWriteLock} does (#1498).
     *
     * @param receiver the lock
     * @param stamp    the stamp to convert
     * @return the read stamp, 0 for failure
     */
    public static long tryConvertToReadLock(StampedLock receiver, long stamp) {
        boolean wasOptimistic = StampedLock.isOptimisticReadStamp(stamp);
        long converted = receiver.tryConvertToReadLock(stamp);
        if (wasOptimistic) {
            TelemetryRegistry.optimisticReadValidated(receiver, converted != 0L);
        }
        if (converted != 0L) {
            HeldLocks.released(receiver, false);
            stampedAcquired(receiver, true);
        }
        return converted;
    }

    /**
     * Weaves {@code StampedLock.tryConvertToOptimisticRead(long)}. A successful conversion
     * releases whatever was held; an optimistic stamp holds nothing, so nothing is pushed, and the
     * reads after it are a speculation its {@code validate} judges, as after
     * {@link #tryOptimisticRead} (#823). Converting an optimistic stamp succeeds only when it still
     * validates, so that counts as its {@code validate} holding before the new speculation opens,
     * and a failure as its {@code validate} failing (#1498).
     *
     * @param receiver the lock
     * @param stamp    the stamp to convert
     * @return the observation stamp, 0 for failure
     */
    public static long tryConvertToOptimisticRead(StampedLock receiver, long stamp) {
        boolean wasOptimistic = StampedLock.isOptimisticReadStamp(stamp);
        long converted = receiver.tryConvertToOptimisticRead(stamp);
        if (converted != 0L) {
            HeldLocks.released(receiver, false);
            if (wasOptimistic) {
                TelemetryRegistry.optimisticReadValidated(receiver, true);
            }
            TelemetryRegistry.optimisticReadStarted(receiver);
        } else if (wasOptimistic) {
            TelemetryRegistry.optimisticReadValidated(receiver, false);
        }
        return converted;
    }

    /**
     * Weaves {@code StampedLock.tryOptimisticRead()}: the start of a speculative read (#740).
     *
     * <p>Nothing is held and nothing is pushed. The start is published after the stamp is taken,
     * so every read that follows it on this thread drains after it and waits for the validation.
     *
     * @param receiver the lock
     * @return the observation stamp, 0 while the lock is held exclusively
     * @since 1.12.3
     */
    public static long tryOptimisticRead(StampedLock receiver) {
        long stamp = receiver.tryOptimisticRead();
        TelemetryRegistry.optimisticReadStarted(receiver);
        return stamp;
    }

    /**
     * Weaves {@code StampedLock.validate(long)}: whether the speculation that stamp started held
     * (#740).
     *
     * <p>Published after the answer, so it drains after every read it judges. A {@code true} means
     * no write lock was taken since the stamp, so the reads in between saw what a reader under the
     * lock in shared mode would have seen; a {@code false} means they may be torn and the caller
     * discards them.
     *
     * @param receiver the lock
     * @param stamp    the stamp to check
     * @return whether no write lock has been taken since the stamp was issued
     * @since 1.12.3
     */
    public static boolean validate(StampedLock receiver, long stamp) {
        boolean valid = receiver.validate(stamp);
        TelemetryRegistry.optimisticReadValidated(receiver, valid);
        return valid;
    }

    /**
     * Woven after {@link #validate} when the caller discards its answer, as
     * {@code lock.validate(stamp);} compiles (#823). A discarded {@code false} means the reads it
     * refuted were used anyway, so they are delivered as plain reads rather than dropped; a
     * discarded {@code true} changes nothing, since those reads were consistent.
     *
     * @param valid what {@code validate} returned, which the caller's {@code POP} would have taken
     * @since 1.12.4
     */
    public static void validateResultDiscarded(boolean valid) {
        if (!valid) {
            TelemetryRegistry.optimisticReadIgnored();
        }
    }

    /**
     * Weaves {@code StampedLock.asReadWriteLock()} (#1498). The views it hands out are the
     * StampedLock's own {@code asReadLock()} and {@code asWriteLock()}, remembered here with the
     * StampedLock as their owner, so a reader through this view and a writer through the stamps
     * share one lock. The woven {@code readLock()}/{@code writeLock()} on the view that follow find
     * them already remembered.
     *
     * @param receiver the lock
     * @return its read-write view
     */
    public static ReadWriteLock asReadWriteLock(StampedLock receiver) {
        ReadWriteLock view = receiver.asReadWriteLock();
        remember(view.readLock(), receiver, true);
        remember(view.writeLock(), receiver, false);
        return view;
    }

    /**
     * Weaves {@code StampedLock.asReadLock()}.
     *
     * @param receiver the lock
     * @return its read view
     */
    public static Lock asReadLock(StampedLock receiver) {
        Lock view = receiver.asReadLock();
        remember(view, receiver, true);
        return view;
    }

    /**
     * Weaves {@code StampedLock.asWriteLock()}.
     *
     * @param receiver the lock
     * @return its write view
     */
    public static Lock asWriteLock(StampedLock receiver) {
        Lock view = receiver.asWriteLock();
        remember(view, receiver, false);
        return view;
    }

    /**
     * Weaves {@code AbstractQueuedSynchronizer.acquire}, an exclusive acquire (#2271).
     *
     * @param receiver the synchronizer
     * @param arg      what its {@code tryAcquire} is given
     */
    public static void synchronizerAcquire(AbstractQueuedSynchronizer receiver, int arg) {
        receiver.acquire(arg);
        SynchronizerLocks.acquired(receiver, arg);
    }

    /**
     * Weaves {@code AbstractQueuedSynchronizer.acquireInterruptibly}.
     *
     * @param receiver the synchronizer
     * @param arg      what its {@code tryAcquire} is given
     * @throws InterruptedException when interrupted before it was acquired
     */
    public static void synchronizerAcquireInterruptibly(AbstractQueuedSynchronizer receiver, int arg)
            throws InterruptedException {
        receiver.acquireInterruptibly(arg);
        SynchronizerLocks.acquired(receiver, arg);
    }

    /**
     * Weaves {@code AbstractQueuedSynchronizer.tryAcquireNanos}.
     *
     * @param receiver     the synchronizer
     * @param arg          what its {@code tryAcquire} is given
     * @param nanosTimeout how long to wait
     * @return whether it was acquired
     * @throws InterruptedException when interrupted before it was acquired
     */
    public static boolean synchronizerTryAcquireNanos(AbstractQueuedSynchronizer receiver, int arg,
                                                      long nanosTimeout) throws InterruptedException {
        boolean acquired = receiver.tryAcquireNanos(arg, nanosTimeout);
        if (acquired) {
            SynchronizerLocks.acquired(receiver, arg);
        }
        return acquired;
    }

    /**
     * Weaves {@code AbstractQueuedSynchronizer.release}.
     *
     * @param receiver the synchronizer
     * @param arg      what its {@code tryRelease} is given
     * @return what the release returned
     */
    public static boolean synchronizerRelease(AbstractQueuedSynchronizer receiver, int arg) {
        SynchronizerLocks.releasing(receiver, arg);
        return receiver.release(arg);
    }

    /**
     * Weaves {@code AbstractQueuedLongSynchronizer.acquire}, an exclusive acquire (#2271).
     *
     * @param receiver the synchronizer
     * @param arg      what its {@code tryAcquire} is given
     */
    public static void synchronizerAcquire(AbstractQueuedLongSynchronizer receiver, long arg) {
        receiver.acquire(arg);
        SynchronizerLocks.acquired(receiver, arg);
    }

    /**
     * Weaves {@code AbstractQueuedLongSynchronizer.acquireInterruptibly}.
     *
     * @param receiver the synchronizer
     * @param arg      what its {@code tryAcquire} is given
     * @throws InterruptedException when interrupted before it was acquired
     */
    public static void synchronizerAcquireInterruptibly(AbstractQueuedLongSynchronizer receiver, long arg)
            throws InterruptedException {
        receiver.acquireInterruptibly(arg);
        SynchronizerLocks.acquired(receiver, arg);
    }

    /**
     * Weaves {@code AbstractQueuedLongSynchronizer.tryAcquireNanos}.
     *
     * @param receiver     the synchronizer
     * @param arg          what its {@code tryAcquire} is given
     * @param nanosTimeout how long to wait
     * @return whether it was acquired
     * @throws InterruptedException when interrupted before it was acquired
     */
    public static boolean synchronizerTryAcquireNanos(AbstractQueuedLongSynchronizer receiver, long arg,
                                                      long nanosTimeout) throws InterruptedException {
        boolean acquired = receiver.tryAcquireNanos(arg, nanosTimeout);
        if (acquired) {
            SynchronizerLocks.acquired(receiver, arg);
        }
        return acquired;
    }

    /**
     * Weaves {@code AbstractQueuedLongSynchronizer.release}.
     *
     * @param receiver the synchronizer
     * @param arg      what its {@code tryRelease} is given
     * @return what the release returned
     */
    public static boolean synchronizerRelease(AbstractQueuedLongSynchronizer receiver, long arg) {
        SynchronizerLocks.releasing(receiver, arg);
        return receiver.release(arg);
    }
}
