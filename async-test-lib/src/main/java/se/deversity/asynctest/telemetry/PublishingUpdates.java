package se.deversity.asynctest.telemetry;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.AgentConcurrencyUtilHooks;
import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.LockWords;

import java.lang.invoke.VarHandle;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;
import java.util.function.IntUnaryOperator;
import java.util.function.LongUnaryOperator;

/**
 * The arithmetic and functional updates of the hooks in {@link TelemetryRegistry}, each a compare-and-set loop, so that
 * the value about to be stored is known, and released, before a reader can find it (#1315, #1317).
 */
final class PublishingUpdates {

    private PublishingUpdates() {
    }

    /**
     * {@code count.addAndGet(delta)} as a compare-and-set loop, so the value about to be stored is
     * known before the store and can be released first (#1315). An arithmetic update's result is
     * not on the stack, and a release made after the store would leave a reader that saw the new
     * value in between nothing to acquire, which a reader spinning on a completion counter does
     * often. An attempt that loses the swap has released a value it did not store, and withdraws
     * that release while it is still the atomic's latest (#1316). When the winner released after
     * it, the winner's release has folded this thread's in, and until the thread stores its own
     * value on the next turn of the loop a reader of the winner's value is ordered after this
     * thread too.
     *
     * @return the updated value
     */
    static int addPublishing(AtomicInteger count, int delta) {
        for (;;) {
            int seen = count.get();
            int next = seen + delta;
            giveUpOwnership(count, delta < 0);
            HappensBefore.releaseAttempted(count, TelemetryRegistry.SLOT_VALUE, seen, next);
            HappensBefore.raising(count, TelemetryRegistry.SLOT_VALUE, seen, next);
            keepLast(count, TelemetryRegistry.SLOT_VALUE, next);
            if (count.compareAndSet(seen, next)) {
                takeOwnershipFromZero(count, seen, delta > 0);
                HappensBefore.counted(count, TelemetryRegistry.SLOT_VALUE, seen, next);
                return next;
            }
            HappensBefore.withdrawVolatile(count, TelemetryRegistry.SLOT_VALUE);
        }
    }

    /** {@link #addPublishing(AtomicInteger, int)} for an {@code AtomicLong}. */
    static long addPublishing(AtomicLong count, long delta) {
        for (;;) {
            long seen = count.get();
            long next = seen + delta;
            giveUpOwnership(count, delta < 0L);
            HappensBefore.releaseAttempted(count, TelemetryRegistry.SLOT_VALUE, seen, next);
            HappensBefore.raising(count, TelemetryRegistry.SLOT_VALUE, seen, next);
            keepLast(count, TelemetryRegistry.SLOT_VALUE, next);
            if (count.compareAndSet(seen, next)) {
                takeOwnershipFromZero(count, seen, delta > 0L);
                HappensBefore.counted(count, TelemetryRegistry.SLOT_VALUE, seen, next);
                AgentConcurrencyUtilHooks.longCounterAdded(count, seen, delta);
                return next;
            }
            HappensBefore.withdrawVolatile(count, TelemetryRegistry.SLOT_VALUE);
        }
    }

    /**
     * {@code getAndUpdate}, {@code updateAndGet} and the accumulate forms as
     * {@link #addPublishing(AtomicInteger, int)} does an add (#1317): the value about to be stored
     * is released before the swap. The function is re-applied after a lost swap, as the JDK's own
     * loop may re-apply it, so it must be free of side effects either way.
     *
     * <p>The value read does not acquire, here or in an add, unless it brings a countdown to zero
     * ({@link HappensBefore#counted}). A counter bumped by every thread, an id source or a statistic,
     * would order every body after the ones that happened to bump it earlier, and hide the races
     * between them; it would also hand each bumper the clock of all the others (AtomicCounterClockTest).
     * A {@code get} of the counter still acquires.
     *
     * @return the previous value when {@code previous}, else the updated one
     */
    static int updatePublishing(AtomicInteger count, IntUnaryOperator function,
                                boolean previous) {
        for (;;) {
            int seen = count.get();
            int next = function.applyAsInt(seen);
            giveUpOwnership(count, next < seen);
            HappensBefore.releaseAttempted(count, TelemetryRegistry.SLOT_VALUE, seen, next);
            HappensBefore.raising(count, TelemetryRegistry.SLOT_VALUE, seen, next);
            keepLast(count, TelemetryRegistry.SLOT_VALUE, next);
            if (count.compareAndSet(seen, next)) {
                takeOwnershipFromZero(count, seen, next > 0);
                HappensBefore.counted(count, TelemetryRegistry.SLOT_VALUE, seen, next);
                TelemetryRegistry.drainSwapped(count, seen, next);
                return previous ? seen : next;
            }
            HappensBefore.withdrawVolatile(count, TelemetryRegistry.SLOT_VALUE);
        }
    }

