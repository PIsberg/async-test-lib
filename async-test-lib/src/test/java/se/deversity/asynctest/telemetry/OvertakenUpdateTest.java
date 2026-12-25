package se.deversity.asynctest.telemetry;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import se.deversity.asynctest.diagnostics.HappensBefore;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A step of a counter that others move on and back while it is under way, a reader-writer lock whose last reader is about to
 * leave as another one comes and goes: the swap of the step finds the number it expects and wins, so the zero it stores comes
 * after what the others did, and so does whoever reads that zero.
 */
class OvertakenUpdateTest {

    static final class Fields {
        static final AtomicIntegerFieldUpdater<Fields> NUMBER = AtomicIntegerFieldUpdater.newUpdater(Fields.class, "number");
        static final AtomicLongFieldUpdater<Fields> WIDE = AtomicLongFieldUpdater.newUpdater(Fields.class, "wide");
        static final VarHandle NUMBER_HANDLE;
        static final VarHandle WIDE_HANDLE;
        static final VarHandle NARROW_HANDLE;

        static {
            try {
                NUMBER_HANDLE = MethodHandles.lookup().findVarHandle(Fields.class, "number", int.class);
                WIDE_HANDLE = MethodHandles.lookup().findVarHandle(Fields.class, "wide", long.class);
                NARROW_HANDLE = MethodHandles.lookup().findVarHandle(Fields.class, "narrow", short.class);
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
            TelemetryRegistry.atomicUpdaterBound(NUMBER, Fields.class.getName() + ".number");
            TelemetryRegistry.atomicUpdaterBound(WIDE, Fields.class.getName() + ".wide");
            TelemetryRegistry.varHandleBound(NUMBER_HANDLE, Fields.class.getName() + ".number");
            TelemetryRegistry.varHandleBound(WIDE_HANDLE, Fields.class.getName() + ".wide");
        }

        volatile int number;
        volatile long wide;
        volatile short narrow;
    }

    /** A counter, by the hooks for one of the ways to count in it. */
    private record Counter(String name, Runnable raise, Runnable lower, LongSupplier read) {
    }

    @BeforeEach
    void drainTelemetry() {
        TelemetryRegistry.start();
    }

    @AfterEach
    void stopTheDrain() {
        PublishingUpdates.setTestHookBeforeSwap(null);
        TelemetryRegistry.stop();
    }

