package se.deversity.asynctest.telemetry;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.AgentConcurrencyUtilHooks;
import se.deversity.asynctest.AgentSwapHooks;
import se.deversity.asynctest.diagnostics.ABAProblemDetector;
import se.deversity.asynctest.diagnostics.HappensBefore;

import java.lang.invoke.VarHandle;
import java.util.concurrent.atomic.AtomicMarkableReference;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;
import java.util.concurrent.atomic.AtomicStampedReference;
import java.util.function.Supplier;

/**
 * How the hooks in {@link TelemetryRegistry} make the program's own compare-and-set of a reference, alone or in a pair
 * with a stamp or a mark, and order the calling thread by what the slot held, as {@link NumberSwaps} does a number's.
 */
final class ReferenceSwaps {

    private ReferenceSwaps() {
    }

    /** What holds a reference a hook swaps. */
    enum ReferenceIn {

        /** An {@code AtomicReference}. */
        ATOMIC("AtomicReference"),

        /** An element of an {@code AtomicReferenceArray}. */
        ELEMENT("AtomicReferenceArray"),

        /** A field an updater or a {@code VarHandle} reaches. */
        FIELD(null),

        /** An array element a {@code VarHandle} reaches, or a static field, for which its handle stands. */
        HANDLED(null);

        /** The class that holds it, for a report; {@code null} when it can also be stored into with no call to see. */
        final @Nullable String container;

        ReferenceIn(@Nullable String container) {
            this.container = container;
        }

        /**
         * {@return whether the slot, a named one, refuses a swap whatever it holds, with an exception} An atomic takes
         * any object. A handle and an updater refuse one the slot cannot hold, and a handle also expects none such.
         */
        boolean refuses(Object holder, @Nullable Object selector, @Nullable Object expected, @Nullable Object update) {
            if (this == ATOMIC || this == ELEMENT) {
                return false;
            }
            if (selector instanceof AtomicReferenceFieldUpdater<?, ?> updater) {
                Class<?> type = ReferenceSlots.typeOf(updater);
                return type == null || !holds(type, update);
            }
            Class<?> type = TelemetryRegistry.asHandle(selector == null ? holder : selector).varType();
            Class<?> stored = this == HANDLED && selector != null ? holder.getClass().getComponentType() : type;
            return !holds(type, expected) || !holds(stored, update);
        }

        private static boolean holds(Class<?> type, @Nullable Object value) {
            return value == null || type.isInstance(value);
        }

        /**
         * Offers {@code update} to the slot, named as {@link TelemetryRegistry#slotOffered} is told. Called for a swap about to be made
         * and not for one a read has decided: an offer costs more than the swap does.
         */
        void offered(@Nullable Object update, Object holder, @Nullable Object selector, int index) {
            switch (this) {
                case ATOMIC -> TelemetryRegistry.ownershipOffered(update, holder);
                case FIELD -> TelemetryRegistry.slotOffered(update, holder, System.identityHashCode(selector));
                default -> TelemetryRegistry.slotOffered(update, holder, index);
            }
        }

        /** Takes back what {@link #offered} released, where it does release, because the swap lost. */
        void refused(@Nullable Object update, Object holder) {
            if (this == ATOMIC) {
                TelemetryRegistry.ownershipRefused(update, holder);
            }
        }
    }

    /**
     * Performs {@code swap}, a compare-and-set of the slot {@code field} names inside {@code holder}, and
     * orders the calling thread after the store of what it found there, whether it won or not.
     *
     * <p>It reads the slot first, as a {@code get} does. That is what keeps a slot handed back and forth ordered: a
     * store of the object that is still to be released is waited for here, where nobody can be waiting for this
     * thread, and whoever swaps the expected object back in later reads this thread's own store first, and waits for
     * its release in turn. A read that found something else decides the swap, unless that throws whatever the slot
     * holds ({@link ReferenceIn#refuses}): then the program's own call is made. One that loses although the slot held what it expected goes round
     * again: the store that beat it is then what the read finds, and the calling thread, which knows that somebody
     * did, comes after it.
     *
     * @param kind  what holds the reference
     * @param reads whether the swap reads as a {@code get} does; a release swap does not (#1336), and the read before
     *              it tells only whether it can win
     * @param read  reads the object the swap will compare, or {@code null} when that cannot be read ({@link #readBy})
     */
    @SuppressWarnings("ReferenceEquality") // the slot compares by identity
    static boolean swapReference(ReferenceIn kind, Object holder, @Nullable Object selector, int index,
                                 @Nullable String field, ABAProblemDetector.@Nullable AgentSlot aba,
                                 @Nullable Object expected, @Nullable Object update, boolean reads,
                                 ABAProblemDetector.AgentSlot.@Nullable SlotRead read,
                                 ABAProblemDetector.AgentSlot.SlotSwap swap) {
        for (;;) {
            Object released = HappensBefore.releasedSoFar(holder, field);
            boolean held = true;
            if (read != null && field != null) {
                Object seen = read.read(holder, selector, index);
                if (reads) {
                    slotAcquired(holder, field, seen, released);
                }
                held = seen == expected; // NOPMD CompareObjectsWithEquals - the slot compares by identity
                if (kind.container != null) {
                    if (held) {
                        AgentSwapHooks.replacing(seen, update);
                    } else {
                        AgentSwapHooks.refused(kind.container, expected, seen);
                    }
                }
            }
            if ((held || kind.refuses(holder, selector, expected, update))
                    && swapOnce(kind, holder, selector, index, field, aba, expected, update, reads, released, swap)) {
                return true;
            }
            if (!held || read == null || field == null || !reads) {
                if (aba != null) {
                    aba.refused();
                }
                return false;
            }
        }
    }

