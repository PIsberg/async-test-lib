package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;

import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;

/**
 * The threads trying to swap a value into one reference slot right now, each listed from
 * {@link HappensBefore#swapping} to {@link HappensBefore#swapEnded} (#1328). A fixed table, so
 * announcing allocates nothing; a thread that finds it full goes on to the next table, made
 * the first time more threads than one table holds swap the slot at once and kept after
 * (#1330). Past {@value #LINKS} tables a thread is not listed, and its reader keeps the answer
 * it had before.
 */
final class Swappers extends AtomicReferenceArray<HappensBefore.ThreadClock> {

    private static final long serialVersionUID = 1L;

    /** Entries per table, a power of two: more threads swapping one slot at once is rare. */
    static final int SIZE = 8;

    /** The most tables one slot chains, {@value #SIZE} threads each. */
    static final int LINKS = 32;

    private static final AtomicReferenceFieldUpdater<Swappers, Swappers> OVERFLOW =
            AtomicReferenceFieldUpdater.newUpdater(Swappers.class, Swappers.class, "overflow");

    /** The table after this one; {@code null} until a thread finds this one full. */
    transient volatile @Nullable Swappers overflow;

    /** This table's place in its slot's chain, the first being 1. */
    private final int link;

    /** Whether the slot holds a number or a flag rather than a reference. */
    final boolean ofPrimitives;

    /** Spins before a waiting reader starts yielding. */
    static final int SPINS = 64;

    /** The longest a reader waits for swaps to end, one millisecond. */
    static final long WAIT_NANOS = 1_000_000L;

    Swappers(boolean ofPrimitives) {
        this(1, ofPrimitives);
    }

    private Swappers(int link, boolean ofPrimitives) {
        super(SIZE);
        this.link = link;
        this.ofPrimitives = ofPrimitives;
    }

    /** {@return whether a thread other than {@code me}, listed here or in a table after this one, announces a swap of {@code value}} */
    @SuppressWarnings("ReferenceEquality") // the very clock
    boolean anyOf(Object value, long bits, HappensBefore.ThreadClock me) {
        for (Swappers table = this; table != null; table = table.overflow) {
            for (int i = 0; i < SIZE; i++) {
                HappensBefore.ThreadClock swapper = table.get(i);
                if (swapper != null && swapper != me && swapper.isSwapping(swapper.swaps, value, bits)) { // NOPMD CompareObjectsWithEquals - identity is the point
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * {@return the table after this one, made when there is none yet; {@code null} past
     * {@value #LINKS}} A thread calls it only after finding this table full.
     */
    @Nullable Swappers next() {
        Swappers after = overflow;
        if (after != null || link >= LINKS) {
            return after;
        }
        Swappers created = new Swappers(link + 1, ofPrimitives);
        // Lost the race to make it: one chain per slot, the winner's.
        return OVERFLOW.compareAndSet(this, null, created) ? created : overflow;
    }
}
