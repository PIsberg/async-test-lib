package se.deversity.asynctest.telemetry;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.AgentConcurrencyUtilHooks;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.lang.reflect.UndeclaredThrowableException;
import java.util.Collections;

/**
 * How the hooks in {@link TelemetryRegistry} make a {@code VarHandle} call given numbers when the call site does not
 * say what the field holds: because the program ignores the answer, or takes it as an {@code Object} or a wider number.
 * The form is then told by its name, and the handle by its field's type which hook that is. A field of a type that
 * holds the boxed number, an {@code Integer} or an {@code Object}, is followed as any other reference is, since that is
 * how the JDK compares it and how the rest of the program reads it. One of any other type is not followed, and the call
 * made as the program wrote it.
 */
final class HandleForms {

    private HandleForms() {
    }

    /** {@return what {@code form}, a {@code getAnd...}, answers for an {@code int} field} */
    static int updatedInt(VarHandle handle, Object receiver, int operand, String form) {
        return switch (form) {
            case "getAndSet" -> TelemetryRegistry.getAndSetInt(handle, receiver, operand);
            case "getAndSetAcquire" -> TelemetryRegistry.getAndSetAcquireInt(handle, receiver, operand);
            case "getAndSetRelease" -> TelemetryRegistry.getAndSetReleaseInt(handle, receiver, operand);
            case "getAndAdd" -> TelemetryRegistry.getAndAddInt(handle, receiver, operand);
            case "getAndAddUnrelated" -> TelemetryRegistry.getAndAddIntUnrelated(handle, receiver, operand);
            case "getAndAddAcquire" -> TelemetryRegistry.getAndAddAcquireInt(handle, receiver, operand);
            case "getAndAddAcquireUnrelated" -> TelemetryRegistry.getAndAddAcquireIntUnrelated(handle, receiver, operand);
            case "getAndAddRelease" -> TelemetryRegistry.getAndAddReleaseInt(handle, receiver, operand);
            case "getAndAddReleaseUnrelated" -> TelemetryRegistry.getAndAddReleaseIntUnrelated(handle, receiver, operand);
            case "getAndBitwiseOr" -> TelemetryRegistry.getAndBitwiseOrInt(handle, receiver, operand);
            case "getAndBitwiseOrAcquire" -> TelemetryRegistry.getAndBitwiseOrAcquireInt(handle, receiver, operand);
            case "getAndBitwiseOrRelease" -> TelemetryRegistry.getAndBitwiseOrReleaseInt(handle, receiver, operand);
            case "getAndBitwiseAnd" -> TelemetryRegistry.getAndBitwiseAndInt(handle, receiver, operand);
            case "getAndBitwiseAndAcquire" -> TelemetryRegistry.getAndBitwiseAndAcquireInt(handle, receiver, operand);
            case "getAndBitwiseAndRelease" -> TelemetryRegistry.getAndBitwiseAndReleaseInt(handle, receiver, operand);
            case "getAndBitwiseXor" -> TelemetryRegistry.getAndBitwiseXorInt(handle, receiver, operand);
            case "getAndBitwiseXorAcquire" -> TelemetryRegistry.getAndBitwiseXorAcquireInt(handle, receiver, operand);
            case "getAndBitwiseXorRelease" -> TelemetryRegistry.getAndBitwiseXorReleaseInt(handle, receiver, operand);
            default -> throw new IllegalArgumentException(form);
        };
    }

    /** As {@link #updatedInt}, for a {@code long} field. */
    static long updatedLong(VarHandle handle, Object receiver, long operand, String form) {
        return switch (form) {
            case "getAndSet" -> TelemetryRegistry.getAndSetLong(handle, receiver, operand);
            case "getAndSetAcquire" -> TelemetryRegistry.getAndSetAcquireLong(handle, receiver, operand);
            case "getAndSetRelease" -> TelemetryRegistry.getAndSetReleaseLong(handle, receiver, operand);
            case "getAndAdd" -> TelemetryRegistry.getAndAddLong(handle, receiver, operand);
            case "getAndAddUnrelated" -> TelemetryRegistry.getAndAddLongUnrelated(handle, receiver, operand);
            case "getAndAddAcquire" -> TelemetryRegistry.getAndAddAcquireLong(handle, receiver, operand);
            case "getAndAddAcquireUnrelated" -> TelemetryRegistry.getAndAddAcquireLongUnrelated(handle, receiver, operand);
            case "getAndAddRelease" -> TelemetryRegistry.getAndAddReleaseLong(handle, receiver, operand);
            case "getAndAddReleaseUnrelated" -> TelemetryRegistry.getAndAddReleaseLongUnrelated(handle, receiver, operand);
            case "getAndBitwiseOr" -> TelemetryRegistry.getAndBitwiseOrLong(handle, receiver, operand);
            case "getAndBitwiseOrAcquire" -> TelemetryRegistry.getAndBitwiseOrAcquireLong(handle, receiver, operand);
            case "getAndBitwiseOrRelease" -> TelemetryRegistry.getAndBitwiseOrReleaseLong(handle, receiver, operand);
            case "getAndBitwiseAnd" -> TelemetryRegistry.getAndBitwiseAndLong(handle, receiver, operand);
            case "getAndBitwiseAndAcquire" -> TelemetryRegistry.getAndBitwiseAndAcquireLong(handle, receiver, operand);
            case "getAndBitwiseAndRelease" -> TelemetryRegistry.getAndBitwiseAndReleaseLong(handle, receiver, operand);
            case "getAndBitwiseXor" -> TelemetryRegistry.getAndBitwiseXorLong(handle, receiver, operand);
            case "getAndBitwiseXorAcquire" -> TelemetryRegistry.getAndBitwiseXorAcquireLong(handle, receiver, operand);
            case "getAndBitwiseXorRelease" -> TelemetryRegistry.getAndBitwiseXorReleaseLong(handle, receiver, operand);
            default -> throw new IllegalArgumentException(form);
        };
    }