    /**
     * {@link #updatePublishing(AtomicInteger, IntUnaryOperator, boolean)} for an {@code AtomicLong}
     * (#1317): the value about to be stored is released before the swap, and a lost attempt
     * withdraws its release.
     *
     * @return the previous value when {@code previous}, else the updated one
     */
    static long updatePublishing(AtomicLong count, LongUnaryOperator function, boolean previous) {
        for (;;) {
            long seen = count.get();
            long next = function.applyAsLong(seen);
            giveUpOwnership(count, next < seen);
            HappensBefore.releaseAttempted(count, TelemetryRegistry.SLOT_VALUE, seen, next);
            HappensBefore.raising(count, TelemetryRegistry.SLOT_VALUE, seen, next);
            keepLast(count, TelemetryRegistry.SLOT_VALUE, next);
            if (count.compareAndSet(seen, next)) {
                takeOwnershipFromZero(count, seen, next > 0);
                HappensBefore.counted(count, TelemetryRegistry.SLOT_VALUE, seen, next);
                TelemetryRegistry.drainSwapped(count, seen, next);
                return previous ? seen : next;
            }
            HappensBefore.withdrawVolatile(count, TelemetryRegistry.SLOT_VALUE);
        }
    }

    /**
     * An updater's arithmetic form as {@link #addPublishing(AtomicInteger, int)} runs an atomic's
     * (#1317): the value about to be stored is released before the swap, a lost attempt withdraws
     * its release, and the value read acquires nothing (AtomicCounterClockTest) unless it brings a
     * countdown to zero ({@link HappensBefore#counted}). With the field unresolved it is the JDK's own call.
     *
     * @return the previous value when {@code previous}, else the updated one
     */
    static int updaterAddPublishing(AtomicIntegerFieldUpdater<Object> target, Object receiver,
                                    @Nullable String field, int delta, boolean previous) {
        if (receiver == null || field == null) {
            int seen = target.getAndAdd(receiver, delta); // a null receiver throws here, as the JDK call does
            HappensBefore.raising(receiver, null, seen, seen + delta); // forgets the thread's last count (#2266)
            AgentConcurrencyUtilHooks.fieldCounterAdded(receiver, target, seen, delta);
            return previous ? seen : seen + delta;
        }
        for (;;) {
            int seen = target.get(receiver);
            int next = seen + delta;
            giveUpSlot(receiver, field, seen, next);
            HappensBefore.releaseAttempted(receiver, field, seen, next);
            HappensBefore.raising(receiver, field, seen, next);
            keepLast(receiver, field, next);
            if (target.compareAndSet(receiver, seen, next)) {
                takeSlotFromZero(receiver, field, seen, next);
                HappensBefore.counted(receiver, field, seen, next);
                TelemetryRegistry.counterFieldAdded(field, receiver, target, seen, delta);
                AgentConcurrencyUtilHooks.fieldCounterAdded(receiver, target, seen, delta);
                return previous ? seen : next;
            }
            HappensBefore.withdrawVolatile(receiver, field);
        }
    }

