package se.deversity.asynctest.telemetry;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import se.deversity.asynctest.diagnostics.HeldLocks;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.function.IntBinaryOperator;
import java.util.function.IntUnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A number that a swap took from 0 to 1 is a lock, and whoever holds it lets go with any store of another number: a hook that
 * misses one leaves the lock in the held set, which hides races, and a hook that lets go on a store of 1 reports false ones.
 *
 * <p>The hooks are found by reflection and each is asked with numbers that leave 0, 1 and more. Pinned before
 * {@link TelemetryRegistry} is split (#2333), where each of them is a condition of its own.
 */
class SpinLockStoresTest {

    /** The field the handle and the updater name. */
    static final class Bean {
        volatile int busy;
    }

    private static final VarHandle HANDLE;

    static {
        try {
            HANDLE = MethodHandles.lookup().findVarHandle(Bean.class, "busy", int.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static final AtomicIntegerFieldUpdater<Bean> UPDATER = AtomicIntegerFieldUpdater.newUpdater(Bean.class, "busy");

    /**
     * What lets go only with a 0. An increment is how another thread says that it waits, and the lock is still the holder's
     * (#2290); a swap or a store on the atomic itself says no more than that.
     */
    private static final Set<String> ONLY_A_ZERO = new TreeSet<>(Set.of("compareAndSetAtomicInteger", "compareAndSetInt",
            "compareAndSetIntUpdater", "getAndIncrementAtomicInteger", "getAndIncrementAtomicIntegerUnrelated",
            "incrementAndGetAtomicInteger", "incrementAndGetAtomicIntegerUnrelated", "lazySetAtomicInteger",
            "lazySetAtomicIntegerUnrelated", "setAtomicInteger", "setAtomicIntegerUnrelated", "setOpaqueAtomicInteger",
            "setOpaqueAtomicIntegerUnrelated", "setPlainAtomicInteger", "setPlainAtomicIntegerUnrelated",
            "setReleaseAtomicInteger", "setReleaseAtomicIntegerUnrelated"));

    /**
     * What says nothing of a swap from another number than 1, not even to 0. That is enough: a hold counts only while its number
     * is 1, and whoever swaps in the next 1 is named as its holder.
     */
    private static final Set<String> ONLY_FROM_ONE = new TreeSet<>(Set.of("compareAndSetAtomicInteger", "compareAndSetInt",
            "compareAndSetIntUpdater"));

    /**
     * What lets go whatever it stores, a 1 included: a store through a handle or an updater, as one to the field itself. A
     * reentrant lock whose inner unlock stores the 1 is therefore not followed, one of the shapes #2292 lists.
     */
    private static final Set<String> ANY_STORE = new TreeSet<>(Set.of("lazySetIntUpdater", "setInt", "setIntUpdater",
            "setOpaqueInt", "setReleaseInt", "setVolatileInt"));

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

    /** A number, how to take it as a lock, and what a hook that works on it is called with first. */
    private interface Number {
        void take();

        void put(int value);

        int now();

        boolean held();

        List<Object> leading();
    }

    private static Number atomic() {
        AtomicInteger count = new AtomicInteger();
        return new Number() {
            @Override
            public void take() {
                assertTrue(TelemetryRegistry.compareAndSetAtomicInteger(count, 0, 1));
            }

            @Override
            public void put(int value) {
                count.set(value);
            }

            @Override
            public int now() {
                return count.get();
            }

            @Override
            public boolean held() {
                SpinLocks.Lock lock = SpinLocks.lockFor(count);
                return lock != null && HeldLocks.holds(lock);
            }

            @Override
            public List<Object> leading() {
                return List.of(count);
            }
        };
    }

    private static Number field(Object accessor) {
        Bean bean = new Bean();
        return new Number() {
            @Override
            public void take() {
                assertTrue(TelemetryRegistry.compareAndSetInt(HANDLE, bean, 0, 1));
            }

            @Override
            public void put(int value) {
                bean.busy = value;
            }

            @Override
            public int now() {
                return bean.busy;
            }

            @Override
            public boolean held() {
                SpinLocks.Lock lock = SpinLocks.lockFor(bean, SpinLocks.fieldOf(HANDLE));
                return lock != null && HeldLocks.holds(lock);
            }

            @Override
            public List<Object> leading() {
                return List.of(accessor, bean);
            }
        };
    }

    /** {@return the arguments after the first {@code from}, or {@code null} for a hook that takes something else} */
    private static List<Object> rest(Method hook, int from, int first, int second) {
        List<Object> rest = new ArrayList<>();
        for (int i = from; i < hook.getParameterCount(); i++) {
            Class<?> type = hook.getParameterTypes()[i];
            if (type == int.class) {
                rest.add(rest.isEmpty() ? first : second);
            } else if (type == IntUnaryOperator.class) {
                rest.add((IntUnaryOperator) value -> value + first);
            } else if (type == IntBinaryOperator.class) {
                rest.add((IntBinaryOperator) Integer::sum);
            } else {
                return null;
            }
        }
        return rest;
    }

    private static Number numberFor(Method hook) {
        Class<?>[] types = hook.getParameterTypes();
        if (types.length > 0 && types[0] == AtomicInteger.class) {
            return atomic();
        } else if (types.length > 1 && types[0] == AtomicIntegerFieldUpdater.class && types[1] == Object.class) {
            return field(UPDATER);
        } else if (types.length > 2 && types[0] == VarHandle.class && types[1] == Object.class && types[2] == int.class
                && !hook.getName().contains("Array")) {
            return field(HANDLE);
        }
        return null;
    }

    @Test
    @DisplayName("a store of 0 lets go of the lock its thread holds, and all but the named hooks let go with any number but 1")
    void whichStoresLetGoOfTheLock() throws Exception {
        Set<String> all = new TreeSet<>();
        Set<String> keptAtZero = new TreeSet<>();
        Set<String> keptAtMore = new TreeSet<>();
        Set<String> letGoAtOne = new TreeSet<>();
        for (Method hook : TelemetryRegistry.class.getMethods()) {
            if (!Modifier.isStatic(hook.getModifiers()) || numberFor(hook) == null) {
                continue;
            }
            for (int before = 0; before < 4; before++) {
                for (int first = -1; first < 3; first++) {
                    for (int second = -1; second < 3; second++) {
                        SpinLocks.resetForTesting();
                        HeldLocks.clear();
                        TelemetryRegistry.atomicUpdaterBound(UPDATER, SpinLocks.fieldOf(HANDLE)); // as the woven newUpdater does
                        Number number = numberFor(hook);
                        List<Object> arguments = new ArrayList<>(number.leading());
                        List<Object> rest = rest(hook, arguments.size(), first, second);
                        if (rest == null) {
                            continue;
                        }
                        arguments.addAll(rest);
                        number.take();
                        assertTrue(number.held(), "premise: the swap from 0 to 1 took it");
                        number.put(before); // behind the library's back, so the hook is the first to say something
                        hook.invoke(null, arguments.toArray());
                        if (number.now() == before) {
                            continue; // a read, a swap that lost, or a store that changed nothing
                        }
                        int left = number.now();
                        all.add(hook.getName());
                        number.put(1); // a hold is confirmed by its number, so what the hook said shows only at a 1
                        boolean held = number.held();
                        if (left == 1 && !held) {
                            letGoAtOne.add(hook.getName());
                        } else if (left != 1 && held) {
                            (left == 0 ? keptAtZero : keptAtMore).add(hook.getName());
                        }
                    }
                }
            }
        }

        assertEquals(ONLY_FROM_ONE, keptAtZero);
        assertEquals(ANY_STORE, letGoAtOne);
        assertEquals(ONLY_A_ZERO, keptAtMore);
        assertTrue(all.size() > 60, "premise: only " + all.size() + " hooks stored something: " + all);
    }
}