    /** {@return the witness of {@code form}, a {@code compareAndExchange}, of an {@code int} field} */
    static int exchangedInt(VarHandle handle, Object receiver, int expected, int update, String form) {
        return switch (form) {
            case "compareAndExchange" -> TelemetryRegistry.compareAndExchangeInt(handle, receiver, expected, update);
            case "compareAndExchangeAcquire" -> TelemetryRegistry.compareAndExchangeAcquireInt(handle, receiver, expected, update);
            case "compareAndExchangeRelease" -> TelemetryRegistry.compareAndExchangeReleaseInt(handle, receiver, expected, update);
            default -> throw new IllegalArgumentException(form);
        };
    }

    /** As {@link #exchangedInt}, for a {@code long} field. */
    static long exchangedLong(VarHandle handle, Object receiver, long expected, long update, String form) {
        return switch (form) {
            case "compareAndExchange" -> TelemetryRegistry.compareAndExchangeLong(handle, receiver, expected, update);
            case "compareAndExchangeAcquire" -> TelemetryRegistry.compareAndExchangeAcquireLong(handle, receiver, expected, update);
            case "compareAndExchangeRelease" -> TelemetryRegistry.compareAndExchangeReleaseLong(handle, receiver, expected, update);
            default -> throw new IllegalArgumentException(form);
        };
    }

    /**
     * {@return whether the field {@code handle} reaches holds objects, a {@code box} among them} The JDK boxes the
     * number then, stores that object, and compares by identity.
     */
    static boolean boxes(VarHandle handle, Class<?> box) {
        Class<?> type = handle.varType();
        return !type.isPrimitive() && type.isAssignableFrom(box);
    }

    /** {@return what {@code form}, a {@code getAndSet}, found in a field that {@link #boxes} the number it stores} */
    static @Nullable Object replaced(VarHandle handle, Object receiver, Number value, String form) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, ReferenceSlots.fieldOf(handle));
        ControlledSchedule.point();
        return ReferenceSwaps.replace(receiver, handle, 0, ReferenceSlots.fieldOf(handle),
                AgentConcurrencyUtilHooks.abaSlot(receiver, handle), value, !form.endsWith("Release"), !form.endsWith("Acquire"),
                switch (form) {
                    case "getAndSet" -> (h, s, i, v) -> TelemetryRegistry.asHandle(s).withInvokeBehavior().getAndSet(h, v);
                    case "getAndSetAcquire" -> (h, s, i, v) -> TelemetryRegistry.asHandle(s).withInvokeBehavior().getAndSetAcquire(h, v);
                    default -> (h, s, i, v) -> TelemetryRegistry.asHandle(s).withInvokeBehavior().getAndSetRelease(h, v);
                });
    }

    /** {@return the witness of {@code form}, a {@code compareAndExchange} of a field that {@link #boxes} its numbers} */
    static @Nullable Object exchanged(VarHandle handle, Object receiver, Number expected, Number update, String form) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, ReferenceSlots.fieldOf(handle));
        return switch (form) {
            case "compareAndExchange" -> TelemetryRegistry.compareAndExchangeReferenceHandle(handle, receiver, expected, update);
            case "compareAndExchangeAcquire" -> TelemetryRegistry.compareAndExchangeAcquireReferenceHandle(handle, receiver, expected, update);
            default -> TelemetryRegistry.compareAndExchangeReleaseReferenceHandle(handle, receiver, expected, update);
        };
    }

    /**
     * {@return what {@code form}, a {@code getAnd...}, answers for a field that is neither an {@code int} nor a
     * {@code long}}
     *
     * @param written the call as the program wrote it
     */
    static @Nullable Object updated(VarHandle handle, Object receiver, Number operand, String form, AsWritten written) {
        if (form.startsWith("getAndSet") && boxes(handle, operand.getClass())) {
            return replaced(handle, receiver, operand, form);
        }
        ControlledSchedule.point();
        return made(form, written);
    }

    /** As {@link #updated}, for a {@code compareAndExchange}. */
    static @Nullable Object exchanged(VarHandle handle, Object receiver, Number expected, Number update, String form, AsWritten written) {
        if (boxes(handle, expected.getClass())) {
            return exchanged(handle, receiver, expected, update, form);
        }
        ControlledSchedule.point();
        return made(form, written);
    }

    /** A call through a handle, made by its name. */
    @FunctionalInterface
    interface AsWritten {
        @Nullable Object make(String form) throws Throwable;
    }

    private static @Nullable Object made(String form, AsWritten written) {
        try {
            return written.make(form.endsWith("Unrelated") ? form.substring(0, form.length() - "Unrelated".length()) : form);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable e) { // NOPMD - what a handle does throws nothing checked
            throw new UndeclaredThrowableException(e);
        }
    }

    /**
     * {@return what calls {@code form} as a call site does that passes {@code operands} numbers of {@code type} and
     * takes an {@code answer}}
     */
    static MethodHandle caller(String form, Class<?> answer, Class<?> type, int operands) {
        return MethodHandles.varHandleInvoker(VarHandle.AccessMode.valueFromMethodName(form),
                MethodType.methodType(answer, Object.class).appendParameterTypes(Collections.nCopies(operands, type)));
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
}
