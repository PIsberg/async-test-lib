package se.deversity.asynctest.diagnostics;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import se.deversity.asynctest.AsyncTestContext;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;

/**
 * The set of locks the calling thread currently holds, as far as the library can know it.
 *
 * <p><strong>Why this exists.</strong> A detector that watches a shared instance can ask
 * {@link Thread#holdsLock(Object)} about that instance and nothing else, because that is the only
 * lock it can name. So {@code synchronized (theInstance)} is recognised as correct guarding and
 * every other guard - a {@code ReentrantLock}, a private lock object, the enclosing service's own
 * monitor - looks identical to no guard at all. That was the single remaining cause of every
 * false positive the accuracy evals pinned.
 *
 * <p>Declaring a lock here closes that gap. What the detectors then compute is the classic Eraser
 * lockset: for each tracked instance, the intersection of the locks held at every recorded access.
 * While that intersection is non-empty some lock consistently protects the instance, and the
 * sharing is reported only once it becomes empty. Guard-on-self falls out as one member of the
 * set rather than a special case.
 *
 * <h2>Usage</h2>
 *
 * <pre>{@code
 * try (var held = AsyncTestContext.holdingLock(cacheLock)) {
 *     cacheLock.lock();
 *     try {
 *         detector.recordAccess(sharedCache, "cache", Thread.currentThread());
 *         sharedCache.put(k, v);
 *     } finally {
 *         cacheLock.unlock();
 *     }
 * }
 * }</pre>
 *
 * <h2>What it does not do</h2>
 *
 * <p>Without the agent, nothing is discovered automatically: a {@code synchronized} block on an
 * object other than the tracked instance emits no callback the library can observe, so a lock only
 * enters this set when the test declares it.
 *
 * <p>With the agent attached, locks arrive on their own. Since 1.9.6 the weaver instruments
 * {@code MONITORENTER} and {@code MONITOREXIT} and routes them here through
 * {@code TelemetryRegistry.monitorEntered}, so a plain {@code synchronized} block in instrumented
 * code counts as a held lock with no declaration at all. A {@code synchronized} method has no such
 * instruction, so the weaver calls {@link #methodMonitorAcquired(Object)} at its entry and
 * {@link #methodMonitorReleased(Object)} before each return, and its monitor counts in everything
 * the method calls (#822). With {@code fields=true}, {@code arrays=true} or {@code collections=true} the woven
 * {@code Lock.lock()}/{@code unlock()} call sites feed the same stack through
 * {@code AgentLockHooks}, read-write views resolved to their owner and read views marked shared,
 * so a {@link java.util.concurrent.locks.ReentrantLock} needs no declaration either. What still
 * does: a lock acquired only inside code the weaver never sees.
 *
 * <p>An undeclared lock the agent cannot see is invisible and the finding stands, which is the safe
 * direction: the library would rather ask you to verify synchronization that exists than stay
 * silent about one that does not.
 *
 * <p>Deliberately not fed from the other detectors' lock-recording APIs
 * ({@code LockLeakDetector.recordLockAcquired} and friends). Those detectors only exist when
 * enabled, so routing through them would make one detector's verdict depend on whether an
 * unrelated detector is switched on - the same code and configuration producing a finding or not
 * depending on a flag somewhere else is worse than reporting consistently.
 *
 * <p>A thread's set keeps at most {@link #MAX_DEPTH} holds. An acquisition past that is dropped, so
 * the accesses made under it look unguarded and a race reported among them may be a lost guard;
 * the run counts the drops and says so (#2065).
 *
 * <p>Locks are identified by {@link System#identityHashCode}, as tracked instances are everywhere
 * else in this package. A collision would make one lock look like another and could only hide a
 * finding, never invent one.
 *
 * @since 1.9.6
 */
public final class HeldLocks {

    /** Shared empty result: this thread holds nothing, or the intersection has collapsed. */
    static final int[] NONE = new int[0];

    /**
     * Depth cap: the holds one thread's set keeps. Nested locks, re-entries of one lock and holds
     * whose release was never seen all count. Past it a new acquisition is not recorded, so accesses
     * under it look unguarded; each one dropped is counted against the run, which says so at INFO
     * and in the atomicity report (#2065).
     *
     * @since 1.15.2
     */
    public static final int MAX_DEPTH = 64;

    /** The {@link #countOnlyHeldSince(long)} setting under which every held lock counts. */
    static final long EVERY_ACQUISITION = Long.MAX_VALUE;

    /**
     * Per-thread lock stack. Not an {@code InheritableThreadLocal}: a lock held by the thread that
     * spawned a worker is not held by the worker, and inheriting it would invent guarding.
     */
    private static final ThreadLocal<Frame> FRAMES = ThreadLocal.withInitial(Frame::new);

    /** Counts the times releases may have gone unseen on any thread; see {@link #releasesWentUnseen()}. */
    private static final AtomicInteger UNSEEN_PERIODS = new AtomicInteger();

    private HeldLocks() {
    }

    /**
     * The agent's code went out of the classes or came back, so any thread may have let go of a lock unseen (#2348). Each asks its
     * locks before its set is used again.
     */
    @API(status = Status.INTERNAL)
    public static void releasesWentUnseen() {
        UNSEEN_PERIODS.incrementAndGet();
    }

    /** A declared lock region. Closing it releases exactly the lock it opened. */
    public interface Guard extends AutoCloseable {
        /** Ends the region. Never throws, so it is safe in a try-with-resources on any path. */
        @Override
        void close();
    }

    /**
     * A lock whose release may happen where nothing reports it, so its hold is re-confirmed against
     * the lock itself whenever this thread's set is read.
     *
     * <p>A compare-and-swap spinlock is the case (#558). The agent sees the swap that takes it, but a
     * release can go through a call it does not substitute - an {@code updateAndGet}, an
     * {@code Unsafe} store, code it does not weave - and a lock that outlives its release makes
     * every later access on this thread look guarded, which hides a real race. Asking the flag
     * whether this thread still holds it turns an invisible release into an observed one the next
     * time the set matters. An entry whose {@link #stillHeld()} answers {@code false}, or throws,
     * leaves the set.
     *
     * @since 1.12.1
     */
    public interface Revocable {
        /**
         * {@return whether the calling thread still holds this lock}
         *
         * <p>Called on the holding thread, on the hot path of every access recorded while the lock
         * is in the set, so it must be allocation-free and must not call back into this class.
         */
        boolean stillHeld();
    }

    /** {@return the calling thread's frame, with any revocable lock it no longer holds dropped} */
    private static Frame current() {
        Frame frame = FRAMES.get();
        return frame.confirmed();
    }

    /**
     * Declares that the calling thread holds {@code lock} until the returned guard is closed.
     *
     * @param lock the lock object; {@code null} is ignored and yields a no-op guard
     * @return a guard to close when the lock is released, intended for try-with-resources
     */
    public static Guard holding(@Nullable Object lock) {
        if (lock == null) {
            return () -> { };
        }
        acquired(lock);
        return new SingleRelease(lock);
    }

    /**
     * Declares that the calling thread has acquired {@code lock}.
     *
     * <p>For callers whose acquire and release are too far apart for {@link #holding(Object)}.
     * Every call must be paired with {@link #released(Object)} on the same thread; an unpaired
     * acquire leaves the lock in the set for the rest of the invocation and can hide findings,
     * which is why the scoped form is the one to reach for first.
     *
     * @param lock the lock object; {@code null} is ignored
     */
    public static void acquired(@Nullable Object lock) {
        acquired(lock, false);
    }