    private static List<Counter> counters() {
        AtomicInteger number = new AtomicInteger();
        AtomicInteger updated = new AtomicInteger();
        AtomicLong wide = new AtomicLong();
        AtomicLong wideUpdated = new AtomicLong();
        AtomicIntegerArray numbers = new AtomicIntegerArray(2);
        AtomicLongArray wides = new AtomicLongArray(2);
        Fields added = new Fields();
        Fields replaced = new Fields();
        Fields handled = new Fields();
        return List.of(
                new Counter("AtomicInteger.decrementAndGet", () -> TelemetryRegistry.incrementAndGetAtomicInteger(number),
                        () -> TelemetryRegistry.decrementAndGetAtomicInteger(number), () -> TelemetryRegistry.getAtomicInteger(number)),
                new Counter("AtomicInteger.updateAndGet", () -> TelemetryRegistry.updateAndGetAtomicInteger(updated, n -> n + 1),
                        () -> TelemetryRegistry.updateAndGetAtomicInteger(updated, n -> n - 1), () -> TelemetryRegistry.getAtomicInteger(updated)),
                new Counter("AtomicLong.decrementAndGet", () -> TelemetryRegistry.incrementAndGetAtomicLong(wide),
                        () -> TelemetryRegistry.decrementAndGetAtomicLong(wide), () -> TelemetryRegistry.getAtomicLong(wide)),
                new Counter("AtomicLong.updateAndGet", () -> TelemetryRegistry.updateAndGetAtomicLong(wideUpdated, n -> n + 1),
                        () -> TelemetryRegistry.updateAndGetAtomicLong(wideUpdated, n -> n - 1), () -> TelemetryRegistry.getAtomicLong(wideUpdated)),
                new Counter("AtomicIntegerFieldUpdater.decrementAndGet", () -> TelemetryRegistry.incrementAndGetIntUpdater(Fields.NUMBER, added),
                        () -> TelemetryRegistry.decrementAndGetIntUpdater(Fields.NUMBER, added), () -> TelemetryRegistry.getIntUpdater(Fields.NUMBER, added)),
                new Counter("AtomicIntegerFieldUpdater.updateAndGet", () -> TelemetryRegistry.updateAndGetIntUpdater(Fields.NUMBER, replaced, n -> n + 1),
                        () -> TelemetryRegistry.updateAndGetIntUpdater(Fields.NUMBER, replaced, n -> n - 1),
                        () -> TelemetryRegistry.getIntUpdater(Fields.NUMBER, replaced)),
                new Counter("AtomicLongFieldUpdater.decrementAndGet", () -> TelemetryRegistry.incrementAndGetLongUpdater(Fields.WIDE, added),
                        () -> TelemetryRegistry.decrementAndGetLongUpdater(Fields.WIDE, added), () -> TelemetryRegistry.getLongUpdater(Fields.WIDE, added)),
                new Counter("AtomicLongFieldUpdater.updateAndGet", () -> TelemetryRegistry.updateAndGetLongUpdater(Fields.WIDE, replaced, n -> n + 1),
                        () -> TelemetryRegistry.updateAndGetLongUpdater(Fields.WIDE, replaced, n -> n - 1),
                        () -> TelemetryRegistry.getLongUpdater(Fields.WIDE, replaced)),
                new Counter("VarHandle.getAndAdd of an int", () -> TelemetryRegistry.getAndAddInt(Fields.NUMBER_HANDLE, handled, 1),
                        () -> TelemetryRegistry.getAndAddInt(Fields.NUMBER_HANDLE, handled, -1),
                        () -> TelemetryRegistry.getVolatileInt(Fields.NUMBER_HANDLE, handled)),
                new Counter("VarHandle.getAndAdd of a long", () -> TelemetryRegistry.getAndAddLong(Fields.WIDE_HANDLE, handled, 1),
                        () -> TelemetryRegistry.getAndAddLong(Fields.WIDE_HANDLE, handled, -1),
                        () -> TelemetryRegistry.getVolatileLong(Fields.WIDE_HANDLE, handled)),
                new Counter("VarHandle.getAndAdd of a short", () -> narrow("getAndAdd", handled, 1), () -> narrow("getAndAdd", handled, -1),
                        () -> narrow("getVolatile", handled)),
                new Counter("AtomicIntegerArray.decrementAndGet", () -> TelemetryRegistry.incrementAndGetAtomicIntegerArray(numbers, 0),
                        () -> TelemetryRegistry.decrementAndGetAtomicIntegerArray(numbers, 0), () -> TelemetryRegistry.getAtomicIntegerArray(numbers, 0)),
                new Counter("AtomicIntegerArray.updateAndGet", () -> TelemetryRegistry.updateAndGetAtomicIntegerArray(numbers, 1, n -> n + 1),
                        () -> TelemetryRegistry.updateAndGetAtomicIntegerArray(numbers, 1, n -> n - 1),
                        () -> TelemetryRegistry.getAtomicIntegerArray(numbers, 1)),
                new Counter("AtomicLongArray.decrementAndGet", () -> TelemetryRegistry.incrementAndGetAtomicLongArray(wides, 0),
                        () -> TelemetryRegistry.decrementAndGetAtomicLongArray(wides, 0), () -> TelemetryRegistry.getAtomicLongArray(wides, 0)),
                new Counter("AtomicLongArray.updateAndGet", () -> TelemetryRegistry.updateAndGetAtomicLongArray(wides, 1, n -> n + 1),
                        () -> TelemetryRegistry.updateAndGetAtomicLongArray(wides, 1, n -> n - 1),
                        () -> TelemetryRegistry.getAtomicLongArray(wides, 1)));
    }

    /** A call through a handle that the agent links to {@link HandleSites}. */
    private static long narrow(String form, Fields held, int... operands) {
        MethodType type = MethodType.methodType(short.class, VarHandle.class, Fields.class);
        MethodHandle call = HandleSites.link(MethodHandles.lookup(), form,
                operands.length == 0 ? type : type.appendParameterTypes(short.class)).getTarget();
        try {
            return operands.length == 0 ? (short) call.invokeExact(Fields.NARROW_HANDLE, held)
                    : (short) call.invokeExact(Fields.NARROW_HANDLE, held, (short) operands[0]);
        } catch (Throwable e) {
            throw new IllegalStateException(e);
        }
    }

