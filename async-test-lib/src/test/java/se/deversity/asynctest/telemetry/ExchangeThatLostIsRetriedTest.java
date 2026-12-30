package se.deversity.asynctest.telemetry;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import se.deversity.asynctest.diagnostics.HeldLocks;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.BiPredicate;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * An exchange that answers with the reference it expected has happened.
 *
 * <p>{@link TelemetryRegistry} makes each {@code compareAndExchange} of a reference of a swap and, when that lost, a read. The slot can
 * hold the expected reference again by the time of the read, and that answer would tell the caller that its value is in the slot. Such
 * an exchange is tried again. Here a second thread moves the slot between two references all the time, so that this happens often; when
 * it does not, the test holds all the same. Pinned before the class is split (#2333).
 */
class ExchangeThatLostIsRetriedTest {

    private static final int EXCHANGES = 20_000;
    private static final Object FREE = "free";
    private static final Object BUSY = "busy";
    private static final Object MINE = "mine";

    static volatile Object staticSlot;

    static final class Holder {
        volatile Object slot = FREE;
    }

    private static final VarHandle FIELD;
    private static final VarHandle STATIC;
    private static final VarHandle ELEMENT = MethodHandles.arrayElementVarHandle(Object[].class);

    static {
        try {
            FIELD = MethodHandles.lookup().findVarHandle(Holder.class, "slot", Object.class);
            STATIC = MethodHandles.lookup().findStaticVarHandle(ExchangeThatLostIsRetriedTest.class, "staticSlot", Object.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** What a hook is called with first, and the slot it then works on, reached without the library. */
    private record Slot(List<Object> leading, BiPredicate<Object, Object> swap, Supplier<Object> read) {
    }

    private static Slot slotFor(Method hook) {
        Class<?>[] types = hook.getParameterTypes();
        if (types[0] == AtomicReference.class) {
            AtomicReference<Object> slot = new AtomicReference<>(FREE);
            return new Slot(List.of(slot), slot::compareAndSet, slot::get);
        } else if (types[0] == AtomicReferenceArray.class) {
            AtomicReferenceArray<Object> slots = new AtomicReferenceArray<>(new Object[] {BUSY, FREE});
            return new Slot(List.of(slots, 1), (from, to) -> slots.compareAndSet(1, from, to), () -> slots.get(1));
        } else if (types.length == 3) {
            staticSlot = FREE;
            return new Slot(List.of(STATIC), (from, to) -> STATIC.compareAndSet(from, to), () -> staticSlot);
        } else if (types.length == 4) {
            Holder holder = new Holder();
            return new Slot(List.of(FIELD, holder), (from, to) -> FIELD.compareAndSet(holder, from, to), () -> holder.slot);
        }
        Object[] array = {BUSY, FREE};
        return new Slot(List.of(ELEMENT, array, 1), (from, to) -> ELEMENT.compareAndSet(array, 1, from, to),
                () -> ELEMENT.getVolatile(array, 1));
    }

    @BeforeEach
    void drainWhatTheHooksPublish() {
        TelemetryRegistry.start();
    }

    @AfterEach
    void stopDraining() {
        TelemetryRegistry.stop();
        SpinLocks.resetForTesting();
        HeldLocks.clear();
    }

    @TestFactory
    @DisplayName("an exchange answers with what it expected only when its value is in the slot")
    Stream<DynamicTest> theAnswerSaysWhetherTheValueIsInTheSlot() {
        List<Method> hooks = Arrays.stream(TelemetryRegistry.class.getMethods())
                .filter(hook -> hook.getName().startsWith("compareAndExchange") && hook.getReturnType() == Object.class).toList();
        assertEquals(15, hooks.size(), "the reference forms: " + hooks);
        return hooks.stream().map(hook -> DynamicTest.dynamicTest(hook.getName(), () -> exchangeWhileTheSlotMoves(hook)));
    }

    private static void exchangeWhileTheSlotMoves(Method hook) throws Exception {
        Slot slot = slotFor(hook);
        List<Object> arguments = new ArrayList<>(slot.leading());
        arguments.add(FREE);
        arguments.add(MINE);
        AtomicBoolean done = new AtomicBoolean();
        Thread mover = new Thread(() -> {
            while (!done.get()) {
                slot.swap().test(FREE, BUSY);
                slot.swap().test(BUSY, FREE);
            }
        }, "mover");
        mover.start();
        try {
            for (int i = 0; i < EXCHANGES; i++) {
                if (hook.invoke(null, arguments.toArray()) == FREE) {
                    assertSame(MINE, slot.read().get(), "it said that it stored the value, and the slot has another");
                    slot.swap().test(MINE, FREE);
                }
            }
        } finally {
            done.set(true);
            mover.join();
        }
    }
}
