package se.deversity.asynctest.diagnostics;

import se.deversity.asynctest.diagnostics.HappensBefore.Stamp;
import org.jspecify.annotations.Nullable;

/**
 * The lock a thread tried for in vain last, while it has touched nothing since ({@link LockWords#missed}).
 *
 * <p>One that takes the lock after all comes after nobody: another schedule has it take the lock first. One that goes on without
 * the lock is the loser in every schedule that gets there, so its next access comes after what the winner had done before it
 * took the lock, and so does its try for another lock (#2292).
 *
 * <p>Read and written by the owning thread only.
 */
abstract class LostLock {

    /** {@code null} for none. */
    private @Nullable LockWord lock;

    /** What the one that had {@link #lock} had done before it took it; {@code null} for nothing known. */
    private @Nullable Stamp winner;

    /** The thread comes after all of {@code done} from here on. */
    abstract void comeAfter(Stamp done);

    /** The thread found {@code lost} taken by one that had done all of {@code done} before; {@code null} for nothing known. */
    @SuppressWarnings("ReferenceEquality") // the very field
    final void lostTo(LockWord lost, @Nullable Stamp done) {
        if (lock != lost) { // NOPMD CompareObjectsWithEquals - identity is the point
            goOnWithoutIt();
        }
        lock = done == null ? null : lost;
        winner = done;
    }

    /** The thread took {@code taken}: that it had to wait for it says nothing of the next schedule. */
    @SuppressWarnings("ReferenceEquality") // the very field
    final void took(LockWord taken) {
        if (lock == taken) { // NOPMD CompareObjectsWithEquals - identity is the point
            lock = null;
            winner = null;
        }
    }

    /** The thread is about to touch something, or to try for another lock. */
    final void goOnWithoutIt() {
        Stamp done = winner;
        if (done != null) {
            lock = null;
            winner = null;
            comeAfter(done);
        }
    }
}