    /**
     * Declares that the calling thread has acquired {@code lock}, in shared or exclusive mode.
     *
     * <p>A shared acquisition is a read lock: it keeps writers out, and nothing else. It therefore
     * guards a read and never a write, which is the one distinction the lockset has to keep, or a
     * write made under a read lock would look protected by the very lock that permits it. Mapping
     * both views of a {@link java.util.concurrent.locks.ReentrantReadWriteLock} to the one lock
     * object, with this flag telling them apart, is what lets a reader holding the read view and
     * a writer holding the write view share a lockset.
     *
     * @param lock   the lock object; {@code null} is ignored
     * @param shared {@code true} for a read lock, {@code false} for exclusive ownership
     * @since 1.9.8
     */
    public static void acquired(@Nullable Object lock, boolean shared) {
        if (lock != null) {
            FRAMES.get().push(lock, shared, false);
            // after the push, acquire-after: a callback the agent saw dispatched under a lock took this one (#2184)
            AlienCallUnderLockDetector.wovenLockAcquired(lock);
            CompletableFutureCompleteUnderLockDetector.wovenLockAcquired(lock); // or a dependent of a future did (#2327)
        }
    }

    /**
     * Declares that the calling thread is closing {@code closed}, which may release locks declared
     * in its class without calling {@code unlock()}, as Chronicle Map's query context does (#2097).
     * Every hold of such a lock on this thread leaves the set: one whose class is declared in the
     * closed object's class or a superclass of it, or the closed object itself, as
     * {@link #closes(Object, Object)} decides.
     *
     * <p>The match is by class, not instance: nothing says which lock an owner's close releases.
     * Dropping a hold the close did not end is the under-claiming side, which at worst reports a
     * guarded access, while a hold kept past its release makes every later access on this thread
     * look guarded and hides a race. For the same reason a use made under such a lock is
     * discarded rather than published: the release is inferred, not seen.
     *
     * @param closed the object being closed; {@code null} is ignored
     * @since 1.15.2
     */
    public static void ownerClosed(@Nullable Object closed) {
        if (closed != null) {
            Frame frame = FRAMES.get();
            if (frame.depth > 0) {
                frame.dropOwnedBy(closed);
            }
        }
    }

    /**
     * The class whose {@code close()} may release a lock of each class: the class it is declared in,
     * or {@code Void.class} for none. Cached, since every woven {@code close()} asks for each custom
     * lock its thread holds (#2097).
     */
    private static final ClassValue<Class<?>> CLOSING_OWNERS = new ClassValue<>() {
        @Override
        protected Class<?> computeValue(Class<?> type) {
            try {
                Class<?> declaring = type.getDeclaringClass();
                return declaring != null ? declaring : Void.class;
            } catch (RuntimeException | LinkageError unresolvable) {
                // A shaded or stripped jar can leave the InnerClasses entry naming a class that is
                // gone, and a closed loader can refuse; this runs inside woven code that must not throw.
                return Void.class;
            }
        }
    };

    /**
     * {@return whether {@code lock} is a lock a {@code close()} may release without {@code unlock()}:
     * a {@link java.util.concurrent.locks.Lock} or the {@link java.util.concurrent.locks.ReadWriteLock}
     * behind a view, other than a JDK class, a {@code ReentrantLock} or a {@code ReentrantReadWriteLock},
     * whose release is an {@code unlock()} the agent sees}
     */
    static boolean closable(Object lock) {
        return (lock instanceof java.util.concurrent.locks.Lock
                        || lock instanceof java.util.concurrent.locks.ReadWriteLock)
                && !(lock instanceof ReentrantLock)
                && !(lock instanceof ReentrantReadWriteLock)
                && !lock.getClass().getName().startsWith("java.");
    }

    /**
     * {@return the class whose {@code close()} may release {@code lock} (#1986): the class the
     * lock's class is declared in, or {@code null} for a lock that is not {@link #closable}, or one
     * whose class is top-level, local or anonymous}
     *
     * @param lock a lockset identity: a {@link java.util.concurrent.locks.Lock}, or the
     *             {@link java.util.concurrent.locks.ReadWriteLock} behind a view
     */
    static @Nullable Class<?> closingOwnerOf(Object lock) {
        if (!closable(lock)) {
            return null;
        }
        Class<?> owner = CLOSING_OWNERS.get(lock.getClass());
        return owner == Void.class ? null : owner;
    }

    /**
     * {@return whether closing {@code closed} may release {@code lock} (#2097)}: the lock is
     * {@link #closable} and is the closed object itself, or, for the {@code ReadWriteLock} behind a
     * view, of the closed object's class, or its class is declared in the closed object's class or
     * a superclass of it
     */
    @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"}) // a lock closing itself, by identity
    static boolean closes(Object closed, Object lock) {
        if (!closable(lock)) {
            return false;
        }
        if (closed == lock) {
            return true;
        }
        Class<?> type = closed.getClass();
        if (lock instanceof java.util.concurrent.locks.ReadWriteLock && declaredIn(type, lock.getClass())) {
            return true;
        }
        Class<?> owner = CLOSING_OWNERS.get(lock.getClass());
        return owner != Void.class && declaredIn(type, owner);
    }

