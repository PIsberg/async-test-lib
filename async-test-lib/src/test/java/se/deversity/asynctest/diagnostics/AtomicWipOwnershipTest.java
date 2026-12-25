package se.deversity.asynctest.diagnostics;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import se.deversity.asynctest.telemetry.TelemetryRegistry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The caller that raises a work-in-progress counter from zero owns what the loop touches until it
 * brings the counter back to zero (Reactor's and RxJava's drain loop). The thread that took it
 * before and gave it up released the zero, and the one that raises it from zero next takes it:
 * everything the earlier owner did is ordered before everything the later one does (#1952).
 */
class AtomicWipOwnershipTest {

    /** A thread's id and its clock at one moment. */
    private record Moment(long thread, HappensBefore.Stamp stamp) {
        static Moment now() {
            return new Moment(Thread.currentThread().threadId(), HappensBefore.current());
        }
    }

    private static Moment onThread(Consumer<AtomicReference<Moment>> body) throws InterruptedException {
        AtomicReference<Moment> out = new AtomicReference<>();
        Thread t = new Thread(() -> body.accept(out));
        t.start();
        t.join();
        return out.get();
    }

    @Test
    @DisplayName("a thread that raises the counter from zero is ordered after the one that brought it to zero")
    void raisingFromZeroTakesTheOwnershipTheLastOwnerGaveUp() throws Exception {
        AtomicInteger wip = new AtomicInteger();
        Moment owner = onThread(out -> {
            TelemetryRegistry.getAndIncrementAtomicInteger(wip);
            out.set(Moment.now()); // what the owner did inside the loop
            TelemetryRegistry.decrementAndGetAtomicInteger(wip);
        });
        Moment next = onThread(out -> {
            TelemetryRegistry.getAndIncrementAtomicInteger(wip);
            out.set(Moment.now());
        });

        assertTrue(HappensBefore.ordered(owner.thread(), owner.stamp(), next.thread(), next.stamp()),
                "the earlier owner's work is before the later owner's");
    }

    @Test
    @DisplayName("the same for an AtomicLong counter")
    void aLongCounterAlso() throws Exception {
        AtomicLong wip = new AtomicLong();
        Moment owner = onThread(out -> {
            TelemetryRegistry.getAndIncrementAtomicLong(wip);
            out.set(Moment.now());
            TelemetryRegistry.decrementAndGetAtomicLong(wip);
        });
        Moment next = onThread(out -> {
            TelemetryRegistry.getAndIncrementAtomicLong(wip);
            out.set(Moment.now());
        });

        assertTrue(HappensBefore.ordered(owner.thread(), owner.stamp(), next.thread(), next.stamp()));
    }

    @Test
    @DisplayName("a thread that raises a counter somebody still holds is not ordered after the holder")
    void raisingANonZeroCounterOrdersNothing() throws Exception {
        AtomicInteger wip = new AtomicInteger();
        Moment holder = onThread(out -> {
            TelemetryRegistry.getAndIncrementAtomicInteger(wip);
            out.set(Moment.now()); // still inside: the counter stays at 1
        });
        Moment skipper = onThread(out -> {
            TelemetryRegistry.getAndIncrementAtomicInteger(wip); // 1 to 2: queued behind the holder
            out.set(Moment.now());
        });

        assertFalse(HappensBefore.ordered(holder.thread(), holder.stamp(), skipper.thread(), skipper.stamp()),
                "the holder has not given the loop up, so nothing it does is before this thread's");
    }

    /** One kind of counter, through the hooks for it: raise by one, lower by one, swap one value for another, set and get-and-set. */
    private record Counter(String name, Runnable raise, Runnable lower, BiPredicate<Integer, Integer> swap, IntConsumer set,
                           IntConsumer exchange) {

        /** {@return the ways a thread that swapped a 1 into this slot stores the 0 again} */
        Map<String, Runnable> lettingGo() {
            Map<String, Runnable> ways = new LinkedHashMap<>();
            ways.put("set(0)", () -> set.accept(0));
            ways.put("a decrement", lower);
            ways.put("a swap from 1 to 0", () -> assertTrue(swap.test(1, 0)));
            ways.put("getAndSet(0)", () -> exchange.accept(0));
            return ways;
        }

        /** {@return a slot of each kind whose swap from 0 to 1 is known to take a lock; no lock is known by its long} */
        static List<Counter> locks() {
            List<Counter> locks = new ArrayList<>(all());
            locks.removeIf(slot -> "AtomicLong".equals(slot.name()));
            locks.add(Handled.slot());
            return locks;
        }

        /** {@return an {@code AtomicBoolean}, 1 for {@code true}, which holds {@code at} and says nothing of it} */
        static Counter flag(boolean at) {
            AtomicBoolean flag = new AtomicBoolean(at);
            Runnable off = () -> TelemetryRegistry.setAtomicBoolean(flag, false);
            return new Counter("AtomicBoolean", () -> TelemetryRegistry.setAtomicBoolean(flag, true), off,
                    (from, to) -> TelemetryRegistry.compareAndSetAtomicBoolean(flag, from == 1, to == 1),
                    value -> TelemetryRegistry.setAtomicBoolean(flag, value == 1),
                    value -> TelemetryRegistry.getAndSetAtomicBoolean(flag, value == 1));
        }

        static List<Counter> all() {
            AtomicInteger number = new AtomicInteger();
            AtomicLong wide = new AtomicLong();
            UpdaterWip counted = new UpdaterWip();
            return List.of(
                    new Counter("AtomicInteger", () -> TelemetryRegistry.incrementAndGetAtomicInteger(number),
                            () -> TelemetryRegistry.decrementAndGetAtomicInteger(number),
                            (from, to) -> TelemetryRegistry.compareAndSetAtomicInteger(number, from, to),
                            value -> TelemetryRegistry.setAtomicInteger(number, value),
                            value -> TelemetryRegistry.getAndSetAtomicInteger(number, value)),
                    new Counter("AtomicLong", () -> TelemetryRegistry.incrementAndGetAtomicLong(wide),
                            () -> TelemetryRegistry.decrementAndGetAtomicLong(wide),
                            (from, to) -> TelemetryRegistry.compareAndSetAtomicLong(wide, from, to),
                            value -> TelemetryRegistry.setAtomicLong(wide, value),
                            value -> TelemetryRegistry.getAndSetAtomicLong(wide, value)),
                    new Counter("AtomicIntegerFieldUpdater", () -> TelemetryRegistry.incrementAndGetIntUpdater(UpdaterWip.WIP, counted),
                            () -> TelemetryRegistry.decrementAndGetIntUpdater(UpdaterWip.WIP, counted),
                            (from, to) -> TelemetryRegistry.compareAndSetIntUpdater(UpdaterWip.WIP, counted, from, to),
                            value -> TelemetryRegistry.setIntUpdater(UpdaterWip.WIP, counted, value),
                            value -> TelemetryRegistry.getAndSetIntUpdater(UpdaterWip.WIP, counted, value)));
        }
    }

    /** A slot that is only swapped and stored, through a {@code VarHandle}. */
    static final class Handled {
        static final VarHandle STATE;

        static {
            try {
                STATE = MethodHandles.lookup().findVarHandle(Handled.class, "state", int.class);
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
            TelemetryRegistry.varHandleBound(STATE, Handled.class.getName() + ".state");
        }

        volatile int state;

        static Counter slot() {
            Handled held = new Handled();
            return new Counter("VarHandle", () -> TelemetryRegistry.getAndAddInt(STATE, held, 1),
                    () -> TelemetryRegistry.getAndAddInt(STATE, held, -1),
                    (from, to) -> TelemetryRegistry.compareAndSetInt(STATE, held, from, to),
                    value -> TelemetryRegistry.setVolatileInt(STATE, held, value),
                    value -> TelemetryRegistry.getAndSetInt(STATE, held, value));
        }
    }

    private static boolean ordered(Moment earlier, Moment later) {
        return HappensBefore.ordered(earlier.thread(), earlier.stamp(), later.thread(), later.stamp());
    }

    @Test
    @DisplayName("the next owner comes after the last one also when somebody else brought the counter to zero")
    void whoeverStepsBackLastBringsItToZero() throws Exception {
        for (Counter busy : Counter.all()) {
            Moment owner = onThread(out -> {
                busy.raise().run();
                out.set(Moment.now());
                Thread second = new Thread(busy.raise()); // not the first, so it will step back
                second.start();
                try {
                    second.join();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                busy.lower().run();
            });
            Moment steppedBack = onThread(out -> {
                out.set(Moment.now());
                busy.lower().run();
            });
            Moment next = onThread(out -> {
                busy.raise().run();
                out.set(Moment.now());
            });

            assertTrue(ordered(steppedBack, next), busy.name());
            assertTrue(ordered(owner, next), busy.name() + ": the owner let go of it before it was raised from zero");
        }
    }

    @Test
    @DisplayName("a claim by a swap from 0 to 1 comes after the store of the 0 once the slot has held another number")
    void aClaimOfASlotWithMoreStatesIsOrdered() throws Exception {
        List<Counter> slots = new ArrayList<>(Counter.all());
        slots.add(Handled.slot());
        for (Counter state : slots) {
            onThread(out -> {
                assertTrue(state.swap().test(0, 1)); // being filled
                state.set().accept(2);               // full
            });
            Moment emptied = onThread(out -> {
                assertTrue(state.swap().test(2, 3)); // being emptied
                out.set(Moment.now());
                state.set().accept(0);
            });
            Moment next = onThread(out -> {
                assertTrue(state.swap().test(0, 1));
                out.set(Moment.now());
            });

            assertTrue(ordered(emptied, next), state.name() + ": it found the slot empty");
        }
    }

    /** {@return the slots of {@link Counter#locks} and an {@code AtomicBoolean}, all of them free} */
    private static List<Counter> freeLocks() {
        List<Counter> locks = Counter.locks();
        locks.add(Counter.flag(false));
        return locks;
    }

    @Test
    @DisplayName("a swap from 0 to 1 takes a lock, which the lockset judges, however the last holder let go of it")
    void aLockIsNoHandOff() throws Exception {
        for (Counter lock : freeLocks()) {
            for (Map.Entry<String, Runnable> way : lock.lettingGo().entrySet()) {
                Moment holder = onThread(out -> {
                    out.set(Moment.now()); // what it did before it took the lock
                    assertTrue(lock.swap().test(0, 1));
                    way.getValue().run();
                });
                Moment next = onThread(out -> {
                    assertTrue(lock.swap().test(0, 1));
                    way.getValue().run();
                    out.set(Moment.now()); // what it does after it let go
                });

                assertFalse(ordered(holder, next), lock.name() + " let go of by " + way.getKey()
                        + ": another schedule has them the other way round");
            }
        }
    }

    @Test
    @DisplayName("whoever takes a lock comes after the thread that opened it, and after none of those that held it since")
    void aClaimOfWhatWasOpenedIsOrdered() throws Exception {
        Map<String, Consumer<Counter>> closings = new LinkedHashMap<>();
        closings.put("made closed", state -> { }); // by the constructor, which nobody sees
        closings.put("closed by a store of -1", state -> state.set().accept(-1));
        closings.put("closed by a store of 1", state -> state.set().accept(1));
        closings.put("closed by a swap of 0 for -1", state -> assertTrue(state.swap().test(0, -1)));
        closings.put("closed by a swap of 0 for 2", state -> assertTrue(state.swap().test(0, 2)));
        for (Map.Entry<String, Consumer<Counter>> closing : closings.entrySet()) {
            for (Counter state : Counter.locks()) {
                String name = state.name() + " " + closing.getKey();
                Moment opener = onThread(out -> {
                    closing.getValue().accept(state);
                    out.set(Moment.now());
                    state.set().accept(0);
                });
                assertEveryTakerComesAfter(opener, state, name);
            }
        }
    }

    @Test
    @DisplayName("so does whoever takes what a swap opened, or a flag somebody else let go of")
    void whateverOpensIt() throws Exception {
        for (Counter state : Counter.locks()) {
            state.set().accept(-1);
            Moment opener = onThread(out -> {
                out.set(Moment.now());
                assertTrue(state.swap().test(-1, 0));
            });
            assertEveryTakerComesAfter(opener, state, state.name() + " opened by a swap");
        }
        for (Counter lock : freeLocks()) {
            onThread(out -> assertTrue(lock.swap().test(0, 1)));
            Moment other = onThread(out -> {
                out.set(Moment.now());
                lock.set().accept(0); // handed to it by the one that took it
            });
            assertEveryTakerComesAfter(other, lock, lock.name() + " let go of by another thread");
        }
        Counter gate = Counter.flag(true);
        Moment opener = onThread(out -> {
            out.set(Moment.now());
            gate.set().accept(0);
        });
        assertEveryTakerComesAfter(opener, gate, "a gate made closed");
    }

    private static void assertEveryTakerComesAfter(Moment opener, Counter state, String name) throws InterruptedException {
        List<Moment> takers = new ArrayList<>();
        for (int i = 0; i < 6; i++) { // more than the field keeps releases
            takers.add(onThread(out -> {
                assertTrue(state.swap().test(0, 1));
                out.set(Moment.now());
                state.set().accept(0);
            }));
        }
        for (int i = 0; i < takers.size(); i++) {
            assertTrue(ordered(opener, takers.get(i)), name + ": taker " + i + " found it open");
            assertFalse(i > 0 && ordered(takers.get(i - 1), takers.get(i)),
                    name + ": another schedule has the two that lock it the other way round");
        }
    }

    /** What the calling thread has done by now, asked as the recording of an access does: first the lockset, then the clock. */
    private static Moment looks() {
        HeldLocks.anyHeld();
        return Moment.now();
    }

    @Test
    @DisplayName("an owner whose counter others count on comes after the last one, however many they are and whatever it does next")
    void anOwnerThatIsCountedOnIsOrdered() throws Exception {
        for (int others = 1; others <= 8; others++) {
            int raised = others;
            for (boolean tryFirst : new boolean[] {false, true}) {
                for (Counter busy : Counter.locks()) {
                    String name = busy.name() + ", counted on " + others + " times" + (tryFirst ? ", each after a swap that lost" : "");
                    Moment last = onThread(out -> {
                        assertTrue(busy.swap().test(0, 1));
                        out.set(looks());
                        busy.lower().run();
                    });
                    AtomicReference<Moment> lowered = new AtomicReference<>();
                    Moment owner = onThread(out -> {
                        assertTrue(busy.swap().test(0, 1));
                        for (int i = 0; i < raised; i++) {
                            elsewhere(() -> {
                                if (tryFirst) {
                                    assertFalse(busy.swap().test(0, 1));
                                }
                                busy.raise().run();
                            });
                        }
                        out.set(looks());
                        busy.lower().run();
                        lowered.set(looks());
                        busy.set().accept(0);
                    });

                    assertTrue(ordered(last, owner), name + ": no access of the owner is under a lock from there on");
                    assertTrue(ordered(last, lowered.get()), name + ": nor once it has counted down");
                }
            }
        }
    }

    @Test
    @DisplayName("so does one that takes any number of flags meanwhile, each set free once before, whether they are let go of or not")
    void anOwnerThatTakesOtherFlagsIsOrdered() throws Exception {
        for (int flags : new int[] {1, 8, 100}) {
            for (boolean countedFirst : new boolean[] {false, true}) {
                for (boolean cleared : new boolean[] {false, true}) {
                    Counter busy = Counter.locks().get(0);
                    List<Counter> scheduled = new ArrayList<>();
                    for (int i = 0; i < flags; i++) {
                        scheduled.add(Counter.flag(true));
                    }
                    Moment last = onThread(out -> {
                        scheduled.forEach(flag -> flag.set().accept(0));
                        assertTrue(busy.swap().test(0, 1));
                        out.set(looks());
                        busy.lower().run();
                    });
                    Moment owner = onThread(out -> {
                        assertTrue(busy.swap().test(0, 1));
                        if (countedFirst) {
                            elsewhere(busy.raise());
                        }
                        for (Counter flag : scheduled) {
                            assertTrue(flag.swap().test(0, 1));
                            if (cleared) {
                                elsewhere(() -> flag.set().accept(0));
                            }
                        }
                        if (!countedFirst) {
                            elsewhere(busy.raise());
                        }
                        out.set(looks());
                    });
                    assertTrue(ordered(last, owner), flags + " flags" + (cleared ? " that others clear" : "")
                            + ", counted on " + (countedFirst ? "before" : "after"));
                }
            }
        }
    }

    @Test
    @DisplayName("so does an owner that stores another number itself")
    void anOwnerThatCountsOnItselfIsOrdered() throws Exception {
        for (Counter state : Counter.locks()) {
            Map<String, Runnable> steps = new LinkedHashMap<>();
            steps.put("set(2)", () -> state.set().accept(2));
            steps.put("getAndSet(2)", () -> state.exchange().accept(2));
            steps.put("a swap from 1 to 2", () -> assertTrue(state.swap().test(1, 2)));
            steps.put("a raise", state.raise());
            for (Map.Entry<String, Runnable> step : steps.entrySet()) {
                Moment last = onThread(out -> {
                    assertTrue(state.swap().test(0, 1));
                    out.set(looks());
                    state.set().accept(0);
                });
                Moment owner = onThread(out -> {
                    assertTrue(state.swap().test(0, 1));
                    step.getValue().run();
                    out.set(looks());
                    state.set().accept(0);
                });
                assertTrue(ordered(last, owner), state.name() + ": " + step.getKey());
            }
        }
    }

    @Test
    @DisplayName("a token that is there while the slot holds a 1: whoever swaps the 1 for a 0 comes after the one that put it there")
    void aTokenIsHandedOn() throws Exception {
        for (Counter token : freeLocks()) {
            Map<String, Runnable> giving = new LinkedHashMap<>();
            giving.put("a swap from 0 to 1", () -> assertTrue(token.swap().test(0, 1)));
            giving.put("set(1)", () -> token.set().accept(1));
            giving.put("getAndSet(1)", () -> token.exchange().accept(1));
            giving.put("a raise", token.raise());
            for (Map.Entry<String, Runnable> give : giving.entrySet()) {
                token.set().accept(0);
                AtomicReference<Moment> other = new AtomicReference<>();
                Moment first = onThread(out -> {
                    assertTrue(token.swap().test(0, 1)); // puts it there
                    elsewhere(() -> {
                        assertTrue(token.swap().test(1, 0));
                        other.set(Moment.now());
                        give.getValue().run();
                    });
                    assertTrue(token.swap().test(1, 0));
                    out.set(Moment.now());
                });
                assertTrue(ordered(other.get(), first), token.name() + " given back by " + give.getKey());
            }
        }
    }

    @Test
    @DisplayName("a swap from 0 to 1 that finds another number comes after its store, and one that finds a held lock after nobody")
    void aClaimThatIsLost() throws Exception {
        for (Counter state : Counter.locks()) {
            for (int found : new int[] {2, -1, 1}) {
                Moment stored = onThread(out -> {
                    out.set(Moment.now());
                    state.set().accept(found);
                });
                Moment loser = onThread(out -> {
                    assertFalse(state.swap().test(0, 1));
                    out.set(Moment.now());
                });
                assertTrue(ordered(stored, loser), state.name() + " holds a " + found);
            }
        }
        for (Counter lock : freeLocks()) {
            Moment holder = onThread(out -> {
                out.set(Moment.now());
                assertTrue(lock.swap().test(0, 1));
            });
            Moment loser = onThread(out -> {
                assertFalse(lock.swap().test(0, 1));
                out.set(Moment.now());
            });
            assertFalse(ordered(holder, loser), lock.name() + ": another schedule has it take the lock first");
        }
    }

    @Test
    @DisplayName("a flag taken by getAndSet(true) is a lock to whoever takes it by a swap next")
    void aFlagIsTakenEitherWay() throws Exception {
        AtomicBoolean flag = new AtomicBoolean();
        Moment holder = onThread(out -> {
            out.set(Moment.now());
            assertFalse(TelemetryRegistry.getAndSetAtomicBoolean(flag, true));
            TelemetryRegistry.setAtomicBoolean(flag, false);
        });
        Moment next = onThread(out -> {
            assertTrue(TelemetryRegistry.compareAndSetAtomicBoolean(flag, false, true));
            out.set(Moment.now());
        });
        assertFalse(ordered(holder, next), "another schedule has them the other way round");
    }

    @Test
    @DisplayName("a lock is one while others try to take it, and a drain loop's counter while others only count on it is none")
    void whatOthersDoWhileItIsHeld() throws Exception {
        for (Counter lock : freeLocks()) {
            Moment holder = onThread(out -> {
                out.set(Moment.now());
                assertTrue(lock.swap().test(0, 1));
                elsewhere(() -> assertFalse(lock.swap().test(0, 1)));
                elsewhere(() -> lock.exchange().accept(1)); // finds the 1 and stores another one
                lock.set().accept(0);
            });
            Moment next = onThread(out -> {
                assertTrue(lock.swap().test(0, 1));
                out.set(Moment.now());
            });
            assertFalse(ordered(holder, next), lock.name());
        }
        for (Counter busy : Counter.locks()) {
            Moment owner = onThread(out -> {
                assertTrue(busy.swap().test(0, 1));
                elsewhere(busy.raise()); // no access of the owner is under a lock from here on
                out.set(Moment.now());
                busy.lower().run();
                busy.lower().run();
            });
            Moment next = onThread(out -> {
                assertTrue(busy.swap().test(0, 1));
                out.set(Moment.now());
            });
            assertTrue(ordered(owner, next), busy.name());
        }
    }

    private static void elsewhere(Runnable what) {
        Thread thread = new Thread(what);
        thread.start();
        try {
            thread.join();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("a claim by a swap from 0 to 1 comes after the thread that let go of the counter by lowering it")
    void aClaimOfACounterIsOrdered() throws Exception {
        for (Counter busy : Counter.all()) {
            Moment counted = onThread(out -> {
                busy.raise().run();
                out.set(Moment.now());
                busy.lower().run();
            });
            Moment claimed = onThread(out -> {
                assertTrue(busy.swap().test(0, 1));
                out.set(Moment.now());
            });

            assertTrue(ordered(counted, claimed), busy.name());
        }
    }

    /** A write inside the drain loop, as the validator sees it. */
    private record Write(long thread, HappensBefore.Stamp stamp) implements HappensBefore.Access {
        public long orderThread() { return thread; }
        public boolean orderWrite() { return true; }
        public HappensBefore.Stamp orderStamp() { return stamp; }
    }

    @Test
    @DisplayName("every access made inside a contended drain loop is ordered after the one before it")
    void aContendedDrainLoopIsOneChain() throws Exception {
        AtomicInteger wip = new AtomicInteger();
        java.util.List<Write> trace = new java.util.ArrayList<>();
        Thread[] threads = new Thread[8];
        for (int i = 0; i < threads.length; i++) {
            threads[i] = new Thread(() -> {
                for (int n = 0; n < 500; n++) {
                    if (TelemetryRegistry.getAndIncrementAtomicInteger(wip) != 0) {
                        continue;
                    }
                    do {
                        trace.add(new Write(Thread.currentThread().threadId(), HappensBefore.current()));
                    } while (TelemetryRegistry.decrementAndGetAtomicInteger(wip) != 0);
                }
            });
        }
        for (Thread t : threads) { t.start(); }
        for (Thread t : threads) { t.join(); }

        assertTrue(trace.size() > 1, "the loop ran");
        assertTrue(HappensBefore.everyConflictOrdered(trace, true),
                "the drain loop's owner is alone in it, so its accesses form one chain");
    }

    /** rsocket-java's guard, reduced: the work-in-progress count in the low 32 bits of a volatile long. */
    static final class PackedState {
        static final long WIP = 0xFFFF_FFFFL;
        static final AtomicLongFieldUpdater<PackedState> STATE =
                AtomicLongFieldUpdater.newUpdater(PackedState.class, "state");

        static {
            TelemetryRegistry.atomicUpdaterBound(STATE, PackedState.class.getName() + ".state");
        }

        /** A flag in the high half, so the count's zero is not the field's. */
        volatile long state = 1L << 32;

        /** {@return whether the caller raised the count from zero and so owns the loop} */
        boolean enter() {
            long previous;
            do {
                previous = state;
            } while (!TelemetryRegistry.compareAndSetLongUpdater(STATE, this, previous, previous + 1));
            return (previous & WIP) == 0;
        }

        /** Brings the count back to zero, as rsocket's done() does once nothing more came in. */
        void leave() {
            long current = state;
            TelemetryRegistry.compareAndSetLongUpdater(STATE, this, current, current & ~WIP);
        }
    }

    @Test
    @DisplayName("a compare-and-set that raises a packed count from zero is ordered after the one that cleared it")
    void aPackedCountOnALongUpdaterAlso() throws Exception {
        PackedState packed = new PackedState();
        Moment owner = onThread(out -> {
            assertTrue(packed.enter());
            out.set(Moment.now());
            packed.leave();
        });
        Moment next = onThread(out -> {
            assertTrue(packed.enter());
            out.set(Moment.now());
        });

        assertTrue(HappensBefore.ordered(owner.thread(), owner.stamp(), next.thread(), next.stamp()),
                "the earlier owner cleared the count, the later one raised it from zero");
    }

    @Test
    @DisplayName("a compare-and-set that raises a packed count somebody holds orders nothing")
    void raisingAHeldPackedCountOrdersNothing() throws Exception {
        PackedState packed = new PackedState();
        Moment holder = onThread(out -> {
            assertTrue(packed.enter());
            out.set(Moment.now()); // still inside: the count stays at 1
        });
        Moment skipper = onThread(out -> {
            assertFalse(packed.enter()); // 1 to 2: queued behind the holder
            out.set(Moment.now());
        });

        assertFalse(HappensBefore.ordered(holder.thread(), holder.stamp(), skipper.thread(), skipper.stamp()),
                "the holder has not given the loop up");
    }

    /** Reactor's guard: a volatile int counted through an updater. */
    static final class UpdaterWip {
        static final AtomicIntegerFieldUpdater<UpdaterWip> WIP =
                AtomicIntegerFieldUpdater.newUpdater(UpdaterWip.class, "wip");

        static {
            TelemetryRegistry.atomicUpdaterBound(WIP, UpdaterWip.class.getName() + ".wip");
        }

        volatile int wip;
    }

    @Test
    @DisplayName("the same for a counter on an AtomicIntegerFieldUpdater, Reactor's drain loop")
    void anIntUpdaterCounterAlso() throws Exception {
        UpdaterWip guard = new UpdaterWip();
        Moment owner = onThread(out -> {
            TelemetryRegistry.getAndIncrementIntUpdater(UpdaterWip.WIP, guard);
            out.set(Moment.now());
            TelemetryRegistry.decrementAndGetIntUpdater(UpdaterWip.WIP, guard);
        });
        Moment next = onThread(out -> {
            TelemetryRegistry.getAndIncrementIntUpdater(UpdaterWip.WIP, guard);
            out.set(Moment.now());
        });

        assertTrue(HappensBefore.ordered(owner.thread(), owner.stamp(), next.thread(), next.stamp()));
    }
}