    /**
     * {@return {@code read}, or {@code null} when what it reads through {@code handle} is not what a swap through it
     * compares} A handle that converts what it reads makes another object of it each time, and one of a primitive
     * boxes it. One of a {@code final} field compares nothing.
     */
    static ABAProblemDetector.AgentSlot.@Nullable SlotRead readBy(
            VarHandle handle, ABAProblemDetector.AgentSlot.SlotRead read) {
        return readsWhatItSwaps(handle) ? read : null;
    }

    static boolean readsWhatItSwaps(VarHandle handle) {
        return !handle.varType().isPrimitive() && ReferenceSlots.isDirect(handle) && isSwappable(handle);
    }

    /** {@return whether a swap through {@code handle} is not refused whatever it is given, as of a {@code final} field} */
    static boolean isSwappable(VarHandle handle) {
        return handle.isAccessModeSupported(VarHandle.AccessMode.COMPARE_AND_SET);
    }

    /**
     * One attempt of a compare-and-set, announced beforehand and released once it has won.
     *
     * <p>After the swap, not before: a release a failed swap left behind would match a later read of the same
     * object stored by somebody else. A read that returns the object before the release lands finds the swap
     * announced, waits for it to end, and then finds the release (#1328).
     *
     * <p>A swap that won looks once more for the store of what it expected: since {@link #swapReference} read it,
     * another thread may have taken the object out and put it back. That one may still be about to release it, and
     * then this thread waits only once it has released its own.
     *
     * @param reads    whether the swap reads as a {@code get} does; a release swap does not
     * @param released what the slot had released before it was seen to hold what is expected
     */
    static boolean swapOnce(ReferenceIn kind, Object holder, @Nullable Object selector, int index,
                            @Nullable String field, ABAProblemDetector.@Nullable AgentSlot aba,
                            @Nullable Object expected, @Nullable Object update, boolean reads,
                            @Nullable Object released, ABAProblemDetector.AgentSlot.SlotSwap swap) {
        boolean swapped;
        boolean late = false;
        kind.offered(update, holder, selector, index);
        HappensBefore.swapping(holder, field, update, released);
        try {
            swapped = aba == null ? swap.swap(holder, selector, index, expected, update)
                    : aba.compareAndSet(holder, selector, index, expected, update, swap);
            if (swapped) {
                late = reads && !HappensBefore.acquireReferenceIfReleased(holder, field, expected);
                slotReleased(holder, field, update);
            }
        } finally {
            // A swap that throws stored nothing, and its announcement must not outlive it (#1356).
            HappensBefore.swapEnded();
        }
        if (late) {
            slotAcquired(holder, field, expected, null);
        }
        if (!swapped) {
            kind.refused(update, holder);
        }
        return swapped;
    }

    /**
     * Performs {@code exchange}, a compare-and-exchange through a handle whose reads do not say what it compares
     * ({@link #readsWhatItSwaps}), once: read again, such a slot may seem to hold what was expected although the
     * exchange lost, which no loop of swaps ends on. It won as far as its witness tells.
     *
     * @param reads    whether it reads as a {@code get} does; one that only releases does not
     * @param exchange the call as the program wrote it, of which the witness is returned
     */
    @SuppressWarnings("ReferenceEquality") // the slot compares by identity, except where it holds a primitive
    static @Nullable Object exchangeOnce(ReferenceIn kind, VarHandle handle, Object holder,
                                         @Nullable Object selector, int index, @Nullable String field,
                                         ABAProblemDetector.@Nullable AgentSlot aba, @Nullable Object expected,
                                         @Nullable Object update, boolean reads,
                                         Supplier<@Nullable Object> exchange) {
        ControlledSchedule.point();
        @Nullable Object[] witness = new Object[1];
        boolean won = swapOnce(kind, holder, selector, index, field, aba, expected, update, reads,
                HappensBefore.releasedSoFar(holder, field), (h, s, i, e, u) -> {
                    Object found = exchange.get();
                    witness[0] = found;
                    return found == e // NOPMD CompareObjectsWithEquals - the slot compares by identity
                            || (handle.varType().isPrimitive() && found != null && found.equals(e));
                });
        if (!won && reads) {
            slotAcquired(holder, field, witness[0], null);
        }
        if (!won && aba != null) {
            aba.refused();
        }
        return witness[0];
    }

