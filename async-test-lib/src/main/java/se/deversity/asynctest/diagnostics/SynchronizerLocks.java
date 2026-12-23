package se.deversity.asynctest.diagnostics;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;

import java.lang.ref.WeakReference;

/**
 * The locks code builds on {@code AbstractQueuedSynchronizer} without implementing {@code Lock} (#2271).
 *
 * <p>The exclusive {@code acquire} of a synchronizer usually lets one thread in, as the mutex of its javadoc
 * does, but {@code tryAcquire} is the user's and may let in more. So a synchronizer counts until two threads
 * are seen in it at once, or one lets go of what another took, and then no more for the rest of the run. Until
 * then a synchronizer that lets in two hides what they race on, as a run in which they never meet shows no
 * sign of it. A thread waiting on the synchronizer's own condition reads as in
 * it, so one that uses conditions stops counting at the first wait another thread gets past.
 *
 * <p>Only the lockset counts it. A pool's worker that extends the synchronizer holds itself around every
 * task, and what a task does is not done under a lock anybody else wants.
 *
 * <p>Not followed: a {@code tryAcquire} the user's code calls itself, which is how a {@code tryLock} is
 * usually written.
 *
 * @since 1.17.0
 */
@API(status = Status.INTERNAL)
public final class SynchronizerLocks {

    private static final WeakInstances<Held> LOCKS = new WeakInstances<>();

    private SynchronizerLocks() { }

    /**
     * Records that the calling thread's exclusive acquire of {@code synchronizer} has returned.
     *
     * @param synchronizer the lock itself, not what it guards
     * @param arg          what its {@code tryAcquire} was given
     */
    public static void acquired(Object synchronizer, long arg) {
        Held held = LOCKS.computeIfAbsent(synchronizer, () -> new Held(synchronizer));
        if (held.entered(Thread.currentThread().threadId(), arg)) {
            HeldLocks.mayHoldUnseen(held);
        }
    }

    /**
     * Records that the calling thread is about to release {@code synchronizer}.
     *
     * @param synchronizer what {@link #acquired} was given, or one never acquired, which is ignored
     * @param arg          what its {@code tryRelease} is given
     */
    public static void releasing(Object synchronizer, long arg) {
        Held held = LOCKS.get(synchronizer);
        if (held != null && held.left(Thread.currentThread().threadId(), arg)) {
            HeldLocks.unseenReleased(held);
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
        /** Acquires not released yet, and the sum of what they asked for: either says when it is free. */
        private int depth;
        private long permits;

        Held(Object synchronizer) {
            this.synchronizer = new WeakReference<>(synchronizer);
            // Negative, so that it is no object's identity hash: its monitor is another lock.
            this.identity = System.identityHashCode(synchronizer) | Integer.MIN_VALUE;
        }

        /** {@return whether {@code thread} is in now, and was not before} */
        synchronized boolean entered(long thread, long arg) {
            if (holder == thread) {
                depth++;
                permits += Math.max(1, arg);
                return false;
            }
            if (holder != NOBODY) {
                noLock = true;
            }
            holder = thread;
            depth = 1;
            permits = Math.max(1, arg);
            return !noLock;
        }

        /** {@return whether {@code thread} was in, and is no more} */
        synchronized boolean left(long thread, long arg) {
            if (holder != thread) {
                noLock |= holder != NOBODY;
                return false;
            }
            depth--;
            permits -= arg;
            if (depth > 0 && permits > 0) {
                return false;
            }
            holder = NOBODY;
            return true;
        }

        @Override
        public int identity() {
            return identity;
        }

        @Override
        public boolean heldNow() {
            return !noLock && holder == Thread.currentThread().threadId() && synchronizer.get() != null;
        }
    }
}
