package se.deversity.asynctest.diagnostics;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;

import java.lang.ref.WeakReference;

/**
 * The locks code builds on {@code AbstractQueuedSynchronizer} (#2271).
 *
 * <p>A synchronizer whose {@code tryAcquire} lets one thread in, as the mutex of its javadoc does, is a lock,
 * whether or not a class around it implements {@code Lock}. That method is the user's and may let in more. So
 * a synchronizer counts until two threads are seen in it at once, or one frees what another took, and then no
 * more for the rest of the run. Until then one that lets in two hides what they race on, as a run in which
 * they never meet shows no sign of it.
 *
 * <p>What {@code tryAcquire} and {@code tryRelease} do themselves once the state says so, such as counting
 * holds in a plain field, has no answer to go by yet, and reads as unguarded.
 *
 * <p>Only the lockset counts it. A pool's worker that extends the synchronizer holds itself around every
 * task, and what a task does is not done under a lock anybody else wants.
 *
 * @since 1.17.0
 */
@API(status = Status.INTERNAL)
public final class SynchronizerLocks {

    private static final WeakInstances<Held> LOCKS = new WeakInstances<>();

    private SynchronizerLocks() { }

    /**
     * Records the answer of a synchronizer's {@code tryAcquire} to the calling thread.
     *
     * @param synchronizer the lock itself, not what it guards
     * @param acquired     whether the thread has it now
     */
    public static void tried(Object synchronizer, boolean acquired) {
        if (!acquired) {
            return;
        }
        Held held = LOCKS.computeIfAbsent(synchronizer, () -> new Held(synchronizer));
        if (held.entered(Thread.currentThread().threadId())) {
            HeldLocks.mayHoldUnseen(held);
        }
    }

    /**
     * Records that the calling thread is in {@code tryRelease}: another may be let in before that returns.
     *
     * @param synchronizer what {@link #tried} was given, or one nobody acquired, which is ignored
     */
    public static void releasing(Object synchronizer) {
        Held held = LOCKS.get(synchronizer);
        if (held != null) {
            held.leaves(Thread.currentThread().threadId(), true);
        }
    }

    /**
     * Records the answer of {@code tryRelease} to the calling thread.
     *
     * @param synchronizer what {@link #releasing} was given
     * @param free         whether the thread has let go of it, rather than of one of several holds
     */
    public static void released(Object synchronizer, boolean free) {
        Held held = LOCKS.get(synchronizer);
        if (held == null) {
            return;
        }
        long thread = Thread.currentThread().threadId();
        if (free) {
            held.freed(thread);
            HeldLocks.unseenReleased(held);
        } else {
            held.leaves(thread, false);
        }
    }

    /** Forgets every synchronizer, at the start of a run. */
    public static void clear() {
        for (Held held : LOCKS.values()) {
            held.noLock = true; // a thread of no run may hold it still, and would for ever
        }
        LOCKS.clear();
    }

    /** One synchronizer. */
    private static final class Held implements HeldLocks.UnseenLock {
        private static final long NOBODY = 0L;

        private final WeakReference<Object> synchronizer;
        private final int identity;
        private volatile long holder = NOBODY;
        private volatile boolean noLock;
        /** Whether the holder is in {@code tryRelease}, so that another may be let in; it stays when that throws. */
        private volatile boolean leaving;
        /** A thread that began to free it while another had it. */
        private long foreign = NOBODY;

        Held(Object synchronizer) {
            this.synchronizer = new WeakReference<>(synchronizer);
            // Negative, so that it is no object's identity hash: its monitor is another lock.
            this.identity = System.identityHashCode(synchronizer) | Integer.MIN_VALUE;
        }

        /** {@return whether it is still a lock, now that {@code thread} is in} */
        synchronized boolean entered(long thread) {
            if (holder != NOBODY && holder != thread && !leaving) {
                noLock = true;
            }
            holder = thread;
            leaving = false;
            return !noLock;
        }

        /** {@code thread} is in {@code tryRelease}, or stays after all. */
        synchronized void leaves(long thread, boolean now) {
            if (holder == thread) {
                leaving = now;
            } else if (now && holder != NOBODY && !leaving) {
                foreign = thread; // judged here: when the method returns, the next thread may be in
            }
        }

        synchronized void freed(long thread) {
            if (holder == thread) {
                holder = NOBODY;
            } else if (foreign == thread) {
                noLock = true;
            }
        }

        @Override
        public int identity() {
            return identity;
        }

        @Override
        public boolean heldNow() {
            return !noLock && !leaving && holder == Thread.currentThread().threadId() && synchronizer.get() != null;
        }
    }
}