    /**
     * {@link #updaterAddPublishing} for the update and accumulate forms. The function is applied
     * again after a lost swap, as the JDK's own loop may apply it.
     *
     * @return the previous value when {@code previous}, else the updated one
     */
    static int updaterUpdatePublishing(AtomicIntegerFieldUpdater<Object> target, Object receiver,
                                       @Nullable String field, IntUnaryOperator function,
                                       boolean previous) {
        if (receiver == null || field == null) {
            // The JDK's own loop, so a work-in-progress drain still sees the update (#2105); a null
            // receiver throws at the first get, as the JDK call does.
            for (;;) {
                int seen = target.get(receiver);
                int next = function.applyAsInt(seen);
                if (target.compareAndSet(receiver, seen, next)) {
                    TelemetryRegistry.drainFieldSwapped(receiver, target, seen, next);
                    return previous ? seen : next;
                }
            }
        }
        for (;;) {
            int seen = target.get(receiver);
            int next = function.applyAsInt(seen);
            giveUpSlot(receiver, field, seen, next);
            HappensBefore.releaseAttempted(receiver, field, seen, next);
            HappensBefore.raising(receiver, field, seen, next);
            keepLast(receiver, field, next);
            if (target.compareAndSet(receiver, seen, next)) {
                takeSlotFromZero(receiver, field, seen, next);
                HappensBefore.counted(receiver, field, seen, next);
                TelemetryRegistry.drainFieldSwapped(receiver, target, seen, next);
                return previous ? seen : next;
            }
            HappensBefore.withdrawVolatile(receiver, field);
        }
    }

    /**
     * {@link #updaterAddPublishing} for an {@code AtomicLongFieldUpdater} (#1317).
     *
     * @return the previous value when {@code previous}, else the updated one
     */
    static long longUpdaterAddPublishing(AtomicLongFieldUpdater<Object> target, Object receiver,
                                         @Nullable String field, long delta, boolean previous) {
        if (receiver == null || field == null) {
            long seen = target.getAndAdd(receiver, delta); // a null receiver throws here, as the JDK call does
            AgentConcurrencyUtilHooks.longFieldCounterAdded(receiver, target, seen, delta);
            return previous ? seen : seen + delta;
        }
        for (;;) {
            long seen = target.get(receiver);
            long next = seen + delta;
            giveUpSlot(receiver, field, seen, next);
            HappensBefore.releaseAttempted(receiver, field, seen, next);
            HappensBefore.raising(receiver, field, seen, next);
            keepLast(receiver, field, next);
            if (target.compareAndSet(receiver, seen, next)) {
                takeSlotFromZero(receiver, field, seen, next);
                HappensBefore.counted(receiver, field, seen, next);
                TelemetryRegistry.counterFieldAdded(field, receiver, target, seen, delta);
                AgentConcurrencyUtilHooks.longFieldCounterAdded(receiver, target, seen, delta);
                return previous ? seen : next;
            }
            HappensBefore.withdrawVolatile(receiver, field);
        }
    }

    /**
     * {@link #updaterUpdatePublishing} for an {@code AtomicLongFieldUpdater} (#1317).
     *
     * @return the previous value when {@code previous}, else the updated one
     */
    static long longUpdaterUpdatePublishing(AtomicLongFieldUpdater<Object> target, Object receiver,
                                            @Nullable String field, LongUnaryOperator function,
                                            boolean previous) {
        if (receiver == null || field == null) {
            // The JDK's own loop, so a work-in-progress drain still sees the update (#2105); a null
            // receiver throws at the first get, as the JDK call does.
            for (;;) {
                long seen = target.get(receiver);
                long next = function.applyAsLong(seen);
                if (target.compareAndSet(receiver, seen, next)) {
                    TelemetryRegistry.drainLongFieldSwapped(receiver, target, seen, next);
                    return previous ? seen : next;
                }
            }
        }
        for (;;) {
            long seen = target.get(receiver);
            long next = function.applyAsLong(seen);
            giveUpSlot(receiver, field, seen, next);
            HappensBefore.releaseAttempted(receiver, field, seen, next);
            HappensBefore.raising(receiver, field, seen, next);
            keepLast(receiver, field, next);
            if (target.compareAndSet(receiver, seen, next)) {
                takeSlotFromZero(receiver, field, seen, next);
                HappensBefore.counted(receiver, field, seen, next);
                TelemetryRegistry.drainLongFieldSwapped(receiver, target, seen, next);
                return previous ? seen : next;
            }
            HappensBefore.withdrawVolatile(receiver, field);
        }
    }

