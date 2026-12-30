package se.deversity.asynctest.diagnostics;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import se.deversity.asynctest.telemetry.TelemetryRegistry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The last one out reads what the others wrote (#1445): the thread whose decrement brings a countdown
 * to zero comes after every earlier decrement in any schedule, so it is ordered after them. A gauge
 * that is raised and lowered reaches zero by the luck of one schedule, and orders nobody.
 */
class AtomicCountdownOrderTest {

    /** The counters a countdown is kept in, each starting at 3. */
    static final class Pending {
        static final AtomicIntegerFieldUpdater<Pending> LEFT =
                AtomicIntegerFieldUpdater.newUpdater(Pending.class, "left");
        static final AtomicLongFieldUpdater<Pending> LEFT_LONG =
                AtomicLongFieldUpdater.newUpdater(Pending.class, "leftLong");

        final AtomicInteger count = new AtomicInteger(3);
        final AtomicLong total = new AtomicLong(3L);
        volatile int left = 3;
        volatile long leftLong = 3L;
        volatile int held = 3;
        volatile long heldLong = 3L;

        static final VarHandle HELD;
        static final VarHandle HELD_LONG;

        static {
            try {
                HELD = MethodHandles.lookup().findVarHandle(Pending.class, "held", int.class);
                HELD_LONG = MethodHandles.lookup().findVarHandle(Pending.class, "heldLong", long.class);
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
            TelemetryRegistry.varHandleBound(HELD, Pending.class.getName() + ".held");
            TelemetryRegistry.varHandleBound(HELD_LONG, Pending.class.getName() + ".heldLong");
            // As the agent does where newUpdater is called; without it the field has no name here.
            TelemetryRegistry.atomicUpdaterBound(LEFT, Pending.class.getName() + ".left");
            TelemetryRegistry.atomicUpdaterBound(LEFT_LONG, Pending.class.getName() + ".leftLong");
        }
    }

    /** The steps that do not tell the caller what they found, and those that are a compare-and-set. */
    private static Stream<Named<Consumer<Pending>>> countdowns() {
        return Stream.concat(decrements(), swaps());
    }

    /** Whoever counts with a compare-and-set has read the count: it cannot name the value it expects otherwise. */
    private static Stream<Named<Consumer<Pending>>> swaps() {
        return Stream.of(
                Named.of("AtomicInteger.compareAndSet", p -> {
                    int seen = p.count.get();
                    assertTrue(TelemetryRegistry.compareAndSetAtomicInteger(p.count, seen, seen - 1));
                }),
                Named.of("AtomicLong.compareAndSet", p -> {
                    long seen = p.total.get();
                    assertTrue(TelemetryRegistry.compareAndSetAtomicLong(p.total, seen, seen - 1L));
                }),
                Named.of("AtomicIntegerFieldUpdater.compareAndSet", p ->
                        assertTrue(TelemetryRegistry.compareAndSetIntUpdater(Pending.LEFT, p, p.left, p.left - 1))),
                Named.of("AtomicLongFieldUpdater.compareAndSet", p -> assertTrue(
                        TelemetryRegistry.compareAndSetLongUpdater(Pending.LEFT_LONG, p, p.leftLong, p.leftLong - 1L))),
                Named.of("int VarHandle.compareAndSet", p -> assertTrue(TelemetryRegistry.compareAndSetInt(Pending.HELD, p, p.held, p.held - 1))),
                Named.of("long VarHandle.compareAndSet",
                        p -> assertTrue(TelemetryRegistry.compareAndSetLong(Pending.HELD_LONG, p, p.heldLong, p.heldLong - 1L))));
    }

    private static Stream<Named<Consumer<Pending>>> decrements() {
        return Stream.of(
                Named.of("AtomicInteger.decrementAndGet", p -> TelemetryRegistry.decrementAndGetAtomicInteger(p.count)),
                Named.of("AtomicInteger.addAndGet", p -> TelemetryRegistry.addAndGetAtomicInteger(p.count, -1)),
                Named.of("AtomicInteger.updateAndGet",
                        p -> TelemetryRegistry.updateAndGetAtomicInteger(p.count, c -> c - 1)),
                Named.of("AtomicLong.getAndAdd", p -> TelemetryRegistry.getAndAddAtomicLong(p.total, -1L)),
                Named.of("AtomicIntegerFieldUpdater.decrementAndGet",
                        p -> TelemetryRegistry.decrementAndGetIntUpdater(Pending.LEFT, p)),
                Named.of("AtomicLongFieldUpdater.decrementAndGet",
                        p -> TelemetryRegistry.decrementAndGetLongUpdater(Pending.LEFT_LONG, p)),
                Named.of("int VarHandle.getAndAdd", p -> TelemetryRegistry.getAndAddInt(Pending.HELD, p, -1)),
                Named.of("long VarHandle.getAndAdd", p -> TelemetryRegistry.getAndAddLong(Pending.HELD_LONG, p, -1L)));
    }

    @TestFactory
    @DisplayName("the step that reaches zero is ordered after every earlier one")
    Stream<DynamicTest> theLastOneOutKnowsTheOthers() {
        return DynamicTest.stream(countdowns(), countDown -> {
            Pending pending = new Pending();
            Party first = after(() -> countDown.accept(pending));
            Party second = after(() -> countDown.accept(pending));
            Party last = after(() -> countDown.accept(pending));

            assertTrue(knows(last, first), "the first was counted down before zero was reached");
            assertTrue(knows(last, second), "so was the second");
        });
    }

    @TestFactory
    @DisplayName("a decrement that leaves some pending waited for nobody, and is ordered after nobody")
    Stream<DynamicTest> aDecrementOnTheWayDownKnowsNobody() {
        return DynamicTest.stream(decrements(), countDown -> {
            Pending pending = new Pending();
            Party first = after(() -> countDown.accept(pending));
            Party second = after(() -> countDown.accept(pending));

            assertFalse(knows(second, first), "who came first was luck");
        });
    }

    @TestFactory
    @DisplayName("a step made with a compare-and-set read the count, so it is ordered after the step before")
    Stream<DynamicTest> aSwapReadTheCount() {
        return DynamicTest.stream(swaps(), countDown -> {
            Pending pending = new Pending();
            Party first = after(() -> countDown.accept(pending));
            Party second = after(() -> countDown.accept(pending));

            assertTrue(knows(second, first), "it expected the value that the first one stored");
        });
    }

    @Test
    @DisplayName("a gauge that was raised reaches zero by chance and orders nobody")
    void aGaugeAtZeroOrdersNobody() throws InterruptedException {
        AtomicInteger active = new AtomicInteger();
        Party first = after(() -> {
            TelemetryRegistry.incrementAndGetAtomicInteger(active);
            TelemetryRegistry.incrementAndGetAtomicInteger(active); // the second worker is in as well
            TelemetryRegistry.decrementAndGetAtomicInteger(active);
        });
        Party second = after(() -> TelemetryRegistry.decrementAndGetAtomicInteger(active));

        assertFalse(knows(second, first), "the other order was just as likely");
    }

    @Test
    @DisplayName("so does a gauge behind a VarHandle, by whichever call it was raised (#2292)")
    void aHandlesGaugeAtZeroOrdersNobody() throws InterruptedException {
        for (Consumer<Pending> raise : List.<Consumer<Pending>>of(
                p -> TelemetryRegistry.getAndAddInt(Pending.HELD, p, 1),
                p -> TelemetryRegistry.getAndAddAcquireInt(Pending.HELD, p, 1),
                p -> assertTrue(TelemetryRegistry.compareAndSetInt(Pending.HELD, p, p.held, p.held + 1)))) {
            Pending active = new Pending();
            active.held = 0;
            Party first = after(() -> {
                raise.accept(active);
                raise.accept(active); // the second worker is in as well
                TelemetryRegistry.getAndAddInt(Pending.HELD, active, -1);
            });
            Party second = after(() -> TelemetryRegistry.getAndAddInt(Pending.HELD, active, -1));

            assertEquals(0, active.held);
            assertFalse(knows(second, first), "the other order was just as likely");
        }
    }

    /** Every compare-and-set of a counter, as one that takes it from zero to three, with the plain decrement of the same counter. */
    private static Stream<Named<List<Consumer<Pending>>>> armings() {
        Consumer<Pending> count = p -> TelemetryRegistry.decrementAndGetAtomicInteger(p.count);
        Consumer<Pending> total = p -> TelemetryRegistry.decrementAndGetAtomicLong(p.total);
        return Stream.of(
                Named.of("AtomicInteger.compareAndSet", List.of(
                        p -> assertTrue(TelemetryRegistry.compareAndSetAtomicInteger(p.count, 0, 3)), count)),
                Named.of("AtomicInteger.weakCompareAndSetAcquire", List.of(p -> {
                    while (!TelemetryRegistry.weakCompareAndSetAcquireAtomicInteger(p.count, 0, 3)) {
                        Thread.onSpinWait(); // a weak swap may fail for no reason
                    }
                }, count)),
                Named.of("AtomicLong.compareAndSet", List.of(
                        p -> assertTrue(TelemetryRegistry.compareAndSetAtomicLong(p.total, 0L, 3L)), total)),
                Named.of("AtomicIntegerFieldUpdater.compareAndSet", List.of(
                        p -> assertTrue(TelemetryRegistry.compareAndSetIntUpdater(Pending.LEFT, p, 0, 3)),
                        p -> TelemetryRegistry.decrementAndGetIntUpdater(Pending.LEFT, p))),
                Named.of("int VarHandle.compareAndSet", List.of(
                        p -> assertTrue(TelemetryRegistry.compareAndSetInt(Pending.HELD, p, 0, 3)),
                        p -> TelemetryRegistry.getAndAddInt(Pending.HELD, p, -1))));
    }

    @TestFactory
    @DisplayName("a countdown that a swap arms, round after round, is one (#2266)")
    Stream<DynamicTest> aCountdownArmedBySwap() {
        return DynamicTest.stream(armings(), forms -> {
            Consumer<Pending> arm = forms.get(0);
            Consumer<Pending> countDown = forms.get(1);
            Pending pending = new Pending();
            pending.count.set(0);
            pending.total.set(0L);
            pending.left = 0;
            pending.held = 0;
            for (int round = 0; round < 2; round++) {
                after(() -> arm.accept(pending));
                Party first = after(() -> countDown.accept(pending));
                Party second = after(() -> countDown.accept(pending));
                Party last = after(() -> countDown.accept(pending));

                assertFalse(knows(second, first), "who came first was luck");
                assertTrue(knows(last, first), "the first was counted down before zero was reached");
                assertTrue(knows(last, second), "so was the second");
            }
        });
    }

    @Test
    @DisplayName("a gauge that swaps raise is no countdown, though one of them found it at zero (#2266)")
    void aGaugeRaisedBySwapsOrdersNobody() throws InterruptedException {
        AtomicInteger bytes = new AtomicInteger();
        assertTrue(TelemetryRegistry.compareAndSetAtomicInteger(bytes, 0, 3));
        assertTrue(TelemetryRegistry.compareAndSetAtomicInteger(bytes, 3, 5));
        Party first = after(() -> TelemetryRegistry.addAndGetAtomicInteger(bytes, -3));
        Party last = after(() -> TelemetryRegistry.addAndGetAtomicInteger(bytes, -2));

        assertEquals(0, bytes.get());
        assertFalse(knows(last, first), "the other order was just as likely");
    }

    @Test
    @DisplayName("nor is one that an add raises from zero (#2266)")
    void aGaugeRaisedByAnAddOrdersNobody() throws InterruptedException {
        AtomicInteger bytes = new AtomicInteger();
        TelemetryRegistry.addAndGetAtomicInteger(bytes, 5);
        Party first = after(() -> TelemetryRegistry.addAndGetAtomicInteger(bytes, -3));
        Party last = after(() -> TelemetryRegistry.addAndGetAtomicInteger(bytes, -2));

        assertFalse(knows(last, first), "more may have been added in between");
    }

    /** {@return a reference count of one, kept in {@code count} and in {@code left}} */
    private static Pending oneReference() {
        Pending buffer = new Pending();
        buffer.count.set(1);
        buffer.left = 1;
        return buffer;
    }

    @TestFactory
    @DisplayName("the last release of a reference count is ordered after every earlier one (#2266)")
    Stream<DynamicTest> theLastReleaseKnowsTheOthers() {
        return DynamicTest.stream(Stream.of(
                Named.of("AtomicInteger", List.<Consumer<Pending>>of(
                        p -> TelemetryRegistry.incrementAndGetAtomicInteger(p.count),
                        p -> TelemetryRegistry.decrementAndGetAtomicInteger(p.count))),
                Named.of("AtomicIntegerFieldUpdater, by swap", List.<Consumer<Pending>>of(
                        p -> assertTrue(TelemetryRegistry.compareAndSetIntUpdater(Pending.LEFT, p, p.left, p.left + 1)),
                        p -> TelemetryRegistry.decrementAndGetIntUpdater(Pending.LEFT, p)))), forms -> {
            Consumer<Pending> retain = forms.get(0);
            Consumer<Pending> release = forms.get(1);
            Pending buffer = oneReference();
            after(() -> retain.accept(buffer));
            Party first = after(() -> release.accept(buffer));
            after(() -> retain.accept(buffer));
            Party second = after(() -> release.accept(buffer));
            Party last = after(() -> release.accept(buffer));

            assertFalse(knows(second, first), "a release that leaves a reference waited for nobody");
            assertTrue(knows(last, first), "whoever frees the object comes after every other holder");
            assertTrue(knows(last, second), "in every schedule");
        });
    }

    @Test
    @DisplayName("a pooled buffer is still a reference count in its second life (#2266)")
    void aBufferTakenFromAPoolAgainIsStillCounted() throws InterruptedException {
        AtomicInteger references = new AtomicInteger(1);
        TelemetryRegistry.decrementAndGetAtomicInteger(references); // its first life, never retained
        TelemetryRegistry.setAtomicInteger(references, 1);
        TelemetryRegistry.incrementAndGetAtomicInteger(references);
        Party first = after(() -> TelemetryRegistry.decrementAndGetAtomicInteger(references));
        Party last = after(() -> TelemetryRegistry.decrementAndGetAtomicInteger(references));

        assertTrue(knows(last, first), "a last release that left nothing says nothing about the next life");
    }

    @Test
    @DisplayName("permits taken and given back are no reference count, whatever they start at (#2266)")
    void permitsOrderNobody() throws InterruptedException {
        for (int permits = 1; permits <= 3; permits++) {
            AtomicInteger free = new AtomicInteger(permits);
            for (int i = 0; i < permits; i++) { // down to zero or one, then back up: the raise seen from 1 is no retain
                TelemetryRegistry.decrementAndGetAtomicInteger(free);
                TelemetryRegistry.incrementAndGetAtomicInteger(free);
            }
            Party first = after(() -> TelemetryRegistry.decrementAndGetAtomicInteger(free));
            after(() -> TelemetryRegistry.incrementAndGetAtomicInteger(free));
            Party last = first;
            for (int i = 0; i < permits; i++) {
                last = after(() -> TelemetryRegistry.decrementAndGetAtomicInteger(free));
            }
            assertEquals(0, free.get());
            assertFalse(knows(last, first), permits + " permits: the last one was taken in this order by chance");
        }
    }

    @Test
    @DisplayName("a reference count raised from zero is a gauge after all (#2266)")
    void aCountRaisedFromZeroIsAGauge() throws InterruptedException {
        AtomicInteger users = new AtomicInteger(1);
        TelemetryRegistry.incrementAndGetAtomicInteger(users);
        TelemetryRegistry.decrementAndGetAtomicInteger(users);
        TelemetryRegistry.decrementAndGetAtomicInteger(users);
        TelemetryRegistry.addAndGetAtomicInteger(users, 2);
        Party first = after(() -> TelemetryRegistry.decrementAndGetAtomicInteger(users));
        Party last = after(() -> TelemetryRegistry.decrementAndGetAtomicInteger(users));

        assertFalse(knows(last, first), "an object that came back from zero is not freed once");
    }

    /** Every way to raise a counter by one, with the plain decrement of the same counter. */
    private static Stream<Named<List<Consumer<Pending>>>> raises() {
        Consumer<Pending> count = p -> TelemetryRegistry.decrementAndGetAtomicInteger(p.count);
        Consumer<Pending> total = p -> TelemetryRegistry.decrementAndGetAtomicLong(p.total);
        Consumer<Pending> left = p -> TelemetryRegistry.decrementAndGetIntUpdater(Pending.LEFT, p);
        Consumer<Pending> leftLong = p -> TelemetryRegistry.decrementAndGetLongUpdater(Pending.LEFT_LONG, p);
        return Stream.of(
                Named.of("AtomicInteger.incrementAndGet", List.of(
                        p -> TelemetryRegistry.incrementAndGetAtomicInteger(p.count), count)),
                Named.of("AtomicInteger.compareAndSet", List.of(
                        p -> TelemetryRegistry.compareAndSetAtomicInteger(p.count, 3, 4), count)),
                Named.of("AtomicInteger.compareAndExchange", List.of(
                        p -> TelemetryRegistry.compareAndExchangeAtomicInteger(p.count, 3, 4), count)),
                Named.of("AtomicInteger.weakCompareAndSetVolatile", List.of(p -> {
                    while (!TelemetryRegistry.weakCompareAndSetVolatileAtomicInteger(p.count, 3, 4)) {
                        Thread.onSpinWait(); // a weak swap may fail for no reason
                    }
                }, count)),
                Named.of("AtomicLong.incrementAndGet", List.of(
                        p -> TelemetryRegistry.incrementAndGetAtomicLong(p.total), total)),
                Named.of("AtomicLong.compareAndExchange", List.of(
                        p -> TelemetryRegistry.compareAndExchangeAtomicLong(p.total, 3L, 4L), total)),
                Named.of("AtomicIntegerFieldUpdater.compareAndSet", List.of(
                        p -> TelemetryRegistry.compareAndSetIntUpdater(Pending.LEFT, p, 3, 4), left)),
                Named.of("AtomicLongFieldUpdater.compareAndSet", List.of(
                        p -> TelemetryRegistry.compareAndSetLongUpdater(Pending.LEFT_LONG, p, 3L, 4L), leftLong)));
    }

    @TestFactory
    @DisplayName("a counter raised once, through any form, is a gauge")
    Stream<DynamicTest> aCounterRaisedOnceOrdersNobody() {
        return DynamicTest.stream(raises(), forms -> {
            Pending pending = new Pending();
            after(() -> forms.get(0).accept(pending));
            after(() -> forms.get(1).accept(pending));
            after(() -> forms.get(1).accept(pending));
            Party first = after(() -> forms.get(1).accept(pending));
            Party last = after(() -> forms.get(1).accept(pending));

            assertEquals(9L, pending.count.get() + pending.left + pending.total.get() + pending.leftLong,
                    "one counter of the four went from 3 to 0");
            assertFalse(knows(last, first), "it reached zero in this order by chance");
        });
    }

    @Test
    @DisplayName("a countdown set again for the next batch is still one")
    void aCountdownSetAgainStillOrders() throws InterruptedException {
        AtomicInteger pending = new AtomicInteger(1);
        TelemetryRegistry.decrementAndGetAtomicInteger(pending);
        TelemetryRegistry.setAtomicInteger(pending, 2);
        Party first = after(() -> TelemetryRegistry.decrementAndGetAtomicInteger(pending));
        Party last = after(() -> TelemetryRegistry.decrementAndGetAtomicInteger(pending));

        assertTrue(knows(last, first), "every party of the second batch counted down before zero");
    }

    @Test
    @DisplayName("a long count orders its finder once the jump after the comparison says it is one (#2266)")
    void aCompleteLongCountOrdersItsFinder() throws InterruptedException {
        AtomicLong done = new AtomicLong();
        Party first = after(() -> TelemetryRegistry.incrementAndGetAtomicLong(done));
        Party asked = after(() -> TelemetryRegistry.compareCount(longCounted(done), 2L, 7)); // a limit's jump
        Party unequal = after(() -> {
            assertEquals(-1, TelemetryRegistry.compareCount(longCounted(done), 9L, 7));
            TelemetryRegistry.countFound(7);
        });
        Party late = after(() -> {
            assertEquals(0, TelemetryRegistry.compareCount(longCounted(done), 4L, 7));
            TelemetryRegistry.incrementAndGetAtomicLong(new AtomicLong());
            TelemetryRegistry.countFound(7);
        });
        Party last = after(() -> {
            assertEquals(0, TelemetryRegistry.compareCount(5L, longCounted(done), 7));
            TelemetryRegistry.countFound(7);
        });

        assertFalse(knows(asked, first), "the number was met, but no jump of a finder followed");
        assertFalse(knows(unequal, first), "nothing was complete");
        assertFalse(knows(late, first), "another counter was the last thing counted");
        assertTrue(knows(last, first), "all five had arrived");
        assertEquals(1, TelemetryRegistry.compareCount(3L, 2L, 7), "what LCMP answers");
    }

    private static long longCounted(AtomicLong count) {
        long value = TelemetryRegistry.incrementAndGetAtomicLong(count);
        TelemetryRegistry.countMade(7, false);
        return value;
    }

    @Test
    @DisplayName("a count that is found complete orders its finder, once and only for that count (#2266)")
    void aCompleteCountOrdersItsFinder() throws InterruptedException {
        AtomicInteger done = new AtomicInteger();
        Party first = after(() -> TelemetryRegistry.incrementAndGetAtomicInteger(done));
        Party unequal = after(() -> TelemetryRegistry.countCompared(counted(done, 7), 9, 7));
        Party another = after(() -> {
            counted(done, 7);
            TelemetryRegistry.countCompared(9, 9, 7); // two other numbers, equal
        });
        Party elsewhere = after(() -> TelemetryRegistry.countCompared(4, counted(done, 7), 8));
        Party last = after(() -> TelemetryRegistry.countCompared(5, counted(done, 7), 7));
        Party stranger = after(() -> TelemetryRegistry.countCompared(5, 5, 7));

        assertFalse(knows(unequal, first), "nothing was complete");
        assertFalse(knows(another, first), "the count was not what was compared");
        assertFalse(knows(elsewhere, first), "the comparison was about another count");
        assertTrue(knows(last, first), "all five had arrived");
        assertFalse(knows(stranger, first), "a thread that counted nothing knows nothing");
    }

    @Test
    @DisplayName("whoever takes a permit comes after the one that gave it back, and one that found none after nobody (#2292)")
    void aPermitOrdersItsNextTaker() throws InterruptedException {
        AtomicInteger permits = new AtomicInteger(1);
        Party first = after(() -> {
            taken(permits, 7);
            TelemetryRegistry.permitAsked(7);
        });
        Party none = after(() -> {
            assertEquals(-1, taken(permits, 7));
            TelemetryRegistry.permitAsked(7);
            TelemetryRegistry.incrementAndGetAtomicInteger(permits);
        });
        Party holder = after(() -> TelemetryRegistry.incrementAndGetAtomicInteger(permits)); // the first one's, given back
        Party elsewhere = after(() -> {
            assertEquals(0, taken(permits, 7));
            TelemetryRegistry.permitAsked(8);
            TelemetryRegistry.incrementAndGetAtomicInteger(permits);
        });
        Party unasked = after(() -> {
            taken(permits, 7);
            TelemetryRegistry.incrementAndGetAtomicInteger(permits);
        });
        Party late = after(() -> {
            taken(permits, 7);
            TelemetryRegistry.incrementAndGetAtomicInteger(permits);
            TelemetryRegistry.permitAsked(7);
        });
        Party next = after(() -> {
            assertEquals(0, taken(permits, 7));
            TelemetryRegistry.permitAsked(7);
        });

        assertFalse(knows(none, first), "there was no permit");
        assertFalse(knows(elsewhere, holder), "the jump was about another step");
        assertFalse(knows(unasked, holder), "nobody asked");
        assertFalse(knows(late, holder), "it had given the permit back before it asked");
        assertTrue(knows(next, holder), "it was given back before it was taken again");
    }

    @Test
    @DisplayName("a budget that nobody gives back lets its callers in without an order (#2292)")
    void aBudgetOrdersNobody() throws InterruptedException {
        AtomicInteger budget = new AtomicInteger(5);
        Party first = after(() -> {
            taken(budget, 7);
            TelemetryRegistry.permitAsked(7);
        });
        Party second = after(() -> {
            taken(budget, 7);
            TelemetryRegistry.permitAsked(7);
        });

        assertFalse(knows(second, first), "both were let in at once");
    }

    private static int taken(AtomicInteger permits, int site) {
        int left = TelemetryRegistry.decrementAndGetAtomicInteger(permits);
        TelemetryRegistry.countMade(site, false);
        return left;
    }

    @Test
    @DisplayName("a step that counts nothing up leaves no earlier count to be compared (#2266)")
    void aStepThatCountsNothingIsForgotten() throws InterruptedException {
        AtomicIntegerFieldUpdater<Pending> unnamed = AtomicIntegerFieldUpdater.newUpdater(Pending.class, "left");
        for (Consumer<Pending> look : List.<Consumer<Pending>>of(
                p -> TelemetryRegistry.addAndGetAtomicInteger(p.count, 0),
                p -> TelemetryRegistry.incrementAndGetIntUpdater(unnamed, p))) {
            AtomicInteger done = new AtomicInteger();
            Party first = after(() -> counted(done, 7));
            Party last = after(() -> {
                counted(done, 7);
                look.accept(new Pending());
                TelemetryRegistry.countMade(8, false);
                TelemetryRegistry.countCompared(2, 2, 8);
            });

            assertFalse(knows(last, first), "what reached 2 is not what was looked at");
        }
    }

    @Test
    @DisplayName("the first to arrive comes after nobody, also when another had tried before it (#2266)")
    void theFirstToArriveComesAfterNobody() throws InterruptedException {
        AtomicInteger started = new AtomicInteger();
        Party loser = after(() -> HappensBefore.releaseVolatile(started, "value", 1)); // before its lost attempt
        Party winner = after(() -> TelemetryRegistry.countCompared(counted(started, 7), 1, 7));

        assertFalse(knows(winner, loser), "nobody had been counted");
    }

    private static int counted(AtomicInteger counter, int site) {
        int count = TelemetryRegistry.incrementAndGetAtomicInteger(counter);
        TelemetryRegistry.countMade(site, false);
        return count;
    }

    /** One thread, its clock at what it wrote before {@code step}, and its clock after it. */
    private record Party(long threadId, HappensBefore.Stamp wrote, HappensBefore.Stamp then) {
    }

    /** {@return a new thread that ran {@code step}, which only the atomic could order after another} */
    private static Party after(Runnable step) throws InterruptedException {
        AtomicReference<Party> party = new AtomicReference<>();
        Thread thread = new Thread(() -> {
            HappensBefore.Stamp wrote = HappensBefore.current();
            step.run();
            party.set(new Party(Thread.currentThread().threadId(), wrote, HappensBefore.current()));
        });
        thread.start();
        thread.join();
        return party.get();
    }

    private static boolean knows(Party later, Party earlier) {
        return HappensBefore.ordered(earlier.threadId(), earlier.wrote(), later.threadId(), later.then());
    }
}