    /** {@return whether {@code type} is {@code owner} or extends it} */
    static boolean declaredIn(Class<?> type, Class<?> owner) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            if (c == owner) {
                return true;
            }
        }
        return false;
    }

    /**
     * Declares that the calling thread has released {@code lock}.
     *
     * <p>Releases the most recent matching acquisition, so reentrant acquisition works and a
     * non-LIFO release order does not corrupt the set. A release with no matching acquire is
     * ignored rather than throwing: this is diagnostic bookkeeping and must never be the reason a
     * user's test fails.
     *
     * @param lock the lock object; {@code null} is ignored
     */
    public static void released(@Nullable Object lock) {
        released(lock, false);
    }

    /**
     * Declares that the calling thread has released {@code lock}, matching the mode it was
     * acquired in, so a thread that holds both views of a read-write lock releases the right one.
     *
     * @param lock   the lock object; {@code null} is ignored
     * @param shared the mode passed to {@link #acquired(Object, boolean)}
     * @since 1.9.8
     */
    public static void released(@Nullable Object lock, boolean shared) {
        if (lock != null) {
            FRAMES.get().pop(lock, shared);
        }
    }

    /**
     * Declares that the calling thread has entered a {@code synchronized} method holding
     * {@code monitor}: {@code this} for an instance method, the class for a static one.
     *
     * <p>A {@code synchronized} method takes its monitor from an access flag, so no instruction
     * says so, and the woven code this is called from sits at the method's entry (#822). Its
     * matching {@link #methodMonitorReleased(Object)} is woven before each return, but nothing is
     * woven on an exception leaving the method: that would need a handler, and a handler needs
     * stack map frames the weaver does not compute. So the entry is re-confirmed with
     * {@link Thread#holdsLock(Object)} whenever this thread's set is read, as a
     * {@link Revocable} lock is, and one the thread no longer holds leaves the set. An entry kept
     * after its release would make every later access on this thread look guarded, which hides a
     * race; one dropped while still held, as by a stale entry's removal while an outer frame holds
     * the same monitor, can only report an access that was guarded.
     *
     * <p>Being inside the method is proof the monitor is held, so a lock taken this way counts
     * wherever the thread goes from there: in a helper, in another object's method, in a static
     * method or a lambda body the {@code synchronized} method calls.
     *
     * @param monitor the monitor the method holds; {@code null} is ignored
     * @since 1.12.3
     */
    public static void methodMonitorAcquired(@Nullable Object monitor) {
        if (monitor != null) {
            FRAMES.get().push(monitor, false, true);
            AlienCallUnderLockDetector.wovenLockAcquired(monitor);
            CompletableFutureCompleteUnderLockDetector.wovenLockAcquired(monitor);
        }
    }

    /**
     * Declares that the calling thread is returning from the {@code synchronized} method whose
     * entry {@link #methodMonitorAcquired(Object)} declared, releasing the most recent such entry
     * for {@code monitor} and no {@code synchronized} block's, so a block on the same object keeps
     * its own. A release with no matching entry is ignored.
     *
     * @param monitor the monitor the method held; {@code null} is ignored
     * @since 1.12.3
     */
    public static void methodMonitorReleased(@Nullable Object monitor) {
        if (monitor != null) {
            FRAMES.get().popMethodMonitor(monitor);
        }
    }

    /**
     * A lock taken in JDK code, where nothing is woven, so nothing reports when it is taken or let go
     * (#1982, #2269). It counts in the lockset exactly while {@link #heldNow()} says so, asked whenever
     * the calling thread's set is read. Only the lockset has it, not {@link #anyHeld()},
     * {@link #holds(Object)} or the lock order.
     *
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL)
    public interface UnseenLock {
        /** {@return what stands for the lock in a lockset, as an identity hash does for a monitor} */
        int identity();

        /** {@return whether the calling thread holds the lock} Called on every read; must not call back into this class. */
        boolean heldNow();
    }

    /**
     * Declares that the calling thread is about to hold {@code lock}, or may already.
     *
     * @param lock the lock; one already declared on this thread is not added again
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL)
    public static void mayHoldUnseen(UnseenLock lock) {
        FRAMES.get().addUnseen(lock);
    }

    /**
     * Ends {@link #mayHoldUnseen} for {@code lock}; one never declared is ignored.
     *
     * @param lock what {@link #mayHoldUnseen} was given, compared by reference
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL)
    public static void unseenReleased(UnseenLock lock) {
        FRAMES.get().removeUnseen(lock);
    }

    /**
     * Declares that the calling thread is about to call JDK code that synchronizes on {@code monitor}: a
     * method of a {@code Collections.synchronized*} wrapper, a {@code Hashtable} or a {@code Vector}.
     * What that call runs, a function, an {@code equals} or a backing collection of the caller's own,
     * then counts as guarded by it (#2269). Held weakly.
     *
     * @param monitor the object the call locks
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL)
    public static void callLocking(Object monitor) {
        FRAMES.get().callLocking(monitor);
    }

    /** The monitor of a JDK call: held while {@link Thread#holdsLock} says so. */
    private static final class CalledMonitor implements UnseenLock {
        private final java.lang.ref.WeakReference<Object> monitor;
        private final int identity;

        CalledMonitor(Object monitor) {
            this.monitor = new java.lang.ref.WeakReference<>(monitor);
            this.identity = System.identityHashCode(monitor);
        }

        @Override
        public int identity() {
            return identity;
        }

        @Override
        public boolean heldNow() {
            Object known = monitor.get();
            return known != null && Thread.holdsLock(known);
        }
    }

    /**
     * {@return whether the calling thread currently holds {@code lock} by declaration}
     *
     * <p>Says nothing about monitors the thread holds without declaring them; use
     * {@link Thread#holdsLock(Object)} for that.
     *
     * @param lock the lock object
     */
    public static boolean holds(@Nullable Object lock) {
        return lock != null && current().indexOf(lock) >= 0;
    }

    /**
     * {@return whether the calling thread currently holds any lock this class knows about}
     *
     * <p>{@link #holds(Object)} answers the question a detector asks about a named lock: was this
     * access guarded by <em>that</em> one. This asks the question a detector asks about the
     * thread: is it inside a critical section at all. Sleeping while holding a lock is a bug
     * whichever lock it is, so naming one would be the wrong shape.
     *
     * <p>Reads only the calling thread's own frame, so it is a plain field read with no
     * synchronisation and nothing to leak.
     */
    public static boolean anyHeld() {
        return current().depth > 0;
    }

    /**
     * {@return whether the calling thread may hold a lock} {@link #anyHeld} without asking each lock
     * that can go unseen whether it is still held: {@code false} is certain, {@code true} is not (#1798).
     *
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL)
    public static boolean mayHold() {
        return FRAMES.get().depth > 0;
    }

    /**
     * {@return how many locks the calling thread currently holds by this class's accounting}
     *
     * <p>Package-private, with {@link #heldFromTop(int)} and {@link #sharedFromTop(int)}, so that
     * {@code SleepInLockDetector} can walk the whole set. The innermost lock is not always one it
     * can confirm, and one it can confirm may sit below it (#543).
     */
    static int depth() {
        return current().depth;
    }

    /**
     * {@return the lock {@code index} entries below the innermost one, or {@code null} past the end}
     *
     * @param index 0 for the most recently acquired lock
     */
    static @Nullable Object heldFromTop(int index) {
        Frame frame = current();
        return index < 0 || index >= frame.depth ? null : frame.locks[frame.depth - 1 - index];
    }

    /**
     * {@return the lock {@code index} entries below the innermost one when this thread holds it
     * exclusively, or {@code null} for a shared one or past the end}
     *
     * <p>Reads the frame as the last {@link #depth()} on this thread left it, without confirming
     * revocable locks again: for a caller that walks every held lock right after one
     * {@code depth()}. Only the holding thread lets one of its locks go, and it is in here, so the
     * answer cannot change in between. Confirming on every read swept the whole frame twice per
     * held lock on every guarded load, which was most of a {@code fields=true} run's time (#2056).
     *
     * @param index 0 for the most recently acquired lock
     */
    static @Nullable Object exclusiveFromTopAsLastConfirmed(int index) {
        Frame frame = FRAMES.get();
        int at = frame.depth - 1 - index;
        return index < 0 || at < 0 || frame.shared[at] ? null : frame.locks[at];
    }

    /**
     * {@return whether the lock {@code index} entries below the innermost one was taken shared}
     *
     * @param index 0 for the most recently acquired lock
     */
    static boolean sharedFromTop(int index) {
        Frame frame = current();
        return index >= 0 && index < frame.depth && frame.shared[frame.depth - 1 - index];
    }

    /**
     * {@return the most recently acquired lock this thread still holds, or {@code null}} The stand-in for the lock of a
     * map's bin ({@link AtomicMapUpdateTokens}) is passed over: it would hide the lock around the update.
     *
     * <p>The innermost one rather than any one: a detector reporting a sleep under a lock wants
     * the lock the code was actually inside, and that is the last one pushed.
     *
     * <p>Reads only the calling thread's own frame, so it is a plain array read.
     */
    public static @Nullable Object topHeld() {
        Frame frame = current();
        for (int i = frame.depth - 1; i >= 0; i--) {
            if (!AtomicMapUpdateTokens.isToken(frame.locks[i])) {
                return frame.locks[i];
            }
        }
        return null;
    }

    /**
     * Remembers that the calling thread loaded {@code value} from {@code owner}'s {@code field}
     * under each exclusive lock it holds now (#1814), until it lets go of that lock: then
     * {@link HappensBefore} publishes what the thread did while holding it to whoever later takes
     * {@code value} out of the field under the same lock. At most a few uses are kept per thread;
     * one not kept publishes nothing, which can only report.
     *
     * @param owner the object the field belongs to, the declaring class for a static field
     * @param field the field's name, qualified as the agent names it
     * @param value the object the load returned
     */
    static void noteUse(Object owner, String field, Object value) {
        Frame frame = current();
        if (frame.depth > 0) {
            frame.noteUse(owner, field, value);
        }
    }

    /**
     * A store of {@code stored} into {@code owner}'s {@code field}: for each other object the
     * calling thread loaded from that field under a lock it still holds, a take (#1814). It
     * receives what every thread that used that object under the same lock published when it let
     * go, and forgets the use.
     *
     * @param owner  the object the field belongs to, the declaring class for a static field
     * @param field  the field's name, qualified as the agent names it
     * @param stored the value stored, {@code null} included
     */
    static void take(Object owner, String field, @Nullable Object stored) {
        Frame frame = FRAMES.get();
        if (frame.uses > 0) {
            frame.take(owner, field, stored);
        }
    }

    /**
     * Clears the calling thread's declared locks.
     *
     * <p>Called from {@code AsyncTestContext.uninstall()} so the set cannot outlive the invocation
     * that built it. A leak here would carry one round's locks into the next and silence real
     * findings, which is the same hazard the ThreadLocal symmetry rule exists for.
     */
    public static void clear() {
        FRAMES.get().end(); // for whoever kept it, see ofThread()
        FRAMES.remove();
    }

    /**
     * The calling thread's locks, for a caller on that thread that asks at every field access and keeps
     * this rather than have each question look the thread up again (#1798).
     *
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL)
    public interface OfThread {

        /** {@return whether {@link HeldLocks#clear} ended this one} Ask {@link HeldLocks#ofThread} again then. */
        boolean cleared();

        /**
         * {@return what {@link HeldLocks#lockFingerprint(boolean)} answers}
         *
         * @param forWrite whether the access being recorded is a write
         */
        long lockFingerprint(boolean forWrite);
    }

    /**
     * {@return the calling thread's locks, to be used on this thread only}
     *
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL)
    public static OfThread ofThread() {
        return FRAMES.get();
    }

    /**
     * {@return a mark in the calling thread's order of lock acquisitions: every lock it holds now
     * was acquired at or before it, and every lock it acquires from now on, including one it
     * releases and takes again, after it}
     *
     * <p>For a detector that judges two accesses as one unit, such as a seek and the read relying
     * on it (#831). A lock guards the unit only if it was held without a break from the first
     * access to the second, and probing it at both ends cannot tell that from a release and a new
     * acquisition in between. The mark taken at the first access, passed to
     * {@link #countOnlyHeldSince(long)} around the probe at the second, can.
     */
    static long acquisitionMark() {
        return current().acquisitions;
    }

    /**
     * Makes {@link #intersect} on the calling thread count only the locks this thread has held
     * without a break since {@code mark}, until the returned setting is passed back.
     *
     * <p>The tracked instance's own monitor, which {@link Thread#holdsLock} answers for, counts
     * when this frame has an entry for it acquired at or before the mark, and also when the frame
     * has no entry for it at all: a {@code synchronized} block the agent did not weave never
     * reaches this class, so whether that monitor was released in between cannot be seen, and it
     * is taken as held across, as it was before the mark existed. A monitor such a block held at
     * the mark and a woven one entered again since is the case
     * {@link #countOnlyHeldSince(long, boolean)} covers; this form says it was not.
     *
     * @param mark a value {@link #acquisitionMark()} returned at the first access of the unit, or
     *             {@link #EVERY_ACQUISITION} to count every held lock again
     * @return the setting in force before this call, to restore in a {@code finally}
     */
    static long countOnlyHeldSince(long mark) {
        return countOnlyHeldSince(mark, false);
    }

    /**
     * {@link #countOnlyHeldSince(long)}, saying whether the tracked instance's own monitor was
     * held at the mark by a hold this frame has no entry for, as {@link #heldUnseen(Object)}
     * answered then.
     *
     * <p>Such a hold, a {@code synchronized} block or method the agent did not weave, has no
     * release anything could report, so with {@code true} the monitor counts whenever
     * {@link Thread#holdsLock} finds it held, whatever entries this frame gained for it since the
     * mark: a woven block or {@code synchronized} method re-entering it inside the unwoven one is
     * no break (#835). It is the assumption a monitor with no entry at all already gets. The
     * flag is not part of the returned setting: passing that back through
     * {@link #countOnlyHeldSince(long)} clears it, so the setting does not nest.
     *
     * @param mark                    a value {@link #acquisitionMark()} returned at the first
     *                                access of the unit, or {@link #EVERY_ACQUISITION}
     * @param monitorHeldUnseenAtMark what {@link #heldUnseen(Object)} answered for the tracked
     *                                instance when {@code mark} was taken
     * @return the setting in force before this call, to restore in a {@code finally}
     */
    static long countOnlyHeldSince(long mark, boolean monitorHeldUnseenAtMark) {
        Frame frame = current();
        long previous = frame.heldSince;
        frame.heldSince = mark;
        frame.monitorHeldUnseenAtMark = monitorHeldUnseenAtMark;
        return previous;
    }

    /**
     * {@return whether the calling thread holds {@code monitor} while this set has no entry for
     * it: the thread entered it in code the agent did not weave, or without the agent at all}
     *
     * <p>Taken with {@link #acquisitionMark()} for {@link #countOnlyHeldSince(long, boolean)}.
     *
     * @param monitor the object whose monitor is asked about, never {@code null}
     */
    static boolean heldUnseen(Object monitor) {
        return Thread.holdsLock(monitor) && current().indexOf(monitor) < 0;
    }

    /**
     * {@return a value identifying the exact set of locks this thread currently holds, or 0 for
     * none}
     *
     * <p>For callers that cannot carry a lockset with them. The agent's telemetry path is the
     * case that needs it: the producer runs on the worker thread, where the set is known, while
     * the analysis runs later on a drain thread, where it is not, and the ring buffer between
     * them is deliberately allocation-free so a set cannot be passed through it.
     *
     * <p>Two accesses holding the same locks produce the same value regardless of the order they
     * took them, which is what lets the drain side ask "was this field always covered by the same
     * locks" without ever seeing the locks. It is a weaker question than the intersection
     * {@link #intersect} computes: a thread holding {@code {A, B}} and one holding {@code {A}}
     * are genuinely both protected by {@code A}, but their values differ and the field is
     * reported. That direction is the safe one, and the detectors say which model produced a
     * finding.
     */
    public static long lockFingerprint() {
        return lockFingerprint(false);
    }

    /**
     * {@return a value identifying the locks this thread holds that guard an access of the given
     * kind, or 0 for none}
     *
     * <p>For a write, a lock held in shared mode is left out: a read lock admits other readers and
     * guards nothing a writer does. For a read every held lock counts.
     *
     * <p>Unlike the fingerprint alone, the set behind this value is recoverable: the first time a
     * thread computes it for a new set, the members are registered so that a consumer on another
     * thread can intersect sets instead of comparing digests. See {@link #members(long)}.
     *
     * @param forWrite whether the access being recorded is a write
     * @since 1.9.8
     */
    public static long lockFingerprint(boolean forWrite) {
        return current().registeredFingerprint(forWrite);
    }

    /**
     * {@return {@link #lockFingerprint(boolean)} with {@code heldMonitor} counted among the held
     * locks, registered the same way, or 0 for none}
     *
     * <p>For a monitor this thread holds without this registry having seen it taken: the monitor of
     * a {@code synchronized} method, which comes from the access flag with no instruction to weave.
     * The weaver knows it statically and passes it to the hooks that need it (#796). The caller
     * vouches that it is held, and nothing is probed. The members stay recoverable through
     * {@link #members(long)}, so a set holding the monitor this way and one holding it through a
     * woven {@code synchronized} block intersect on it.
     *
     * @param heldMonitor a monitor this thread holds, {@code null} for none
     * @param forWrite    whether the access being recorded is a write
     * @since 1.12.3
     */
    public static long registeredLockFingerprint(@Nullable Object heldMonitor, boolean forWrite) {
        if (heldMonitor == null) {
            return lockFingerprint(forWrite);
        }
        return current().registeredFingerprint(System.identityHashCode(heldMonitor), forWrite);
    }

    /**
     * {@return the fingerprint of the locks behind {@code fingerprint} plus the lock whose identity
     * hash is {@code lockHash}, registered like the rest, or {@code fingerprint} itself when its
     * members cannot be recovered}
     *
     * <p>For a consumer that learns after the fact that an access was covered by one more lock
     * than the producer held: the reads of a {@code StampedLock} optimistic read whose
     * {@code validate} held saw what a reader holding that lock in shared mode sees (#740). The
     * value is the one a producer holding both would have computed for a read, so it intersects
     * with everything recorded under the lock itself. A fingerprint the registry no longer knows,
     * because it filled, is returned unchanged rather than guessed at.
     *
     * @param fingerprint a value from {@link #lockFingerprint(boolean)} for a read, 0 for none
     * @param lockHash    {@code System.identityHashCode} of the lock to add
     * @since 1.12.3
     */
    public static long withLock(long fingerprint, int lockHash) {
        int[] held = members(fingerprint);
        if (held == null) {
            return fingerprint;
        }
        long sum = 0L;
        long xor = 0L;
        for (int hash : held) {
            if (hash == lockHash) {
                return fingerprint;
            }
            sum += hash;
            xor ^= hash;
        }
        long value = digest(sum + lockHash, xor ^ lockHash, held.length + 1);
        if (!LocksetRegistry.isRegistered(value)) {
            int[] withLock = Arrays.copyOf(held, held.length + 1);
            withLock[held.length] = lockHash;
            LocksetRegistry.register(value, withLock);
        }
        return value;
    }

    /**
     * {@return the commutative digest of a lockset from the sum and xor of its identity hashes and
     * its size}, never 0, which means nothing held
     */
    private static long digest(long sum, long xor, int size) {
        long value = (sum * 0x9E3779B97F4A7C15L) ^ (xor << 1) ^ ((long) size << 48);
        // 0 is reserved for "nothing held", so a set that digests to it borrows another bit.
        return value == 0L ? 1L : value;
    }

    /**
     * {@return the identity hashes behind a fingerprint produced by {@link #lockFingerprint(boolean)},
     * or {@code null} when the fingerprint is not one this registry has seen}
     *
     * <p>This is what turns the agent path's equality test into the intersection the owner-aware
     * path always computed: a thread holding {@code {A, B}} and one holding {@code {A}} are both
     * covered by {@code A}, which only a consumer that can see the members can tell. The registry
     * is bounded; once full, new sets stay unregistered and a consumer falls back to treating the
     * fingerprint as one opaque lock, which is the equality model this replaces. A caller must not
     * modify the returned array.
     *
     * @param fingerprint a value from {@link #lockFingerprint(boolean)}
     * @since 1.9.8
     */
    public static int @Nullable [] members(long fingerprint) {
        return fingerprint == 0L ? NONE : LocksetRegistry.members(fingerprint);
    }

    /**
     * Forgets every registered lockset. Called when the telemetry registry starts a run: every
     * consumer resolves members as events arrive, so nothing from an earlier run needs them.
     *
     * @since 1.9.8
     */
    public static void forgetRegisteredLocksets() {
        LocksetRegistry.clear();
    }

    /**
     * {@return a value identifying the locks this thread holds, counting {@code self}'s own
     * monitor when it is held, or 0 for none}
     *
     * <p>The variant for detectors that track a specific object and keep per-access state rather
     * than a running intersection. Folding the instance's own monitor in here is what keeps
     * {@code synchronized (theInstance)} recognised without any declaration, exactly as it is for
     * the intersection model.
     *
     * @param self the tracked instance, or {@code null} to ask about declared locks only
     */
    public static long lockFingerprint(@Nullable Object self) {
        return lockFingerprint(self, false);
    }

    /**
     * {@return a value identifying the locks this thread holds that guard an access of the given
     * kind on {@code self}, or 0 for none}
     *
     * <p>The self-aware counterpart of {@link #lockFingerprint(boolean)}: {@code self}'s own
     * monitor joins the set when this thread holds it, and a lock held in shared mode is left out
     * for a write. Two threads writing under the same read lock therefore share no fingerprint,
     * which is the point - a read lock admits every other reader and guards nothing a writer does
     * (#500).
     *
     * @param self     the instance being accessed, whose own monitor counts as a lock on it
     * @param forWrite whether the access being recorded is a write
     * @since 1.11.2
     */
    public static long lockFingerprint(@Nullable Object self, boolean forWrite) {
        int selfHash = self != null && Thread.holdsLock(self) ? System.identityHashCode(self) : 0;
        return current().fingerprint(selfHash, forWrite);
    }

    /**
     * Intersects {@code candidate} with the locks this thread holds right now.
     *
     * <p>Returns {@code null} rather than the input when nothing dropped out, so the caller can
     * skip its compare-and-set entirely on the common path where the guarding is consistent.
     *
     * @param candidate the locks common to every previous access, or {@code null} for none yet
     * @param self      the tracked instance, whose own monitor counts as held when it is
     * @return the new intersection, which is {@code candidate} itself when nothing dropped out
     */
    static int[] intersect(int @Nullable [] candidate, Object self) {
        return intersect(candidate, self, true);
    }

    /**
     * Intersects {@code candidate} with the locks this thread holds right now that guard an access
     * of the given kind: every held lock for a read, only exclusively held ones for a write.
     *
     * @param candidate the locks common to every previous access, or {@code null} for none yet
     * @param self      the tracked instance, whose own monitor counts as held when it is
     * @param forWrite  whether the access is a write, which a shared lock does not guard
     * @return the new intersection, which is {@code candidate} itself when nothing dropped out
     */
    static int[] intersect(int @Nullable [] candidate, Object self, boolean forWrite) {
        Frame frame = current();
        long since = frame.heldSince;
        boolean selfHeld = Thread.holdsLock(self);
        int selfHash = selfHeld ? System.identityHashCode(self) : 0;
        if (selfHeld && since != EVERY_ACQUISITION && !frame.monitorHeldUnseenAtMark) {
            selfHeld = frame.monitorHeldSince(selfHash, since);
        }

        if (candidate == null) {
            return frame.snapshot(selfHeld, selfHash, forWrite, since);
        }
        if (candidate.length == 0) {
            return candidate;
        }

        int kept = 0;
        // Stays null while every candidate lock is still held, which is both the common case and
        // the allocation-free one: a consistently guarded instance never copies its set again.
        int[] survivors = null;
        for (int hash : candidate) {
            boolean stillHeld = (selfHeld && hash == selfHash)
                    || frame.containsHash(hash, forWrite, since);
            if (stillHeld) {
                if (survivors != null) {
                    survivors[kept] = hash;
                }
                kept++;
            } else if (survivors == null) {
                // First drop: copy what survived so far into a fresh array, leaving the shared
                // candidate untouched for any thread reading it concurrently.
                survivors = new int[candidate.length - 1];
                System.arraycopy(candidate, 0, survivors, 0, kept);
            }
        }
        if (survivors == null) {
            return candidate;
        }
        if (kept == 0) {
            return NONE;
        }
        return kept == survivors.length ? survivors : Arrays.copyOf(survivors, kept);
    }

    /** One thread's lock stack. Confined to its own thread, so it needs no synchronization. */
    private static final class Frame implements OfThread {

        /** Set when the thread's frame was replaced; a keeper of this one has to ask again. */
        private boolean cleared;

        @Override
        public boolean cleared() {
            return cleared;
        }

        @Override
        public long lockFingerprint(boolean forWrite) {
            return confirmed().registeredFingerprint(forWrite);
        }

        /** Ends this frame: it holds nothing and keeps no lock or loaded object reachable. */
        void end() {
            cleared = true;
            Arrays.fill(locks, 0, depth, null);
            depth = 0;
            revocable = 0;
            useLocks = null;
            useOwners = new Object[0];
            useValues = new Object[0];
            uses = 0;
            Arrays.fill(unseen, 0, unseenCount, null);
            unseenCount = 0;
            fingerprintsValid = false;
        }

        /** How many reads in a row may find an unseen lock not held before it is forgotten. */
        private static final int MOST_MISSES = 16;

        /** The unseen locks this thread may hold: whether it does, since when, and reads that said no. */
        private UnseenLock[] unseen = new UnseenLock[0];
        private boolean[] unseenHeld = new boolean[0];
        private long[] unseenAt = new long[0];
        private int[] unseenMisses = new int[0];
        private int unseenCount;

        @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"}) // identity, as for locks
        void addUnseen(UnseenLock lock) {
            for (int i = 0; i < unseenCount; i++) {
                if (unseen[i] == lock) {
                    unseenMisses[i] = 0;
                    return;
                }
            }
            if (unseenCount == MAX_DEPTH) {
                return; // locks taken and never released; one lost reports an access and hides none
            }
            if (unseenCount == unseen.length) {
                int size = Math.max(2, unseenCount * 2);
                unseen = Arrays.copyOf(unseen, size);
                unseenHeld = Arrays.copyOf(unseenHeld, size);
                unseenAt = Arrays.copyOf(unseenAt, size);
                unseenMisses = Arrays.copyOf(unseenMisses, size);
            }
            unseen[unseenCount] = lock;
            unseenHeld[unseenCount] = false;
            unseenMisses[unseenCount] = 0;
            unseenCount++;
        }

        @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"}) // identity, as for locks
        void removeUnseen(UnseenLock lock) {
            for (int i = 0; i < unseenCount; i++) {
                if (unseen[i] == lock) {
                    removeUnseenAt(i);
                    return;
                }
            }
        }

        private void removeUnseenAt(int at) {
            if (unseenHeld[at]) {
                fingerprintsValid = false;
            }
            unseenCount--;
            unseen[at] = unseen[unseenCount];
            unseenHeld[at] = unseenHeld[unseenCount];
            unseenAt[at] = unseenAt[unseenCount];
            unseenMisses[at] = unseenMisses[unseenCount];
            unseen[unseenCount] = null;
        }

        /** Adds {@code monitor}, and forgets the monitors of earlier calls that have returned. */
        @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"}) // the monitor, by identity
        void callLocking(Object monitor) {
            for (int i = unseenCount - 1; i >= 0; i--) {
                if (unseen[i] instanceof CalledMonitor called) {
                    boolean held = called.heldNow();
                    if (called.monitor.get() == monitor) {
                        unseenMisses[i] = 0;
                        if (!held && unseenHeld[i]) {
                            unseenHeld[i] = false; // the call before let go: the next hold is a new one
                            fingerprintsValid = false;
                        }
                        return;
                    }
                    if (!held) {
                        removeUnseenAt(i);
                    }
                }
            }
            addUnseen(new CalledMonitor(monitor));
        }

        /** Asks each unseen lock whether it is held now. */
        private void settleUnseen() {
            for (int i = unseenCount - 1; i >= 0; i--) {
                boolean held = unseen[i].heldNow();
                if (held && !unseenHeld[i] && hasHash(unseen[i].identity())) {
                    unseenMisses[i] = 0; // held by a woven block, whose entry says since when
                    continue;
                }
                if (held != unseenHeld[i]) {
                    unseenHeld[i] = held;
                    acquisitions++;
                    unseenAt[i] = acquisitions;
                    fingerprintsValid = false;
                }
                unseenMisses[i] = held ? 0 : unseenMisses[i] + 1;
                if (unseenMisses[i] > MOST_MISSES) {
                    removeUnseenAt(i);
                }
            }
        }

        private boolean hasHash(int hash) {
            for (int i = 0; i < depth; i++) {
                if (hashes[i] == hash) {
                    return true;
                }
            }
            return false;
        }

        /**
         * Ends an unseen hold of the lock with {@code hash} that is over when woven code takes that lock, so
         * the hold that starts now does not pass for the earlier one going on. At the start of a
         * {@code synchronized} method nothing tells the two apart, and it counts as over.
         */
        private void endUnseenBefore(int hash, boolean isMethodMonitor) {
            for (int i = 0; i < unseenCount; i++) {
                if (unseenHeld[i] && unseen[i].identity() == hash && (isMethodMonitor || !unseen[i].heldNow())) {
                    unseenHeld[i] = false;
                }
            }
        }

        /**
         * {@return whether the unseen lock at {@code at} joins the set: held since {@code since}, and not
         * counted already as a lock this frame saw taken, by a woven block inside the call}
         */
        private boolean unseenCounts(int at, boolean forWrite, long since) {
            if (!unseenHeld[at] || unseenAt[at] > since) {
                return false;
            }
            int hash = unseen[at].identity();
            for (int i = 0; i < depth; i++) {
                if (hashes[i] == hash && !(forWrite && shared[i]) && acquiredAt[i] <= since) {
                    return false;
                }
            }
            return true;
        }

        /** {@return this frame, with any revocable lock its thread no longer holds dropped} */
        Frame confirmed() {
            if (unseenPeriods != UNSEEN_PERIODS.get()) {
                dropReleasedUnseen(null, false);
            }
            if (revocable > 0) {
                dropRevoked();
            }
            if (unseenCount > 0) {
                settleUnseen();
            }
            return this;
        }

        /** {@link #UNSEEN_PERIODS} when this frame last knew of every release of its thread. */
        private int unseenPeriods = UNSEEN_PERIODS.get();

        /**
         * Drops the locks this thread let go of while the agent's code was out of the classes (#2348). A lock that cannot be asked
         * goes too: kept, it would guard what the thread does from now on, and hide a race.
         *
         * @param joining       the lock whose acquisition brought the thread here, or {@code null}: a lock it holds once for that
         *                      reason, taken already but not in this set yet, is no answer about the entries that are (#2354)
         * @param joiningShared whether it took {@code joining} as a read lock
         */
        @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"}) // locks are tracked by identity
        private void dropReleasedUnseen(@Nullable Object joining, boolean joiningShared) {
            unseenPeriods = UNSEEN_PERIODS.get();
            for (int i = depth - 1; i >= 0; i--) {
                if (ofMethod[i] || locks[i] instanceof Revocable) {
                    continue; // asked each time the set is read
                }
                int entries = 0;
                for (int j = 0; j <= i; j++) {
                    if (locks[j] == locks[i] && shared[j] == shared[i] && !ofMethod[j]) {
                        entries++;
                    }
                }
                boolean taken = locks[i] == joining && shared[i] == joiningShared
                        && (joining instanceof ReentrantLock || joining instanceof ReentrantReadWriteLock); // a monitor's hook runs before it
                if (entries > timesHeld(locks[i], shared[i]) - (taken ? 1 : 0)) {
                    removeAt(i);
                }
            }
        }

        /**
         * {@return how often the calling thread holds {@code lock} in that mode} A monitor does not say, only whether, and counts
         * once: a second entry kept for a block that ended would guard the thread for good.
         */
        private static int timesHeld(Object lock, boolean isShared) {
            if (lock instanceof ReentrantLock reentrant) {
                return reentrant.getHoldCount();
            }
            if (lock instanceof ReentrantReadWriteLock readWrite) {
                return isShared ? readWrite.getReadHoldCount() : readWrite.getWriteHoldCount();
            }
            return Thread.holdsLock(lock) ? 1 : 0;
        }

        /** The most uses one thread keeps (#1814): a few fields read in one critical section. */
        private static final int MAX_USES = 8;

        /**
         * The objects this thread loaded from a field under a lock it still holds (#1814): the
         * lock and when it was taken, the field's owner and name, and the object. Allocated on
         * the first use, then reused.
         */
        private Object @Nullable [] useLocks;
        private long[] useAcquiredAt = new long[0];
        private Object[] useOwners = new Object[0];
        private String[] useFields = new String[0];
        private Object[] useValues = new Object[0];
        private int uses;

        void noteUse(Object owner, String field, Object value) {
            for (int i = 0; i < depth; i++) {
                if (!shared[i]) {
                    addUse(locks[i], acquiredAt[i], owner, field, value);
                }
            }
        }

        @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"}) // identity, as for locks
        private void addUse(Object lock, long at, Object owner, String field, Object value) {
            Object[] held = useLocks;
            if (held == null) {
                held = new Object[MAX_USES];
                useLocks = held;
                useAcquiredAt = new long[MAX_USES];
                useOwners = new Object[MAX_USES];
                useFields = new String[MAX_USES];
                useValues = new Object[MAX_USES];
            }
            for (int r = 0; r < uses; r++) {
                if (held[r] == lock && useAcquiredAt[r] == at && useOwners[r] == owner
                        && useValues[r] == value && useFields[r].equals(field)) {
                    return;
                }
            }
            if (uses == MAX_USES) {
                return;
            }
            held[uses] = lock;
            useAcquiredAt[uses] = at;
            useOwners[uses] = owner;
            useFields[uses] = field;
            useValues[uses] = value;
            uses++;
        }

        /** Publishes, then forgets, the uses made under the entry at {@code at}, which is let go. */
        private void publishUses(int at) {
            forgetUses(at, true);
        }

        private void discardUses(int at) {
            forgetUses(at, false);
        }

        @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"}) // identity, as for locks
        private void forgetUses(int at, boolean publish) {
            Object[] held = useLocks;
            if (uses == 0 || held == null) {
                return;
            }
            Object lock = locks[at];
            long taken = acquiredAt[at];
            for (int r = uses - 1; r >= 0; r--) {
                if (held[r] == lock && useAcquiredAt[r] == taken) {
                    if (publish) {
                        GuardedHandOffs.releaseUse(lock, useOwners[r], useFields[r], useValues[r]);
                    }
                    removeUse(r);
                }
            }
        }

        @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"}) // identity, as for locks
        void take(Object owner, String field, @Nullable Object stored) {
            Object[] held = useLocks;
            if (held == null) {
                return;
            }
            for (int r = uses - 1; r >= 0; r--) {
                if (useOwners[r] == owner && useValues[r] != stored && useFields[r].equals(field)) {
                    GuardedHandOffs.acquireUse(held[r], owner, field, useValues[r]);
                    removeUse(r);
                }
            }
        }

        /** Moves the last use into {@code r}; one already visited by a loop running downwards. */
        private void removeUse(int r) {
            Object[] held = useLocks;
            if (held == null) {
                return;
            }
            int last = uses - 1;
            held[r] = held[last];
            useAcquiredAt[r] = useAcquiredAt[last];
            useOwners[r] = useOwners[last];
            useFields[r] = useFields[last];
            useValues[r] = useValues[last];
            held[last] = null;
            useOwners[last] = null;
            useFields[last] = null;
            useValues[last] = null;
            uses = last;
        }
        private Object[] locks = new Object[8];
        private int[] hashes = new int[8];
        private boolean[] shared = new boolean[8];

        /** When each entry was acquired: the value {@link #acquisitions} took at its push. */
        private long[] acquiredAt = new long[8];

        /** Whether each entry is a {@code synchronized} method's monitor (#822). */
        private boolean[] ofMethod = new boolean[8];
        private int depth;

        /** How many acquisitions this frame has seen; see {@link HeldLocks#acquisitionMark()}. */
        private long acquisitions;

        /** The {@link HeldLocks#countOnlyHeldSince(long)} setting that {@code intersect} reads. */
        private long heldSince = EVERY_ACQUISITION;

        /** Whether the tracked instance's monitor was held unseen at {@link #heldSince} (#835). */
        private boolean monitorHeldUnseenAtMark;

        /**
         * How many entries are re-confirmed when the set is read, a {@link Revocable} lock or a
         * {@code synchronized} method's monitor, so a frame without one never re-confirms.
         */
        private int revocable;

        /**
         * Cached per-mode fingerprints, recomputed lazily after a push or pop.
         *
         * <p>An access records the fingerprint and nothing changes between two accesses under the
         * same locks, so the digest, and the registration that goes with it, are paid once per
         * lock transition rather than once per field instruction.
         */
        private long readFingerprint;
        private long writeFingerprint;
        private boolean fingerprintsValid;
        private int registeredGeneration;

        void push(Object lock, boolean isShared, boolean isMethodMonitor) {
            if (unseenPeriods != UNSEEN_PERIODS.get()) {
                dropReleasedUnseen(lock, isShared); // before this lock joins, whose acquisition was seen
            }
            if (depth == MAX_DEPTH && revocable > 0) {
                // A full frame may be full of method monitors an exception left behind (#822).
                dropRevoked();
            }
            if (depth == MAX_DEPTH) {
                // Accesses under this lock will look unguarded; count it so the run says so (#2065).
                AsyncTestContext.lockDroppedFromFullLockset();
                return;
            }
            if (depth == locks.length) {
                locks = Arrays.copyOf(locks, locks.length * 2);
                hashes = Arrays.copyOf(hashes, hashes.length * 2);
                shared = Arrays.copyOf(shared, shared.length * 2);
                acquiredAt = Arrays.copyOf(acquiredAt, acquiredAt.length * 2);
                ofMethod = Arrays.copyOf(ofMethod, ofMethod.length * 2);
            }
            locks[depth] = lock;
            hashes[depth] = System.identityHashCode(lock);
            endUnseenBefore(hashes[depth], isMethodMonitor);
            shared[depth] = isShared;
            ofMethod[depth] = isMethodMonitor;
            acquisitions++;
            acquiredAt[depth] = acquisitions;
            depth++;
            if (isMethodMonitor || lock instanceof Revocable) {
                revocable++;
            }
            fingerprintsValid = false;
        }

        void pop(Object lock, boolean isShared) {
            int at = indexOf(lock, isShared, false);
            if (at < 0) {
                // A release in the other mode still refers to this lock: a caller that acquired
                // without a mode and releases with one, or the reverse, must not leak an entry.
                at = indexOf(lock, isShared, true);
                if (at < 0) {
                    return;
                }
            }
            publishUses(at);
            removeAt(at);
        }

        /**
         * Removes every entry, other than a {@code synchronized} method's monitor, that closing
         * {@code closed} may release (#2097).
         */
        void dropOwnedBy(Object closed) {
            for (int i = depth - 1; i >= 0; i--) {
                if (!ofMethod[i] && closes(closed, locks[i])) {
                    removeAt(i);
                }
            }
        }

        /** Removes the topmost {@code synchronized}-method entry for {@code monitor}, if any. */
        @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"})
        void popMethodMonitor(Object monitor) {
            for (int i = depth - 1; i >= 0; i--) {
                if (ofMethod[i] && locks[i] == monitor) {
                    publishUses(i);
                    removeAt(i);
                    return;
                }
            }
        }

        private void removeAt(int at) {
            // A lock left without a release the frame saw, an exception out of a synchronized
            // method, publishes nothing: the thread may have done more since it let go (#1814).
            discardUses(at);
            if (ofMethod[at] || locks[at] instanceof Revocable) {
                revocable--;
            }
            System.arraycopy(locks, at + 1, locks, at, depth - at - 1);
            System.arraycopy(hashes, at + 1, hashes, at, depth - at - 1);
            System.arraycopy(shared, at + 1, shared, at, depth - at - 1);
            System.arraycopy(acquiredAt, at + 1, acquiredAt, at, depth - at - 1);
            System.arraycopy(ofMethod, at + 1, ofMethod, at, depth - at - 1);
            depth--;
            locks[depth] = null;
            fingerprintsValid = false;
        }

        /**
         * Removes every revocable entry this thread no longer holds: a {@link Revocable} lock
         * that says so, and a {@code synchronized} method's monitor {@link Thread#holdsLock}
         * no longer finds, which is one an exception carried out of its method (#822).
         *
         * <p>A lock that cannot answer is treated as released: keeping it would be the direction
         * that hides a race, and dropping it at worst reports an access that was guarded.
         */
        void dropRevoked() {
            for (int i = depth - 1; i >= 0; i--) {
                boolean released = ofMethod[i]
                        ? !Thread.holdsLock(locks[i])
                        : locks[i] instanceof Revocable lock && !confirmHeld(lock);
                if (released) {
                    removeAt(i);
                }
            }
        }

        private static boolean confirmHeld(Revocable lock) {
            try {
                return lock.stillHeld();
            } catch (RuntimeException e) { // NOPMD - diagnostic bookkeeping never fails a test
                return false;
            }
        }

        /**
         * {@return the topmost index holding {@code lock}, or -1}
         *
         * <p>Identity, not {@code equals}: a lock is the object whose monitor is held, and two
         * objects that compare equal are two different monitors. Matching by {@code equals} here
         * would let one lock stand in for another and report consistent guarding that never
         * happened, so the Error Prone suggestion is wrong for this comparison.
         */
        @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"})
        int indexOf(Object lock) {
            for (int i = depth - 1; i >= 0; i--) {
                if (locks[i] == lock) {
                    return i;
                }
            }
            return -1;
        }

        /**
         * {@return the topmost index holding {@code lock} in the given mode, or in either mode
         * when {@code anyMode}, other than a {@code synchronized} method's entry, or -1}
         *
         * <p>A method's entry is left to {@link #popMethodMonitor}: a block on the same object
         * releasing it would leave the block's own entry behind, which nothing re-confirms (#822).
         */
        @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"})
        int indexOf(Object lock, boolean isShared, boolean anyMode) {
            for (int i = depth - 1; i >= 0; i--) {
                if (locks[i] == lock && (anyMode || shared[i] == isShared) && !ofMethod[i]) {
                    return i;
                }
            }
            return -1;
        }

        /**
         * {@return a commutative digest of the held hashes that guard an access of the given kind,
         * or 0 when nothing is held}
         *
         * <p>Commutative on purpose: two threads that took the same two locks in opposite orders
         * are equally protected, and an order-sensitive digest would call that a race. The count
         * is folded in so that a set and a strict subset cannot collide by summing alike.
         */
        long fingerprint(int extraHash, boolean forWrite) {
            boolean addExtra = extraHash != 0 && !containsHash(extraHash, forWrite);
            int size = addExtra ? 1 : 0;
            long sum = 0L;
            long xor = 0L;
            for (int i = 0; i < depth; i++) {
                if (forWrite && shared[i]) {
                    continue;
                }
                sum += hashes[i];
                xor ^= hashes[i];
                size++;
            }
            for (int i = 0; i < unseenCount; i++) {
                if (unseenCounts(i, forWrite, EVERY_ACQUISITION)) {
                    sum += unseen[i].identity();
                    xor ^= unseen[i].identity();
                    size++;
                }
            }
            if (size == 0) {
                return 0L;
            }
            if (addExtra) {
                sum += extraHash;
                xor ^= extraHash;
            }
            return digest(sum, xor, size);
        }

        /**
         * {@return the per-mode fingerprint, registering its members the first time this frame
         * computes it since the last lock transition}
         */
        long registeredFingerprint(boolean forWrite) {
            int generation = LocksetRegistry.generation();
            if (!fingerprintsValid || registeredGeneration != generation) {
                readFingerprint = fingerprint(0, false);
                writeFingerprint = fingerprint(0, true);
                fingerprintsValid = true;
                registeredGeneration = generation;
                if (readFingerprint != 0L && !LocksetRegistry.isRegistered(readFingerprint)) {
                    LocksetRegistry.register(readFingerprint, snapshot(false, 0, false));
                }
                if (writeFingerprint != 0L && !LocksetRegistry.isRegistered(writeFingerprint)) {
                    LocksetRegistry.register(writeFingerprint, snapshot(false, 0, true));
                }
            }
            return forWrite ? writeFingerprint : readFingerprint;
        }

        /**
         * {@return the digest over the held locks plus {@code extraHash}, registering its members
         * the first time any thread computes it since the registry was last cleared}
         */
        long registeredFingerprint(int extraHash, boolean forWrite) {
            long value = fingerprint(extraHash, forWrite);
            if (value != 0L && !LocksetRegistry.isRegistered(value)) {
                LocksetRegistry.register(value, snapshot(true, extraHash, forWrite));
            }
            return value;
        }

        /** {@return whether {@code hash} is held in a mode that guards the given access kind} */
        boolean containsHash(int hash, boolean forWrite) {
            return containsHash(hash, forWrite, EVERY_ACQUISITION);
        }

        /**
         * {@return whether {@code hash} is held in a mode that guards the given access kind by an
         * entry acquired at or before {@code since}}
         */
        boolean containsHash(int hash, boolean forWrite, long since) {
            for (int i = 0; i < depth; i++) {
                if (hashes[i] == hash && !(forWrite && shared[i]) && acquiredAt[i] <= since) {
                    return true;
                }
            }
            for (int i = 0; i < unseenCount; i++) {
                if (unseenHeld[i] && unseen[i].identity() == hash && unseenAt[i] <= since) {
                    return true;
                }
            }
            return false;
        }

        /**
         * {@return whether a monitor this thread holds, with identity hash {@code hash}, has been
         * held since {@code since}: an entry for it acquired at or before then, or no entry for it
         * at all, since a monitor entered in code the agent did not weave never gets one}
         */
        boolean monitorHeldSince(int hash, long since) {
            boolean entered = false;
            for (int i = 0; i < depth; i++) {
                if (hashes[i] == hash) {
                    if (acquiredAt[i] <= since) {
                        return true;
                    }
                    entered = true;
                }
            }
            return !entered;
        }

        /** {@return a fresh array of the hashes guarding the given access kind, plus self} */
        int[] snapshot(boolean selfHeld, int selfHash, boolean forWrite) {
            return snapshot(selfHeld, selfHash, forWrite, EVERY_ACQUISITION);
        }

        /**
         * {@return a fresh array of the hashes guarding the given access kind whose entries were
         * acquired at or before {@code since}, plus self}
         */
        int[] snapshot(boolean selfHeld, int selfHash, boolean forWrite, long since) {
            boolean selfAlreadyIn = selfHeld && containsHash(selfHash, forWrite, since);
            int size = selfHeld && !selfAlreadyIn ? 1 : 0;
            for (int i = 0; i < depth; i++) {
                if (!(forWrite && shared[i]) && acquiredAt[i] <= since) {
                    size++;
                }
            }
            for (int i = 0; i < unseenCount; i++) {
                if (unseenCounts(i, forWrite, since)) {
                    size++;
                }
            }
            if (size == 0) {
                return NONE;
            }
            int[] out = new int[size];
            int at = 0;
            for (int i = 0; i < depth; i++) {
                if (!(forWrite && shared[i]) && acquiredAt[i] <= since) {
                    out[at] = hashes[i];
                    at++;
                }
            }
            for (int i = 0; i < unseenCount; i++) {
                if (unseenCounts(i, forWrite, since)) {
                    out[at] = unseen[i].identity();
                    at++;
                }
            }
            if (at < size) {
                out[at] = selfHash;
            }
            return out;
        }
    }

    /** Guard for exactly one acquisition, so closing twice cannot pop somebody else's lock. */
    private static final class SingleRelease implements Guard {
        private final Object lock;
        private boolean open = true;

        SingleRelease(Object lock) {
            this.lock = lock;
        }

        @Override
        public void close() {
            if (open) {
                open = false;
                released(lock);
            }
        }
    }
}
