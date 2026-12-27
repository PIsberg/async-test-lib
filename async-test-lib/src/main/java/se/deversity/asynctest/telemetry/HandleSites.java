package se.deversity.asynctest.telemetry;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.AgentConcurrencyUtilHooks;
import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.telemetry.NumberSwaps.NumberIn;

import java.lang.invoke.CallSite;
import java.lang.invoke.ConstantCallSite;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.lang.invoke.VarHandle.AccessMode;
import java.lang.invoke.WrongMethodTypeException;
import java.lang.reflect.UndeclaredThrowableException;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Links the {@code VarHandle} calls that give or ask for a number or a flag, of any primitive type or boxed (#1317).
 *
 * <p>Such a call says nothing of what the handle reaches: a program may ignore its answer, take it as an
 * {@code Object}, or give an {@code int} to a {@code long} field. A hook for each type, place and form would be some
 * hundreds, and could not tell a call the JDK refuses from one it converts. So the agent makes the call an
 * {@code invokedynamic} of the same name and stack, and what that runs is put together here, once for each call site,
 * and asks the handle when it is called:
 * <ul>
 *   <li>an instance field that holds an {@code int} or a {@code long}: the hook of {@link TelemetryRegistry} for it,
 *       which knows of spin locks and lost updates too;</li>
 *   <li>a slot that holds objects, a box of the number among them: the hook for a reference there, since the JDK stores
 *       and compares the box;</li>
 *   <li>any other slot: the call as the program wrote it, with what the happens-before model has to be told before and
 *       after it. Values are told as the {@code long} a direct access to the same field is known by, so nothing is
 *       boxed, and a store through a handle meets a read of the field itself.</li>
 * </ul>
 * Each of these is converted to the types of the call as {@code MethodHandle.asType} does, which is how the JDK converts
 * them, and where that is impossible the call stays as it was written, and throws what it throws.
 *
 * <p>A form that computes what it stores is made as a compare-and-set loop, and a swap reads before it swaps, as the
 * hooks for an {@code int} field do ({@link PublishingUpdates}, {@link NumberSwaps}). Both need a slot they can read
 * and compare as they swap it, so they are made only on one that is known.
 */
final class HandleSites {

    private static final MethodHandles.Lookup HERE = MethodHandles.lookup();

    private static final String UNRELATED = "Unrelated";

    private HandleSites() {
    }

    /**
     * {@return what to call for {@code name}, called with {@code type}, the handle first}
     *
     * @param caller the class that makes the call
     * @param name   the method of {@code VarHandle}, with the end of the hook's name for an addition that no read before
     *               it decides ({@code TelemetryRegistry.getAndAddIntUnrelated})
     */
    static CallSite link(MethodHandles.Lookup caller, String name, MethodType type) {
        String twin = name.endsWith(UNRELATED) ? UNRELATED : "";
        AccessMode mode = AccessMode.valueFromMethodName(name.substring(0, name.length() - twin.length()));
        MethodHandle asWritten = MethodHandles.varHandleInvoker(mode, type.dropParameterTypes(0, 1));
        MethodHandle linked;
        try {
            linked = new Linking(mode, twin, type, asWritten, caller.lookupClass().getClassLoader()).linked();
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) { // NOPMD - the program's call must still be made
            linked = asWritten;
        }
        return new ConstantCallSite(linked);
    }

    /** What a call reaches, by how many coordinates it passes with the handle. */
    enum Place {
        STATIC, FIELD, ELEMENT;

        static Place at(int coordinates) {
            return switch (coordinates) {
                case 0 -> STATIC;
                case 1 -> FIELD;
                case 2 -> ELEMENT;
                default -> throw new IllegalArgumentException(coordinates + " coordinates");
            };
        }

        /** Takes the coordinates such a call does not pass out of {@code step}, which has a receiver and an index at {@code at}. */
        MethodHandle narrowed(MethodHandle step, int at) {
            return switch (this) {
                case STATIC -> MethodHandles.insertArguments(step, at, null, -1);
                case FIELD -> MethodHandles.insertArguments(step, at + 1, -1);
                case ELEMENT -> step;
            };
        }

        /** The other way: has {@code call} take a receiver and an index after the handle, whatever it does with them. */
        MethodHandle widened(MethodHandle call) {
            return switch (this) {
                case STATIC -> MethodHandles.dropArguments(call, 1, Object.class, int.class);
                case FIELD -> MethodHandles.dropArguments(call.asType(call.type().changeParameterType(1, Object.class)), 2, int.class);
                case ELEMENT -> call.asType(call.type().changeParameterType(1, Object.class));
            };
        }
    }

    /**
     * What a call site reaches, as far as it says so.
     *
     * @param loader finds the class of a static field by the name its handle gives
     * @param mode   what the call does there
     * @param call   the types of the call, less the handle
     */
    record Site(Place place, @Nullable ClassLoader loader, AccessMode mode, MethodType call) {

        /** {@return whether {@code handle} makes the call} One of exact behaviour wants these very types, and refuses any other. */
        boolean takes(VarHandle handle) {
            return !handle.hasInvokeExactBehavior() || handle.accessModeType(mode).equals(call);
        }

        /** {@return whose clock the slot is on, or {@code null} for a slot that is not known} */
        @Nullable Object owner(VarHandle handle, @Nullable Object receiver) {
            if (place != Place.STATIC) {
                return receiver;
            }
            ReferenceSlots.StaticField field = ReferenceSlots.staticFieldOf(handle, loader);
            return field == null ? null : field.owner();
        }

        /** {@return whether a drain loop or a countdown may keep its number in a field that holds {@code held}} An array's element is taken for none. */
        boolean mayCount(Class<?> held) {
            return place != Place.ELEMENT && (held == int.class || held == long.class);
        }

        /** {@return what {@link NumberSwaps} takes the slot for} */
        NumberIn kind(VarHandle handle) {
            return mayCount(handle.varType()) ? NumberIn.HANDLED_FIELD : NumberIn.ATOMIC;
        }

        /** {@return the slot's name there, or {@code null}} */
        @Nullable String field(VarHandle handle, @Nullable Object receiver, int index) {
            return switch (place) {
                case FIELD -> receiver == null ? null : SpinLocks.fieldOf(handle);
                case STATIC -> {
                    ReferenceSlots.StaticField field = ReferenceSlots.staticFieldOf(handle, loader);
                    yield field == null ? null : field.name();
                }
                case ELEMENT -> receiver != null && receiver.getClass().getComponentType() == handle.varType()
                        && ReferenceSlots.isDirect(handle) ? ReferenceSlots.element(index) : null;
            };
        }
    }

    // What a linked call is made of. Linking finds each by its name, so none of them is private: nothing in the source
    // calls them.

    /** A scheduling point, as every hook for an atomic access is. */
    static void point() {
        ControlledSchedule.point();
    }

    /** Orders the thread after the store of what a read through {@code handle} just answered. */
    static void loaded(Site site, long value, VarHandle handle, @Nullable Object receiver, int index) {
        acquire(site, handle, receiver, index, bitsIn(handle.varType(), value));
    }

    /** {@link #loaded(Site, long, VarHandle, Object, int)} where the program asks for a {@code float} or a {@code double}. */
    static void loaded(Site site, double value, VarHandle handle, @Nullable Object receiver, int index) {
        acquire(site, handle, receiver, index, bitsIn(handle.varType(), value));
    }

    private static void acquire(Site site, VarHandle handle, @Nullable Object receiver, int index, long bits) {
        String field = handle.varType().isPrimitive() ? site.field(handle, receiver, index) : null;
        if (field != null) {
            HappensBefore.acquireVolatile(site.owner(handle, receiver), field, bits);
        }
    }

    /** An acquiring weak swap read what it expected if it won. If it did not, that may have been for no reason. */
    static void loadedIfWon(Site site, boolean won, VarHandle handle, @Nullable Object receiver, int index, long expected) {
        if (won) {
            loaded(site, expected, handle, receiver, index);
        }
    }

    /** {@link #loadedIfWon(Site, boolean, VarHandle, Object, int, long)} for a {@code float} or a {@code double}. */
    static void loadedIfWon(Site site, boolean won, VarHandle handle, @Nullable Object receiver, int index, double expected) {
        if (won) {
            loaded(site, expected, handle, receiver, index);
        }
    }

    /** Publishes what the thread did so far to whoever reads {@code value}, which is about to be stored. */
    static void stored(Site site, @Nullable VarHandle handle, @Nullable Object receiver, int index, long value) {
        if (handle != null && isStoring(site, handle)) {
            release(site, handle, receiver, index, bitsIn(handle.varType(), value));
        }
    }

    /** {@link #stored(Site, VarHandle, Object, int, long)} for a {@code float} or a {@code double}. */
    static void stored(Site site, @Nullable VarHandle handle, @Nullable Object receiver, int index, double value) {
        if (handle != null && isStoring(site, handle)) {
            release(site, handle, receiver, index, bitsIn(handle.varType(), value));
        }
    }

    /** {@return whether the call will not throw for what {@code handle} is} One that throws has stored nothing to be found. */
    private static boolean isStoring(Site site, VarHandle handle) {
        return site.takes(handle) && handle.isAccessModeSupported(site.mode());
    }

    /** {@return whether a box holds something} The call throws for one that does not, unless the slot holds objects. */
    static boolean isThere(@Nullable Object box) {
        return box != null;
    }

    private static void release(Site site, VarHandle handle, @Nullable Object receiver, int index, long bits) {
        String field = handle.varType().isPrimitive() ? site.field(handle, receiver, index) : null;
        if (field != null) {
            HappensBefore.releaseVolatile(site.owner(handle, receiver), field, bits);
        }
    }

    /** {@return what a slot of type {@code held} is known by once it holds {@code value}} */
    static long bitsIn(Class<?> held, long value) {
        return held == double.class ? Double.doubleToRawLongBits((double) value) : held == float.class ? Float.floatToRawIntBits((float) value) : value;
    }

    private static long bitsIn(Class<?> held, double value) {
        return held == double.class ? Double.doubleToRawLongBits(value) : held == float.class ? Float.floatToRawIntBits((float) value) : (long) value;
    }

    /** {@return whether the slot is known and holds {@code held}, so that a read of it tells what a swap would compare} */
    static boolean isKnown(Site site, Class<?> held, @Nullable VarHandle handle, @Nullable Object receiver, int index) {
        return handle != null && handle.varType() == held && site.takes(handle) && ReferenceSwaps.isSwappable(handle)
                && site.field(handle, receiver, index) != null;
    }

    /** {@return whether the slot holds one of {@code held}, and the handle takes what the call gives and asks for} */
    static boolean holds(Site site, Set<Class<?>> held, @Nullable VarHandle handle) {
        return handle != null && held.contains(handle.varType()) && site.takes(handle);
    }

    /** Tells of the access to a field that holds a box what the hooks for an {@code int} field tell of theirs (#1961). */
    static void noted(AccessMode mode, VarHandle handle, Object receiver) {
        String field = ReferenceSlots.fieldOf(handle);
        switch (mode) {
            case GET_VOLATILE, GET_ACQUIRE -> AgentConcurrencyUtilHooks.updaterRead(receiver, field);
            case SET, SET_OPAQUE, SET_VOLATILE, SET_RELEASE -> AgentConcurrencyUtilHooks.updaterStored(receiver, field);
            default -> AgentConcurrencyUtilHooks.updaterSwapped(receiver, field);
        }
    }

    /** A one-sided {@code getAndSet} of a field that holds a box. The one of both sides is a hook of its own. */
    static @Nullable Object replaced(boolean reads, VarHandle handle, Object receiver, @Nullable Object value) {
        ControlledSchedule.point();
        return ReferenceSwaps.replace(receiver, handle, 0, ReferenceSlots.fieldOf(handle),
                AgentConcurrencyUtilHooks.abaSlot(receiver, handle), value, reads, !reads,
                reads ? (h, s, i, v) -> TelemetryRegistry.asHandle(s).withInvokeBehavior().getAndSetAcquire(h, v)
                        : (h, s, i, v) -> TelemetryRegistry.asHandle(s).withInvokeBehavior().getAndSetRelease(h, v));
    }

    /** Makes a compare-and-set of a known slot, all values by their bits. */
    static boolean swapped(Site site, boolean reads, MethodHandle read, MethodHandle swap, VarHandle handle,
                                   @Nullable Object receiver, int index, long expected, long update) {
        return NumberSwaps.swapValue(site.kind(handle), site.owner(handle, receiver), site.field(handle, receiver, index),
                expected, update, reads, () -> held(read, handle, receiver, index), () -> won(swap, handle, receiver, index, expected, update));
    }

    /** {@link #swapped} for a compare-and-exchange. */
    static long exchanged(Site site, boolean reads, MethodHandle read, MethodHandle exchange, VarHandle handle,
                                  @Nullable Object receiver, int index, long expected, long update) {
        return NumberSwaps.exchangeValue(site.kind(handle), site.owner(handle, receiver), site.field(handle, receiver, index),
                expected, update, reads, () -> held(read, handle, receiver, index), () -> {
                    try {
                        return (long) exchange.invokeExact(handle, receiver, index, expected, update);
                    } catch (Throwable e) { // NOPMD - rethrown as it is
                        throw thrown(e);
                    }
                });
    }

    /**
     * Makes a {@code getAnd...} that computes what it stores, as {@link PublishingUpdates#handleUpdatePublishing} does an
     * {@code int} field's: what it returns orders its thread after nobody, but for a raise from zero and the end of a countdown.
     */
    static long updated(Site site, Class<?> held, Update update, MethodHandle read, MethodHandle swap, VarHandle handle,
                                @Nullable Object receiver, int index, long operand) {
        Object owner = site.owner(handle, receiver);
        String field = site.field(handle, receiver, index);
        boolean mayCount = site.mayCount(held);
        PublishingUpdates.Sides sides = Update.reads(site.mode()) ? PublishingUpdates.Sides.BOTH : PublishingUpdates.Sides.RELEASE;
        for (;;) {
            long seen = held(read, handle, receiver, index);
            long next = update.of(held, seen, operand);
            if (field == null) {
                if (won(swap, handle, receiver, index, seen, next)) {
                    return seen;
                }
                continue;
            }
            if (mayCount) {
                PublishingUpdates.handleAboutToUpdate(owner, field, seen, next, sides);
            } else {
                HappensBefore.releaseAttempted(owner, field, seen, next);
                PublishingUpdates.keepLast(owner, field, next);
            }
            if (won(swap, handle, receiver, index, seen, next)) {
                if (mayCount) {
                    PublishingUpdates.handleUpdated(owner, field, seen, next, sides);
                }
                return seen;
            }
            HappensBefore.withdrawVolatile(owner, field);
        }
    }

    private static long held(MethodHandle read, VarHandle handle, @Nullable Object receiver, int index) {
        try {
            return (long) read.invokeExact(handle, receiver, index);
        } catch (Throwable e) { // NOPMD - rethrown as it is
            throw thrown(e);
        }
    }

    private static boolean won(MethodHandle swap, VarHandle handle, @Nullable Object receiver, int index, long expected, long update) {
        try {
            return (boolean) swap.invokeExact(handle, receiver, index, expected, update);
        } catch (Throwable e) { // NOPMD - rethrown as it is
            throw thrown(e);
        }
    }

    /** Throws what a call through a handle threw. {@return never} */
    private static RuntimeException thrown(Throwable failure) {
        if (failure instanceof RuntimeException unchecked) {
            throw unchecked;
        }
        if (failure instanceof Error error) {
            throw error;
        }
        return new UndeclaredThrowableException(failure); // a handle's calls throw nothing checked
    }

    /** What a {@code getAnd...} makes of two numbers, both by their bits. */
    enum Update {
        ADD, BITWISE_OR, BITWISE_AND, BITWISE_XOR;

        /** {@return whether an update of that mode reads as a {@code get} does} */
        static boolean reads(AccessMode mode) {
            return switch (mode) {
                case GET_AND_ADD_RELEASE, GET_AND_BITWISE_OR_RELEASE, GET_AND_BITWISE_AND_RELEASE, GET_AND_BITWISE_XOR_RELEASE -> false;
                default -> true;
            };
        }

        static Update by(AccessMode mode) {
            return switch (mode) {
                case GET_AND_ADD, GET_AND_ADD_RELEASE -> ADD;
                case GET_AND_BITWISE_OR, GET_AND_BITWISE_OR_RELEASE -> BITWISE_OR;
                case GET_AND_BITWISE_AND, GET_AND_BITWISE_AND_RELEASE -> BITWISE_AND;
                case GET_AND_BITWISE_XOR, GET_AND_BITWISE_XOR_RELEASE -> BITWISE_XOR;
                default -> throw new IllegalArgumentException(mode.toString());
            };
        }

        long of(Class<?> held, long seen, long operand) {
            return switch (this) {
                case ADD -> sum(held, seen, operand);
                case BITWISE_OR -> seen | operand;
                case BITWISE_AND -> seen & operand;
                case BITWISE_XOR -> seen ^ operand;
            };
        }

        private static long sum(Class<?> held, long seen, long operand) {
            if (held == double.class) {
                return Double.doubleToRawLongBits(Double.longBitsToDouble(seen) + Double.longBitsToDouble(operand));
            }
            if (held == float.class) {
                return Float.floatToRawIntBits(Float.intBitsToFloat((int) seen) + Float.intBitsToFloat((int) operand));
            }
            long sum = seen + operand;
            return held == int.class ? (int) sum : held == short.class ? (short) sum : held == byte.class ? (byte) sum
                    : held == char.class ? (char) sum : sum;
        }
    }

    /** Puts one call site together. Every step of it takes the handle first, and then what the call says of where. */
    private static final class Linking {

        private final AccessMode mode;
        private final String twin;
        private final MethodType type;
        private final MethodHandle asWritten;
        private final Site site;
        private final Place place;
        /** The handle and the coordinates. */
        private final List<Class<?>> where;
        /** How many numbers the call gives. */
        private final int operands;
        /** The types of those, or of the one it asks for, as the call has them: perhaps boxed, or {@code Void} for a {@code null}. */
        private final List<Class<?>> written;

        Linking(AccessMode mode, String twin, MethodType type, MethodHandle asWritten, @Nullable ClassLoader loader) {
            this.mode = mode;
            this.twin = twin;
            this.type = type;
            this.asWritten = asWritten;
            String name = mode.methodName();
            this.operands = name.contains("ompareAnd") ? 2 : name.startsWith("getAnd") || name.startsWith("set") ? 1 : 0;
            this.where = type.parameterList().subList(0, type.parameterCount() - operands);
            this.place = Place.at(where.size() - 1);
            this.site = new Site(place, loader, mode, type.dropParameterTypes(0, 1));
            this.written = operands == 0 ? List.of(type.returnType()) : type.parameterList().subList(where.size(), type.parameterCount());
        }

        MethodHandle linked() throws ReflectiveOperationException {
            MethodHandle followed = switch (mode) {
                case GET_VOLATILE, GET_ACQUIRE -> thenLoaded(asWritten, type.returnType());
                case SET_VOLATILE, SET_RELEASE -> storedFirst(asWritten, type.lastParameterType());
                case WEAK_COMPARE_AND_SET_ACQUIRE -> thenLoadedIfWon();
                // These publish nothing, and what an update finds orders its thread after nobody.
                case SET, SET_OPAQUE, WEAK_COMPARE_AND_SET_PLAIN, GET_AND_ADD_ACQUIRE, GET_AND_BITWISE_OR_ACQUIRE,
                     GET_AND_BITWISE_AND_ACQUIRE, GET_AND_BITWISE_XOR_ACQUIRE -> asWritten;
                default -> {
                    MethodHandle onOthers = asWritten;
                    for (Class<?> held : widened()) {
                        onOthers = on(held, onOthers);
                    }
                    yield onOthers;
                }
            };
            followed = pointThen(followed);
            MethodHandle onNumbers = place == Place.FIELD ? hookedOr(int.class, hookedOr(long.class, followed)) : followed;
            return unlessNull(1, where.size(), boxedOr(unlessNull(where.size(), type.parameterCount(), onNumbers)));
        }

        private static MethodHandle pointThen(MethodHandle call) throws ReflectiveOperationException {
            return MethodHandles.foldArguments(call, step("point", MethodType.methodType(void.class)));
        }

        /**
         * {@code followed}, and with a {@code null} among those arguments the call as it was written: it throws, and which
         * of several complaints the JDK has comes first is up to the JDK. A slot that holds objects may take one for a number.
         */
        private MethodHandle unlessNull(int from, int to, MethodHandle followed) throws ReflectiveOperationException {
            MethodHandle guarded = followed;
            for (int i = from; i < to; i++) {
                if (!type.parameterType(i).isPrimitive()) {
                    MethodHandle test = step("isThere", MethodType.methodType(boolean.class, Object.class))
                            .asType(MethodType.methodType(boolean.class, type.parameterType(i)));
                    guarded = MethodHandles.guardWithTest(MethodHandles.dropArguments(test, 0, type.parameterList().subList(0, i)), guarded,
                            pointThen(asWritten));
                }
            }
            return guarded;
        }

        /** What a slot may hold that takes the call's numbers, the narrowest last, less what has hooks of its own. */
        private List<Class<?>> widened() {
            return Stream.<Class<?>>of(boolean.class, double.class, float.class, long.class, int.class, char.class, short.class, byte.class)
                    .filter(held -> converts(held) && (place != Place.FIELD || (held != int.class && held != long.class))).toList();
        }

        /** {@code call}, and then what it answered. */
        private MethodHandle thenLoaded(MethodHandle call, Class<?> answer) throws ReflectiveOperationException {
            MethodHandle tell = MethodHandles.insertArguments(step("loaded", steps(void.class).insertParameterTypes(0, Site.class, told(answer))), 0, site);
            return after(call, place.narrowed(tell, 2), MethodType.methodType(void.class, answer)
                    .appendParameterTypes(call.type().parameterList().subList(0, where.size())));
        }

        /** An acquiring weak swap, which stores without publishing. */
        private MethodHandle thenLoadedIfWon() throws ReflectiveOperationException {
            Class<?> expected = written.get(0);
            if (expected == Void.class) {
                return asWritten; // no number is null
            }
            MethodHandle tell = MethodHandles.insertArguments(step("loadedIfWon", steps(void.class, told(expected))
                    .insertParameterTypes(0, Site.class, boolean.class)), 0, site);
            return after(asWritten, place.narrowed(tell, 2), MethodType.methodType(void.class, boolean.class).appendParameterTypes(where).appendParameterTypes(expected));
        }

        private static MethodHandle after(MethodHandle call, MethodHandle tell, MethodType told) {
            MethodHandle answered = MethodHandles.dropArguments(MethodHandles.identity(call.type().returnType()), 1, call.type().parameterList());
            return MethodHandles.foldArguments(MethodHandles.foldArguments(answered, MethodHandles.explicitCastArguments(tell, told)), call);
        }

        /** What {@code call} is given last, and then the call. */
        private MethodHandle storedFirst(MethodHandle call, Class<?> stored) throws ReflectiveOperationException {
            MethodHandle tell = MethodHandles.insertArguments(step("stored", steps(void.class, told(stored)).insertParameterTypes(0, Site.class)), 0, site);
            return MethodHandles.foldArguments(call, MethodHandles.explicitCastArguments(place.narrowed(tell, 1), call.type().changeReturnType(void.class)));
        }

        /** The call as it is followed on a slot that holds {@code held}, and {@code otherwise} on any other. */
        private MethodHandle on(Class<?> held, MethodHandle otherwise) throws ReflectiveOperationException {
            MethodHandle followed;
            try {
                followed = followed(held).asType(type);
            } catch (WrongMethodTypeException e) {
                return otherwise; // no slot of that type answers what the program asks for
            }
            MethodHandle test = MethodHandles.insertArguments(step("isKnown", steps(boolean.class).insertParameterTypes(0, Site.class, Class.class)), 0, site, held);
            return MethodHandles.guardWithTest(place.narrowed(test, 1).asType(MethodType.methodType(boolean.class, where)), followed, otherwise);
        }

        private MethodHandle followed(Class<?> held) throws ReflectiveOperationException {
            return switch (mode) {
                case GET_AND_SET -> thenLoaded(storedFirst(calling(mode, held, held, 1), held), held);
                case GET_AND_SET_RELEASE -> storedFirst(calling(mode, held, held, 1), held);
                case GET_AND_SET_ACQUIRE -> thenLoaded(calling(mode, held, held, 1), held);
                case COMPARE_AND_EXCHANGE_ACQUIRE -> thenLoaded(calling(mode, held, held, 2), held);
                case COMPARE_AND_EXCHANGE, COMPARE_AND_EXCHANGE_RELEASE -> MethodHandles.filterReturnValue(byBits(MethodHandles.insertArguments(
                        step("exchanged", steps(long.class, long.class, long.class).insertParameterTypes(0, Site.class, boolean.class, MethodHandle.class, MethodHandle.class)),
                        0, site, mode == AccessMode.COMPARE_AND_EXCHANGE, reading(held),
                        MethodHandles.filterReturnValue(onBits(calling(mode, held, held, 2), held), toBits(held))), held), fromBits(held));
                case COMPARE_AND_SET, WEAK_COMPARE_AND_SET, WEAK_COMPARE_AND_SET_RELEASE -> byBits(MethodHandles.insertArguments(
                        step("swapped", steps(boolean.class, long.class, long.class).insertParameterTypes(0, Site.class, boolean.class, MethodHandle.class, MethodHandle.class)),
                        0, site, mode != AccessMode.WEAK_COMPARE_AND_SET_RELEASE, reading(held), onBits(calling(mode, boolean.class, held, 2), held)), held);
                case GET_AND_ADD, GET_AND_ADD_RELEASE, GET_AND_BITWISE_OR, GET_AND_BITWISE_OR_RELEASE, GET_AND_BITWISE_AND,
                     GET_AND_BITWISE_AND_RELEASE, GET_AND_BITWISE_XOR, GET_AND_BITWISE_XOR_RELEASE -> {
                    if (!isUpdatable(held)) {
                        yield calling(mode, held, held, 1); // which throws
                    }
                    yield MethodHandles.filterReturnValue(byBits(MethodHandles.insertArguments(
                            step("updated", steps(long.class, long.class).insertParameterTypes(0, Site.class, Class.class, Update.class, MethodHandle.class, MethodHandle.class)),
                            0, site, held, Update.by(mode), reading(held), onBits(calling(AccessMode.COMPARE_AND_SET, boolean.class, held, 2), held)), held), fromBits(held));
                }
                default -> throw new IllegalArgumentException(mode.toString());
            };
        }

        /** Whether the JDK has the update for a slot of that type: no sum of flags, and no bits of a {@code double}. */
        private boolean isUpdatable(Class<?> held) {
            boolean adds = Update.by(mode) == Update.ADD;
            return adds ? held != boolean.class : held != float.class && held != double.class;
        }

        /** {@return a volatile read, by its bits, and with a receiver and an index in any case} */
        private MethodHandle reading(Class<?> held) {
            return MethodHandles.filterReturnValue(place.widened(calling(AccessMode.GET_VOLATILE, held, held, 0)), toBits(held));
        }

        /** Has {@code call} take its numbers as bits, and a receiver and an index in any case. */
        private MethodHandle onBits(MethodHandle call, Class<?> held) {
            MethodHandle bits = place.widened(call);
            for (int i = 3; i < bits.type().parameterCount(); i++) {
                bits = MethodHandles.filterArguments(bits, i, fromBits(held));
            }
            return bits;
        }

        /** The other way: has {@code steps}, which goes by bits, take numbers, and only the coordinates the call passes. */
        private MethodHandle byBits(MethodHandle steps, Class<?> held) {
            MethodHandle numbers = steps;
            for (int i = 3; i < numbers.type().parameterCount(); i++) {
                numbers = MethodHandles.filterArguments(numbers, i, toBits(held));
            }
            return place.narrowed(numbers, 1);
        }

        /** A call of the types the steps here use, which a handle of exact behaviour that {@link Site#takes} the program's makes too. */
        private MethodHandle calling(AccessMode which, Class<?> answer, Class<?> held, int numbers) {
            MethodType coordinates = MethodType.methodType(answer, where.subList(1, where.size()));
            return MethodHandles.filterArguments(MethodHandles.varHandleInvoker(which,
                    (place == Place.ELEMENT ? coordinates.changeParameterType(1, int.class) : coordinates)
                            .appendParameterTypes(Collections.nCopies(numbers, held))), 0, LENIENT);
        }

        /** The hook for a field that holds {@code held} on one that does, and {@code otherwise} on any other. */
        private MethodHandle hookedOr(Class<?> held, MethodHandle otherwise) throws ReflectiveOperationException {
            MethodType erased = MethodType.methodType(answerOf(held), VarHandle.class, Object.class)
                    .appendParameterTypes(Collections.nCopies(operands, held));
            MethodHandle hook = HERE.findStatic(TelemetryRegistry.class, mode.methodName() + (held == int.class ? "Int" : "Long") + twin, erased);
            return onlyIf(Set.of(held), hook, otherwise);
        }

        /** The hook for a slot that holds objects on one that does, a box of the number among them, and else {@code otherwise}. */
        private MethodHandle boxedOr(MethodHandle otherwise) throws ReflectiveOperationException {
            MethodHandle hook;
            if (place == Place.FIELD && (mode == AccessMode.GET_AND_SET_ACQUIRE || mode == AccessMode.GET_AND_SET_RELEASE)) {
                hook = MethodHandles.insertArguments(step("replaced", MethodType.methodType(Object.class, boolean.class, VarHandle.class, Object.class, Object.class)),
                        0, mode == AccessMode.GET_AND_SET_ACQUIRE);
            } else {
                String name = mode.methodName() + switch (place) {
                    case STATIC -> "StaticReferenceHandle";
                    case FIELD -> "ReferenceHandle";
                    case ELEMENT -> "ArrayReferenceHandle";
                } + (mode == AccessMode.GET_AND_SET ? "Ignored" : ""); // a number that is taken out makes nobody its owner
                try {
                    hook = HERE.findStatic(TelemetryRegistry.class, name, MethodType.methodType(answerOf(Object.class), VarHandle.class)
                            .appendParameterTypes(List.<Class<?>>of(Object.class, int.class).subList(0, where.size() - 1))
                            .appendParameterTypes(Collections.nCopies(operands, Object.class)));
                } catch (NoSuchMethodException e) {
                    return otherwise; // no object is followed through that form
                }
            }
            if (place == Place.FIELD && (written.contains(int.class) || written.contains(long.class))) {
                hook = MethodHandles.foldArguments(hook, MethodHandles.insertArguments(
                        step("noted", MethodType.methodType(void.class, AccessMode.class, VarHandle.class, Object.class)), 0, mode));
            }
            Set<Class<?>> held = null;
            for (Class<?> number : written) {
                if (number != Void.class) { // what a null is written as, which any of them takes
                    Set<Class<?>> takes = supertypes(MethodType.methodType(number).wrap().returnType());
                    if (held == null) {
                        held = new HashSet<>(takes);
                    } else {
                        held.retainAll(takes);
                    }
                }
            }
            return held == null ? otherwise : onlyIf(held, hook, otherwise);
        }

        private static Set<Class<?>> supertypes(Class<?> type) {
            Set<Class<?>> all = new HashSet<>(Set.of(type));
            for (Class<?> parent : type.getInterfaces()) {
                all.addAll(supertypes(parent));
            }
            if (type.getSuperclass() != null) {
                all.addAll(supertypes(type.getSuperclass()));
            }
            return all;
        }

        /** {@code hook} on a slot that holds one of {@code held}, less those that do not take or answer what the call says. */
        private MethodHandle onlyIf(Set<Class<?>> held, MethodHandle hook, MethodHandle otherwise) throws ReflectiveOperationException {
            Set<Class<?>> suitable = held.stream().filter(this::converts).collect(Collectors.toUnmodifiableSet());
            return suitable.isEmpty() ? otherwise : MethodHandles.guardWithTest(MethodHandles.insertArguments(
                    step("holds", MethodType.methodType(boolean.class, Site.class, Set.class, VarHandle.class)), 0, site, suitable), hook.asType(type), otherwise);
        }

        private boolean converts(Class<?> held) {
            try {
                calling(mode, answerOf(held), held, operands).asType(type);
                return true;
            } catch (WrongMethodTypeException e) {
                return false;
            }
        }

        /** {@return what this form answers on a slot that holds {@code held}} */
        private Class<?> answerOf(Class<?> held) {
            String name = mode.methodName();
            return name.startsWith("set") ? void.class : name.startsWith("compareAndSet") || name.startsWith("weak") ? boolean.class : held;
        }

        /** {@return the type of a step that is told where, and then {@code numbers}} */
        private static MethodType steps(Class<?> answer, Class<?>... numbers) {
            return MethodType.methodType(answer, VarHandle.class, Object.class, int.class).appendParameterTypes(numbers);
        }

        private static MethodHandle step(String name, MethodType type) throws ReflectiveOperationException {
            return HERE.findStatic(HandleSites.class, name, type);
        }

        /** {@return the type the model is told a number as: any whole one or a flag, or any other} */
        private static Class<?> told(Class<?> number) {
            Class<?> primitive = MethodType.methodType(number).unwrap().returnType();
            return primitive == float.class || primitive == double.class ? double.class : long.class;
        }

        private static MethodHandle toBits(Class<?> held) {
            return held == double.class ? DOUBLE_TO_BITS : held == float.class ? FLOAT_TO_BITS
                    : MethodHandles.explicitCastArguments(MethodHandles.identity(long.class), MethodType.methodType(long.class, held));
        }

        private static MethodHandle fromBits(Class<?> held) {
            return held == double.class ? BITS_TO_DOUBLE : held == float.class ? BITS_TO_FLOAT
                    : MethodHandles.explicitCastArguments(MethodHandles.identity(long.class), MethodType.methodType(held, long.class));
        }

        private static final MethodHandle LENIENT = lenient();
        private static final MethodHandle DOUBLE_TO_BITS = bits(Double.class, "doubleToRawLongBits", MethodType.methodType(long.class, double.class));
        private static final MethodHandle BITS_TO_DOUBLE = bits(Double.class, "longBitsToDouble", MethodType.methodType(double.class, long.class));
        private static final MethodHandle FLOAT_TO_BITS = MethodHandles.explicitCastArguments(
                bits(Float.class, "floatToRawIntBits", MethodType.methodType(int.class, float.class)), MethodType.methodType(long.class, float.class));
        private static final MethodHandle BITS_TO_FLOAT = MethodHandles.explicitCastArguments(
                bits(Float.class, "intBitsToFloat", MethodType.methodType(float.class, int.class)), MethodType.methodType(float.class, long.class));

        private static MethodHandle lenient() {
            try {
                return HERE.findVirtual(VarHandle.class, "withInvokeBehavior", MethodType.methodType(VarHandle.class));
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }

        private static MethodHandle bits(Class<?> of, String name, MethodType type) {
            try {
                return HERE.findStatic(of, name, type);
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }
    }
}
