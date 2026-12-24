package se.deversity.asynctest;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicMarkableReference;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;
import java.util.concurrent.atomic.AtomicStampedReference;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import se.deversity.asynctest.diagnostics.RaceConditionDetector;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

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

        final int fixedInt = Integer.parseInt("7");
        final long fixedLong = Long.parseLong("7");
        final Object fixed = new Object();
        volatile String text = "1000";
        volatile Box box;
        volatile int number = 1000;
        volatile long tally = 5;
        volatile Long boxedLong = 5L;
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
    private static final VarHandle SHARED;
    private static final VarHandle TEXTS = MethodHandles.arrayElementVarHandle(String[].class);
    private static final VarHandle OBJECTS = MethodHandles.arrayElementVarHandle(Object[].class);
    private static final MethodHandle TO_TEXT;
    private static final MethodHandle TO_NUMBER;
    private static final MethodHandle ONE_LESS;
    private static final MethodHandle ONE_MORE;

    private static final AtomicReferenceFieldUpdater<Holder, Box> BOX_UPDATER =
            AtomicReferenceFieldUpdater.newUpdater(Holder.class, Box.class, "box");

    static {
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            SHARED = lookup.findStaticVarHandle(Holder.class, "shared", String.class);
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
    void aSwapThroughAnAdaptedHandle() {
        VarHandle text = MethodHandles.filterValue(TEXT, TO_TEXT, TO_NUMBER);
        VarHandle shared = MethodHandles.filterValue(SHARED, TO_TEXT, TO_NUMBER);
        VarHandle texts = MethodHandles.filterValue(TEXTS, TO_TEXT, TO_NUMBER);
        VarHandle first = MethodHandles.insertCoordinates(texts, 1, 0);
        VarHandle next = MethodHandles.filterValue(NUMBER, ONE_LESS, ONE_MORE);
        Integer held = Integer.valueOf(1000);
        Integer other = Integer.valueOf(2000);
        eachIsTheSame(
                new Call("a field", h -> text.compareAndSet(h, held, other) + h.text,
                        h -> TelemetryRegistry.compareAndSetReferenceHandle(text, h, held, other) + h.text),
                new Call("a field, exchanged", h -> (Integer) text.compareAndExchange(h, held, other) + h.text,
                        h -> TelemetryRegistry.compareAndExchangeReferenceHandle(text, h, held, other) + h.text),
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

    /** Two swaps that expect the same: one of them wins, and the other then knows that it did. */
    private record Contest(BooleanSupplier writer, BooleanSupplier reader) {
    }

    /** Rounds per kind: enough for the one swap to land between the other's look at the slot and its attempt. */
    private static final int ROUNDS = 10_000;

    /**
     * In each round one thread writes a box and swaps, and another swaps and uses the box when it lost, since the
     * first had then won. {@return whether any of that was reported}
     */
    private static boolean losersReported(Supplier<Contest> kind) throws InterruptedException {
        RaceConditionDetector detector = new RaceConditionDetector();
        List<Contest> contests = new ArrayList<>();
        List<Box> boxes = new ArrayList<>();
        for (int round = 0; round < ROUNDS; round++) {
            contests.add(kind.get());
            boxes.add(new Box());
        }
        AtomicInteger arrivals = new AtomicInteger();
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread writer = new Thread(() -> {
            for (int round = 0; round < ROUNDS; round++) {
                Box box = boxes.get(round);
                meet(arrivals, round);
                box.value = 1;
                detector.recordFieldWrite(box, "value");
                contests.get(round).writer().getAsBoolean();
            }
        });
        Thread reader = new Thread(() -> {
            for (int round = 0; round < ROUNDS; round++) {
                Box box = boxes.get(round);
                meet(arrivals, round);
                if (!contests.get(round).reader().getAsBoolean()) {
                    detector.recordFieldRead(box, "value");
                    box.value++;
                    detector.recordFieldWrite(box, "value");
                }
            }
        });
        for (Thread thread : List.of(writer, reader)) {
            thread.setDaemon(true);
            thread.setUncaughtExceptionHandler((which, failure) -> failed.compareAndSet(null, failure));
            thread.start();
        }
        for (Thread thread : List.of(writer, reader)) {
            thread.join(60_000);
            assertFalse(thread.isAlive(), () -> "it did not finish: " + failed.get());
        }
        assertNull(failed.get());
        return detector.analyzeRaceConditions().hasIssues();
    }

    /** Lets both threads into a round at once; unwoven, so it orders nothing as far as the model knows. */
    private static void meet(AtomicInteger arrivals, int round) {
        arrivals.incrementAndGet();
        for (int spins = 0; arrivals.get() < 2 * (round + 1); spins++) {
            if (spins < 1_000) {
                Thread.onSpinWait();
            } else {
                Thread.yield();
            }
        }
    }

    @Test
    @DisplayName("a swap that lost to another comes after that one, also when it had just seen what it expected")
    void aLoserComesAfterWhoBeatIt() {
        Box mine = new Box();
        Box theirs = new Box();
        List<Runnable> kinds = new ArrayList<>(); // not the updaters: only with the agent can their field be told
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

    private static void run(AtomicReference<Throwable> failed, Runnable body) throws InterruptedException {
        Thread thread = new Thread(body);
        thread.setUncaughtExceptionHandler((which, failure) -> failed.compareAndSet(null, failure));
        thread.start();
        thread.join();
    }
}
