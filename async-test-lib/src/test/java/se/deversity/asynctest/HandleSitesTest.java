package se.deversity.asynctest;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Array;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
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
    }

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
                    new Slot("int in bytes", place, MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.nativeOrder()), List.of(new byte[16], 8))));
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
        slot.hold(slot.handle().varType() == String.class ? "5" : number(slot.handle().varType(), 5));
        Object outcome;
        try {
            outcome = invoked(call, site.arguments(slot.handle(), coordinates, expected, 6));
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

    @Test
    @DisplayName("every call orders threads as its name says")
    void everyCallOrders() throws InterruptedException {
        List<String> wrong = new ArrayList<>();
        int asked = 0;
        for (Place place : Place.values()) {
            for (Class<?> type : PRIMITIVES) {
                List<Runnable> read = new ArrayList<>();
                List<Runnable> store = new ArrayList<>();
                Slot slot = Slot.of(place, type);
                Object five = number(type, 5);
                read.add(calling(new Site("getVolatile", place, type, type), slot, 0, 0));
                store.add(calling(new Site("setVolatile", place, type, void.class), slot, 0, 5));
                if (place != Place.ELEMENT) {
                    read.add(() -> loaded(slot, type));
                    store.add(() -> stored(slot, five));
                }
                for (Site site : Site.all(place, type)) {
                    if (!slot.handle().isAccessModeSupported(VarHandle.AccessMode.valueFromMethodName(site.form()))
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
        }
        assertTrue(asked > 700, "only " + asked + " calls the JDK makes");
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

    /** A weak swap may fail for no reason, so it gets more than one try. */
    private static Runnable calling(Site site, Slot slot, int expected, int update) {
        MethodHandle woven = site.woven(slot.handle().varType() != site.type()); // whose array would be another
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

    private static int asInt(@Nullable Object value) {
        return value instanceof Boolean flag ? (flag ? 1 : 0) : value instanceof Character letter ? letter : ((Number) value).intValue();
    }

    static final class Box {
        int value;
    }

    /** {@return whether the first thread's plain write before {@code store} races the second's use after {@code take}} */
    private static boolean reported(Slot slot, @Nullable Object held, Runnable store, Runnable take) throws InterruptedException {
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
        AtomicReference<Throwable> failed = new AtomicReference<>();
        for (BiConsumer<Box, RaceConditionDetector> step : steps) {
            Thread thread = new Thread(() -> step.accept(box, detector));
            thread.setUncaughtExceptionHandler((which, failure) -> failed.compareAndSet(null, failure));
            thread.start();
            thread.join();
        }
        assertNull(failed.get());
        return detector.analyzeRaceConditions().hasIssues();
    }
}