    /**
     * The last thing before the swap of a loop here: sees to it that nothing was released to the field since the attempt was.
     * The swap wins whenever the field holds the number it was read as, also when others have moved it on and back in between: a
     * reader that joins and leaves a reader-writer lock while another one is about to step from 1 to 0. That one's 0 comes
     * after their stores, so its release has to come after theirs. One that loses its processor between this and its swap is
     * still overtaken: 1 round in 13,000 or fewer of eight threads that did nothing else, where it was 1 in 35.
     */
    static void keepLast(@Nullable Object owner, String field, long next) {
        Runnable hook = testHookBeforeSwap;
        if (hook != null) {
            hook.run();
        }
        int tries = 0;
        while (tries < 16 && HappensBefore.releaseAgain(owner, field, next)) {
            tries++;
        }
    }

    /** Test-only seam: runs on a thread that has read a number and released the next one, and before it looks at what others released. */
    private static volatile @Nullable Runnable testHookBeforeSwap;

    static void setTestHookBeforeSwap(@Nullable Runnable hook) {
        testHookBeforeSwap = hook;
    }

    /**
     * The sides an update through a {@code VarHandle} has. One that only acquires publishes nothing, and one that only
     * releases reads as a plain read does, so it comes after nobody.
     */
    enum Sides {
        BOTH, ACQUIRE, RELEASE;

        boolean publish() {
            return this != ACQUIRE;
        }

        boolean read() {
            return this != RELEASE;
        }
    }

    /** Which update a {@link #handleUpdatePublishing} loop applies. */
    static final int HANDLE_ADD = 0;
    static final int HANDLE_OR = 1;
    static final int HANDLE_AND = 2;
    static final int HANDLE_XOR = 3;

    /**
     * An {@code int} {@code VarHandle} add or bitwise update as a compare-and-set loop that releases
     * the value about to be stored and withdraws a lost attempt, as
     * {@link #updaterAddPublishing} runs an updater's (#1317). The value it returns
     * acquires nothing (AtomicCounterClockTest), unless it raises the count from zero ({@link #takeSlotFromZero})
     * or brings a countdown there ({@link HappensBefore#counted}), as in a drain loop whose counter a handle
     * reaches (#2292).
     *
     * @param sides what the call is besides atomic
     * @return the previous value
     */
    static int handleUpdatePublishing(VarHandle handle, Object receiver, String field, int op,
                                      int operand, Sides sides) {
        VarHandle exact = handle.withInvokeBehavior();
        for (;;) {
            int seen = (int) exact.getVolatile(receiver);
            int next = switch (op) {
                case HANDLE_OR -> seen | operand;
                case HANDLE_AND -> seen & operand;
                case HANDLE_XOR -> seen ^ operand;
                default -> seen + operand;
            };
            handleAboutToUpdate(receiver, field, seen, next, sides);
            if (exact.compareAndSet(receiver, seen, next)) {
                handleUpdated(receiver, field, seen, next, sides);
                return seen;
            }
            if (sides.publish()) {
                HappensBefore.withdrawVolatile(receiver, field);
            }
        }
    }