    /**
     * Performs {@code swap}, an acquire swap of the slot {@code field} names inside {@code holder}:
     * a won one read {@code expected}, so it acquires what the store of that reference published,
     * and releases nothing.
     */
    static boolean swapAcquiring(Object holder, @Nullable Object selector, int index,
                                 @Nullable String field, ABAProblemDetector.@Nullable AgentSlot aba,
                                 @Nullable Object expected, @Nullable Object update,
                                 ABAProblemDetector.AgentSlot.SlotSwap swap) {
        Object released = HappensBefore.releasedSoFar(holder, field);
        boolean swapped = aba == null ? swap.swap(holder, selector, index, expected, update)
                : aba.compareAndSet(holder, selector, index, expected, update, swap);
        if (swapped) {
            slotAcquired(holder, field, expected, released);
        } else if (aba != null) {
            aba.refused();
        }
        return swapped;
    }

    /**
     * Performs {@code exchange}, a {@code getAndSet} of the slot {@code field} names inside {@code holder}: a store, and
     * a read of what was there, which orders the calling thread after the store of that.
     *
     * @param reads    whether it reads as a {@code get} does; one that only releases does not
     * @param releases whether it stores as a {@code set} does; one that only acquires does not
     * @return what the slot held
     */
    static @Nullable Object replace(Object holder, @Nullable Object selector, int index, @Nullable String field,
                                    ABAProblemDetector.@Nullable AgentSlot aba, @Nullable Object value, boolean reads,
                                    boolean releases, ABAProblemDetector.AgentSlot.SlotExchange exchange) {
        Object released = reads ? HappensBefore.releasedSoFar(holder, field) : null;
        if (releases) {
            slotReleased(holder, field, value);
        }
        Object found = aba == null ? exchange.exchange(holder, selector, index, value)
                : aba.getAndSet(holder, selector, index, value, exchange);
        if (reads) {
            slotAcquired(holder, field, found, released);
        }
        return found;
    }

    /** The release half of a store into a reference slot; nothing when the slot cannot be named. */
    static void slotReleased(@Nullable Object owner, @Nullable String field,
                             @Nullable Object value) {
        if (owner != null && field != null) {
            HappensBefore.releaseVolatileReference(owner, field, value);
        }
    }

    /**
     * The acquire half of {@link #slotReleased}, for the value an acquiring read returned and
     * what the slot had released before that read ({@link HappensBefore#releasedSoFar}, #1328).
     */
    static void slotAcquired(@Nullable Object owner, @Nullable String field,
                             @Nullable Object value, @Nullable Object released) {
        if (owner != null && field != null) {
            HappensBefore.acquireVolatileReference(owner, field, value, released);
        }
    }

    /** As {@link #swapReference}, for the pair. */
    @SuppressWarnings("ReferenceEquality") // the slot compares identity
    static boolean stampedSwap(AtomicStampedReference<Object> slot, @Nullable Object expected,
                               @Nullable Object update, int expectedStamp, int newStamp, boolean weak) {
        ABAProblemDetector.AgentSlot aba = stampedAbaSlot(slot);
        boolean known = isPlain(slot);
        for (;;) {
            Object released = HappensBefore.releasedSoFar(slot, TelemetryRegistry.SLOT_VALUE);
            if (known) {
                int[] stamp = new int[1];
                Object seen = slot.get(stamp);
                pairRead(slot, true, seen, stamp[0], released);
                if (seen != expected || stamp[0] != expectedStamp) { // NOPMD CompareObjectsWithEquals - identity
                    if (stamp[0] == expectedStamp) {
                        AgentSwapHooks.refused("AtomicStampedReference", expected, seen);
                    }
                    if (aba != null) {
                        aba.refused();
                    }
                    return false; // as the swap would: the JDK's does nothing but compare the same two
                }
                AgentSwapHooks.replacing(seen, update);
            }
            boolean swapped;
            boolean late = false;
            HappensBefore.swappingPair(slot, TelemetryRegistry.SLOT_VALUE, update, newStamp, released);
            try {
                if (aba == null) {
                    swapped = weak ? slot.weakCompareAndSet(expected, update, expectedStamp, newStamp)
                            : slot.compareAndSet(expected, update, expectedStamp, newStamp);
                } else {
                    swapped = aba.compareAndSetStamped(slot, expected, update, expectedStamp, newStamp, weak);
                }
                if (swapped) {
                    late = !pairFound(slot, known, expected, expectedStamp);
                    if (expected != update || expectedStamp != newStamp) { // NOPMD CompareObjectsWithEquals - identity
                        HappensBefore.releasePair(slot, TelemetryRegistry.SLOT_VALUE, update, newStamp);
                    }
                }
            } finally {
                // A swap that throws stored nothing, and its announcement must not outlive it (#1356).
                HappensBefore.swapEnded();
            }
            if (late) {
                HappensBefore.acquirePair(slot, TelemetryRegistry.SLOT_VALUE, expected, expectedStamp, null);
            }
            if (swapped || !known) {
                return swapped;
            }
        }
    }

