package se.deversity.asynctest.telemetry;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.diagnostics.HappensBefore;

import java.lang.invoke.VarHandle;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * How the hooks in {@link TelemetryRegistry} make the program's own compare-and-set of a number or a flag, and order
 * the calling thread by what the slot held: read first, announce the swap, make it, and release what it stored once
 * it won.
 */
final class NumberSwaps {

    private NumberSwaps() {
    }

    /**
     * {@return whether a won swap from {@code expected} to {@code update} is one {@link SpinLocks} takes for an
     * acquired lock} Such a swap orders its thread after nobody: the lockset judges a lock, and ordering its holders by the one
     * hand-off a run had would hide what another schedule exposes.
     */
    static boolean takesSpinLock(int expected, int update) {
        return expected == 0 && update == 1;
    }

    /**
     * {@link #swapValue} for a compare-and-set that reads as a {@code get} does, unless it takes a lock
     * ({@link #takesSpinLock}): then whoever wins it comes after the thread that opened the slot, if one did, and after none
     * of those that held the lock since ({@link HappensBefore#lockTaken}).
     */
    static boolean swapOrLock(NumberIn kind, @Nullable Object owner, @Nullable String field, int expected, int update,
                              @Nullable LongSupplier slot, BooleanSupplier swap) {
        if (field == null || !takesSpinLock(expected, update)) {
            return swapValue(kind, owner, field, expected, update, true, slot, swap);
        }
        Object released = HappensBefore.releasedSoFar(owner, field);
        if (slot != null && slot.getAsLong() != 0L) {
            return false;
        }
        HappensBefore.acquireOpening(owner, field); // before the swap too, for one who sees the 1 while this thread is stalled
        kind.moving(owner, field, 0L, 1L);
        HappensBefore.swappingValue(owner, field, 1L, released);
        try {
            boolean won = swap.getAsBoolean();
            if (won) {
                HappensBefore.lockTaken(owner, field);
            }
            return won;
        } finally {
            HappensBefore.swapEnded();
        }
    }

    /**
     * Performs {@code swap}, a compare-and-set of a number or a flag, as {@link ReferenceSwaps#swapReference} does a reference's.
     *
     * @param kind  what holds the number
     * @param reads whether the swap reads as a {@code get} does, and not one that only releases; the read before one of those
     *              tells only whether it can win
     * @param slot  reads what the swap will compare, or {@code null} for a handle whose read says something else than
     *              its swap compares
     * @param swap  the compare-and-set the call site named
     * @return whether it won
     */
    static boolean swapValue(NumberIn kind, @Nullable Object owner, @Nullable String field, long expected,
                             long update, boolean reads, @Nullable LongSupplier slot, BooleanSupplier swap) {
        if (field == null) {
            kind.moving(owner, null, expected, update);
            return swap.getAsBoolean();
        }
        for (;;) {
            Object released = HappensBefore.releasedSoFar(owner, field);
            boolean own = expected == 1L && HappensBefore.holdsLock(owner, field); // the 1, by which it took the lock
            if (slot != null) {
                long seen = slot.getAsLong();
                if (reads && !(own && seen == 1L)) {
                    HappensBefore.acquireVolatile(owner, field, seen, released);
                }
                if (seen != expected) {
                    return false; // as the swap would: it could have thrown only what the read throws
                }
            }
            kind.moving(owner, field, expected, update);
            boolean won = swapValueOnce(owner, field, expected, update, reads && !own, own && update == 0L, released, swap);
            if (won || slot == null || !reads) {
                return won;
            }
        }
    }

    /** What holds a number a hook swaps. */
    enum NumberIn {

        /** An {@code AtomicBoolean}, or an element of an {@code AtomicIntegerArray} or {@code AtomicLongArray}. */
        ATOMIC,

        /** An {@code AtomicInteger} or {@code AtomicLong}, which may count something. */
        COUNTER,

        /** A field an updater reaches, which may count something, or say who runs a drain loop. */
        UPDATED_FIELD,

        /** A field a {@code VarHandle} reaches. */
        HANDLED_FIELD;

        /** Called before a swap that the slot, as far as is known, lets win. */
        void moving(@Nullable Object owner, @Nullable String field, long expected, long update) {
            if (this == UPDATED_FIELD) {
                PublishingUpdates.giveUpSlot(owner, field, expected, update);
            }
            if (this == UPDATED_FIELD || this == COUNTER) {
                HappensBefore.raising(owner, field, expected, update);
            }
        }
    }

    /** One attempt of {@link #swapValue}, as {@link ReferenceSwaps#swapOnce} is of a reference's; one that {@code frees} lets go of a lock. */
    private static boolean swapValueOnce(@Nullable Object owner, String field, long expected, long update, boolean reads,
                                         boolean frees, @Nullable Object released, BooleanSupplier swap) {
        boolean won;
        boolean late = false;
        HappensBefore.swappingValue(owner, field, update, released);
        try {
            won = swap.getAsBoolean();
            if (won) {
                late = reads && !HappensBefore.acquireVolatileIfReleased(owner, field, expected);
                if (frees) {
                    HappensBefore.lockFreed(owner, field);
                } else {
                    HappensBefore.releaseVolatile(owner, field, update);
                }
            }
        } finally {
            // A swap that throws stored nothing, and its announcement must not outlive it (#1356).
            HappensBefore.swapEnded();
        }
        if (late) {
            HappensBefore.acquireVolatile(owner, field, expected, released);
        }
        return won;
    }

    /**
     * What follows a get-and-set that found {@code previous}, which it read as a {@code get} does.
     *
     * @param own what {@link HappensBefore#holdsLock} answered before it: whether the 1 it found was the thread's own
     */
    static void exchanged(@Nullable Object owner, @Nullable String field, long previous, boolean own) {
        if (field != null && !(own && previous == 1L)) {
            HappensBefore.acquireVolatile(owner, field, previous);
        }
    }

    /**
     * {@link #swapValue} for a compare-and-exchange. The witness of one that lost is a read as well, when it
     * {@code reads}.
     *
     * @param exchange the compare-and-exchange the call site named
     * @return its witness
     */
    static long exchangeValue(NumberIn kind, @Nullable Object owner, @Nullable String field, long expected,
                              long update, boolean reads, @Nullable LongSupplier slot, LongSupplier exchange) {
        long[] witness = new long[1];
        boolean won = swapValue(kind, owner, field, expected, update, reads,
                slot == null ? null : () -> witness[0] = slot.getAsLong(), () -> {
                    witness[0] = exchange.getAsLong();
                    return witness[0] == expected;
                });
        if (!won && reads && field != null) {
            HappensBefore.acquireVolatile(owner, field, witness[0]);
        }
        return witness[0];
    }

    /**
     * {@return a volatile read of the {@code int} field {@code handle} reaches, or {@code null} for one that no handle
     * writes} A swap of a {@code final} field is refused whatever that holds.
     */
    static @Nullable LongSupplier intSlot(VarHandle handle, @Nullable Object receiver) {
        return ReferenceSwaps.isSwappable(handle) ? () -> (int) handle.withInvokeBehavior().getVolatile(receiver) : null;
    }

    /** {@link #intSlot} for a {@code long} field. */
    static @Nullable LongSupplier longSlot(VarHandle handle, @Nullable Object receiver) {
        return ReferenceSwaps.isSwappable(handle) ? () -> (long) handle.withInvokeBehavior().getVolatile(receiver) : null;
    }
}
