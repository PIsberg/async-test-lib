package se.deversity.asynctest.telemetry;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.LockWords;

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
     * of those that held the lock since ({@link LockWords#taken}).
     */
    static boolean swapOrLock(NumberIn kind, @Nullable Object owner, @Nullable String field, int expected, int update,
                              @Nullable LongSupplier slot, BooleanSupplier swap) {
        if (field == null || !takesSpinLock(expected, update)) {
            return swapValue(kind, owner, field, expected, update, true, slot, swap);
        }
        Object released = HappensBefore.releasedSoFar(owner, field);
        long seen = slot == null ? 0L : slot.getAsLong();
        if (seen != 0L) {
            LockWords.missed(owner, field, seen, released);
            return false;
        }
        LockWords.acquireOpening(owner, field); // before the swap too, for one who sees the 1 while this thread is stalled
        kind.moving(owner, field, 0L, 1L);
        HappensBefore.swappingValue(owner, field, 1L, released);
        boolean won;
        try {
            won = swap.getAsBoolean();
            if (won) {
                LockWords.taken(owner, field);
                if (slot != null && slot.getAsLong() != 1L) {
                    LockWords.lost(owner, field, true); // another thread moved it on, and noted that, before this one had noted its 1
                }
            }
        } finally {
            HappensBefore.swapEnded();
        }
        if (!won && slot != null) {
            long now = slot.getAsLong(); // it lost to whoever came in between, and that one may have let go by now
            LockWords.missed(owner, field, now == 0L ? 1L : now, released);
        }
        return won;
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
            boolean own = expected == 1L && LockWords.isHeld(owner, field); // the 1, by which it took the lock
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
            boolean won = swapValueOnce(owner, field, expected, update, reads, own, released, swap);
            if (won && reads) {
                kind.moved(owner, field, expected, update);
            }
            if (won || slot == null || !reads) {
                return won;
            }
        }
    }

    /** What holds a number a hook swaps. */
    enum NumberIn {

        /** An {@code AtomicBoolean}, an element of an array, or a field that holds no {@code int} or {@code long}: nothing is counted in it. */
        ATOMIC,

        /** An {@code AtomicInteger} or {@code AtomicLong}, which may count something. */
        COUNTER,

        /** A field an updater reaches, which may count something, or say who runs a drain loop. */
        UPDATED_FIELD,

        /** An {@code int} or {@code long} field a {@code VarHandle} reaches, which may do the same (#2292). */
        HANDLED_FIELD;

        /** Called before a swap that the slot, as far as is known, lets win. */
        void moving(@Nullable Object owner, @Nullable String field, long expected, long update) {
            if (isField()) {
                PublishingUpdates.giveUpSlot(owner, field, expected, update);
            }
            if (this != ATOMIC) {
                HappensBefore.swapping(owner, field, expected, update);
            }
        }

        /** Called after a swap that won and read what it expected. An atomic's hooks do this themselves, and so do not here. */
        void moved(@Nullable Object owner, String field, long expected, long update) {
            if (isField()) {
                PublishingUpdates.takeSlotFromZero(owner, field, expected, update);
                HappensBefore.counted(owner, field, expected, update);
            }
        }

        private boolean isField() {
            return this == UPDATED_FIELD || this == HANDLED_FIELD;
        }
    }

    /**
     * One attempt of {@link #swapValue}, as {@link ReferenceSwaps#swapOnce} is of a reference's. The 1 it expects is the
     * thread's own when {@code isOwn}, by which it took a lock.
     */
    private static boolean swapValueOnce(@Nullable Object owner, String field, long expected, long update, boolean reads,
                                         boolean isOwn, @Nullable Object released, BooleanSupplier swap) {
        boolean won;
        boolean late = false;
        HappensBefore.swappingValue(owner, field, update, released);
        try {
            won = swap.getAsBoolean();
            if (won) {
                // Another thread may have taken the 1 and put its own there since this one looked, or taken the lock by now.
                boolean own = isOwn && (LockWords.isHeld(owner, field) || HappensBefore.isSwapOverrun());
                late = reads && !own && !HappensBefore.acquireVolatileIfReleased(owner, field, expected);
                if (own && update == 0L) {
                    LockWords.freed(owner, field);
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
     * @param own what {@link LockWords#isHeld} answered before it: whether the 1 it found was the thread's own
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
