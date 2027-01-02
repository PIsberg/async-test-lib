package se.deversity.asynctest;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.lang.invoke.WrongMethodTypeException;
import java.lang.reflect.Array;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import se.deversity.asynctest.diagnostics.RaceConditionDetector;
import se.deversity.asynctest.telemetry.ControlledSchedule;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the agent links a {@code VarHandle} call to that no hook of its own stands for (#1317): for every primitive
 * type, in a field, a static field and an array element, it does what the JDK's call does and orders threads as its
 * name says.
 */
class HandleSitesTest {

    private static final MethodHandles.Lookup LOOKUP = MethodHandles.lookup();

    private static final List<Class<?>> PRIMITIVES = List.of(boolean.class, byte.class, short.class, char.class, int.class,
            long.class, float.class, double.class);

    private static final List<String> FORMS = Stream.of(VarHandle.AccessMode.values()).map(VarHandle.AccessMode::methodName)
            .filter(name -> !List.of("get", "getOpaque", "set", "setOpaque", "weakCompareAndSetPlain").contains(name)).toList();

    /** One field of each type a call can reach. */
    @SuppressWarnings("unused") // reached through handles alone
    static final class Holder {
        volatile boolean aBoolean;
        volatile byte aByte;
        volatile short aShort;
        volatile char aChar;
        volatile int anInt;
        volatile long aLong;
        volatile float aFloat;
        volatile double aDouble;
        volatile Boolean boxedBoolean;
        volatile Integer boxedInt;
        volatile Object any;
        volatile String text;
        final int fixed = Integer.parseInt("5");
        final byte fixedByte = Byte.parseByte("5");
        final double fixedDouble = Double.parseDouble("5");

        static volatile boolean sharedBoolean;
        static volatile byte sharedByte;
        static volatile short sharedShort;
        static volatile char sharedChar;
        static volatile int sharedInt;
        static volatile long sharedLong;
        static volatile float sharedFloat;
        static volatile double sharedDouble;
        static volatile Boolean sharedBoxedBoolean;
        static volatile Object sharedAny;
    }

    private enum Place { FIELD, STATIC, ELEMENT }

    /** Something a call can reach: a handle, and what the call passes with it to say where. */
    private record Slot(String what, Place place, VarHandle handle, List<Object> coordinates) {

        static Slot of(Place place, Class<?> type) {
            String name = type.getSimpleName();
            String capital = name.substring(0, 1).toUpperCase(java.util.Locale.ROOT) + name.substring(1);
            try {
                return switch (place) {
                    case FIELD -> new Slot(name + " field", place, LOOKUP.findVarHandle(Holder.class, (type == int.class ? "an" : "a") + capital, type), List.of(new Holder()));
                    case STATIC -> new Slot("static " + name, place, LOOKUP.findStaticVarHandle(Holder.class, "shared" + capital, type), List.of());
                    case ELEMENT -> new Slot(name + " element", place, MethodHandles.arrayElementVarHandle(type.arrayType()), List.of(Array.newInstance(type, 3), 1));
                };
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        }

        /** A number eight bytes into a buffer outside the heap, the only kind every JDK reaches atomically (#2296). */
        static Slot inBuffer(Class<?> type) {
            return new Slot(type.getSimpleName() + " in a buffer", Place.ELEMENT, MethodHandles.byteBufferViewVarHandle(type.arrayType(), ByteOrder.nativeOrder()),
                    List.of(ByteBuffer.allocateDirect(32), 8));
        }

        /** {@return whether the handle reaches numbers in something other than an array of them} */
        boolean isView() {
            return place == Place.ELEMENT && handle.coordinateTypes().get(0) != handle.varType().arrayType();
        }

        static Slot field(String name, Class<?> type) {
            try {
                return new Slot(name + " field", Place.FIELD, LOOKUP.findVarHandle(Holder.class, name, type), List.of(new Holder()));
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        }

        /** A volatile read or write as the JDK does it, which tells the model nothing. */
        @Nullable Object held() {
            VarHandle.AccessMode mode = handle.isAccessModeSupported(VarHandle.AccessMode.GET_VOLATILE) ? VarHandle.AccessMode.GET_VOLATILE
                    : VarHandle.AccessMode.GET;
            return invoked(MethodHandles.varHandleInvoker(mode, MethodType.methodType(Object.class, handle.coordinateTypes()))
                    .bindTo(handle.withInvokeBehavior()), coordinates);
        }

        void hold(@Nullable Object value) {
            List<Object> arguments = new ArrayList<>(coordinates);
            arguments.add(value);
            VarHandle.AccessMode mode = VarHandle.AccessMode.SET_VOLATILE;
            if (handle.isAccessModeSupported(mode)) {
                invoked(MethodHandles.varHandleInvoker(mode, MethodType.methodType(void.class, handle.coordinateTypes()).appendParameterTypes(handle.varType()))
                        .bindTo(handle.withInvokeBehavior()), arguments);
            }
        }
    }

    /** A call the program makes: which, on what kind of place, given numbers of a {@code type}, for an {@code answer}. */
    private record Site(String form, Place place, Class<?> type, Class<?> answer) {

        static List<Site> all(Place place, Class<?> type) {
            List<Site> sites = new ArrayList<>();
            for (String form : FORMS) {
                if (form.startsWith("set")) {
                    sites.add(new Site(form, place, type, void.class));
                } else if (form.startsWith("getVolatile") || form.equals("getAcquire")) {
                    sites.add(new Site(form, place, type, type));
                } else if (!form.startsWith("getAnd") && !form.startsWith("compareAndExchange")) {
                    sites.add(new Site(form, place, type, boolean.class));
                } else {
                    for (Class<?> answer : new LinkedHashSet<>(List.of(type, void.class, Object.class, long.class))) {
                        sites.add(new Site(form, place, type, answer));
                    }
                }
            }
            return sites;
        }

        boolean swaps() {
            return form.contains("ompareAnd");
        }

        boolean publishes() {
            return !form.equals("getVolatile") && !form.contains("Acquire");
        }

        boolean reads() {
            return !form.startsWith("set") && !form.contains("Release") && (!form.startsWith("getAnd") || form.startsWith("getAndSet"));
        }

        /** What javac writes into the class file, the handle first. */
        MethodType written(boolean coordinatesAsObjects) {
            List<Class<?>> parameters = new ArrayList<>(List.of(VarHandle.class));
            if (place != Place.STATIC) {
                parameters.add(coordinatesAsObjects ? Object.class : place == Place.FIELD ? Holder.class : type.arrayType());
            }
            if (place == Place.ELEMENT) {
                parameters.add(int.class);
            }
            parameters.addAll(Collections.nCopies(swaps() ? 2 : form.startsWith("getAnd") || form.startsWith("set") ? 1 : 0, type));
            return MethodType.methodType(answer, parameters);
        }

        MethodHandle plain() {
            return MethodHandles.varHandleInvoker(VarHandle.AccessMode.valueFromMethodName(form), written(true).dropParameterTypes(0, 1));
        }

        MethodHandle woven(boolean coordinatesAsObjects) {
            return TelemetryRegistry.handleCall(LOOKUP, form, written(coordinatesAsObjects)).getTarget();
        }

        List<Object> arguments(VarHandle handle, List<Object> coordinates, int expected, int update) {
            List<Object> arguments = new ArrayList<>(Collections.singletonList(handle));
            arguments.addAll(coordinates);
            if (swaps()) {
                arguments.add(number(type, expected));
            }
            if (swaps() || form.startsWith("getAnd") || form.startsWith("set")) {
                arguments.add(number(type, update));
            }
            return arguments;
        }

        @Override
        public String toString() {
            return form + " given " + type + " for " + answer.getSimpleName();
        }
    }

    /** {@code number} as the type holds it; of a {@code boolean} 5 is false and every other number true. */
    private static Object number(Class<?> type, int number) {
        return switch (type.getSimpleName()) {
            case "boolean", "Boolean" -> number != 5;
            case "byte" -> (byte) number;
            case "short" -> (short) number;
            case "char" -> (char) number;
            case "long" -> (long) number;
            case "float" -> (float) number;
            case "double" -> (double) number;
            case "String" -> "5";
            default -> number;
        };
    }

    @BeforeEach
    void drainTelemetry() {
        TelemetryRegistry.start();
    }

    @AfterEach
    void stopTheDrain() {
        TelemetryRegistry.stop();
        threads.forEach(ExecutorService::shutdown);
    }

    /** The two that {@link #reported} works on: thousands of calls are tried, and a thread for each took a minute. */
    private final List<ExecutorService> threads = List.of(Executors.newSingleThreadExecutor(), Executors.newSingleThreadExecutor());

    @Test
    @DisplayName("every call does what the JDK's does, whatever it is given and whatever it reaches")
    void everyCallDoesWhatTheJdksDoes() {
        List<String> differ = new ArrayList<>();
        int compared = 0;
        int answered = 0;
        for (Place place : Place.values()) {
            List<Slot> slots = slots(place);
            for (Class<?> type : PRIMITIVES) {
                for (Site site : Site.all(place, type)) {
                    MethodHandle plain = site.plain();
                    MethodHandle woven = site.woven(true);
                    for (Slot slot : slots) {
                        for (List<Object> coordinates : coordinates(slot)) {
                            for (int expected : site.swaps() ? new int[] {5, 8} : new int[] {5}) {
                                String jdk = effectOf(plain, site, slot, coordinates, expected);
                                String linked = effectOf(woven, site, slot, coordinates, expected);
                                compared++;
                                answered += jdk.contains("Exception") ? 0 : 1;
                                if (!jdk.equals(linked)) {
                                    differ.add(site + ", " + slot.what() + " at " + where(coordinates) + ", expecting " + expected + ": " + jdk + " but " + linked);
                                }
                            }
                        }
                    }
                }
            }
        }
        assertTrue(compared > 50_000 && answered > 5_000, "only " + compared + " calls, " + answered + " that the JDK answers");
        assertEquals("", differ.stream().limit(20).collect(Collectors.joining("\n")), differ.size() + " differ");
    }

    /** What a call may be given, and {@code Void} for a {@code null}. */
    private static final List<Class<?>> OPERANDS = List.of(boolean.class, byte.class, char.class, int.class, long.class, double.class,
            Integer.class, Long.class, Void.class);

    @Test
    @DisplayName("a call given a null, numbers of two types or an index that is widened does what the JDK's does")
    void anOddCallDoesWhatTheJdksDoes() {
        Set<String> differ = new TreeSet<>();
        int answered = 0;
        for (Place place : Place.values()) {
            List<Slot> slots = slots(place);
            for (String form : List.of("setRelease", "getAndSet", "getAndSetRelease", "getAndAdd", "getAndBitwiseOr", "compareAndSet",
                    "weakCompareAndSetAcquire", "weakCompareAndSetRelease", "compareAndExchange")) {
                for (Class<?> index : place == Place.ELEMENT ? List.<Class<?>>of(int.class, char.class, Integer.class) : List.<Class<?>>of(int.class)) {
                    for (List<Class<?>> operands : operandsOf(form, index == int.class ? OPERANDS : List.of(int.class, Integer.class))) {
                        MethodType type = MethodType.methodType(form.startsWith("set") ? void.class : form.contains("AndSet") && form.contains("ompare")
                                ? boolean.class : Object.class, List.of(Object.class, index).subList(0, place.ordinal() == 1 ? 0 : place == Place.FIELD ? 1 : 2))
                                .appendParameterTypes(operands);
                        MethodHandle plain = MethodHandles.varHandleInvoker(VarHandle.AccessMode.valueFromMethodName(form), type);
                        MethodHandle woven = TelemetryRegistry.handleCall(LOOKUP, form, type.insertParameterTypes(0, VarHandle.class)).getTarget();
                        for (Slot slot : slots) {
                            for (List<Object> coordinates : coordinates(slot)) {
                                for (boolean nulls : new boolean[] {false, true}) {
                                    List<Object> arguments = new ArrayList<>(Collections.singletonList(slot.handle()));
                                    arguments.addAll(coordinates);
                                    if (index == char.class) {
                                        arguments.set(2, (char) (int) coordinates.get(1));
                                    } else if (index == Integer.class && nulls) {
                                        arguments.set(2, null); // which is no index
                                    }
                                    for (int i = 0; i < operands.size(); i++) {
                                        Class<?> operand = operands.get(i);
                                        arguments.add(operand == Void.class || (nulls && !operand.isPrimitive()) ? null
                                                : number(operand, i == operands.size() - 1 ? 6 : 5));
                                    }
                                    String jdk = effectOf(plain, slot, arguments);
                                    String linked = effectOf(woven, slot, arguments);
                                    answered += jdk.contains("Exception") ? 0 : 1;
                                    if (!jdk.equals(linked)) {
                                        differ.add(form + type + ", " + slot.what() + " at " + where(coordinates) + (nulls ? ", nulls" : "") + ": " + jdk + " but " + linked);
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        assertTrue(answered > 2_000, "only " + answered + " that the JDK answers");
        assertEquals("", differ.stream().limit(20).collect(Collectors.joining("\n")), differ.size() + " differ");
    }

    /** The types the numbers of a call can have. */
    private static List<List<Class<?>>> operandsOf(String form, List<Class<?>> types) {
        return form.contains("ompare") ? types.stream().flatMap(one -> types.stream().map(other -> List.<Class<?>>of(one, other))).toList()
                : types.stream().map(List::<Class<?>>of).toList();
    }

    @Test
    @DisplayName("a handle of exact behaviour takes the calls it takes without the agent, and refuses the others")
    void anExactHandleDoesWhatTheJdksDoes() {
        List<String> differ = new ArrayList<>();
        for (Place place : Place.values()) {
            for (Class<?> type : Stream.concat(PRIMITIVES.stream(), place == Place.FIELD ? Stream.of(Integer.class) : Stream.empty()).toList()) {
                Slot slot = exact(type == Integer.class ? Slot.field("boxedInt", type) : Slot.of(place, type));
                for (Site site : Site.all(place, type)) {
                    for (boolean asObjects : new boolean[] {false, true}) {
                        List<Object> arguments = site.arguments(slot.handle(), slot.coordinates(), 5, 6);
                        String jdk = effectOf(MethodHandles.varHandleInvoker(VarHandle.AccessMode.valueFromMethodName(site.form()),
                                site.written(asObjects).dropParameterTypes(0, 1)), slot, arguments);
                        String linked = effectOf(site.woven(asObjects), slot, arguments);
                        if (!jdk.equals(linked)) {
                            differ.add(site + ", " + slot.what() + ": " + jdk + " but " + linked);
                        }
                    }
                }
            }
        }
        assertEquals(List.of(), differ);
    }

    private static Slot exact(Slot slot) {
        return new Slot("exact " + slot.what(), slot.place(), slot.handle().withInvokeExactBehavior(), slot.coordinates());
    }

    private static List<Slot> slots(Place place) {
        List<Slot> slots = new ArrayList<>();
        PRIMITIVES.forEach(type -> slots.add(Slot.of(place, type)));
        Slot plainInt = Slot.of(place, int.class);
        slots.add(new Slot("exact int", place, plainInt.handle().withInvokeExactBehavior(), plainInt.coordinates()));
        slots.add(new Slot("converted int", place, converting(plainInt.handle()), plainInt.coordinates()));
        switch (place) {
            case FIELD -> slots.addAll(List.of(Slot.field("boxedBoolean", Boolean.class), Slot.field("boxedInt", Integer.class),
                    Slot.field("any", Object.class), Slot.field("text", String.class), Slot.field("fixed", int.class)));
            case ELEMENT -> slots.addAll(List.of(new Slot("Object element", place, MethodHandles.arrayElementVarHandle(Object[].class), List.of(new Object[3], 1)),
                    new Slot("Boolean element", place, MethodHandles.arrayElementVarHandle(Boolean[].class), List.of(new Boolean[3], 1)),
                    new Slot("int in bytes", place, MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.nativeOrder()), List.of(new byte[16], 8)),
                    // One the JDK does not swap there, one it does, and one it swaps and does not add to.
                    Slot.inBuffer(short.class), Slot.inBuffer(int.class), Slot.inBuffer(float.class)));
            case STATIC -> {
                try {
                    slots.add(new Slot("static Boolean", place, LOOKUP.findStaticVarHandle(Holder.class, "sharedBoxedBoolean", Boolean.class), List.of()));
                    slots.add(new Slot("static Object", place, LOOKUP.findStaticVarHandle(Holder.class, "sharedAny", Object.class), List.of()));
                } catch (ReflectiveOperationException e) {
                    throw new AssertionError(e);
                }
            }
        }
        return slots;
    }

    /** Where the slot is, and the places that are none. */
    private static List<List<Object>> coordinates(Slot slot) {
        return switch (slot.place()) {
            case STATIC -> List.of(slot.coordinates());
            case FIELD -> List.of(slot.coordinates(), Collections.singletonList(null), List.of("no holder"));
            case ELEMENT -> List.of(slot.coordinates(), java.util.Arrays.asList(null, 1), List.of("no array", 1), List.of(slot.coordinates().get(0), 77),
                    List.of(slot.coordinates().get(0), -1));
        };
    }

    private static String where(List<Object> coordinates) {
        return coordinates.stream().map(c -> c == null ? "null" : c.getClass().getSimpleName() + (c instanceof Integer ? " " + c : "")).toList().toString();
    }

    static int toInt(boolean value) {
        return value ? 6 : 5;
    }

    static boolean toBoolean(int value) {
        return value != 5;
    }

    /** {@code handle}, of an int, as one of a flag. */
    private static VarHandle converting(VarHandle handle) {
        try {
            // Preview API on JDK 21, which javac refuses and reflection does not.
            return (VarHandle) MethodHandles.class.getMethod("filterValue", VarHandle.class, MethodHandle.class, MethodHandle.class)
                    .invoke(null, handle, LOOKUP.findStatic(HandleSitesTest.class, "toInt", MethodType.methodType(int.class, boolean.class)),
                            LOOKUP.findStatic(HandleSitesTest.class, "toBoolean", MethodType.methodType(boolean.class, int.class)));
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    /** What a call answers or throws, and what the slot holds after it. */
    private static String effectOf(MethodHandle call, Site site, Slot slot, List<Object> coordinates, int expected) {
        return effectOf(call, slot, site.arguments(slot.handle(), coordinates, expected, 6));
    }

    private static String effectOf(MethodHandle call, Slot slot, List<Object> arguments) {
        slot.hold(slot.handle().varType() == String.class ? "5" : number(slot.handle().varType(), 5));
        Object outcome;
        try {
            outcome = invoked(call, arguments);
        } catch (Exception | Error e) {
            outcome = e.getClass().getName();
        }
        return named(outcome) + " leaving " + named(slot.held());
    }

    private static String named(@Nullable Object value) {
        return value == null ? "null" : value.getClass().getSimpleName() + " " + (value instanceof Character letter ? (int) letter : value);
    }

    private static @Nullable Object invoked(MethodHandle handle, List<Object> arguments) {
        try {
            return handle.invokeWithArguments(arguments);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable e) {
            throw new AssertionError(e);
        }
    }

    /** What a buffer has a view of. */
    private static final List<Class<?>> IN_A_BUFFER = List.of(short.class, char.class, int.class, long.class, float.class, double.class);

    @Test
    @DisplayName("every call orders threads as its name says")
    void everyCallOrders() throws InterruptedException {
        List<String> wrong = new ArrayList<>();
        int asked = 0;
        for (Slot slot : Stream.concat(Stream.of(Place.values()).flatMap(place -> PRIMITIVES.stream().map(type -> Slot.of(place, type)))
                .flatMap(slot -> Stream.of(slot, exact(slot))), IN_A_BUFFER.stream().map(Slot::inBuffer)).toList()) {
                Place place = slot.place();
                Class<?> type = slot.handle().varType();
                List<Runnable> read = new ArrayList<>();
                List<Runnable> store = new ArrayList<>();
                Object five = number(type, 5);
                read.add(calling(new Site("getVolatile", place, type, type), slot, 0, 0));
                store.add(calling(new Site("setVolatile", place, type, void.class), slot, 0, 5));
                if (place != Place.ELEMENT) {
                    read.add(() -> loaded(slot, type));
                    store.add(() -> stored(slot, five));
                }
                for (Site site : Site.all(place, type)) {
                    VarHandle.AccessMode mode = VarHandle.AccessMode.valueFromMethodName(site.form());
                    if (!slot.handle().isAccessModeSupported(mode) || (slot.handle().hasInvokeExactBehavior()
                            && !slot.handle().accessModeType(mode).equals(site.written(false).dropParameterTypes(0, 1)))
                            || (site.answer() == long.class && (type == boolean.class || type == float.class || type == double.class))) {
                        continue;
                    }
                    asked++;
                    String what = site + ", " + slot.what();
                    for (int how = 0; how < read.size(); how++) {
                        String direct = how == 0 ? "" : ", accessed directly by the other";
                        if (site.publishes() == reported(slot, five, calling(site, slot, 5, 6), read.get(how))) {
                            wrong.add(what + (site.publishes() ? " is not seen to publish" : " publishes") + direct);
                        }
                        if (site.reads() == reported(slot, five, store.get(how), calling(site, slot, 5, 6))) {
                            wrong.add(what + (site.reads() ? " is not ordered by what it found" : " is ordered by what it found") + direct);
                        }
                        // A weak one may fail for no reason, so whoever is told that it did knows nothing of the field.
                        if (site.swaps() && !site.form().startsWith("weak")
                                && site.reads() == reported(slot, five, store.get(how), calling(site, slot, 8, 6))) {
                            wrong.add(what + (site.reads() ? " that lost is not ordered by what it found" : " that lost is ordered by what it found") + direct);
                        }
                        if (site.swaps() && !reported(slot, five, calling(site, slot, 8, 5), read.get(how))) {
                            wrong.add(what + " that lost is seen to publish" + direct);
                        }
                    }
                }
        }
        assertTrue(asked > 1_000, "only " + asked + " calls the JDK makes");
        assertEquals("", wrong.stream().limit(20).collect(Collectors.joining("\n")), wrong.size() + " wrong");
    }

    @Test
    @DisplayName("a controlled schedule can change hands at every call")
    void everyCallIsASchedulingPoint() throws Exception {
        List<String> whole = new ArrayList<>();
        for (Place place : Place.values()) {
            for (Class<?> type : List.of(boolean.class, int.class, double.class)) {
                Slot slot = Slot.of(place, type);
                for (Site site : Site.all(place, type)) {
                    if (site.answer() != Object.class && slot.handle().isAccessModeSupported(VarHandle.AccessMode.valueFromMethodName(site.form()))
                            && (site.answer() != long.class || type == int.class) && !isSplit(calling(site, slot, 5, 6))) {
                        whole.add(site + ", " + slot.what());
                    }
                }
            }
        }
        assertEquals(List.of(), whole);
    }

    /** {@return whether a seed lets one worker in between what the other does before the call and after it} */
    private static boolean isSplit(Runnable call) throws InterruptedException {
        for (long seed = 1; seed <= 100; seed++) {
            StringBuffer order = new StringBuffer();
            AtomicReference<Throwable> failed = new AtomicReference<>();
            ControlledSchedule schedule = ControlledSchedule.open(2, seed);
            List<Thread> workers = new ArrayList<>();
            for (int slot = 0; slot < 2; slot++) {
                int which = slot;
                workers.add(new Thread(() -> {
                    try {
                        schedule.enter(which);
                        try {
                            order.append(which);
                            call.run();
                            order.append(which);
                        } finally {
                            schedule.leave();
                        }
                    } catch (Throwable e) { // NOPMD - reported to the test thread below
                        failed.set(e);
                    }
                }));
            }
            try {
                workers.forEach(Thread::start);
                for (Thread worker : workers) {
                    worker.join();
                }
            } finally {
                schedule.close();
            }
            assertNull(failed.get());
            if (schedule.summary().escapes() == 0 && order.charAt(0) != order.charAt(1)) {
                return true;
            }
        }
        return false;
    }

    @Test
    @DisplayName("an int given to a long or double slot is found as what the slot holds")
    void aNumberIsFoundAsTheSlotHoldsIt() throws InterruptedException {
        for (Place place : Place.values()) {
            for (Class<?> held : List.of(long.class, float.class, double.class)) {
                Slot slot = Slot.of(place, held);
                Runnable read = calling(new Site("getVolatile", place, held, held), slot, 0, 0);
                for (String form : List.of("setRelease", "getAndAdd", "getAndSet", "compareAndSet", "compareAndExchange")) {
                    Class<?> answer = form.equals("compareAndSet") ? boolean.class : void.class;
                    assertFalse(reported(slot, number(held, 5), calling(new Site(form, place, int.class, answer), slot, 5, 6), read),
                            slot.what() + ", " + form);
                }
            }
        }
    }

    @Test
    @DisplayName("a flag in a field that holds it boxed is found by whoever reads the object")
    void aBoxedFlagIsFound() throws InterruptedException {
        for (Slot slot : List.of(Slot.field("boxedBoolean", Boolean.class), Slot.field("any", Object.class))) {
            Runnable reads = () -> assertEquals(true, TelemetryRegistry.getVolatileReferenceHandle(slot.handle(), slot.coordinates().get(0)));
            for (String form : List.of("setRelease", "compareAndSet", "getAndSet")) {
                Class<?> answer = form.startsWith("set") ? void.class : boolean.class;
                assertFalse(reported(slot, false, calling(new Site(form, Place.FIELD, boolean.class, answer), slot, 5, 6), reads), form + ", " + slot.what());
            }
            assertFalse(reported(slot, false, () -> TelemetryRegistry.setReleaseReferenceHandle(slot.handle(), slot.coordinates().get(0), true),
                    calling(new Site("getAcquire", Place.FIELD, boolean.class, boolean.class), slot, 0, 0)), "read as a flag, " + slot.what());
        }
    }

    @Test
    @DisplayName("a store into one element says nothing about another that holds the same")
    void anotherElementIsAnotherSlot() throws InterruptedException {
        int[] numbers = new int[3];
        VarHandle handle = MethodHandles.arrayElementVarHandle(int[].class);
        Slot first = new Slot("the first", Place.ELEMENT, handle, List.of(numbers, 0));
        Slot second = new Slot("the second", Place.ELEMENT, handle, List.of(numbers, 1));
        Runnable store = calling(new Site("setVolatile", Place.ELEMENT, int.class, void.class), first, 0, 5);
        Site reads = new Site("getVolatile", Place.ELEMENT, int.class, int.class);
        assertFalse(reported(second, 5, store, calling(reads, first, 0, 0)));
        assertTrue(reported(second, 5, store, calling(reads, second, 0, 0)));
    }

    @Test
    @DisplayName("a store into a buffer says nothing about the number next to it, and is found through another buffer over the same array (#2296)")
    void aNumberInABufferIsWhereItsBytesAre() throws InterruptedException {
        Slot first = Slot.inBuffer(int.class);
        Slot second = new Slot("the next", Place.ELEMENT, first.handle(), List.of(first.coordinates().get(0), 12));
        Runnable store = calling(new Site("setVolatile", Place.ELEMENT, int.class, void.class), first, 0, 5);
        Site reads = new Site("getVolatile", Place.ELEMENT, int.class, int.class);
        assertFalse(reported(second, 5, store, calling(reads, first, 0, 0)));
        assertTrue(reported(second, 5, store, calling(reads, second, 0, 0)));

        ByteBuffer whole = ByteBuffer.allocate(32);
        Slot inArray = new Slot("in an array", Place.ELEMENT, first.handle(), List.of(whole, 12));
        Slot sliced = new Slot("in a slice", Place.ELEMENT, first.handle(), List.of(whole.slice(8, 16), 4));
        Runnable release = calling(new Site("setRelease", Place.ELEMENT, int.class, void.class), inArray, 0, 5);
        try {
            inArray.hold(0);
        } catch (IllegalStateException refused) { // a later JDK reaches no buffer on the heap atomically
            assertThrows(IllegalStateException.class, release::run);
            return;
        }
        assertFalse(reported(inArray, 0, release, calling(reads, sliced, 0, 0)));
    }

    @Test
    @DisplayName("a call given numbers of two types, a null or an index of another type orders as any other")
    void anOddCallOrders() throws InterruptedException {
        Slot longs = Slot.of(Place.FIELD, long.class);
        Slot boxed = Slot.field("boxedInt", Integer.class);
        Slot element = Slot.of(Place.ELEMENT, int.class);
        Runnable readsLong = calling(new Site("getVolatile", Place.FIELD, long.class, long.class), longs, 0, 0);
        Runnable readsElement = calling(new Site("getVolatile", Place.ELEMENT, int.class, int.class), element, 0, 0);
        assertFalse(reported(longs, 5L, linked("compareAndSet", longs, MethodType.methodType(boolean.class, Holder.class, int.class, long.class),
                5, 6L), readsLong), "an int expected and a long stored");
        assertFalse(reported(boxed, null, linked("compareAndSet", boxed, MethodType.methodType(boolean.class, Holder.class, Void.class, int.class),
                null, 6), () -> assertEquals(6, TelemetryRegistry.getVolatileReferenceHandle(boxed.handle(), boxed.coordinates().get(0)))),
                "the first number of a field that held none");
        List<Object> arguments = List.of(element.handle(), element.coordinates().get(0), (byte) 1, 6);
        MethodHandle store = TelemetryRegistry.handleCall(LOOKUP, "setRelease",
                MethodType.methodType(void.class, VarHandle.class, int[].class, byte.class, int.class)).getTarget();
        assertFalse(reported(element, 5, () -> invoked(store, arguments), readsElement), "at an index that is a byte");
    }

    @Test
    @DisplayName("a store that throws publishes nothing, and a weak swap that lost has read nothing")
    void whatDidNotHappenOrdersNobody() throws InterruptedException {
        for (Place place : List.of(Place.FIELD, Place.STATIC, Place.ELEMENT)) {
            Slot slot = Slot.of(place, int.class);
            Runnable reads = calling(new Site("getVolatile", place, int.class, int.class), slot, 0, 0);
            MethodHandle store = TelemetryRegistry.handleCall(LOOKUP, "setVolatile",
                    new Site("setVolatile", place, int.class, void.class).written(true).changeParameterType(1 + slot.coordinates().size(), Integer.class)).getTarget();
            List<Object> arguments = new ArrayList<>(List.of(slot.handle()));
            arguments.addAll(slot.coordinates());
            arguments.add(null);
            assertTrue(reported(slot, 0, () -> assertThrows(NullPointerException.class, () -> invoked(store, arguments)), reads), "a null, " + slot.what());
        }
        for (Class<?> type : List.of(int.class, double.class)) {
            Slot slot = Slot.of(Place.STATIC, type);
            MethodHandle swap = new Site("weakCompareAndSetAcquire", Place.STATIC, type, boolean.class).woven(false);
            assertTrue(reported(slot, number(type, 5), () -> {
                calling(new Site("setRelease", Place.STATIC, type, void.class), slot, 0, 7).run();
                slot.hold(number(type, 5));
            }, () -> assertEquals(false, invoked(swap, List.of(slot.handle(), number(type, 7), number(type, 9))))), "it did not find the 7 it expected");
        }
    }

    @Test
    @DisplayName("a store that its handle refuses publishes nothing")
    void aRefusedStoreOrdersNobody() throws InterruptedException {
        for (Slot fixed : List.of(Slot.field("fixedByte", byte.class), Slot.field("fixedDouble", double.class))) {
            Class<?> type = fixed.handle().varType();
            Runnable store = calling(new Site("setRelease", Place.FIELD, type, void.class), fixed, 0, 5);
            Runnable read = calling(new Site("getVolatile", Place.FIELD, type, type), fixed, 0, 0);
            assertTrue(reported(fixed, null, () -> assertThrows(UnsupportedOperationException.class, store::run), read), "the field is final, " + fixed.what());
        }
        for (Class<?> type : List.of(byte.class, double.class)) {
            Slot slot = exact(Slot.of(Place.STATIC, type));
            Class<?> given = type == byte.class ? int.class : float.class;
            Runnable store = calling(new Site("setRelease", Place.STATIC, given, void.class), slot, 0, 5);
            Runnable read = calling(new Site("getVolatile", Place.STATIC, type, type), slot, 0, 0);
            assertTrue(reported(slot, number(type, 5), () -> assertThrows(WrongMethodTypeException.class, store::run), read), "exact, " + slot.what());
        }
    }

    @Test
    @DisplayName("a NaN is found by its bits")
    void aNanIsFound() throws InterruptedException {
        double payload = Double.longBitsToDouble(0x7ff8000000000123L);
        Slot slot = Slot.of(Place.STATIC, double.class);
        MethodHandle store = new Site("setRelease", Place.STATIC, double.class, void.class).woven(false);
        assertFalse(reported(slot, 5.0, () -> invoked(store, List.of(slot.handle(), payload)),
                calling(new Site("getAcquire", Place.STATIC, double.class, double.class), slot, 0, 0)));
        assertFalse(reported(slot, 5.0, () -> invoked(store, List.of(slot.handle(), payload)), () -> loaded(slot, double.class)), "read directly");
    }

    private static Runnable linked(String form, Slot slot, MethodType type, @Nullable Object expected, Object update) {
        MethodHandle woven = TelemetryRegistry.handleCall(LOOKUP, form, type.insertParameterTypes(0, VarHandle.class)).getTarget();
        List<Object> arguments = new ArrayList<>(List.of(slot.handle()));
        arguments.addAll(slot.coordinates());
        arguments.add(expected);
        arguments.add(update);
        return () -> assertEquals(true, invoked(woven, arguments));
    }

    /** A weak swap may fail for no reason, so it gets more than one try. */
    private static Runnable calling(Site site, Slot slot, int expected, int update) {
        MethodHandle woven = site.woven(slot.handle().varType() != site.type() || slot.isView()); // whose array would be another
        List<Object> arguments = site.arguments(slot.handle(), slot.coordinates(), expected, update);
        return () -> {
            for (int tries = 0; Boolean.FALSE.equals(invoked(woven, arguments)) && site.form().startsWith("weak") && tries < 100; tries++) {
                Thread.onSpinWait();
            }
        };
    }

    private static @Nullable Object owner(Slot slot) {
        return slot.place() == Place.STATIC ? Holder.class : slot.coordinates().get(0);
    }

    private static String field(Slot slot, Class<?> type) {
        String name = type.getSimpleName().substring(0, 1).toUpperCase(java.util.Locale.ROOT) + type.getSimpleName().substring(1);
        return Holder.class.getName() + "." + (slot.place() == Place.STATIC ? "shared" : type == int.class ? "an" : "a") + name;
    }

    /** What the agent weaves behind a read of the volatile field itself. */
    private static void loaded(Slot slot, Class<?> type) {
        Object held = slot.held();
        switch (held) {
            case Long number -> TelemetryRegistry.volatileLoad(owner(slot), (long) number, field(slot, type));
            case Float number -> TelemetryRegistry.volatileLoad(owner(slot), (float) number, field(slot, type));
            case Double number -> TelemetryRegistry.volatileLoad(owner(slot), (double) number, field(slot, type));
            case null, default -> TelemetryRegistry.volatileLoad(owner(slot), asInt(held), field(slot, type));
        }
    }

    private static void stored(Slot slot, Object value) {
        Class<?> type = slot.handle().varType();
        switch (value) {
            case Long number -> TelemetryRegistry.volatileStore(owner(slot), (long) number, field(slot, type));
            case Float number -> TelemetryRegistry.volatileStore(owner(slot), (float) number, field(slot, type));
            case Double number -> TelemetryRegistry.volatileStore(owner(slot), (double) number, field(slot, type));
            default -> TelemetryRegistry.volatileStore(owner(slot), asInt(value), field(slot, type));
        }
        slot.hold(value);
    }

    @Test
    @DisplayName("whoever raises a static count from zero comes after the thread that brought it there, and a raise that only releases after nobody (#2292)")
    void aStaticCountSaysWhoRunsADrainLoop() throws InterruptedException {
        for (Class<?> type : List.of(int.class, long.class)) {
            Slot slot = Slot.of(Place.STATIC, type);
            // Raised, and lowered by adding the raise's opposite, all through what the agent links.
            Runnable lower = adding(slot, "getAndAdd", -1);
            assertFalse(reported(slot, number(type, 1), lower, adding(slot, "getAndAdd", 1)), slot.what() + ": it was given up");
            assertTrue(reported(slot, number(type, 1), lower, adding(slot, "getAndAddRelease", 1)), slot.what() + ": that raise reads nothing");
            assertTrue(reported(slot, number(type, 2), lower, adding(slot, "getAndAdd", 1)), slot.what() + ": another one still runs the loop");
            assertFalse(reported(slot, number(type, 1), swapping(slot, 1, 0), swapping(slot, 0, 3)), slot.what() + ", swapped");
        }
    }

    private static Runnable adding(Slot slot, String form, int delta) {
        return calling(new Site(form, slot.place(), slot.handle().varType(), slot.handle().varType()), slot, 0, delta);
    }

    private static Runnable swapping(Slot slot, int expected, int update) {
        return calling(new Site("compareAndSet", slot.place(), slot.handle().varType(), boolean.class), slot, expected, update);
    }

    private static int asInt(@Nullable Object value) {
        return value instanceof Boolean flag ? (flag ? 1 : 0) : value instanceof Character letter ? letter : ((Number) value).intValue();
    }

    static final class Box {
        int value;
    }

    /** {@return whether the first thread's plain write before {@code store} races the second's use after {@code take}} */
    private boolean reported(Slot slot, @Nullable Object held, Runnable store, Runnable take) throws InterruptedException {
        slot.hold(held);
        RaceConditionDetector detector = new RaceConditionDetector();
        Box box = new Box();
        List<BiConsumer<Box, RaceConditionDetector>> steps = List.of((shared, says) -> {
            shared.value = 1;
            says.recordFieldWrite(shared, "value");
            store.run();
        }, (shared, says) -> {
            take.run();
            says.recordFieldRead(shared, "value");
            shared.value++;
            says.recordFieldWrite(shared, "value");
        });
        for (int i = 0; i < steps.size(); i++) {
            BiConsumer<Box, RaceConditionDetector> step = steps.get(i);
            try {
                threads.get(i).submit(() -> step.accept(box, detector)).get();
            } catch (ExecutionException e) {
                throw new AssertionError(e.getCause());
            }
        }
        return detector.analyzeRaceConditions().hasIssues();
    }
}
