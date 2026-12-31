package se.deversity.asynctest.diagnostics;

import se.deversity.asynctest.diagnostics.HappensBefore.Stamp;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.atomic.AtomicLongFieldUpdater;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;

/**
 * What the numbers stored in a field say of it as a spin lock: 0 for a free one, and 1 for one that a thread took by
 * swapping the 0 for it.
 *
 * <p>Whoever swaps a 1 for the 0 comes after the store of that 0 under the Java memory model, but in one schedule only
 * when that store let go of the lock: in the next one the two take it the other way round. The lockset judges what they
 * do while they hold it, and ordering them would hide a race in what they do before and after. Every other store of a 0
 * opens the field: over what it was made with, a -1 or a 2, over the 1 of another thread, or once somebody has counted on
 * from the holder's 1. Whoever takes the lock then, and everybody who takes it later, comes after that store in every
 * schedule. So a taker acquires what the last opening published, and nothing of those that held the lock since.
 *
 * <p>A release and its store are two steps, and so are a swap and its release. {@link #takenBy}, {@link #stored} and
 * {@link #freedBy} are called on the storing thread, and each changes {@link #holder} only from what its own thread
 * put there or, for a number that ends every hold, to nobody. What is left of the races between them opens the field
 * once more, which orders by the schedule at hand as a volatile read does.
 *
 * <p>That a number is no lock shows only when somebody stores one that is neither 0 nor 1, or when another thread than the
 * holder stores the 0. What the holder comes after then is in its {@link Holds}.
 */
abstract class LockWord extends CounterKind {

    private static final AtomicLongFieldUpdater<LockWord> HOLDER =
            AtomicLongFieldUpdater.newUpdater(LockWord.class, "holder");

    private static final AtomicLongFieldUpdater<LockWord> TAKER =
            AtomicLongFieldUpdater.newUpdater(LockWord.class, "taker");

    private static final AtomicReferenceFieldUpdater<LockWord, Stamp> OPENED =
            AtomicReferenceFieldUpdater.newUpdater(LockWord.class, Stamp.class, "opened");

    private static final AtomicReferenceFieldUpdater<LockWord, Stamp> LEFT =
            AtomicReferenceFieldUpdater.newUpdater(LockWord.class, Stamp.class, "left");

    /** The id of the thread that swapped a 1 for the 0, while no thread has stored another number since; 0 for nobody. */
    private volatile long holder;

    /**
     * The id of the thread that swapped a 1 for the 0, while every number stored since is its own and it has found no 0 there; 0
     * for nobody. It outlives a number above 1, which ends a hold: the owner of a reentrant lock counts in it how often it
     * entered (#2292).
     */
    private volatile long taker;

    /**
     * Whether the last 1 is that of a thread that took the lock. It is there for a moment yet when nobody holds the lock any more:
     * a store of the 0 is released before it is made.
     */
    private volatile boolean isOneOfATaker;

    /** Everything published up to the last store of a 0 that let go of no lock; {@code null} before the first. */
    private volatile @Nullable Stamp opened;

    /** Whether a thread has raised the number from 0 by counting, as whoever enters a drain loop does; never cleared. */
    private volatile boolean isCounted;

    /**
     * What each thread that stored a 0 in a counted number came after by then, without what the field had published of others:
     * those that only raised the number have let go of nothing (#2292). {@code null} before the first.
     */
    private volatile @Nullable Stamp left;

    /** What the last thread to take the lock had done by then, and nothing of earlier holders; {@code null} before the first. */
    private volatile @Nullable Stamp takenAfter;

    /** {@return what whoever takes the lock comes after; {@code null} for nothing} */
    final @Nullable Stamp opened() {
        return opened;
    }

    /** A thread has raised the number from 0 by counting. {@return what it comes after, {@code null} for nothing} */
    final @Nullable Stamp countedFromZero() {
        if (!isCounted) {
            isCounted = true;
        }
        return left;
    }

    /** {@return whether {@code thread} took the lock, and the field holds that 1 still, or another thread's 1} */
    final boolean isHeldBy(long thread) {
        return holder == thread;
    }

    /** {@return whether {@code thread} swapped a 1 for the 0, has stored every number since, and has found no 0 since} */
    final boolean isTakenBy(long thread) {
        return taker == thread;
    }

    /** {@code thread} found a 0 in the field: had it taken the number, it has let go of it, with a store that was seen or not. */
    final void foundFree(long thread) {
        if (taker == thread) {
            TAKER.compareAndSet(this, thread, 0L); // unless the next one has it by now
        }
    }

    /** {@return whether a thread took the lock, or has just stored the 0 by a swap and is about to say so} */
    final boolean isHeld() {
        return holder != 0L;
    }

    /** {@return whether a 1 that a thread finds in the field says that another one holds the lock, or is letting go of it} */
    final boolean isOneOfATaker() {
        return isHeld() || isOneOfATaker;
    }

    /**
     * {@return what the one whose 1 a thread finds had done before it took the lock} Whoever loses to it and goes on without the
     * lock comes after that in every schedule in which it loses (#2292).
     */
    final @Nullable Stamp takenAfter() {
        return takenAfter;
    }

    /** {@code thread}, which has done all of {@code done}, has swapped a 1 for the 0, and is about to release that 1. */
    final void takenBy(long thread, Stamp done) {
        takenAfter = done; // before the holder, by which a loser knows that it is there
        if (!isOneOfATaker) {
            isOneOfATaker = true;
        }
        holder = thread;
        taker = thread;
    }

    /** The holder {@code thread} let go of the lock, or has found it to be none. */
    final void freedBy(long thread) {
        HOLDER.compareAndSet(this, thread, 0L);
    }

    /**
     * {@code thread} has released the store of {@code value}, a number, which goes into the field next or, for a swap, is in it.
     *
     * @param published what the field has published with that
     * @param done      what the thread itself comes after, without what others have published there
     * @return whether the thread let go of the lock with it
     */
    final boolean stored(long thread, long value, Stamp published, Stamp done) {
        if (value == 0L && isCounted) {
            Stamp before;
            Stamp now;
            do {
                before = left;
                now = grown(before, done);
            } while (now != before && !LEFT.compareAndSet(this, before, now)); // NOPMD CompareObjectsWithEquals - the very stamp
        }
        long owner = taker;
        if (owner != 0L && owner != thread) {
            TAKER.compareAndSet(this, owner, 0L);
        }
        if (value == 1L) {
            if (isOneOfATaker && !isHeld()) {
                isOneOfATaker = false;
            }
            return false; // of a holder, or of one who waits for the lock and stores the 1 again, when somebody holds it
        }
        if (value == 0L && isHeldBy(thread)) {
            freedBy(thread);
            return true;
        }
        if (holder != 0L) {
            holder = 0L; // counted on, or let go of by another thread
        }
        if (value != 0L) {
            return false;
        }
        Stamp before;
        Stamp now;
        do {
            before = opened;
            // What a field publishes only grows, but for a release that is withdrawn, so this is nearly always the same stamp.
            now = grown(before, published);
        } while (now != before && !OPENED.compareAndSet(this, before, now)); // NOPMD CompareObjectsWithEquals - the very stamp
        return false;
    }

    private static Stamp grown(@Nullable Stamp before, Stamp more) {
        return before == null ? more : more.join(before, HappensBefore.NO_OWNER);
    }
}
