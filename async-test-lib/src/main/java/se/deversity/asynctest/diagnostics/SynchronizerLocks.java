package se.deversity.asynctest.diagnostics;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * The locks code builds on {@code AbstractQueuedSynchronizer} without implementing {@code Lock} (#2271).
 *
 * <p>The exclusive {@code acquire} of a synchronizer usually lets one thread in, as the mutex of its javadoc
 * does, but {@code tryAcquire} is the user's and may let in more. So a synchronizer counts until two threads
 * are seen in it at once, or one lets go of what another took, and then no more: that loses a guard, which
 * can report an access and never hide one. A thread waiting on the synchronizer's own condition reads as in
 * it, so one that uses conditions stops counting at the first wait another thread gets past.
 *
 * <p>Only the lockset counts it. A pool's worker that extends the synchronizer holds itself around every
 * task, and what a task does is not done under a lock anybody else wants.
 *
 * @since 1.17.0
 */
@API(status = Status.INTERNAL)
public final class SynchronizerLocks {

    private static final Map<Object, Held> LOCKS = Collections.synchronizedMap(new WeakHashMap<>());

    private SynchronizerLocks() { }

    /**
     * Records that the calling thread's exclusive acquire of {@code synchronizer} has returned.
     *
     * @param synchronizer the synchronizer
     */
    public static void acquired(Object synchronizer) {
        Held held = LOCKS.computeIfAbsent(synchronizer, key -> new Held(System.identityHashCode(key)));
        if (held.entered(Thread.currentThread().threadId())) {
            HeldLocks.mayHoldUnseen(held);
        }
    }

    /**
     * Records that the calling thread is about to release {@code synchronizer}.
     *
     * @param synchronizer the synchronizer
     */
    public static void releasing(Object synchronizer) {
        Held held = LOCKS.get(synchronizer);
        if (held != null && held.left(Thread.currentThread().threadId())) {
            HeldLocks.unseenReleased(held);
        }
    }

    /** One synchronizer. */
    private static final class Held implements HeldLocks.UnseenLock {
        private static final long NOBODY = 0L;

        private final int identity;
        private volatile long holder = NOBODY;
        private volatile boolean noLock;
        private int depth;

        Held(int identity) {
            this.identity = identity;
        }

        /** {@return whether {@code thread} is in now, and was not before} */
        synchronized boolean entered(long thread) {
            if (holder == thread) {
                depth++;
                return false;
            }
            if (holder != NOBODY) {
                noLock = true;
            }
            holder = thread;
            depth = 1;
            return !noLock;
        }

        /** {@return whether {@code thread} was in, and is no more} */
        synchronized boolean left(long thread) {
            if (holder != thread) {
                noLock |= holder != NOBODY;
                return false;
            }
            depth--;
            if (depth > 0) {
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
            return !noLock && holder == Thread.currentThread().threadId();
        }
    }
}