    private static HappensBefore.Stamp onThread(Runnable before, Runnable after) {
        AtomicReference<HappensBefore.Stamp> at = new AtomicReference<>();
        Thread thread = new Thread(() -> {
            before.run();
            at.set(HappensBefore.current());
            after.run();
        });
        thread.start();
        try {
            thread.join();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
        return at.get();
    }

    @Test
    @DisplayName("whoever reads the number a step stored comes after those who moved it on and back while the step was under way")
    void aStepComesAfterThoseThatOvertookIt() {
        for (Counter count : counters()) {
            AtomicReference<HappensBefore.Stamp> overtaking = new AtomicReference<>();
            onThread(count.raise(), () -> { });
            onThread(() -> PublishingUpdates.setTestHookBeforeSwap(() -> {
                PublishingUpdates.setTestHookBeforeSwap(null);
                overtaking.set(onThread(count.raise(), count.lower()));
            }), count.lower());
            HappensBefore.Stamp reader = onThread(() -> assertEquals(0L, count.read().getAsLong(), count.name()), () -> { });

            assertSame(reader, HappensBefore.merged(reader, overtaking.get()), count.name() + ": nothing of the other thread's is missing");
        }
    }

    @Test
    @DisplayName("a lock let go of by a decrement orders nobody, though others that wait for it store their 1 while the step is under way")
    void aLockLetGoOfAmongWaitersOrdersNobody() {
        AtomicInteger lock = new AtomicInteger();
        AtomicReference<HappensBefore.Stamp> holding = new AtomicReference<>();
        onThread(() -> assertTrue(TelemetryRegistry.compareAndSetAtomicInteger(lock, 0, 1)), () -> {
            holding.set(HappensBefore.current());
            PublishingUpdates.setTestHookBeforeSwap(() -> {
                PublishingUpdates.setTestHookBeforeSwap(null);
                onThread(() -> assertEquals(1, TelemetryRegistry.getAndSetAtomicInteger(lock, 1)), () -> { });
            });
            TelemetryRegistry.decrementAndGetAtomicInteger(lock);
        });
        HappensBefore.Stamp taker = onThread(() -> assertTrue(TelemetryRegistry.compareAndSetAtomicInteger(lock, 0, 1)), () -> { });

        assertNotSame(taker, HappensBefore.merged(taker, holding.get()));
    }

    /** {@return whether whoever reads the number a step stored comes after the slow swap the step followed} */
    private static boolean isOrderedAfterASlowSwap() throws Exception {
        AtomicInteger number = new AtomicInteger(2);
        AtomicBoolean swapped = new AtomicBoolean();
        AtomicReference<HappensBefore.Stamp> swapping = new AtomicReference<>();
        Thread stepping = new Thread(() -> {
            while (!swapped.get()) {
                Thread.onSpinWait();
            }
            TelemetryRegistry.decrementAndGetAtomicInteger(number);
        });
        stepping.start();
        Thread swapper = new Thread(() -> {
            swapping.set(HappensBefore.current());
            HappensBefore.swappingValue(number, TelemetryRegistry.SLOT_VALUE, 1L, null);
            number.set(1);
            swapped.set(true); // the 1 is there, and its release still to come
            long deadline = System.nanoTime() + 200_000L; // less than a reader waits at most
            while (System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            HappensBefore.releaseVolatile(number, TelemetryRegistry.SLOT_VALUE, 1L);
            HappensBefore.swapEnded();
        });
        swapper.start();
        swapper.join();
        stepping.join();
        HappensBefore.Stamp reader = onThread(() -> assertEquals(0, TelemetryRegistry.getAtomicInteger(number)), () -> { });
        return reader == HappensBefore.merged(reader, swapping.get());
    }

    @Test
    @DisplayName("a step comes after the swap that stored the number it starts from, though that one has yet to say so")
    void aStepWaitsForTheSwapItFollows() throws Exception {
        int ordered = 0;
        for (int i = 0; i < 100; i++) {
            ordered += isOrderedAfterASlowSwap() ? 1 : 0;
        }

        // A machine under load can keep the swap from its release for longer than a step waits.
        assertTrue(ordered > 70, ordered + " of 100");
    }
}
