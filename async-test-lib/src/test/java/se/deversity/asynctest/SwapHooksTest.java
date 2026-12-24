package se.deversity.asynctest;

import java.io.IOException;
import java.io.InputStream;
import java.io.Serializable;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.lang.ref.WeakReference;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;
import java.util.concurrent.atomic.AtomicMarkableReference;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;
import java.util.concurrent.atomic.AtomicStampedReference;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import se.deversity.asynctest.diagnostics.RaceConditionDetector;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A woven swap does what the call it stands for does, whatever it is given, and one that lost orders its thread after
 * the store that beat it.
 */
class SwapHooksTest {

    static final class Box {
        int value;
    }

    /** One slot of each kind a handle or an updater reaches. */
    static final class Holder {
        static volatile String shared = "1000";
        static volatile Box sharedBox;

        final int fixedInt = Integer.parseInt("7");
        final long fixedLong = Long.parseLong("7");
        final Object fixed = new Object();
        volatile String text = "1000";
        volatile Box box;
        volatile int number = 1000;
        volatile long tally = 5;
        volatile Long boxedLong = 5L;
        volatile Integer boxedInt = 5;
        volatile Object any = 5;
        volatile short small = 5;
        volatile float weight = 5;
        volatile double mass = 5;
        volatile byte tiny = 5;
        volatile char letter = 5;
        volatile boolean flag = true;
        volatile Number anyNumber = 5;
        volatile Comparable<?> comparable = 5;
        volatile Serializable serializable = 5;
        volatile int state;
        volatile long stateLong;
        final String[] texts = {"1000"};
    }

    private static final VarHandle FIXED_INT = field("fixedInt", int.class);
    private static final VarHandle FIXED_LONG = field("fixedLong", long.class);
    private static final VarHandle FIXED = field("fixed", Object.class);
    private static final VarHandle TEXT = field("text", String.class);
    private static final VarHandle BOX = field("box", Box.class);
    private static final VarHandle NUMBER = field("number", int.class);
    private static final VarHandle TALLY = field("tally", long.class);
    private static final VarHandle BOXED_LONG = field("boxedLong", Long.class);
    private static final VarHandle BOXED_INT = field("boxedInt", Integer.class);
    private static final VarHandle ANY = field("any", Object.class);
    private static final VarHandle SMALL = field("small", short.class);
    private static final VarHandle WEIGHT = field("weight", float.class);
    private static final VarHandle MASS = field("mass", double.class);
    private static final VarHandle TINY = field("tiny", byte.class);
    private static final VarHandle LETTER = field("letter", char.class);
    private static final VarHandle FLAG = field("flag", boolean.class);
    private static final VarHandle ANY_NUMBER = field("anyNumber", Number.class);
    private static final VarHandle COMPARABLE = field("comparable", Comparable.class);
    private static final VarHandle SERIALIZABLE = field("serializable", Serializable.class);
    private static final VarHandle SHARED;
    private static final VarHandle SHARED_BOX;
    private static final VarHandle TEXTS = MethodHandles.arrayElementVarHandle(String[].class);
    private static final VarHandle OBJECTS = MethodHandles.arrayElementVarHandle(Object[].class);
    private static final MethodHandle TO_TEXT;
    private static final MethodHandle TO_NUMBER;
    private static final MethodHandle ONE_LESS;
    private static final MethodHandle ONE_MORE;

    private static final AtomicReferenceFieldUpdater<Holder, Box> BOX_UPDATER =
            AtomicReferenceFieldUpdater.newUpdater(Holder.class, Box.class, "box");
    private static final AtomicIntegerFieldUpdater<Holder> STATE =
            AtomicIntegerFieldUpdater.newUpdater(Holder.class, "state");
    private static final AtomicLongFieldUpdater<Holder> STATE_LONG =
            AtomicLongFieldUpdater.newUpdater(Holder.class, "stateLong");