    /** As {@link #stampedSwap}. */
    @SuppressWarnings("ReferenceEquality") // the slot compares identity
    static boolean markedSwap(AtomicMarkableReference<Object> slot, @Nullable Object expected,
                              @Nullable Object update, boolean expectedMark, boolean newMark, boolean weak) {
        boolean known = isPlain(slot);
        for (;;) {
            Object released = HappensBefore.releasedSoFar(slot, TelemetryRegistry.SLOT_VALUE);
            if (known) {
                boolean[] mark = new boolean[1];
                Object seen = slot.get(mark);
                pairRead(slot, true, seen, stampOf(mark[0]), released);
                if (seen != expected || mark[0] != expectedMark) { // NOPMD CompareObjectsWithEquals - identity
                    if (mark[0] == expectedMark) {
                        AgentSwapHooks.refused("AtomicMarkableReference", expected, seen);
                    }
                    return false; // as in stampedSwap
                }
                AgentSwapHooks.replacing(seen, update);
            }
            boolean swapped;
            boolean late = false;
            HappensBefore.swappingPair(slot, TelemetryRegistry.SLOT_VALUE, update, stampOf(newMark), released);
            try {
                swapped = weak ? slot.weakCompareAndSet(expected, update, expectedMark, newMark)
                        : slot.compareAndSet(expected, update, expectedMark, newMark);
                if (swapped) {
                    late = !pairFound(slot, known, expected, stampOf(expectedMark));
                    if (expected != update || expectedMark != newMark) { // NOPMD CompareObjectsWithEquals - identity
                        HappensBefore.releasePair(slot, TelemetryRegistry.SLOT_VALUE, update, stampOf(newMark));
                    }
                }
            } finally {
                HappensBefore.swapEnded(); // as after a stamped swap (#1356)
            }
            if (late) {
                HappensBefore.acquirePair(slot, TelemetryRegistry.SLOT_VALUE, expected, stampOf(expectedMark), null);
            }
            if (swapped || !known) {
                return swapped;
            }
        }
    }

    /** Orders the calling thread, which read {@code slot}, after the store of the pair it found, if that is known. */
    static void pairRead(Object slot, boolean known, @Nullable Object value, int stamp,
                         @Nullable Object released) {
        if (known) {
            HappensBefore.acquirePair(slot, TelemetryRegistry.SLOT_VALUE, value, stamp, released);
        } else {
            HappensBefore.acquireVolatile(slot, TelemetryRegistry.SLOT_VALUE);
        }
    }

    /**
     * Orders the calling thread, whose swap or {@code attemptStamp} or {@code attemptMark} won, after the store of the
     * pair it found. The JDK's classes store nothing when that is the very pair to store, so a caller releases only
     * a pair that differs.
     *
     * @param known whether the class is the JDK's own, so the caller has read what the swap was to find; a class of
     *              the program's own may have found anything, and its thread comes after every store so far
     * @return whether that is done; when not, the store of the pair is still to be released, and the caller is to
     *         come back for it once it has released its own, as {@link #swapOnce} says
     */
    static boolean pairFound(Object slot, boolean known, @Nullable Object found, int stamp) {
        if (known) {
            return HappensBefore.acquirePairIfReleased(slot, TelemetryRegistry.SLOT_VALUE, found, stamp);
        }
        HappensBefore.acquireVolatile(slot, TelemetryRegistry.SLOT_VALUE);
        return true;
    }

    /** {@return whether the pair {@code slot} holds can be read with a call other than the program's own} */
    static boolean isPlain(AtomicStampedReference<Object> slot) {
        return slot.getClass() == AtomicStampedReference.class;
    }

    /** As for a stamped reference. */
    static boolean isPlain(AtomicMarkableReference<Object> slot) {
        return slot.getClass() == AtomicMarkableReference.class;
    }

    static ABAProblemDetector.@Nullable AgentSlot stampedAbaSlot(AtomicStampedReference<Object> slot) {
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(slot);
        return aba == null || isPlain(slot) ? aba : null;
    }

    static int stampOf(boolean mark) {
        return mark ? 1 : 0;
    }
}
