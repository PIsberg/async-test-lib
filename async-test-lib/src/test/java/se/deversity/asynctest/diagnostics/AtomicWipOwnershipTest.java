package se.deversity.asynctest.diagnostics;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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

    @Test
    @DisplayName("a caller that raises any counter from zero comes after the last owner, and one that raises it further after nobody (#2292)")
    void onlyARaiseFromZeroTakesTheLoop() throws Exception {
        for (Counter busy : Counter.all()) {
            Moment first = onThread(out -> {
                busy.raise().run();
                out.set(Moment.now());
                busy.lower().run();
            });
            Moment owner = onThread(out -> {
                busy.raise().run();
                out.set(Moment.now()); // still inside: the counter stays at 1
            });
            Moment skipper = onThread(out -> {
                busy.raise().run(); // 1 to 2: queued behind the owner
                out.set(Moment.now());
            });

            assertTrue(ordered(first, owner), busy.name() + ": the first owner gave the loop up");
            assertFalse(ordered(owner, skipper), busy.name() + ": the owner has not given the loop up");
        }
    }

    @Test
    @DisplayName("one that swaps a handle's count down to zero gives the loop up, and one that swaps it up from zero takes it (#2292)")
    void aHandlesCountIsSwappedEitherWay() throws Exception {
        for (Counter busy : List.of(Handled.slot(), Handled.wideSlot())) {
            Moment first = onThread(out -> {
                busy.raise().run();
                busy.raise().run();
                out.set(Moment.now());
                assertTrue(busy.swap().test(2, 0)); // done with all it had been asked for
            });
            Moment second = onThread(out -> {
                busy.raise().run();
                out.set(Moment.now());
                busy.lower().run();
            });
            Moment third = onThread(out -> {
                assertTrue(busy.swap().test(0, 2));
                out.set(Moment.now());
            });

            assertTrue(ordered(first, second), busy.name());
            assertTrue(ordered(second, third), busy.name());
        }
    }

    @Test
    @DisplayName("an acquiring raise takes the loop that a releasing step gave up; a releasing raise and an acquiring step do neither (#2292)")
    void eachSideOfAHandlesUpdateDoesItsHalf() throws Exception {
        /* what raises a count, or sets its bit, and what undoes that: of both sides, acquiring only, releasing only */
        record Forms(String name, List<Consumer<Handled>> enter, List<Consumer<Handled>> leave) { }
        List<Forms> all = List.of(
                new Forms("int add", List.of(h -> TelemetryRegistry.getAndAddInt(Handled.STATE, h, 1),
                                h -> TelemetryRegistry.getAndAddAcquireInt(Handled.STATE, h, 1), h -> TelemetryRegistry.getAndAddReleaseInt(Handled.STATE, h, 1)),
                        List.of(h -> TelemetryRegistry.getAndAddInt(Handled.STATE, h, -1),
                                h -> TelemetryRegistry.getAndAddAcquireInt(Handled.STATE, h, -1), h -> TelemetryRegistry.getAndAddReleaseInt(Handled.STATE, h, -1))),
                new Forms("long add", List.of(h -> TelemetryRegistry.getAndAddLong(Handled.WIDE, h, 1L),
                                h -> TelemetryRegistry.getAndAddAcquireLong(Handled.WIDE, h, 1L), h -> TelemetryRegistry.getAndAddReleaseLong(Handled.WIDE, h, 1L)),
                        List.of(h -> TelemetryRegistry.getAndAddLong(Handled.WIDE, h, -1L),
                                h -> TelemetryRegistry.getAndAddAcquireLong(Handled.WIDE, h, -1L), h -> TelemetryRegistry.getAndAddReleaseLong(Handled.WIDE, h, -1L))),
                new Forms("int or, and", List.of(h -> TelemetryRegistry.getAndBitwiseOrInt(Handled.STATE, h, 1),
                                h -> TelemetryRegistry.getAndBitwiseOrAcquireInt(Handled.STATE, h, 1), h -> TelemetryRegistry.getAndBitwiseOrReleaseInt(Handled.STATE, h, 1)),
                        List.of(h -> TelemetryRegistry.getAndBitwiseAndInt(Handled.STATE, h, ~1),
                                h -> TelemetryRegistry.getAndBitwiseAndAcquireInt(Handled.STATE, h, ~1), h -> TelemetryRegistry.getAndBitwiseAndReleaseInt(Handled.STATE, h, ~1))),
                new Forms("long or, and", List.of(h -> TelemetryRegistry.getAndBitwiseOrLong(Handled.WIDE, h, 1L),
                                h -> TelemetryRegistry.getAndBitwiseOrAcquireLong(Handled.WIDE, h, 1L), h -> TelemetryRegistry.getAndBitwiseOrReleaseLong(Handled.WIDE, h, 1L)),
                        List.of(h -> TelemetryRegistry.getAndBitwiseAndLong(Handled.WIDE, h, ~1L),
                                h -> TelemetryRegistry.getAndBitwiseAndAcquireLong(Handled.WIDE, h, ~1L), h -> TelemetryRegistry.getAndBitwiseAndReleaseLong(Handled.WIDE, h, ~1L))),
                new Forms("int xor", List.of(h -> TelemetryRegistry.getAndBitwiseXorInt(Handled.STATE, h, 1),
                                h -> TelemetryRegistry.getAndBitwiseXorAcquireInt(Handled.STATE, h, 1), h -> TelemetryRegistry.getAndBitwiseXorReleaseInt(Handled.STATE, h, 1)),
                        List.of(h -> TelemetryRegistry.getAndBitwiseXorInt(Handled.STATE, h, 1),
                                h -> TelemetryRegistry.getAndBitwiseXorAcquireInt(Handled.STATE, h, 1), h -> TelemetryRegistry.getAndBitwiseXorReleaseInt(Handled.STATE, h, 1))),
                new Forms("long xor", List.of(h -> TelemetryRegistry.getAndBitwiseXorLong(Handled.WIDE, h, 1L),
                                h -> TelemetryRegistry.getAndBitwiseXorAcquireLong(Handled.WIDE, h, 1L), h -> TelemetryRegistry.getAndBitwiseXorReleaseLong(Handled.WIDE, h, 1L)),
                        List.of(h -> TelemetryRegistry.getAndBitwiseXorLong(Handled.WIDE, h, 1L),
                                h -> TelemetryRegistry.getAndBitwiseXorAcquireLong(Handled.WIDE, h, 1L), h -> TelemetryRegistry.getAndBitwiseXorReleaseLong(Handled.WIDE, h, 1L))));
        int acquiring = 1;
        int releasing = 2;
        for (Forms form : all) {
            for (int in = 0; in < 3; in++) {
                for (int out = 0; out < 3; out++) {
                    Handled held = new Handled();
                    Consumer<Handled> enter = form.enter().get(in);
                    Consumer<Handled> leave = form.leave().get(out);
                    Moment first = onThread(moment -> {
                        enter.accept(held);
                        moment.set(Moment.now());
                        leave.accept(held);
                    });
                    Moment next = onThread(moment -> {
                        enter.accept(held);
                        moment.set(Moment.now());
                    });

                    assertEquals(in != releasing && out != acquiring, ordered(first, next),
                            form.name() + ", in by form " + in + " and out by form " + out);
                }
            }
        }
    }

    @Test
    @DisplayName("a raise from the 0 that a store left comes after who stored it, whoever else was counted meanwhile (#2292)")
    void theOwnerLetsGoWithAStore() throws Exception {
        for (Counter busy : Counter.all()) {
            for (Map.Entry<String, Runnable> stores : Map.<String, Runnable>of("set(0)", () -> busy.set().accept(0),
                    "getAndSet(0)", () -> busy.exchange().accept(0)).entrySet()) {
                String name = busy.name() + ", " + stores.getKey();
                AtomicReference<Moment> after = new AtomicReference<>();
                Moment owner = onThread(out -> {
                    busy.raise().run();
                    out.set(Moment.now());
                    try {
                        onThread(skipped -> busy.raise().run()); // finds the 1 and goes away
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                    stores.getValue().run();
                    HappensBefore.release(new Object()); // what follows is no longer what the 0 published
                    after.set(Moment.now());
                });
                Moment next = onThread(out -> {
                    busy.raise().run();
                    out.set(Moment.now());
                });
                Moment skipper = onThread(out -> {
                    busy.raise().run();
                    out.set(Moment.now());
                });
                busy.set().accept(0);

                assertTrue(ordered(owner, next), name + ": it could enter since the owner had stored the 0");
                assertFalse(ordered(after.get(), next), name + ": the owner went on after it had let go");
                assertFalse(ordered(next, skipper), name + ": the counter was not at 0");
            }
        }
    }

    @Test
    @DisplayName("a counter that a function or an array's element keeps hands the loop over as an increment does (#2292)")
    void functionsAndElementsCountToo() throws Exception {
        AtomicInteger number = new AtomicInteger();
        AtomicLong wide = new AtomicLong();
        AtomicIntegerArray numbers = new AtomicIntegerArray(3);
        AtomicLongArray wides = new AtomicLongArray(3);
        /* how a caller is counted, how it is taken off again, and how the 0 is stored */
        record Form(String name, Runnable raise, Runnable lower, Runnable reset) { }
        for (Form form : List.of(
                new Form("AtomicInteger.updateAndGet", () -> TelemetryRegistry.updateAndGetAtomicInteger(number, n -> n + 1),
                        () -> TelemetryRegistry.updateAndGetAtomicInteger(number, n -> n - 1),
                        () -> TelemetryRegistry.setAtomicInteger(number, 0)),
                new Form("AtomicLong.updateAndGet", () -> TelemetryRegistry.updateAndGetAtomicLong(wide, n -> n + 1),
                        () -> TelemetryRegistry.updateAndGetAtomicLong(wide, n -> n - 1),
                        () -> TelemetryRegistry.setAtomicLong(wide, 0L)),
                new Form("AtomicIntegerArray.incrementAndGet", () -> TelemetryRegistry.incrementAndGetAtomicIntegerArray(numbers, 1),
                        () -> TelemetryRegistry.decrementAndGetAtomicIntegerArray(numbers, 1),
                        () -> TelemetryRegistry.setAtomicIntegerArray(numbers, 1, 0)),
                new Form("AtomicLongArray.incrementAndGet", () -> TelemetryRegistry.incrementAndGetAtomicLongArray(wides, 1),
                        () -> TelemetryRegistry.decrementAndGetAtomicLongArray(wides, 1),
                        () -> TelemetryRegistry.setAtomicLongArray(wides, 1, 0L)),
                new Form("AtomicIntegerArray.updateAndGet", () -> TelemetryRegistry.updateAndGetAtomicIntegerArray(numbers, 2, n -> n + 1),
                        () -> TelemetryRegistry.updateAndGetAtomicIntegerArray(numbers, 2, n -> n - 1),
                        () -> TelemetryRegistry.setAtomicIntegerArray(numbers, 2, 0)),
                new Form("AtomicLongArray.updateAndGet", () -> TelemetryRegistry.updateAndGetAtomicLongArray(wides, 2, n -> n + 1),
                        () -> TelemetryRegistry.updateAndGetAtomicLongArray(wides, 2, n -> n - 1),
                        () -> TelemetryRegistry.setAtomicLongArray(wides, 2, 0L)))) {
            for (Runnable leave : List.of(form.lower(), form.reset())) {
                Moment owner = onThread(out -> {
                    form.raise().run();
                    out.set(Moment.now());
                    leave.run();
                });
                Moment next = onThread(out -> {
                    form.raise().run();
                    out.set(Moment.now());
                });
                Moment skipper = onThread(out -> {
                    form.raise().run();
                    out.set(Moment.now());
                });
                form.reset().run();

                assertTrue(ordered(owner, next), form.name() + ": it could enter since the owner had left");
                assertFalse(ordered(next, skipper), form.name() + ": the counter was not at 0");
            }
            Moment leavesFirst = onThread(out -> {
                form.raise().run();
                out.set(Moment.now());
                try {
                    onThread(skipped -> form.raise().run());
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                form.lower().run();
            });
            onThread(out -> form.lower().run()); // the one that was not first steps back, and brings it to 0
            Moment next = onThread(out -> {
                form.raise().run();
                out.set(Moment.now());
            });
            assertTrue(ordered(leavesFirst, next), form.name() + ": the owner left before the counter was at 0");
        }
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
            locks.removeIf(slot -> slot.name().contains("Long"));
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
                            value -> TelemetryRegistry.getAndSetIntUpdater(UpdaterWip.WIP, counted, value)),
                    Handled.slot(), Handled.wideSlot());
        }
    }

    /** Two slots that are counted, swapped and stored through a {@code VarHandle}. */
    static final class Handled {
        static final VarHandle STATE;
        static final VarHandle WIDE;

        static {
            try {
                STATE = MethodHandles.lookup().findVarHandle(Handled.class, "state", int.class);
                WIDE = MethodHandles.lookup().findVarHandle(Handled.class, "wide", long.class);
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
            TelemetryRegistry.varHandleBound(STATE, Handled.class.getName() + ".state");
            TelemetryRegistry.varHandleBound(WIDE, Handled.class.getName() + ".wide");
        }

        volatile int state;
        volatile long wide;

        static Counter wideSlot() {
            Handled held = new Handled();
            return new Counter("VarHandle of a Long", () -> TelemetryRegistry.getAndAddLong(WIDE, held, 1L),
                    () -> TelemetryRegistry.getAndAddLong(WIDE, held, -1L),
                    (from, to) -> TelemetryRegistry.compareAndSetLong(WIDE, held, from, to),
                    value -> TelemetryRegistry.setVolatileLong(WIDE, held, value),
                    value -> TelemetryRegistry.getAndSetLong(WIDE, held, value));
        }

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
        for (Counter state : Counter.all()) {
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

    private static void awaitOrFail(CountDownLatch latch) {
        try {
            assertTrue(latch.await(30, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("the second of two that each bring a half comes after the first, however close the two are (#2292)")
    void theSecondOfTwoComesAfterTheFirst() throws Exception {
        int rounds = 20_000;
        AtomicBoolean[] seen = new AtomicBoolean[rounds];
        Moment[][] brought = new Moment[rounds][2];
        Moment[][] combined = new Moment[rounds][2];
        Arrays.setAll(seen, i -> new AtomicBoolean());
        AtomicInteger arrived = new AtomicInteger(); // the test's own, which orders nobody: no hook sees it
        Thread[] halves = new Thread[2];
        for (int half = 0; half < 2; half++) {
            int me = half;
            halves[half] = new Thread(() -> {
                for (int round = 0; round < rounds; round++) {
                    arrived.incrementAndGet();
                    while (arrived.get() < 2 * (round + 1)) {
                        Thread.onSpinWait();
                    }
                    brought[round][me] = Moment.now();
                    if (!TelemetryRegistry.compareAndSetAtomicBoolean(seen[round], false, true)) {
                        combined[round][me] = Moment.now();
                    }
                }
            });
        }
        for (Thread half : halves) { half.start(); }
        for (Thread half : halves) { half.join(); }

        int late = 0;
        for (int round = 0; round < rounds; round++) {
            int second = combined[round][0] == null ? 1 : 0;
            assertNotNull(combined[round][second], "one of the two is the second");
            assertNull(combined[round][1 - second], "and only one");
            if (!ordered(brought[round][1 - second], combined[round][second])) {
                late++;
            }
        }
        assertEquals(0, late, "rounds of " + rounds + " in which the second does not know what the first brought");
    }

    @Test
    @DisplayName("a loser that tries another lock has gone on without the first (#2292)")
    void aLoserOfTwoLocksComesAfterBothHolders() throws Exception {
        Counter first = Counter.flag(false);
        Counter second = Counter.flag(false);
        List<Moment> holders = new ArrayList<>();
        for (Counter lock : List.of(first, second)) {
            holders.add(onThread(out -> {
                out.set(Moment.now());
                assertTrue(lock.swap().test(0, 1));
            }));
        }
        Moment loser = onThread(out -> {
            assertFalse(first.swap().test(0, 1));
            assertFalse(second.swap().test(0, 1));
            out.set(Moment.now());
        });

        for (Moment holder : holders) {
            assertTrue(ordered(holder, loser));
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
    @DisplayName("a swap from 0 to 1 that finds another number comes after its store, and one that finds a held lock after none of its earlier holders")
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
            Moment earlier = onThread(out -> {
                out.set(Moment.now());
                assertTrue(lock.swap().test(0, 1));
                lock.set().accept(0);
            });
            AtomicReference<Moment> since = new AtomicReference<>();
            Moment holder = onThread(out -> {
                out.set(Moment.now());
                assertTrue(lock.swap().test(0, 1));
                since.set(Moment.now());
            });
            Moment loser = onThread(out -> {
                assertFalse(lock.swap().test(0, 1));
                out.set(Moment.now()); // it goes on without the lock
            });

            assertTrue(ordered(holder, loser), lock.name() + ": it is the loser wherever it gets there (#2292)");
            assertFalse(ordered(since.get(), loser), lock.name() + ": the holder is still at it");
            assertFalse(ordered(earlier, loser), lock.name() + ": another schedule has it lose to somebody before that one");
        }
    }

    @Test
    @DisplayName("a thread that loses a lock and takes it later comes after nobody (#2292)")
    void aTakerThatHadToWaitIsOrderedAfterNobody() throws Exception {
        for (Counter lock : freeLocks()) {
            CountDownLatch isTaken = new CountDownLatch(1);
            CountDownLatch hasLost = new CountDownLatch(1);
            CountDownLatch isFree = new CountDownLatch(1);
            AtomicReference<Moment> before = new AtomicReference<>();
            AtomicReference<Moment> after = new AtomicReference<>();
            Thread holder = new Thread(() -> {
                before.set(Moment.now());
                assertTrue(lock.swap().test(0, 1));
                isTaken.countDown();
                awaitOrFail(hasLost);
                lock.set().accept(0);
                isFree.countDown();
            });
            Thread waiter = new Thread(() -> {
                awaitOrFail(isTaken);
                assertFalse(lock.swap().test(0, 1));
                hasLost.countDown();
                awaitOrFail(isFree);
                assertTrue(lock.swap().test(0, 1));
                after.set(Moment.now());
            });
            holder.start();
            waiter.start();
            holder.join();
            waiter.join();

            assertFalse(ordered(before.get(), after.get()), lock.name() + ": another schedule has it take the lock first");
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