    static {
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            SHARED = lookup.findStaticVarHandle(Holder.class, "shared", String.class);
            SHARED_BOX = lookup.findStaticVarHandle(Holder.class, "sharedBox", Box.class);
            TO_TEXT = lookup.findStatic(SwapHooksTest.class, "toText", MethodType.methodType(String.class, Integer.class));
            TO_NUMBER = lookup.findStatic(SwapHooksTest.class, "toNumber", MethodType.methodType(Integer.class, String.class));
            ONE_LESS = lookup.findStatic(SwapHooksTest.class, "oneLess", MethodType.methodType(int.class, int.class));
            ONE_MORE = lookup.findStatic(SwapHooksTest.class, "oneMore", MethodType.methodType(int.class, int.class));
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static VarHandle field(String name, Class<?> type) {
        try {
            return MethodHandles.lookup().findVarHandle(Holder.class, name, type);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** One object per number, as a slot compared by identity needs. */
    static String toText(Integer number) {
        return Integer.toString(number).intern();
    }

    /** Another object each time, so what two reads return is never the same. */
    static Integer toNumber(String text) {
        return Integer.parseInt(text);
    }

    static int oneLess(int number) {
        return number - 1;
    }

    static int oneMore(int number) {
        return number + 1;
    }

    @BeforeEach
    void drainTelemetry() {
        TelemetryRegistry.start(); // a swap offers what it stores
        // As the agent does where newUpdater is called; without it the field has no name here.
        TelemetryRegistry.atomicUpdaterBound(STATE, Holder.class.getName() + ".state");
        TelemetryRegistry.atomicUpdaterBound(STATE_LONG, Holder.class.getName() + ".stateLong");
        Holder.shared = "1000";
    }

    @AfterEach
    void stopTheDrain() {
        TelemetryRegistry.stop();
    }

    /** A call on a holder as the program makes it, and the hook woven in its place. */
    private record Call(String what, Function<Holder, Object> plain, Function<Holder, Object> woven) {

        void isTheSame() {
            assertEquals(outcomeOf(plain), outcomeOf(woven), what);
        }

        private static Object outcomeOf(Function<Holder, Object> call) {
            try {
                return call.apply(new Holder());
            } catch (RuntimeException e) {
                return e.getClass();
            }
        }
    }

    private static void eachIsTheSame(Call... calls) {
        assertAll(List.of(calls).stream().map(call -> call::isTheSame));
    }

    @Test
    @DisplayName("a swap the slot refuses whatever it holds throws, also when it holds something else")
    @SuppressWarnings({"unchecked", "rawtypes"})
    void aSwapThatAlwaysThrows() {
        AtomicReferenceFieldUpdater<Object, Object> updater = (AtomicReferenceFieldUpdater) BOX_UPDATER;
        eachIsTheSame(
                new Call("a final int", h -> FIXED_INT.compareAndSet(h, 5, 6),
                        h -> TelemetryRegistry.compareAndSetInt(FIXED_INT, h, 5, 6)),
                new Call("a final int, weakly", h -> FIXED_INT.weakCompareAndSet(h, 5, 6),
                        h -> TelemetryRegistry.weakCompareAndSetInt(FIXED_INT, h, 5, 6)),
                new Call("a final int, exchanged", h -> (int) FIXED_INT.compareAndExchange(h, 5, 6),
                        h -> TelemetryRegistry.compareAndExchangeInt(FIXED_INT, h, 5, 6)),
                new Call("a final int, exchanged with release", h -> (int) FIXED_INT.compareAndExchangeRelease(h, 5, 6),
                        h -> TelemetryRegistry.compareAndExchangeReleaseInt(FIXED_INT, h, 5, 6)),
                new Call("a final long", h -> FIXED_LONG.compareAndSet(h, 5L, 6L),
                        h -> TelemetryRegistry.compareAndSetLong(FIXED_LONG, h, 5L, 6L)),
                new Call("a final long, weakly", h -> FIXED_LONG.weakCompareAndSet(h, 5L, 6L),
                        h -> TelemetryRegistry.weakCompareAndSetLong(FIXED_LONG, h, 5L, 6L)),
                new Call("a final long, exchanged", h -> (long) FIXED_LONG.compareAndExchange(h, 5L, 6L),
                        h -> TelemetryRegistry.compareAndExchangeLong(FIXED_LONG, h, 5L, 6L)),
                new Call("a final long, exchanged with release",
                        h -> (long) FIXED_LONG.compareAndExchangeRelease(h, 5L, 6L),
                        h -> TelemetryRegistry.compareAndExchangeReleaseLong(FIXED_LONG, h, 5L, 6L)),
                new Call("a final reference", h -> FIXED.compareAndSet(h, (Object) "a", (Object) "b"),
                        h -> TelemetryRegistry.compareAndSetReferenceHandle(FIXED, h, "a", "b")),
                new Call("a field of another type", h -> BOX.compareAndSet(h, (Object) "no box", (Object) new Box()),
                        h -> TelemetryRegistry.compareAndSetReferenceHandle(BOX, h, "no box", new Box())),
                new Call("a static field of another type", h -> SHARED.compareAndSet((Object) 1, (Object) "a"),
                        h -> TelemetryRegistry.compareAndSetStaticReferenceHandle(SHARED, 1, "a")),
                new Call("an array of another type", h -> TEXTS.compareAndSet(h.texts, 0, (Object) 1, (Object) "a"),
                        h -> TelemetryRegistry.compareAndSetArrayReferenceHandle(TEXTS, h.texts, 0, 1, "a")),
                new Call("an array that cannot store it",
                        h -> OBJECTS.compareAndSet((Object[]) h.texts, 0, (Object) "a", (Object) 1),
                        h -> TelemetryRegistry.compareAndSetArrayReferenceHandle(OBJECTS, h.texts, 0, "a", 1)),
                new Call("an updater of another type", h -> updater.compareAndSet(h, new Box(), "no box"),
                        h -> TelemetryRegistry.compareAndSetReferenceUpdater(updater, h, new Box(), "no box")),
                new Call("an element that is not there", h -> new AtomicReferenceArray<Object>(1).compareAndSet(1, "a", "b"),
                        h -> TelemetryRegistry.compareAndSetReferenceArray(new AtomicReferenceArray<>(1), 1, "a", "b")));
    }

    @Test
    @DisplayName("a handle that converts what it reads swaps as it does without the agent")
    void aSwapThroughAnAdaptedHandle() throws ReflectiveOperationException {
        VarHandle text = converting(TEXT, TO_TEXT, TO_NUMBER);
        VarHandle shared = converting(SHARED, TO_TEXT, TO_NUMBER);
        VarHandle texts = converting(TEXTS, TO_TEXT, TO_NUMBER);
        // Both are preview API on JDK 21, which javac refuses and reflection does not.
        VarHandle first = (VarHandle) MethodHandles.class
                .getMethod("insertCoordinates", VarHandle.class, int.class, Object[].class)
                .invoke(null, texts, 1, new Object[] {0});
        VarHandle next = converting(NUMBER, ONE_LESS, ONE_MORE);
        Integer held = Integer.valueOf(1000);
        Integer other = Integer.valueOf(2000);
        eachIsTheSame(
                new Call("a field", h -> text.compareAndSet(h, held, other) + h.text,
                        h -> TelemetryRegistry.compareAndSetReferenceHandle(text, h, held, other) + h.text),
                new Call("a field, exchanged", h -> (Integer) text.compareAndExchange(h, held, other) + h.text,
                        h -> TelemetryRegistry.compareAndExchangeReferenceHandle(text, h, held, other) + h.text),
                new Call("a field, exchanged with release",
                        h -> (Integer) text.compareAndExchangeRelease(h, held, other) + h.text,
                        h -> TelemetryRegistry.compareAndExchangeReleaseReferenceHandle(text, h, held, other) + h.text),
                new Call("a field, exchanged with acquire",
                        h -> (Integer) text.compareAndExchangeAcquire(h, held, other) + h.text,
                        h -> TelemetryRegistry.compareAndExchangeAcquireReferenceHandle(text, h, held, other) + h.text),
                new Call("a field, swapped with release", h -> text.weakCompareAndSetRelease(h, held, other) + h.text,
                        h -> TelemetryRegistry.weakCompareAndSetReleaseReferenceHandle(text, h, held, other) + h.text),
                new Call("a field, swapped with acquire", h -> text.weakCompareAndSetAcquire(h, held, other) + h.text,
                        h -> TelemetryRegistry.weakCompareAndSetAcquireReferenceHandle(text, h, held, other) + h.text),
                new Call("an int given as an object", h -> (Object) NUMBER.compareAndExchange(h, held, other) + "" + h.number,
                        h -> TelemetryRegistry.compareAndExchangeReferenceHandle(NUMBER, h, held, other) + "" + h.number),
                new Call("an int given as an object, with release",
                        h -> (Object) NUMBER.compareAndExchangeRelease(h, held, other) + "" + h.number,
                        h -> TelemetryRegistry.compareAndExchangeReleaseReferenceHandle(NUMBER, h, held, other)
                                + "" + h.number),
                new Call("an int given as an object, with acquire",
                        h -> (Object) NUMBER.compareAndExchangeAcquire(h, held, other) + "" + h.number,
                        h -> TelemetryRegistry.compareAndExchangeAcquireReferenceHandle(NUMBER, h, held, other)
                                + "" + h.number),
                new Call("a static field, exchanged with release",
                        h -> withShared(() -> (Integer) shared.compareAndExchangeRelease(held, other) == 1000),
                        h -> withShared(() -> (Integer) TelemetryRegistry.compareAndExchangeReleaseStaticReferenceHandle(
                                shared, held, other) == 1000)),
                new Call("an element, exchanged with acquire",
                        h -> (Integer) texts.compareAndExchangeAcquire(h.texts, 0, held, other) + h.texts[0],
                        h -> TelemetryRegistry.compareAndExchangeAcquireArrayReferenceHandle(texts, h.texts, 0, held, other)
                                + h.texts[0]),
                new Call("a field that holds something else", h -> text.compareAndSet(h, other, held) + h.text,
                        h -> TelemetryRegistry.compareAndSetReferenceHandle(text, h, other, held) + h.text),
                new Call("a static field", h -> withShared(() -> shared.compareAndSet(held, other)),
                        h -> withShared(() -> TelemetryRegistry.compareAndSetStaticReferenceHandle(shared, held, other))),
                new Call("an element", h -> texts.compareAndSet(h.texts, 0, held, other) + h.texts[0],
                        h -> TelemetryRegistry.compareAndSetArrayReferenceHandle(texts, h.texts, 0, held, other)
                                + h.texts[0]),
                new Call("an element with its index bound", h -> first.compareAndSet(h.texts, held, other) + h.texts[0],
                        h -> TelemetryRegistry.compareAndSetReferenceHandle(first, h.texts, held, other) + h.texts[0]),
                new Call("an int", h -> next.compareAndSet(h, 1001, 2001) + "" + h.number,
                        h -> TelemetryRegistry.compareAndSetInt(next, h, 1001, 2001) + "" + h.number));
    }

    private static VarHandle converting(VarHandle handle, MethodHandle toSlot, MethodHandle fromSlot)
            throws ReflectiveOperationException {
        return (VarHandle) MethodHandles.class
                .getMethod("filterValue", VarHandle.class, MethodHandle.class, MethodHandle.class)
                .invoke(null, handle, toSlot, fromSlot);
    }

    /** What a slot holds that reads as the number 1 through {@code LETTER}, and is not the object the number becomes. */
    static Object toLetter(String number) {
        return number.intern();
    }

    static String fromLetter(Object held) {
        return held.toString().intern();
    }

    @Test
    @DisplayName("an exchange that lost although it reads what it expected returns, as it does without the agent")
    void anExchangeThroughAConvertingHandle() throws ReflectiveOperationException {
        MethodHandles.Lookup lookup = MethodHandles.lookup();
        MethodHandle toSlot = lookup.findStatic(SwapHooksTest.class, "toLetter", MethodType.methodType(Object.class, String.class));
        MethodHandle fromSlot = lookup.findStatic(SwapHooksTest.class, "fromLetter", MethodType.methodType(String.class, Object.class));
        VarHandle letters = converting(OBJECTS, toSlot, fromSlot);
        Object[] slots = {new String("A")};
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            assertEquals("A", (String) letters.compareAndExchange(slots, 0, "A", "B"), "the plain call lost");
            assertEquals("A", TelemetryRegistry.compareAndExchangeArrayReferenceHandle(letters, slots, 0, "A", "B"));
            assertEquals("A", slots[0].toString());
        });
    }

    private static String withShared(BooleanSupplier swap) {
        Holder.shared = "1000";
        return swap.getAsBoolean() + Holder.shared;
    }

    /** Answers in its own way, as {@code AtomicInteger} and {@code AtomicLong} let a subclass do. */
    private static final class OwnInt extends AtomicInteger {
        private static final long serialVersionUID = 1L;

        OwnInt() {
            super(5);
        }

        @Override
        public int intValue() {
            return -get();
        }

        @Override
        public long longValue() {
            return 10L * get();
        }
    }

    /** As {@link OwnInt}. */
    private static final class OwnLong extends AtomicLong {
        private static final long serialVersionUID = 1L;

        OwnLong() {
            super(5);
        }

        @Override
        public int intValue() {
            return -(int) get();
        }

        @Override
        public long longValue() {
            return 10L * get();
        }
    }

    @Test
    @DisplayName("an atomic of the program's own class is asked what the program asks it")
    void aNumberOfTheProgramsOwn() {
        assertEquals(-5, TelemetryRegistry.intValueAtomicInteger(new OwnInt()));
        assertEquals(50, TelemetryRegistry.longValueAtomicInteger(new OwnInt()));
        assertEquals(-5, TelemetryRegistry.intValueAtomicLong(new OwnLong()));
        assertEquals(50, TelemetryRegistry.longValueAtomicLong(new OwnLong()));
        assertEquals((int) 5_000_000_000L, TelemetryRegistry.intValueAtomicLong(new AtomicLong(5_000_000_000L)));
    }

    /** Rounds per kind: enough for one thread to land between two steps of another's hook. */
    private static final int ROUNDS = 10_000;

    /** How long the rounds of a kind may take, on a machine too busy for that many. */
    private static final long NANOS_PER_KIND = TimeUnit.SECONDS.toNanos(5);

    /** What one of the threads does in each round. */
    private interface Role {
        void play(int round, Box box, RaceConditionDetector detector);
    }

    /** {@return whether anything the roles did to a round's box was reported, each on a thread of its own} */
    private static boolean reported(Role... roles) throws InterruptedException {
        RaceConditionDetector detector = new RaceConditionDetector();
        List<Box> boxes = new ArrayList<>();
        for (int round = 0; round < ROUNDS; round++) {
            boxes.add(new Box());
        }
        AtomicInteger arrivals = new AtomicInteger();
        AtomicInteger rounds = new AtomicInteger(ROUNDS);
        long end = System.nanoTime() + NANOS_PER_KIND;
        AtomicReference<Throwable> failed = new AtomicReference<>();
        List<Thread> threads = new ArrayList<>();
        for (Role role : roles) {
            Thread thread = new Thread(() -> {
                for (int round = 0; round < rounds.get(); round++) {
                    if (role == roles[0] && System.nanoTime() - end > 0) {
                        rounds.set(round + 1); // the others play this one too, and know by then that it is the last
                    }
                    meet(arrivals, roles.length * (round + 1));
                    role.play(round, boxes.get(round), detector);
                }
            });
            thread.setDaemon(true);
            thread.setUncaughtExceptionHandler((which, failure) -> failed.compareAndSet(null, failure));
            threads.add(thread);
        }
        threads.forEach(Thread::start);
        for (Thread thread : threads) {
            thread.join(60_000);
            assertFalse(thread.isAlive(), () -> "it did not finish: " + failed.get());
        }
        assertNull(failed.get());
        return detector.analyzeRaceConditions().hasIssues();
    }

    private static void write(Box box, RaceConditionDetector detector) {
        box.value = 1;
        detector.recordFieldWrite(box, "value");
    }

    private static void use(Box box, RaceConditionDetector detector) {
        detector.recordFieldRead(box, "value");
        box.value++;
        detector.recordFieldWrite(box, "value");
    }

    /** Lets every thread into a round at once; unwoven, so it orders nothing as far as the model knows. */
    private static void meet(AtomicInteger arrivals, int expected) {
        arrivals.incrementAndGet();
        for (int spins = 0; arrivals.get() < expected; spins++) {
            pause(spins);
        }
    }

    private static void pause(int spins) {
        if (spins < 1_000) {
            Thread.onSpinWait();
        } else {
            Thread.yield();
        }
    }

    private static void until(BooleanSupplier there) {
        for (int spins = 0; !there.getAsBoolean(); spins++) {
            pause(spins);
        }
    }

    /** Two swaps that expect the same: one of them wins, and the other then knows that it did. */
    private record Contest(BooleanSupplier writer, BooleanSupplier reader) {
    }

    /**
     * In each round one thread writes a box and swaps, and another swaps and uses the box when it lost, since the
     * first had then won. {@return whether any of that was reported}
     */
    private static boolean losersReported(Supplier<Contest> kind) throws InterruptedException {
        List<Contest> contests = Stream.generate(kind).limit(ROUNDS).toList();
        return reported((round, box, detector) -> {
            write(box, detector);
            contests.get(round).writer().getAsBoolean();
        }, (round, box, detector) -> {
            if (!contests.get(round).reader().getAsBoolean()) {
                use(box, detector);
            }
        });
    }

    /** A swap that is tried again until {@code arm} has made it possible, and what shows that it won. */
    private record Relay(Runnable arm, BooleanSupplier swap, BooleanSupplier won) {
    }

    /**
     * In each round one thread writes a box and swaps, again and again, a second makes the swap possible, and a third
     * uses the box once it sees what the swap stored. {@return whether any of that was reported}
     */
    private static boolean relayReported(Supplier<Relay> kind) throws InterruptedException {
        List<Relay> relays = Stream.generate(kind).limit(ROUNDS).toList();
        return reported((round, box, detector) -> {
            write(box, detector);
            until(relays.get(round).swap());
        }, (round, box, detector) -> relays.get(round).arm().run(), (round, box, detector) -> {
            until(relays.get(round).won());
            use(box, detector);
        });
    }

    @Test
    @DisplayName("a swap comes before whoever sees it, also when the slot held something else a moment before")
    void aSwapMadePossibleAtTheLastMoment() {
        Box ready = new Box();
        Box taken = new Box();
        List<Runnable> kinds = new ArrayList<>();
        kinds.add(() -> isOrdered("AtomicInteger", () -> {
            AtomicInteger state = new AtomicInteger();
            return new Relay(() -> TelemetryRegistry.setAtomicInteger(state, 1),
                    () -> TelemetryRegistry.compareAndSetAtomicInteger(state, 1, 2),
                    () -> TelemetryRegistry.getAtomicInteger(state) == 2);
        }));
        kinds.add(() -> isOrdered("int updater", () -> {
            Holder holder = new Holder();
            return new Relay(() -> TelemetryRegistry.setIntUpdater(STATE, holder, 1),
                    () -> TelemetryRegistry.compareAndSetIntUpdater(STATE, holder, 1, 2),
                    () -> TelemetryRegistry.getIntUpdater(STATE, holder) == 2);
        }));
        kinds.add(() -> isOrdered("int handle", () -> {
            Holder holder = new Holder();
            return new Relay(() -> TelemetryRegistry.setVolatileInt(NUMBER, holder, 1),
                    () -> TelemetryRegistry.compareAndSetInt(NUMBER, holder, 1, 2),
                    () -> TelemetryRegistry.getVolatileInt(NUMBER, holder) == 2);
        }));
        kinds.add(() -> isOrdered("AtomicReference", () -> {
            AtomicReference<Object> slot = new AtomicReference<>();
            return new Relay(() -> TelemetryRegistry.setAtomicReference(slot, ready),
                    () -> TelemetryRegistry.compareAndSetAtomicReference(slot, ready, taken),
                    () -> TelemetryRegistry.getAtomicReference(slot) == taken);
        }));
        kinds.add(() -> isOrdered("reference handle", () -> {
            Holder holder = new Holder();
            return new Relay(() -> TelemetryRegistry.setVolatileReferenceHandle(BOX, holder, ready),
                    () -> TelemetryRegistry.compareAndSetReferenceHandle(BOX, holder, ready, taken),
                    () -> TelemetryRegistry.getVolatileReferenceHandle(BOX, holder) == taken);
        }));
        kinds.add(() -> isOrdered("AtomicStampedReference", () -> {
            AtomicStampedReference<Object> slot = new AtomicStampedReference<>(null, 0);
            return new Relay(() -> TelemetryRegistry.setStampedReference(slot, ready, 1),
                    () -> TelemetryRegistry.compareAndSetStampedReference(slot, ready, taken, 1, 2),
                    () -> TelemetryRegistry.getReferenceStampedReference(slot) == taken);
        }));
        kinds.add(() -> isOrdered("AtomicMarkableReference", () -> {
            AtomicMarkableReference<Object> slot = new AtomicMarkableReference<>(null, false);
            return new Relay(() -> TelemetryRegistry.setMarkableReference(slot, ready, false),
                    () -> TelemetryRegistry.compareAndSetMarkableReference(slot, ready, taken, false, true),
                    () -> TelemetryRegistry.isMarkedMarkableReference(slot));
        }));
        assertAll(kinds.stream().map(kind -> kind::run));
    }

    private static void isOrdered(String kind, Supplier<Relay> relay) {
        try {
            assertFalse(relayReported(relay), kind);
        } catch (InterruptedException e) {
            throw new AssertionError(kind, e);
        }
    }

    @Test
    @DisplayName("a swap that lost to another comes after that one, also when it had just seen what it expected")
    void aLoserComesAfterWhoBeatIt() {
        Box mine = new Box();
        Box theirs = new Box();
        List<Runnable> kinds = new ArrayList<>(); // not a reference updater: only with the agent can its field be told
        kinds.add(() -> isNotReported("int updater", () -> {
            Holder holder = new Holder();
            return new Contest(() -> TelemetryRegistry.compareAndSetIntUpdater(STATE, holder, 0, 6),
                    () -> TelemetryRegistry.compareAndSetIntUpdater(STATE, holder, 0, 7));
        }));
        kinds.add(() -> isNotReported("long updater", () -> {
            Holder holder = new Holder();
            return new Contest(() -> TelemetryRegistry.compareAndSetLongUpdater(STATE_LONG, holder, 0, 6),
                    () -> TelemetryRegistry.compareAndSetLongUpdater(STATE_LONG, holder, 0, 7));
        }));
        kinds.add(() -> isNotReported("int handle, exchanged", () -> {
            Holder holder = new Holder();
            return new Contest(() -> TelemetryRegistry.compareAndExchangeInt(NUMBER, holder, 1000, 6) == 1000,
                    () -> TelemetryRegistry.compareAndExchangeInt(NUMBER, holder, 1000, 7) == 1000);
        }));
        kinds.add(() -> isNotReported("AtomicInteger", () -> {
            AtomicInteger count = new AtomicInteger(5);
            return new Contest(() -> TelemetryRegistry.compareAndSetAtomicInteger(count, 5, 6),
                    () -> TelemetryRegistry.compareAndSetAtomicInteger(count, 5, 7));
        }));
        kinds.add(() -> isNotReported("AtomicInteger, exchanged", () -> {
            AtomicInteger count = new AtomicInteger(5);
            return new Contest(() -> TelemetryRegistry.compareAndExchangeAtomicInteger(count, 5, 6) == 5,
                    () -> TelemetryRegistry.compareAndExchangeAtomicInteger(count, 5, 7) == 5);
        }));
        kinds.add(() -> isNotReported("AtomicLong", () -> {
            AtomicLong tally = new AtomicLong(5);
            return new Contest(() -> TelemetryRegistry.compareAndSetAtomicLong(tally, 5, 6),
                    () -> TelemetryRegistry.compareAndSetAtomicLong(tally, 5, 7));
        }));
        kinds.add(() -> isNotReported("AtomicBoolean", () -> {
            AtomicBoolean open = new AtomicBoolean(true);
            return new Contest(() -> TelemetryRegistry.compareAndSetAtomicBoolean(open, true, false),
                    () -> TelemetryRegistry.compareAndSetAtomicBoolean(open, true, false));
        }));
        kinds.add(() -> isNotReported("AtomicIntegerArray", () -> {
            AtomicIntegerArray counts = new AtomicIntegerArray(1);
            return new Contest(() -> TelemetryRegistry.compareAndSetAtomicIntegerArray(counts, 0, 0, 6),
                    () -> TelemetryRegistry.compareAndSetAtomicIntegerArray(counts, 0, 0, 7));
        }));
        kinds.add(() -> isNotReported("AtomicLongArray", () -> {
            AtomicLongArray tallies = new AtomicLongArray(1);
            return new Contest(() -> TelemetryRegistry.compareAndSetAtomicLongArray(tallies, 0, 0, 6),
                    () -> TelemetryRegistry.compareAndSetAtomicLongArray(tallies, 0, 0, 7));
        }));
        kinds.add(() -> isNotReported("int handle", () -> {
            Holder holder = new Holder();
            return new Contest(() -> TelemetryRegistry.compareAndSetInt(NUMBER, holder, 1000, 6),
                    () -> TelemetryRegistry.compareAndSetInt(NUMBER, holder, 1000, 7));
        }));
        kinds.add(() -> isNotReported("long handle", () -> {
            Holder holder = new Holder();
            return new Contest(() -> TelemetryRegistry.compareAndSetLong(TALLY, holder, 5, 6),
                    () -> TelemetryRegistry.compareAndSetLong(TALLY, holder, 5, 7));
        }));
        kinds.add(() -> isNotReported("AtomicReference", () -> {
            AtomicReference<Object> slot = new AtomicReference<>();
            return new Contest(() -> TelemetryRegistry.compareAndSetAtomicReference(slot, null, mine),
                    () -> TelemetryRegistry.compareAndSetAtomicReference(slot, null, theirs));
        }));
        kinds.add(() -> isNotReported("reference handle", () -> {
            Holder holder = new Holder();
            return new Contest(() -> TelemetryRegistry.compareAndSetReferenceHandle(BOX, holder, null, mine),
                    () -> TelemetryRegistry.compareAndSetReferenceHandle(BOX, holder, null, theirs));
        }));
        kinds.add(() -> isNotReported("reference handle, exchanged", () -> {
            Holder holder = new Holder();
            return new Contest(() -> TelemetryRegistry.compareAndExchangeReferenceHandle(BOX, holder, null, mine) == null,
                    () -> TelemetryRegistry.compareAndExchangeReferenceHandle(BOX, holder, null, theirs) == null);
        }));
        kinds.add(() -> isNotReported("array handle", () -> {
            Object[] slots = new Object[1];
            return new Contest(() -> TelemetryRegistry.compareAndSetArrayReferenceHandle(OBJECTS, slots, 0, null, mine),
                    () -> TelemetryRegistry.compareAndSetArrayReferenceHandle(OBJECTS, slots, 0, null, theirs));
        }));
        kinds.add(() -> isNotReported("AtomicStampedReference", () -> {
            AtomicStampedReference<Object> slot = new AtomicStampedReference<>(null, 0);
            return new Contest(() -> TelemetryRegistry.compareAndSetStampedReference(slot, null, mine, 0, 1),
                    () -> TelemetryRegistry.compareAndSetStampedReference(slot, null, theirs, 0, 1));
        }));
        kinds.add(() -> isNotReported("AtomicMarkableReference", () -> {
            AtomicMarkableReference<Object> slot = new AtomicMarkableReference<>(null, false);
            return new Contest(() -> TelemetryRegistry.compareAndSetMarkableReference(slot, null, mine, false, true),
                    () -> TelemetryRegistry.compareAndSetMarkableReference(slot, null, theirs, false, true));
        }));
        kinds.add(() -> isNotReported("AtomicStampedReference, its stamp", () -> {
            AtomicStampedReference<Object> slot = new AtomicStampedReference<>(null, 0);
            return new Contest(() -> TelemetryRegistry.compareAndSetStampedReference(slot, null, mine, 0, 1),
                    () -> TelemetryRegistry.attemptStampStampedReference(slot, null, 7));
        }));
        kinds.add(() -> isNotReported("AtomicMarkableReference, its mark", () -> {
            AtomicMarkableReference<Object> slot = new AtomicMarkableReference<>(null, false);
            return new Contest(() -> TelemetryRegistry.compareAndSetMarkableReference(slot, null, mine, false, false),
                    () -> TelemetryRegistry.attemptMarkMarkableReference(slot, null, true));
        }));
        assertAll(kinds.stream().map(kind -> kind::run));
    }

    private static void isNotReported(String kind, Supplier<Contest> contest) {
        try {
            assertFalse(losersReported(contest), kind);
        } catch (InterruptedException e) {
            throw new AssertionError(kind, e);
        }
    }

    @Test
    @DisplayName("an exchange of a boxed long orders whoever reads what it stored")
    void anExchangeOfABoxedLong() throws InterruptedException {
        for (boolean release : new boolean[] {false, true}) {
            Holder holder = new Holder();
            RaceConditionDetector detector = new RaceConditionDetector();
            Box box = new Box();
            AtomicReference<Throwable> failed = new AtomicReference<>();
            run(failed, () -> {
                box.value = 1;
                detector.recordFieldWrite(box, "value");
                assertEquals(5, release ? TelemetryRegistry.compareAndExchangeReleaseLong(BOXED_LONG, holder, 5, 6)
                        : TelemetryRegistry.compareAndExchangeLong(BOXED_LONG, holder, 5, 6));
            });
            run(failed, () -> {
                assertEquals(6, TelemetryRegistry.getVolatileLong(BOXED_LONG, holder));
                detector.recordFieldRead(box, "value");
                box.value++;
                detector.recordFieldWrite(box, "value");
            });
            assertNull(failed.get());
            assertFalse(detector.analyzeRaceConditions().hasIssues(), "with release " + release);
        }
    }

    /** {@return whether a step was reported} Each step runs on a thread of its own, one after the other. */
    @SafeVarargs
    private static boolean reportedInTurn(BiConsumer<Box, RaceConditionDetector>... steps) throws InterruptedException {
        RaceConditionDetector detector = new RaceConditionDetector();
        Box box = new Box();
        AtomicReference<Throwable> failed = new AtomicReference<>();
        for (BiConsumer<Box, RaceConditionDetector> step : steps) {
            run(failed, () -> step.accept(box, detector));
        }
        assertNull(failed.get());
        return detector.analyzeRaceConditions().hasIssues();
    }

    @Test
    @DisplayName("what a swap to zero gives up holds what its thread had just learned from the slot")
    void aSlotHandedOnThroughZero() throws InterruptedException {
        for (int held : new int[] {1, 5}) {
            Holder holder = new Holder();
            assertFalse(reportedInTurn((box, detector) -> {
                write(box, detector);
                TelemetryRegistry.setIntUpdater(STATE, holder, held);
            }, (box, detector) -> assertTrue(TelemetryRegistry.compareAndSetIntUpdater(STATE, holder, held, 0)),
                    (box, detector) -> {
                        assertTrue(TelemetryRegistry.compareAndSetIntUpdater(STATE, holder, 0, 1));
                        use(box, detector);
                    }), "int, from " + held);
            assertFalse(reportedInTurn((box, detector) -> {
                write(box, detector);
                TelemetryRegistry.setLongUpdater(STATE_LONG, holder, held);
            }, (box, detector) -> assertTrue(TelemetryRegistry.compareAndSetLongUpdater(STATE_LONG, holder, held, 0)),
                    (box, detector) -> {
                        assertTrue(TelemetryRegistry.compareAndSetLongUpdater(STATE_LONG, holder, 0, 1));
                        use(box, detector);
                    }), "long, from " + held);
        }
    }

    @Test
    @DisplayName("a swap to zero that lost gives nothing up")
    void aSwapToZeroThatLost() throws InterruptedException {
        Holder holder = new Holder();
        assertTrue(reportedInTurn((box, detector) -> {
            write(box, detector);
            assertFalse(TelemetryRegistry.compareAndSetIntUpdater(STATE, holder, 5, 0));
        }, (box, detector) -> {
            assertTrue(TelemetryRegistry.compareAndSetIntUpdater(STATE, holder, 0, 1));
            use(box, detector);
        }), "int");
        assertTrue(reportedInTurn((box, detector) -> {
            write(box, detector);
            assertFalse(TelemetryRegistry.compareAndSetLongUpdater(STATE_LONG, holder, 5, 0));
        }, (box, detector) -> {
            assertTrue(TelemetryRegistry.compareAndSetLongUpdater(STATE_LONG, holder, 0, 1));
            use(box, detector);
        }), "long");
    }

    @Test
    @DisplayName("a swap that lost does not raise the counter it was tried on")
    void aRaiseThatLost() throws InterruptedException {
        AtomicInteger left = new AtomicInteger(2);
        AtomicLong leftLong = new AtomicLong(2);
        Holder holder = new Holder();
        holder.state = 2;
        holder.stateLong = 2;
        aLostSwapLeavesACountdown("AtomicInteger", () -> TelemetryRegistry.decrementAndGetAtomicInteger(left), () -> {
            assertFalse(TelemetryRegistry.compareAndSetAtomicInteger(left, 7, 8));
            assertEquals(1, TelemetryRegistry.compareAndExchangeAtomicInteger(left, 7, 8));
        });
        aLostSwapLeavesACountdown("AtomicLong", () -> (int) TelemetryRegistry.decrementAndGetAtomicLong(leftLong), () -> {
            assertFalse(TelemetryRegistry.compareAndSetAtomicLong(leftLong, 7, 8));
            assertEquals(1, TelemetryRegistry.compareAndExchangeAtomicLong(leftLong, 7, 8));
        });
        aLostSwapLeavesACountdown("int updater", () -> TelemetryRegistry.decrementAndGetIntUpdater(STATE, holder),
                () -> assertFalse(TelemetryRegistry.compareAndSetIntUpdater(STATE, holder, 7, 8)));
        aLostSwapLeavesACountdown("long updater", () -> (int) TelemetryRegistry.decrementAndGetLongUpdater(STATE_LONG, holder),
                () -> assertFalse(TelemetryRegistry.compareAndSetLongUpdater(STATE_LONG, holder, 7, 8)));
    }

    /** The swap is lost on a thread of its own: it reads the counter, which orders the thread that makes it. */
    private static void aLostSwapLeavesACountdown(String what, IntSupplier decrement, Runnable lose) throws InterruptedException {
        assertFalse(reportedInTurn((box, detector) -> {
            write(box, detector);
            assertEquals(1, decrement.getAsInt());
        }, (box, detector) -> lose.run(), (box, detector) -> {
            assertEquals(0, decrement.getAsInt());
            use(box, detector);
        }), what);
    }

    @Test
    @DisplayName("an exchange of a boxed long that lost, although the numbers are equal, publishes nothing")
    void anExchangeOfABoxedLongThatLost() throws InterruptedException {
        for (boolean release : new boolean[] {false, true}) {
            Holder holder = new Holder();
            holder.boxedLong = 5_000L;
            Long held = holder.boxedLong;
            assertTrue(reportedInTurn((box, detector) -> {
                write(box, detector);
                assertEquals(5_000, release ? TelemetryRegistry.compareAndExchangeReleaseLong(BOXED_LONG, holder, 5_000, 6_000)
                        : TelemetryRegistry.compareAndExchangeLong(BOXED_LONG, holder, 5_000, 6_000));
                assertSame(held, holder.boxedLong, "a boxed long is compared by identity");
            }, (box, detector) -> TelemetryRegistry.setVolatileLong(BOXED_LONG, holder, 6_000), (box, detector) -> {
                assertEquals(6_000, TelemetryRegistry.getVolatileLong(BOXED_LONG, holder));
                use(box, detector);
            }), "with release " + release);
        }
    }

    /** Inherits every answer. */
    private static final class PlainlyExtended extends AtomicLong {
        private static final long serialVersionUID = 1L;
    }

    @Test
    @DisplayName("an int asked of a long that does not fit orders its reader after the store all the same")
    void theLowHalfOfALong() throws InterruptedException {
        for (AtomicLong tally : List.of(new AtomicLong(), new PlainlyExtended())) {
            assertFalse(reportedInTurn((box, detector) -> {
                write(box, detector);
                TelemetryRegistry.setAtomicLong(tally, 5_000_000_000L);
            }, (box, detector) -> {
                assertEquals((int) 5_000_000_000L, TelemetryRegistry.intValueAtomicLong(tally));
                use(box, detector);
            }), tally.getClass().getSimpleName());
        }
    }

    @Test
    @DisplayName("a swap of a static field that found another value comes after the store of that value")
    void aStaticFieldThatHoldsSomethingElse() throws InterruptedException {
        Holder.sharedBox = null;
        assertFalse(reportedInTurn((box, detector) -> {
            write(box, detector);
            TelemetryRegistry.setVolatileStaticReferenceHandle(SHARED_BOX, box);
        }, (box, detector) -> {
            assertFalse(TelemetryRegistry.compareAndSetStaticReferenceHandle(SHARED_BOX, null, new Box()));
            use(box, detector);
        }));
    }

    @Test
    @DisplayName("an int given to a long field is stored as it is without the agent, whatever becomes of the result")
    void anIntGivenToAFieldOfAnotherType() {
        List<Call> calls = new ArrayList<>(List.of(
                new Call("a long set", h -> { TALLY.getAndSet(h, 3); return h.tally; },
                        h -> { TelemetryRegistry.intUpdateAsStatement(TALLY, h, 3, "getAndSet"); return h.tally; }),
                new Call("a long set, acquiring", h -> { TALLY.getAndSetAcquire(h, 3); return h.tally; },
                        h -> { TelemetryRegistry.intUpdateAsStatement(TALLY, h, 3, "getAndSetAcquire"); return h.tally; }),
                new Call("a long set, releasing", h -> { TALLY.getAndSetRelease(h, 3); return h.tally; },
                        h -> { TelemetryRegistry.intUpdateAsStatement(TALLY, h, 3, "getAndSetRelease"); return h.tally; }),
                new Call("a long added to", h -> { TALLY.getAndAdd(h, 3); return h.tally; },
                        h -> { TelemetryRegistry.intUpdateAsStatement(TALLY, h, 3, "getAndAdd"); return h.tally; }),
                new Call("a long added to, unread", h -> { TALLY.getAndAdd(h, 3); return h.tally; },
                        h -> { TelemetryRegistry.intUpdateAsStatement(TALLY, h, 3, "getAndAddUnrelated"); return h.tally; }),
                new Call("a long added to, acquiring", h -> { TALLY.getAndAddAcquire(h, 3); return h.tally; },
                        h -> { TelemetryRegistry.intUpdateAsStatement(TALLY, h, 3, "getAndAddAcquire"); return h.tally; }),
                new Call("a long added to, releasing", h -> { TALLY.getAndAddRelease(h, 3); return h.tally; },
                        h -> { TelemetryRegistry.intUpdateAsStatement(TALLY, h, 3, "getAndAddRelease"); return h.tally; }),
                new Call("bits set in a long", h -> { TALLY.getAndBitwiseOr(h, 3); return h.tally; },
                        h -> { TelemetryRegistry.intUpdateAsStatement(TALLY, h, 3, "getAndBitwiseOr"); return h.tally; }),
                new Call("bits set in a long, acquiring", h -> { TALLY.getAndBitwiseOrAcquire(h, 3); return h.tally; },
                        h -> { TelemetryRegistry.intUpdateAsStatement(TALLY, h, 3, "getAndBitwiseOrAcquire"); return h.tally; }),
                new Call("bits set in a long, releasing", h -> { TALLY.getAndBitwiseOrRelease(h, 3); return h.tally; },
                        h -> { TelemetryRegistry.intUpdateAsStatement(TALLY, h, 3, "getAndBitwiseOrRelease"); return h.tally; }),
                new Call("bits kept in a long", h -> { TALLY.getAndBitwiseAnd(h, 3); return h.tally; },
                        h -> { TelemetryRegistry.intUpdateAsStatement(TALLY, h, 3, "getAndBitwiseAnd"); return h.tally; }),
                new Call("bits kept in a long, acquiring", h -> { TALLY.getAndBitwiseAndAcquire(h, 3); return h.tally; },
                        h -> { TelemetryRegistry.intUpdateAsStatement(TALLY, h, 3, "getAndBitwiseAndAcquire"); return h.tally; }),
                new Call("bits kept in a long, releasing", h -> { TALLY.getAndBitwiseAndRelease(h, 3); return h.tally; },
                        h -> { TelemetryRegistry.intUpdateAsStatement(TALLY, h, 3, "getAndBitwiseAndRelease"); return h.tally; }),
                new Call("bits changed in a long", h -> { TALLY.getAndBitwiseXor(h, 3); return h.tally; },
                        h -> { TelemetryRegistry.intUpdateAsStatement(TALLY, h, 3, "getAndBitwiseXor"); return h.tally; }),
                new Call("bits changed in a long, acquiring", h -> { TALLY.getAndBitwiseXorAcquire(h, 3); return h.tally; },
                        h -> { TelemetryRegistry.intUpdateAsStatement(TALLY, h, 3, "getAndBitwiseXorAcquire"); return h.tally; }),
                new Call("bits changed in a long, releasing", h -> { TALLY.getAndBitwiseXorRelease(h, 3); return h.tally; },
                        h -> { TelemetryRegistry.intUpdateAsStatement(TALLY, h, 3, "getAndBitwiseXorRelease"); return h.tally; })));
        calls.addAll(List.of(
                new Call("a float set", h -> { WEIGHT.getAndSet(h, 3); return h.weight; },
                        h -> { TelemetryRegistry.intUpdateAsStatement(WEIGHT, h, 3, "getAndSet"); return h.weight; }),
                new Call("a float added to", h -> { WEIGHT.getAndAdd(h, 3); return h.weight; },
                        h -> { TelemetryRegistry.intUpdateAsStatement(WEIGHT, h, 3, "getAndAdd"); return h.weight; }),
                new Call("a float added to, releasing", h -> { WEIGHT.getAndAddRelease(h, 3); return h.weight; },
                        h -> { TelemetryRegistry.intUpdateAsStatement(WEIGHT, h, 3, "getAndAddRelease"); return h.weight; }),
                new Call("a double set to a long", h -> { MASS.getAndSet(h, 3L); return h.mass; },
                        h -> { TelemetryRegistry.longUpdateAsStatement(MASS, h, 3L, "getAndSet"); return h.mass; }),
                new Call("a long added to a double", h -> { MASS.getAndAdd(h, 3L); return h.mass; },
                        h -> { TelemetryRegistry.longUpdateAsStatement(MASS, h, 3L, "getAndAdd"); return h.mass; }),
                new Call("a long added to a double, releasing", h -> { MASS.getAndAddRelease(h, 3L); return h.mass; },
                        h -> { TelemetryRegistry.longUpdateAsStatement(MASS, h, 3L, "getAndAddRelease"); return h.mass; }),
                new Call("a long added to a double, acquiring", h -> { MASS.getAndAddAcquire(h, 3L); return h.mass; },
                        h -> { TelemetryRegistry.longUpdateAsStatement(MASS, h, 3L, "getAndAddAcquire"); return h.mass; }),
                new Call("a long added to a boxed one", h -> { BOXED_LONG.getAndAdd(h, 3L); return h.boxedLong; },
                        h -> { TelemetryRegistry.longUpdateAsStatement(BOXED_LONG, h, 3L, "getAndAdd"); return h.boxedLong; }),
                new Call("bits set in a double", h -> { MASS.getAndBitwiseOr(h, 3L); return h.mass; },
                        h -> { TelemetryRegistry.longUpdateAsStatement(MASS, h, 3L, "getAndBitwiseOr"); return h.mass; }),
                new Call("a long swapped", h -> TALLY.compareAndSet(h, 5, 6) + "" + h.tally,
                        h -> TelemetryRegistry.compareAndSetInt(TALLY, h, 5, 6) + "" + h.tally),
                new Call("a long not swapped", h -> TALLY.weakCompareAndSet(h, 4, 6) + "" + h.tally,
                        h -> TelemetryRegistry.weakCompareAndSetInt(TALLY, h, 4, 6) + "" + h.tally),
                new Call("a long exchanged", h -> { TALLY.compareAndExchange(h, 5, 6); return h.tally; },
                        h -> { TelemetryRegistry.intExchangeAsStatement(TALLY, h, 5, 6, "compareAndExchange"); return h.tally; }),
                new Call("a long exchanged, acquiring", h -> { TALLY.compareAndExchangeAcquire(h, 5, 6); return h.tally; },
                        h -> { TelemetryRegistry.intExchangeAsStatement(TALLY, h, 5, 6, "compareAndExchangeAcquire"); return h.tally; }),
                new Call("a long exchanged, releasing", h -> { TALLY.compareAndExchangeRelease(h, 5, 6); return h.tally; },
                        h -> { TelemetryRegistry.intExchangeAsStatement(TALLY, h, 5, 6, "compareAndExchangeRelease"); return h.tally; }),
                new Call("a float exchanged", h -> { WEIGHT.compareAndExchange(h, 5, 6); return h.weight; },
                        h -> { TelemetryRegistry.intExchangeAsStatement(WEIGHT, h, 5, 6, "compareAndExchange"); return h.weight; }),
                new Call("a double exchanged", h -> { MASS.compareAndExchange(h, 5L, 6L); return h.mass; },
                        h -> { TelemetryRegistry.longExchangeAsStatement(MASS, h, 5L, 6L, "compareAndExchange"); return h.mass; }),
                new Call("a double exchanged, acquiring", h -> { MASS.compareAndExchangeAcquire(h, 5L, 6L); return h.mass; },
                        h -> { TelemetryRegistry.longExchangeAsStatement(MASS, h, 5L, 6L, "compareAndExchangeAcquire"); return h.mass; }),
                new Call("a double exchanged, releasing", h -> { MASS.compareAndExchangeRelease(h, 5L, 6L); return h.mass; },
                        h -> { TelemetryRegistry.longExchangeAsStatement(MASS, h, 5L, 6L, "compareAndExchangeRelease"); return h.mass; }),
                new Call("a boxed long set where there was none", h -> { h.boxedLong = null; BOXED_LONG.getAndSet(h, 3L); return h.boxedLong; },
                        h -> { h.boxedLong = null; TelemetryRegistry.longUpdateAsStatement(BOXED_LONG, h, 3L, "getAndSet"); return h.boxedLong; }),
                new Call("a boxed long exchanged where there was none", h -> { h.boxedLong = null; BOXED_LONG.compareAndExchange(h, 5L, 6L); return h.boxedLong; },
                        h -> { h.boxedLong = null; TelemetryRegistry.longExchangeAsStatement(BOXED_LONG, h, 5L, 6L, "compareAndExchange"); return h.boxedLong; }),
                new Call("an int swapped for a long", h -> NUMBER.compareAndExchange(h, 1000L, 6L),
                        h -> TelemetryRegistry.compareAndExchangeLong(NUMBER, h, 1000L, 6L))));
        eachIsTheSame(calls.toArray(Call[]::new));
    }

    /** The number each field holds, or none where it can hold none. */
    private static Holder holding(@Nullable Object value) {
        Holder holder = new Holder();
        holder.boxedInt = value instanceof Integer number ? number : null;
        holder.boxedLong = value instanceof Integer || value instanceof Long ? Long.valueOf(((Number) value).longValue()) : null;
        holder.any = value;
        holder.anyNumber = value instanceof Number number ? number : null;
        holder.comparable = value instanceof Comparable<?> comparable ? comparable : null;
        holder.serializable = value instanceof Serializable serializable ? serializable : null;
        return holder;
    }

    /** What a call did: what it answered or threw, and what the fields hold after it. */
    private static String effectOf(Holder holder, Callable<Object> call) {
        Object outcome;
        try {
            outcome = call.call();
        } catch (InvocationTargetException e) {
            outcome = e.getCause().getClass().getName();
        } catch (Exception | Error e) {
            outcome = e.getClass().getName();
        }
        return named(outcome) + " " + List.of(holder.number, holder.tally, holder.weight, holder.mass, holder.small, holder.tiny,
                (int) holder.letter, holder.flag, holder.fixedInt, named(holder.boxedInt), named(holder.boxedLong), named(holder.any),
                named(holder.anyNumber), named(holder.comparable), named(holder.serializable), holder.text);
    }

    private static String named(@Nullable Object value) {
        return value == null ? "null" : value.getClass().getSimpleName() + ' ' + value;
    }

    /**
     * A call of a handle that is given numbers of {@code type}, or asks for one, and takes an {@code answer}: what the
     * JDK does with it, and what the hook does that the agent puts in its place.
     */
    private record Site(String form, Class<?> type, Class<?> answer) {

        private static final List<String> FORMS = Stream.concat(
                Stream.of(VarHandle.AccessMode.values()).map(VarHandle.AccessMode::methodName)
                        .filter(name -> !name.equals("get") && !name.equals("getOpaque")),
                Stream.of("getAndAddUnrelated", "getAndAddAcquireUnrelated", "getAndAddReleaseUnrelated")).toList();

        static List<Site> all() {
            List<Site> sites = new ArrayList<>();
            for (Class<?> type : List.of(int.class, long.class)) {
                for (String form : FORMS) {
                    if (form.startsWith("set")) {
                        sites.add(new Site(form, type, void.class));
                    } else if (form.endsWith("Volatile") || form.equals("getAcquire")) {
                        sites.add(new Site(form, type, type));
                    } else if (!form.startsWith("getAnd") && !form.startsWith("compareAndExchange")) {
                        sites.add(new Site(form, type, boolean.class));
                    } else {
                        for (Class<?> answer : new LinkedHashSet<>(List.of(type, void.class, Object.class, long.class))) {
                            sites.add(new Site(form, type, answer));
                        }
                    }
                }
            }
            return sites;
        }

        boolean swaps() {
            return form.contains("ompareAnd");
        }

        /** Whether whoever sees what it stored comes after it. */
        boolean publishes() {
            return !form.startsWith("getVolatile") && !form.contains("Acquire") && !form.equals("set") && !form.equals("setOpaque")
                    && !form.endsWith("Plain");
        }

        /**
         * Whether it comes after the store of what it found. An addition or a bitwise update does not say so: a counter
         * that every thread bumps would order all of them, and hide the races between them.
         */
        boolean reads() {
            return !form.startsWith("set") && !form.contains("Release") && !form.endsWith("Plain")
                    && (!form.startsWith("getAnd") || form.startsWith("getAndSet"));
        }

        private List<Class<?>> operands() {
            return Collections.nCopies(swaps() ? 2 : form.startsWith("getAnd") || form.startsWith("set") ? 1 : 0, type);
        }

        private List<Object> given(long expected, long update) {
            List<Object> numbers = new ArrayList<>();
            for (int left = operands().size(); left > 0; left--) {
                long number = left == 2 ? expected : update;
                numbers.add(type == int.class ? (Object) (int) number : (Object) number);
            }
            return numbers;
        }

        Object plain(VarHandle handle, @Nullable Object receiver, long expected, long update) throws Exception {
            MethodHandle invoker = MethodHandles.varHandleInvoker(VarHandle.AccessMode.valueFromMethodName(form.replace("Unrelated", "")),
                    MethodType.methodType(answer, Object.class).appendParameterTypes(operands()));
            List<Object> arguments = new ArrayList<>(Arrays.asList(handle, receiver));
            arguments.addAll(given(expected, update));
            return untilWon(() -> invoked(invoker, arguments));
        }

        Object woven(VarHandle handle, @Nullable Object receiver, long expected, long update) throws Exception {
            List<Class<?>> parameters = new ArrayList<>(List.of(VarHandle.class, Object.class));
            parameters.addAll(operands());
            List<Object> arguments = new ArrayList<>(Arrays.asList(handle, receiver));
            arguments.addAll(given(expected, update));
            boolean unrelated = form.endsWith("Unrelated");
            String hook = form.replace("Unrelated", "") + (type == int.class ? "Int" : "Long") + (unrelated ? "Unrelated" : "");
            if (answer != type && (form.startsWith("getAnd") || form.startsWith("compareAndExchange"))) {
                hook = type + (swaps() ? "Exchange" : "Update") + (answer == void.class ? "AsStatement" : answer == long.class ? "AsLong" : "AsObject");
                parameters.add(String.class);
                arguments.add(form);
            }
            Method method = TelemetryRegistry.class.getMethod(hook, parameters.toArray(Class[]::new));
            return untilWon(() -> method.invoke(null, arguments.toArray()));
        }

        /** A weak swap may fail for no reason, so it gets more than one try. */
        private Object untilWon(Callable<Object> call) throws Exception {
            Object answered = call.call();
            for (int tries = 0; tries < 100 && form.startsWith("weak") && Boolean.FALSE.equals(answered); tries++) {
                answered = call.call();
            }
            return answered;
        }

        @Override
        public String toString() {
            return form + " given " + type + " for " + answer.getSimpleName();
        }
    }

    @Test
    @DisplayName("every call of a handle with numbers does what the JDK's does, on a field of any type, whatever its answer is taken as")
    void everyFormOnEveryField() {
        Map<String, VarHandle> fields = new LinkedHashMap<>();
        fields.put("int", NUMBER);
        fields.put("long", TALLY);
        fields.put("float", WEIGHT);
        fields.put("double", MASS);
        fields.put("short", SMALL);
        fields.put("byte", TINY);
        fields.put("char", LETTER);
        fields.put("boolean", FLAG);
        fields.put("final int", FIXED_INT);
        fields.put("Integer", BOXED_INT);
        fields.put("Long", BOXED_LONG);
        fields.put("Number", ANY_NUMBER);
        fields.put("Comparable", COMPARABLE);
        fields.put("Serializable", SERIALIZABLE);
        fields.put("Object", ANY);
        fields.put("String", TEXT);
        List<String> differ = new ArrayList<>();
        int compared = 0;
        for (Site site : Site.all()) {
            for (Map.Entry<String, VarHandle> field : fields.entrySet()) {
                for (Object held : new Object[] {5, null, "a text", 5L, (short) 5, 'c', 5f}) {
                    for (UnaryOperator<Object> receiver : List.<UnaryOperator<Object>>of(h -> h, h -> null, h -> "no holder")) {
                        Holder one = holding(held);
                        Holder other = holding(held);
                        String jdk = effectOf(one, () -> site.plain(field.getValue(), receiver.apply(one), 5, 6));
                        String hook = effectOf(other, () -> site.woven(field.getValue(), receiver.apply(other), 5, 6));
                        compared++;
                        if (!jdk.equals(hook)) {
                            differ.add(site + ", the " + field.getKey() + " field of " + receiver.apply("a holder") + " holding " + held + ": "
                                    + jdk + " but " + hook);
                        }
                    }
                }
            }
        }
        assertTrue(compared > 50_000, "only " + compared + " calls");
        assertEquals("", differ.stream().limit(20).collect(Collectors.joining("\n")));
    }

    @Test
    @DisplayName("every call of a handle with numbers orders threads as its name says, whatever its answer is taken as")
    void everyFormOrders() throws Exception {
        Map<String, VarHandle> fields = new LinkedHashMap<>();
        fields.put("int", NUMBER);
        fields.put("long", TALLY);
        fields.put("Integer", BOXED_INT);
        fields.put("Long", BOXED_LONG);
        fields.put("Number", ANY_NUMBER);
        fields.put("Object", ANY);
        List<String> wrong = new ArrayList<>();
        int asked = 0;
        for (Site site : Site.all()) {
            for (Map.Entry<String, VarHandle> field : fields.entrySet()) {
                VarHandle handle = field.getValue();
                Object five = handle.varType() == long.class || site.type() == long.class ? (Object) 5L : (Object) 5;
                if (!answers(() -> site.plain(handle, fresh(handle, five), 5, 6))) {
                    continue;
                }
                asked++;
                String what = site + ", " + field.getKey() + " field";
                if (site.publishes() == reported(handle, five, h -> site.woven(handle, h, 5, 6), h -> readVolatile(handle, h))) {
                    wrong.add(what + (site.publishes() ? " is not seen to publish" : " publishes"));
                }
                if (site.reads() == reported(handle, five, h -> storeVolatile(handle, h, five), h -> site.woven(handle, h, 5, 6))) {
                    wrong.add(what + (site.reads() ? " is not ordered by what it found" : " is ordered by what it found"));
                }
                // A weak one may fail for no reason, so whoever is told that it did knows nothing of the field.
                if (site.swaps() && !site.form().startsWith("weak") && site.reads() == reported(handle, five, h -> storeVolatile(handle, h, five), h -> site.woven(handle, h, 8, 6))) {
                    wrong.add(what + (site.reads() ? " that lost is not ordered by what it found" : " that lost is ordered by what it found"));
                }
                if (site.swaps() && !reported(handle, five, h -> site.woven(handle, h, 8, 5), h -> readVolatile(handle, h))) {
                    wrong.add(what + " that lost is seen to publish");
                }
            }
        }
        assertTrue(asked > 250, "only " + asked + " calls the JDK makes");
        assertEquals("", String.join("\n", wrong));
    }

    /** A step with a holder's field. */
    @FunctionalInterface
    private interface Step {
        void take(Holder holder) throws Exception;
    }

    private static boolean answers(Callable<Object> call) {
        try {
            call.call();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static Holder fresh(VarHandle handle, Object held) {
        Holder holder = new Holder();
        handle.setVolatile(holder, held);
        return holder;
    }

    /** {@return whether the first thread's plain write before {@code store} races the second's use after {@code take}} */
    private static boolean reported(VarHandle handle, Object held, Step store, Step take) throws InterruptedException {
        Holder holder = fresh(handle, held);
        return reportedInTurn((box, detector) -> {
            write(box, detector);
            made(store, holder);
        }, (box, detector) -> {
            made(take, holder);
            use(box, detector);
        });
    }

    private static void made(Step step, Holder holder) {
        try {
            step.take(holder);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static void readVolatile(VarHandle handle, Holder holder) {
        Object found = handle.varType() == int.class ? (Object) TelemetryRegistry.getVolatileInt(handle, holder)
                : handle.varType() == long.class ? (Object) TelemetryRegistry.getVolatileLong(handle, holder)
                : TelemetryRegistry.getVolatileReferenceHandle(handle, holder);
        assertNotNull(found);
    }

    private static void storeVolatile(VarHandle handle, Holder holder, Object value) {
        if (handle.varType() == int.class) {
            TelemetryRegistry.setVolatileInt(handle, holder, (int) value);
        } else if (handle.varType() == long.class) {
            TelemetryRegistry.setVolatileLong(handle, holder, (long) value);
        } else {
            TelemetryRegistry.setVolatileReferenceHandle(handle, holder, value);
        }
    }

    private static Object invoked(MethodHandle plain, List<Object> arguments) throws Exception {
        try {
            return plain.invokeWithArguments(arguments);
        } catch (Exception | Error e) {
            throw e;
        } catch (Throwable e) {
            throw new AssertionError(e);
        }
    }

    @Test
    @DisplayName("a swap from 0 to 1 of a field that is no int answers as often as it is asked")
    void aSwapFromZeroOfAFieldThatIsNoInt() {
        eachIsTheSame(
                new Call("a float", h -> { h.weight = 0; return "" + WEIGHT.compareAndSet(h, 0, 1) + WEIGHT.compareAndSet(h, 0, 1); },
                        h -> { h.weight = 0; return "" + TelemetryRegistry.compareAndSetInt(WEIGHT, h, 0, 1)
                                + TelemetryRegistry.compareAndSetInt(WEIGHT, h, 0, 1); }),
                new Call("an Integer", h -> { h.boxedInt = 0; boolean first = BOXED_INT.compareAndSet(h, 0, 1); h.boxedInt = null;
                        return "" + first + BOXED_INT.compareAndSet(h, 0, 1); },
                        h -> { h.boxedInt = 0; boolean first = TelemetryRegistry.compareAndSetInt(BOXED_INT, h, 0, 1); h.boxedInt = null;
                                return "" + first + TelemetryRegistry.compareAndSetInt(BOXED_INT, h, 0, 1); }));
    }

    /** Lets a class be loaded without one its field is of. */
    private static final class Without extends ClassLoader {
        private final String missing;

        Without(Class<?> missing) {
            super(SwapHooksTest.class.getClassLoader());
            this.missing = missing.getName();
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.equals(missing)) {
                throw new ClassNotFoundException(name);
            }
            if (!name.equals(Optionally.class.getName())) {
                return super.loadClass(name, resolve);
            }
            Class<?> loaded = findLoadedClass(name);
            if (loaded != null) {
                return loaded;
            }
            try (InputStream in = SwapHooksTest.class.getResourceAsStream("/" + name.replace('.', '/') + ".class")) {
                byte[] bytes = in.readAllBytes();
                return defineClass(name, bytes, 0, bytes.length);
            } catch (IOException e) {
                throw new ClassNotFoundException(name, e);
            }
        }
    }

    /** On the class path when the class that has it was compiled, and not when it runs. */
    static final class Plugin {
    }

    static final class Optionally {
        static volatile Object current;
        volatile Object mine;
        Plugin plugin;

        static VarHandle shared() throws ReflectiveOperationException {
            return MethodHandles.lookup().findStaticVarHandle(Optionally.class, "current", Object.class);
        }

        static VarHandle own() throws ReflectiveOperationException {
            return MethodHandles.lookup().findVarHandle(Optionally.class, "mine", Object.class);
        }
    }

    @Test
    @DisplayName("a swap in a class with a field of a missing type works as it does without the agent")
    void aClassWithAFieldOfAMissingType() throws ReflectiveOperationException {
        Class<?> type = Class.forName(Optionally.class.getName(), true, new Without(Plugin.class));
        assertThrows(NoClassDefFoundError.class, type::getDeclaredFields, "the type is there");
        var constructor = type.getDeclaredConstructor();
        constructor.setAccessible(true);
        Object holder = constructor.newInstance();
        VarHandle shared = handle(type, "shared");
        VarHandle own = handle(type, "own");
        assertTrue(TelemetryRegistry.compareAndSetStaticReferenceHandle(shared, null, "a"));
        assertTrue(TelemetryRegistry.compareAndSetReferenceHandle(own, holder, null, "a"));
        assertEquals("a", shared.getVolatile());
    }

    private static VarHandle handle(Class<?> type, String name) throws ReflectiveOperationException {
        var made = type.getDeclaredMethod(name);
        made.setAccessible(true);
        return (VarHandle) made.invoke(null);
    }

    /** One reference slot that starts out holding {@code first}, reached through the hooks. */
    private record Watched(String what, Supplier<Object> read, Consumer<Object> store, BiPredicate<Object, Object> swap) {
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static List<Watched> watched(Object first) throws ReflectiveOperationException {
        AtomicReference<Object> atomic = new AtomicReference<>(first);
        AtomicReference<Object> acquired = new AtomicReference<>(first);
        AtomicReferenceArray<Object> array = new AtomicReferenceArray<>(new Object[] {first});
        AtomicReferenceFieldUpdater<Object, Object> updater = (AtomicReferenceFieldUpdater) BOX_UPDATER;
        AtomicStampedReference<Object> stamped = new AtomicStampedReference<>(first, 1);
        Object[] elements = {first};
        Object[] converted = {first};
        VarHandle converting = converting(OBJECTS, MethodHandles.identity(Object.class), MethodHandles.identity(Object.class));
        Holder updated = new Holder();
        Holder handled = new Holder();
        updated.box = (Box) first;
        handled.box = (Box) first;
        Holder.sharedBox = (Box) first;
        return List.of(
                new Watched("an AtomicReference", () -> TelemetryRegistry.getAtomicReference(atomic),
                        value -> TelemetryRegistry.setAtomicReference(atomic, value),
                        (from, to) -> TelemetryRegistry.compareAndSetAtomicReference(atomic, from, to)),
                new Watched("an AtomicReference, acquiring", () -> TelemetryRegistry.getAtomicReference(acquired),
                        value -> TelemetryRegistry.setAtomicReference(acquired, value),
                        (from, to) -> TelemetryRegistry.weakCompareAndSetAcquireAtomicReference(acquired, from, to)),
                new Watched("an AtomicReferenceArray", () -> TelemetryRegistry.getReferenceArray(array, 0),
                        value -> TelemetryRegistry.setReferenceArray(array, 0, value),
                        (from, to) -> TelemetryRegistry.compareAndSetReferenceArray(array, 0, from, to)),
                new Watched("an updater", () -> TelemetryRegistry.getReferenceUpdater(updater, updated),
                        value -> TelemetryRegistry.setReferenceUpdater(updater, updated, value),
                        (from, to) -> TelemetryRegistry.compareAndSetReferenceUpdater(updater, updated, from, to)),
                new Watched("a handle", () -> TelemetryRegistry.getVolatileReferenceHandle(BOX, handled),
                        value -> TelemetryRegistry.setVolatileReferenceHandle(BOX, handled, value),
                        (from, to) -> TelemetryRegistry.compareAndSetReferenceHandle(BOX, handled, from, to)),
                new Watched("a static handle", () -> TelemetryRegistry.getVolatileStaticReferenceHandle(SHARED_BOX),
                        value -> TelemetryRegistry.setVolatileStaticReferenceHandle(SHARED_BOX, value),
                        (from, to) -> TelemetryRegistry.compareAndSetStaticReferenceHandle(SHARED_BOX, from, to)),
                new Watched("an element", () -> TelemetryRegistry.getVolatileArrayReferenceHandle(OBJECTS, elements, 0),
                        value -> TelemetryRegistry.setVolatileArrayReferenceHandle(OBJECTS, elements, 0, value),
                        (from, to) -> TelemetryRegistry.compareAndSetArrayReferenceHandle(OBJECTS, elements, 0, from, to)),
                new Watched("an exchange through a converting handle",
                        () -> TelemetryRegistry.getVolatileArrayReferenceHandle(OBJECTS, converted, 0),
                        value -> TelemetryRegistry.setVolatileArrayReferenceHandle(OBJECTS, converted, 0, value),
                        (from, to) -> TelemetryRegistry.compareAndExchangeArrayReferenceHandle(converting, converted, 0, from, to) == from),
                new Watched("a stamped reference", () -> TelemetryRegistry.getStampedReference(stamped, new int[1]),
                        value -> TelemetryRegistry.setStampedReference(stamped, value, 1),
                        (from, to) -> TelemetryRegistry.compareAndSetStampedReference(stamped, from, to, 1, 1)));
    }

    /**
     * Another thread takes {@code first} out of the slot this thread read it from, changes it and puts it back; then
     * this thread swaps it out.
     *
     * @param before what this thread does to the slot before that, given what the slot holds
     * @return whether the detector calls that an A-B-A
     */
    private static boolean takenForAnAba(int kind, BiConsumer<Watched, Object> before)
            throws ReflectiveOperationException, InterruptedException {
        AsyncTestContext context = new AsyncTestContext(AsyncTestConfig.builder().detectABAProblem(true).build());
        Box first = new Box();
        Box second = new Box();
        Watched slot = watched(first).get(kind);
        AsyncTestContext.install(context);
        try {
            assertSame(first, slot.read().get());
            AtomicReference<Throwable> failed = new AtomicReference<>();
            run(failed, () -> {
                AsyncTestContext.install(context);
                try {
                    slot.store().accept(second);
                    first.value++;
                    slot.store().accept(first);
                } finally {
                    AsyncTestContext.uninstall();
                }
            });
            assertNull(failed.get());
            before.accept(slot, first);
            assertTrue(slot.swap().test(first, new Box()), slot.what());
            return AsyncTestContext.currentABAProblemDetector().analyzeABA().hasIssues();
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a swap that lost, or a store of its own, uses up a thread's read, so no later swap is an A-B-A by it")
    void aLostSwapAndAStoreUseUpTheRead() throws ReflectiveOperationException, InterruptedException {
        List<String> missed = new ArrayList<>();
        List<String> blamed = new ArrayList<>();
        List<Watched> slots = watched(new Box());
        for (int kind = 0; kind < slots.size(); kind++) {
            if (!takenForAnAba(kind, (slot, held) -> { })) {
                missed.add(slots.get(kind).what());
            }
            if (takenForAnAba(kind, (slot, held) -> assertFalse(slot.swap().test(new Box(), new Box()), slot.what()))) {
                blamed.add(slots.get(kind).what() + ", after a lost swap");
            }
            if (takenForAnAba(kind, (slot, held) -> slot.store().accept(held))) {
                blamed.add(slots.get(kind).what() + ", after a store of what it held");
            }
        }
        assertEquals(List.of(), missed, "without either it is one");
        assertEquals(List.of(), blamed);
    }

    @Test
    @DisplayName("a handle to a static field or to elements is not kept once the program lets it go")
    void aHandleIsLetGo() throws InterruptedException {
        Object[] slots = new Object[1];
        VarHandle handle = MethodHandles.arrayElementVarHandle(Object[].class).withInvokeExactBehavior();
        assertTrue(TelemetryRegistry.compareAndSetArrayReferenceHandle(handle, slots, 0, null, "a"));
        WeakReference<VarHandle> gone = new WeakReference<>(handle);
        handle = null;
        for (int i = 0; i < 100 && gone.get() != null; i++) {
            System.gc();
            Thread.sleep(20);
        }
        assertNull(gone.get());
    }

    private static void run(AtomicReference<Throwable> failed, Runnable body) throws InterruptedException {
        Thread thread = new Thread(body);
        thread.setUncaughtExceptionHandler((which, failure) -> failed.compareAndSet(null, failure));
        thread.start();
        thread.join();
    }
}
