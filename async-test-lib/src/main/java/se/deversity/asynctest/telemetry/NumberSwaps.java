package se.deversity.asynctest.telemetry;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.AgentConcurrencyUtilHooks;
import se.deversity.asynctest.diagnostics.HappensBefore;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.lang.reflect.UndeclaredThrowableException;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * How the hooks in {@link TelemetryRegistry} make the program's own compare-and-set of a number or a flag, and order
 * the calling thread by what the slot held: read first, announce the swap, make it, and release what it stored once
 * it won. With them the calls through a {@code VarHandle} whose answer the program ignores, made as it wrote them
 * where the field holds neither an {@code int} nor a {@code long}.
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
     * Performs {@code swap}, a compare-and-set of a number or a flag, as {@link ReferenceSwaps#swapReference} does a reference's.
     *
     * @param kind  what holds the number
     * @param reads whether the swap reads as a {@code get} does: not one that only releases, nor one that takes a lock
     *              ({@link #takesSpinLock}); the read before one of those tells only whether it can win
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
            boolean held = true;
            if (slot != null) {
                long seen = slot.getAsLong();
                if (reads) {
                    HappensBefore.acquireVolatile(owner, field, seen);
                }
                held = seen == expected;
                if (!held && kind.readDecides) {
                    return false;
                }
            }
            kind.moving(owner, field, expected, update); // of a kind that moves anything, only where the slot held what is expected
            boolean won = swapValueOnce(owner, field, expected, update, reads,
                    held ? released : HappensBefore.DOUBTFUL, swap);
            if (won || !held || slot == null || !reads) {
                return won;
            }
        }
    }

    /** What holds a number a hook swaps. */
    enum NumberIn {

        /** An {@code AtomicBoolean}, or an element of an {@code AtomicIntegerArray} or {@code AtomicLongArray}. */
        ATOMIC(true),

        /** An {@code AtomicInteger} or {@code AtomicLong}, which may count something. */
        COUNTER(true),

        /** A field an updater reaches, which may count something, or say who runs a drain loop. */
        UPDATED_FIELD(true),

        /** A field a {@code VarHandle} reaches. */
        HANDLED_FIELD(false);

        /**
         * Whether a read that found something else decides the swap: it would lose, and could have thrown only what the
         * read throws. A handle may refuse a swap whatever its field holds, so the program's own call is made then too.
         */
        final boolean readDecides;

        NumberIn(boolean readDecides) {
            this.readDecides = readDecides;
        }

        /** Called before a swap that the slot, as far as is known, lets win. */
        void moving(@Nullable Object owner, @Nullable String field, long expected, long update) {
            if (this == UPDATED_FIELD) {
                PublishingUpdates.giveUpSlotAtZero(owner, field, expected, update);
            }
            if (this == UPDATED_FIELD || this == COUNTER) {
                HappensBefore.raising(owner, field, expected, update);
            }
        }
    }

    /** One attempt of {@link #swapValue}, as {@link ReferenceSwaps#swapOnce} is of a reference's. */
    static boolean swapValueOnce(@Nullable Object owner, String field, long expected, long update,
                                 boolean reads, @Nullable Object released, BooleanSupplier swap) {
        boolean won;
        boolean late = false;
        HappensBefore.swappingValue(owner, field, update, released);
        try {
            won = swap.getAsBoolean();
            if (won) {
                late = reads && !HappensBefore.acquireVolatileIfReleased(owner, field, expected);
                HappensBefore.releaseVolatile(owner, field, update);
            }
        } finally {
            // A swap that throws stored nothing, and its announcement must not outlive it (#1356).
            HappensBefore.swapEnded();
        }
        if (late) {
            HappensBefore.acquireVolatile(owner, field, expected);
        }
        return won;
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
     * A compare-and-exchange of a field of a boxed type, which the JDK compares by identity: whether it won is told by
     * the very object, not by its number.
     *
     * @param call the form the call site named
     * @return the witness, which may be no number at all: only a program that asks for one minds that
     */
    @SuppressWarnings("ReferenceEquality") // as the field compares
    static @Nullable Object exchangeBoxed(VarHandle handle, Object receiver, @Nullable String field,
                                          Number expected, Number update, String call) {
        VarHandle slot = handle.withInvokeBehavior();
        if ("compareAndExchangeAcquire".equals(call)) {
            Object found = slot.compareAndExchangeAcquire(receiver, expected, update);
            boxedFound(receiver, field, found, expected);
            return found;
        }
        boolean reads = "compareAndExchange".equals(call);
        Object[] witness = new Object[1];
        boolean won = swapValue(NumberIn.HANDLED_FIELD, receiver, field, expected.longValue(), update.longValue(), reads, null, () -> {
            witness[0] = reads ? slot.compareAndExchange(receiver, expected, update)
                    : slot.compareAndExchangeRelease(receiver, expected, update);
            return witness[0] == expected; // NOPMD CompareObjectsWithEquals - identity
        });
        if (!won && reads) {
            boxedFound(receiver, field, witness[0], expected);
        }
        return witness[0];
    }

    /** The acquire half of a read that found {@code found} in a field of a boxed type, a number like {@code given}. */
    static void boxedFound(@Nullable Object receiver, @Nullable String field, @Nullable Object found, Number given) {
        if (receiver != null && field != null && found instanceof Number number && found.getClass() == given.getClass()) {
            HappensBefore.acquireVolatile(receiver, field, number.longValue());
        }
    }

    /** {@return {@code found} as a call site that asks for a {@code long} gets it, which throws as the JDK does} */
    static long asLong(@Nullable Object found) {
        return switch (found) {
            case Long value -> value;
            case Integer value -> value;
            case Short value -> value;
            case Byte value -> value;
            case Character value -> value;
            case null -> throw new NullPointerException("the field held null");
            default -> throw new ClassCastException("a " + found.getClass().getName() + " is no long");
        };
    }

    /** {@link #asLong} for one that asks for an {@code int}. */
    static int asInt(@Nullable Object found) {
        if (found instanceof Long) {
            throw new ClassCastException("a java.lang.Long is no int");
        }
        return (int) asLong(found);
    }

    /**
     * An update of a field that is neither an {@code int} nor a {@code long}, as the program wrote it. A
     * {@code getAndSet} of one that holds the boxed number publishes it, and comes after the store of what it found.
     */
    static void updateAsWritten(VarHandle handle, Object receiver, @Nullable String field, Number operand,
                                String call, AsWritten update) {
        boolean follows = receiver != null && call.startsWith("getAndSet")
                && handle.varType().isAssignableFrom(operand.getClass());
        if (follows) {
            AgentConcurrencyUtilHooks.updaterSwapped(receiver, field);
        }
        ControlledSchedule.point();
        if (follows && field != null && !call.endsWith("Acquire")) {
            HappensBefore.releaseVolatile(receiver, field, operand.longValue());
        }
        Object found = made(call, update);
        if (follows && !call.endsWith("Release")) {
            boxedFound(receiver, field, found, operand);
        }
    }

    /** A call through a handle, made by its name. */
    @FunctionalInterface
    interface AsWritten {
        @Nullable Object make(String form) throws Throwable;
    }

    static @Nullable Object made(String call, AsWritten written) {
        try {
            return written.make(call.endsWith("Unrelated") ? call.substring(0, call.length() - "Unrelated".length()) : call);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable e) { // NOPMD - what a handle does throws nothing checked
            throw new UndeclaredThrowableException(e);
        }
    }

    /** {@return what calls {@code form} as a call site does that passes {@code operands} numbers of {@code type}} */
    static MethodHandle caller(String form, Class<?> type, int operands) {
        return MethodHandles.varHandleInvoker(VarHandle.AccessMode.valueFromMethodName(form),
                MethodType.methodType(Object.class, Object.class).appendParameterTypes(Collections.nCopies(operands, type)));
    }

    /**
     * {@return a volatile read of the {@code int} field {@code handle} reaches, or {@code null} for one of another
     * type} A swap of an {@code Integer} compares by identity, which its value does not tell.
     */
    static @Nullable LongSupplier intSlot(VarHandle handle, @Nullable Object receiver) {
        return handle.varType() == int.class ? () -> (int) handle.withInvokeBehavior().getVolatile(receiver) : null;
    }

    /** {@link #intSlot} for a {@code long} field. */
    static @Nullable LongSupplier longSlot(VarHandle handle, @Nullable Object receiver) {
        return handle.varType() == long.class ? () -> (long) handle.withInvokeBehavior().getVolatile(receiver) : null;
    }
}