    /**
     * {@link #handleUpdatePublishing} for a {@code long} field (#1317).
     *
     * @param sides what the call is besides atomic
     * @return the previous value
     */
    static long longHandleUpdatePublishing(VarHandle handle, Object receiver, String field, int op,
                                           long operand, Sides sides) {
        VarHandle exact = handle.withInvokeBehavior();
        for (;;) {
            long seen = (long) exact.getVolatile(receiver);
            long next = switch (op) {
                case HANDLE_OR -> seen | operand;
                case HANDLE_AND -> seen & operand;
                case HANDLE_XOR -> seen ^ operand;
                default -> seen + operand;
            };
            handleAboutToUpdate(receiver, field, seen, next, sides);
            if (exact.compareAndSet(receiver, seen, next)) {
                handleUpdated(receiver, field, seen, next, sides);
                return seen;
            }
            if (sides.publish()) {
                HappensBefore.withdrawVolatile(receiver, field);
            }
        }
    }

    /** The part of an update's loop before its swap, for a count that a {@code VarHandle} reaches. */
    static void handleAboutToUpdate(@Nullable Object owner, String field, long seen, long next, Sides sides) {
        if (sides.publish()) {
            giveUpSlot(owner, field, seen, next);
            HappensBefore.releaseAttempted(owner, field, seen, next);
        }
        HappensBefore.raising(owner, field, seen, next);
        if (sides.publish()) {
            keepLast(owner, field, next);
        }
    }

    /** The part after it, once the swap has won. */
    static void handleUpdated(@Nullable Object owner, String field, long seen, long next, Sides sides) {
        if (sides.read()) {
            takeSlotFromZero(owner, field, seen, next);
            if (sides.publish()) {
                HappensBefore.counted(owner, field, seen, next);
            }
        }
    }

    /** {@code AtomicIntegerArray}'s arithmetic forms as a releasing compare-and-set loop that withdraws a lost attempt (#1317). */
    static int arrayAddPublishing(AtomicIntegerArray slots, int index, int delta, boolean previous) {
        for (;;) {
            int seen = slots.get(index);
            int next = seen + delta;
            giveUpSlot(slots, ReferenceSlots.element(index), seen, next);
            HappensBefore.releaseAttempted(slots, ReferenceSlots.element(index), seen, next);
            keepLast(slots, ReferenceSlots.element(index), next);
            if (slots.compareAndSet(index, seen, next)) {
                takeSlotFromZero(slots, ReferenceSlots.element(index), seen, next);
                return previous ? seen : next;
            }
            HappensBefore.withdrawVolatile(slots, ReferenceSlots.element(index));
        }
    }

    /** {@code AtomicIntegerArray}'s update and accumulate forms, as {@link #arrayAddPublishing(AtomicIntegerArray, int, int, boolean)} (#1317). */
    static int arrayUpdatePublishing(AtomicIntegerArray slots, int index, IntUnaryOperator function, boolean previous) {
        for (;;) {
            int seen = slots.get(index);
            int next = function.applyAsInt(seen);
            giveUpSlot(slots, ReferenceSlots.element(index), seen, next);
            HappensBefore.releaseAttempted(slots, ReferenceSlots.element(index), seen, next);
            keepLast(slots, ReferenceSlots.element(index), next);
            if (slots.compareAndSet(index, seen, next)) {
                takeSlotFromZero(slots, ReferenceSlots.element(index), seen, next);
                return previous ? seen : next;
            }
            HappensBefore.withdrawVolatile(slots, ReferenceSlots.element(index));
        }
    }

    /** {@code AtomicLongArray}'s arithmetic forms as a releasing compare-and-set loop that withdraws a lost attempt (#1317). */
    static long arrayAddPublishing(AtomicLongArray slots, int index, long delta, boolean previous) {
        for (;;) {
            long seen = slots.get(index);
            long next = seen + delta;
            giveUpSlot(slots, ReferenceSlots.element(index), seen, next);
            HappensBefore.releaseAttempted(slots, ReferenceSlots.element(index), seen, next);
            keepLast(slots, ReferenceSlots.element(index), next);
            if (slots.compareAndSet(index, seen, next)) {
                takeSlotFromZero(slots, ReferenceSlots.element(index), seen, next);
                return previous ? seen : next;
            }
            HappensBefore.withdrawVolatile(slots, ReferenceSlots.element(index));
        }
    }

    /** {@code AtomicLongArray}'s update and accumulate forms, as {@link #arrayAddPublishing(AtomicLongArray, int, long, boolean)} (#1317). */
    static long arrayUpdatePublishing(AtomicLongArray slots, int index, LongUnaryOperator function, boolean previous) {
        for (;;) {
            long seen = slots.get(index);
            long next = function.applyAsLong(seen);
            giveUpSlot(slots, ReferenceSlots.element(index), seen, next);
            HappensBefore.releaseAttempted(slots, ReferenceSlots.element(index), seen, next);
            keepLast(slots, ReferenceSlots.element(index), next);
            if (slots.compareAndSet(index, seen, next)) {
                takeSlotFromZero(slots, ReferenceSlots.element(index), seen, next);
                return previous ? seen : next;
            }
            HappensBefore.withdrawVolatile(slots, ReferenceSlots.element(index));
        }
    }

    /**
     * The low half of a slot an updater counts in: all of an {@code int}, and the count rsocket-java
     * keeps under flags in the high half of a {@code long} (#1952).
     */
    static final long COUNT_BITS = 0xFFFF_FFFFL;

    /**
     * A raise from zero takes what the thread that brought the counter to zero gave up: the work-in-progress
     * counter of a drain loop (Reactor, RxJava), where the caller that raises it from zero is the only one
     * in the loop until it lowers it to zero again (#1952). Only this one raise acquires, and only when the
     * value it read was zero: an acquire on every bump handed the whole clock of every earlier bumper to each
     * bumping thread (#1317), while a counter is at zero only between two owners. It goes through the atomic's
     * own clock and not the field's releases, which keep only the last few: peers that read the zero too have
     * each released a one by then and pushed the zero's out.
     *
     * <p>An owner may let go with a store as well, {@code if (busy.getAndIncrement() == 0) { ...; busy.set(0); }}. The number
     * itself remembers who did ({@link LockWords#countedFromZero}, #2292).
     */
    static void takeOwnershipFromZero(Object atomic, long seen, boolean raised) {
        if (seen == 0L && raised) {
            HappensBefore.acquire(atomic);
            LockWords.countedFromZero(atomic, TelemetryRegistry.SLOT_VALUE);
        }
    }

    /**
     * {@link #takeOwnershipFromZero} for a field swapped through an updater (#1952) or a {@code VarHandle} (#2292): a won swap that
     * raises the count in the field's low half from zero takes what the swap that cleared it gave up,
     * through the field's own clock. Reactor counts its drain loop's owner on an
     * {@code AtomicIntegerFieldUpdater}, and rsocket-java in the low half of a {@code long} whose
     * high half holds flags, so the count's zero is not the field's. Nothing when the field
     * could not be resolved.
     */
    static void takeSlotFromZero(@Nullable Object receiver, @Nullable String field, long seen,
                                 long next) {
        if (receiver != null && field != null && (seen & COUNT_BITS) == 0L && (next & COUNT_BITS) != 0L) {
            HappensBefore.acquire(HappensBefore.fieldKey(receiver, field));
            LockWords.countedFromZero(receiver, field);
        }
    }

    /** The release that pairs with {@link #takeSlotFromZero}, made before a swap that lowers the count, as {@link #giveUpOwnership} is. */
    static void giveUpSlot(@Nullable Object receiver, @Nullable String field, long seen,
                                 long next) {
        if (receiver != null && field != null && (next & COUNT_BITS) < (seen & COUNT_BITS)) {
            HappensBefore.release(HappensBefore.fieldKey(receiver, field));
        }
    }

    /**
     * The release that pairs with {@link #takeOwnershipFromZero}, made before the swap that lowers the count so
     * the next owner cannot read a zero first. Not only by the swap that reaches zero: where all but the first to raise the count
     * step back, the owner lets go while they are still counted, and the last of them brings it to zero. A swap that loses leaves
     * the release behind: it carries only what this thread has already done, which the later zero is ordered after anyway.
     */
    static void giveUpOwnership(Object atomic, boolean lowered) {
        if (lowered) {
            HappensBefore.release(atomic);
        }
    }
}
