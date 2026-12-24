package se.deversity.asynctest.agent;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.stream.Stream;

import com.example.agentfixture.CountedUp;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import se.deversity.asynctest.diagnostics.ClockOrder;
import se.deversity.asynctest.diagnostics.HappensBefore;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Whoever finds that a counter has reached N comes after the other N - 1 in every schedule, so it may
 * read what they wrote (#2266). The weaver marks the comparison; a limit check and a gauge order nobody.
 *
 * <p>Own class: {@code selfAttach} is at most once per JVM and this needs {@code fields=true}.
 */
@Tag("e2e")
class CountedUpWeavingTest {

    @BeforeAll
    static void attachWithFieldWeaving() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported,
                "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");

        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,fields=true");
    }

    private static Stream<Named<Predicate<CountedUp>>> arrivals() {
        return Stream.of(
                Named.of("done.incrementAndGet() == n", CountedUp::equalToTheNumber),
                Named.of("n == done.incrementAndGet()", CountedUp::theNumberFirst),
                Named.of("done.incrementAndGet() != n()", CountedUp::notYet),
                Named.of("done.incrementAndGet() >= n", CountedUp::atLeast),
                Named.of("n <= done.incrementAndGet()", CountedUp::atMostFirst),
                Named.of("count = done.incrementAndGet(); count == n", CountedUp::keptInALocal),
                Named.of("(count = done.incrementAndGet()) == n", CountedUp::assignedInTheTest),
                Named.of("done.getAndIncrement() == n - 1", CountedUp::theOneBefore),
                Named.of("done.addAndGet(1) == max(n, 1)", CountedUp::added),
                Named.of("updater.incrementAndGet(this) == n", CountedUp::throughAnUpdater),
                Named.of("done.incrementAndGet() == numbers[0]", CountedUp::amongTheParties),
                Named.of("bytes.incrementAndGet() == n", CountedUp::longEqualToTheNumber),
                Named.of("n == bytes.addAndGet(1)", CountedUp::theLongNumberFirst),
                Named.of("bytes.incrementAndGet() != n()", CountedUp::longNotYet),
                Named.of("bytes.incrementAndGet() >= n", CountedUp::longAtLeast),
                Named.of("n <= bytes.incrementAndGet()", CountedUp::longAtMostFirst),
                Named.of("count = bytes.incrementAndGet(); count == n", CountedUp::longKeptInALocal),
                Named.of("(count = bytes.incrementAndGet()) == n", CountedUp::longAssignedInTheTest),
                Named.of("bytes.getAndIncrement() == n - 1", CountedUp::theLongBefore),
                Named.of("longUpdater.incrementAndGet(this) == n", CountedUp::throughALongUpdater),
                Named.of("done.incrementAndGet() == (long) n", CountedUp::anIntAgainstALong),
                Named.of("count = done.incrementAndGet(); call(); count == n", CountedUp::afterACallOfItsOwn),
                Named.of("count = done.incrementAndGet(); if (failed) ...; count == n",
                        CountedUp::unlessItFailed));
    }

    @TestFactory
    @DisplayName("whoever brings the count to N is ordered after the others, and no other is")
    Stream<DynamicTest> theLastToArriveKnowsTheOthers() {
        return DynamicTest.stream(arrivals(), arrive -> {
            CountedUp counter = new CountedUp(3);
            Party first = after(arrive, counter);
            Party second = after(arrive, counter);
            Party last = after(arrive, counter);

            assertEquals(List.of(false, false, true), List.of(first.said(), second.said(), last.said()));
            assertFalse(knows(second, first), "an arrival that is not the last waited for nobody");
            assertTrue(knows(last, first), "the first had arrived before the count was N");
            assertTrue(knows(last, second), "so had the second");
        });
    }

    @TestFactory
    @DisplayName("a limit check orders nobody: the last one let in found nothing complete")
    Stream<DynamicTest> aLimitOrdersNobody() {
        return DynamicTest.stream(Stream.<Named<Predicate<CountedUp>>>of(
                Named.of("done.incrementAndGet() > n", CountedUp::overTheLimit),
                Named.of("n < done.incrementAndGet()", CountedUp::theLimitUnder),
                Named.of("done.getAndIncrement() >= n", CountedUp::noSlotLeft),
                Named.of("bytes.incrementAndGet() > n", CountedUp::longOverTheLimit),
                Named.of("n < bytes.incrementAndGet()", CountedUp::theLongLimitUnder),
                Named.of("bytes.getAndIncrement() >= n", CountedUp::noLongSlotLeft),
                Named.of("(slot = done.getAndIncrement()) < n", CountedUp::slotTaken)), enter -> {
            CountedUp counter = new CountedUp(2);
            Party first = after(enter, counter);
            Party second = after(enter, counter);
            Party third = after(enter, counter);

            assertEquals(List.of(false, false, true), List.of(first.said(), second.said(), third.said()));
            assertFalse(knows(second, first), "let in, and another order was just as likely");
            assertFalse(knows(third, first), "refused, which says nothing about who is done");
        });
    }

    @Test
    @DisplayName("a count that was lowered is a gauge, and reaches N by chance")
    void aGaugeOrdersNobody() throws InterruptedException {
        CountedUp counter = new CountedUp(3);
        Party first = after(CountedUp::equalToTheNumber, counter);
        after(c -> {
            c.leave();
            return false;
        }, counter);
        after(CountedUp::equalToTheNumber, counter);
        after(CountedUp::equalToTheNumber, counter);
        Party last = after(CountedUp::equalToTheNumber, counter);

        assertTrue(last.said(), "three are in");
        assertFalse(knows(last, first), "but the first may have come later");
    }

    @Test
    @DisplayName("a limit that is just met does not make the next look at the count a finder's")
    void aLimitJustMetSaysNothingToTheNextLook() throws InterruptedException {
        CountedUp counter = new CountedUp(2);
        Party first = after(CountedUp::aLimitAndThenAnotherLook, counter);
        Party last = after(CountedUp::aLimitAndThenAnotherLook, counter);

        assertEquals(List.of(true, false), List.of(first.said(), last.said()));
        assertFalse(knows(last, first), "two of two were let in, and neither waited for the other");
    }

    @Test
    @DisplayName("a long gauge orders nobody, nor does one beside a long counter that only goes up")
    void aLongGaugeOrdersNobody() throws InterruptedException {
        for (Predicate<CountedUp> enter : List.<Predicate<CountedUp>>of(
                CountedUp::longEqualToTheNumber, CountedUp::whileAnotherLongGoesUp)) {
            CountedUp counter = new CountedUp(2);
            after(c -> {
                c.longEqualToTheNumber();
                c.longLeave();
                return false;
            }, counter);
            Party first = after(enter, counter);
            Party last = after(enter, counter);

            assertTrue(last.said(), "two are in");
            assertFalse(knows(last, first), "but the first may have come later");
        }
    }

    @TestFactory
    @DisplayName("a gauge beside a counter that only goes up is still a gauge")
    Stream<DynamicTest> aGaugeBesideACounterOrdersNobody() {
        return DynamicTest.stream(Stream.<Named<Predicate<CountedUp>>>of(
                Named.of("total.incrementAndGet() in between", CountedUp::whileAnotherGoesUp),
                Named.of("a method that counts in between", CountedUp::whileAnotherIsMarked),
                Named.of("a callback that counts in between", CountedUp::whileACallbackCounts),
                Named.of("a number that is counted itself", CountedUp::whileTheNumberIsCounted),
                Named.of("a loop that counts after the look", CountedUp::whileALoopCounts),
                Named.of("a loop that counts both", CountedUp::whileALoopCountsBoth)), enter -> {
            CountedUp counter = new CountedUp(2);
            after(c -> {
                c.equalToTheNumber();
                c.leave();
                return false;
            }, counter);
            Party first = after(enter, counter);
            Party last = after(enter, counter);

            assertTrue(last.said(), "two are in, and the total passes two as well");
            assertFalse(knows(last, first), "but the first may have come later");
        });
    }

    @Test
    @DisplayName("a gauge lowered to a number another counter has just reached orders nobody")
    void aLoweredGaugeOrdersNobody() throws InterruptedException {
        CountedUp counter = new CountedUp(1);
        Party first = after(CountedUp::loweredToTheNumber, counter);
        after(c -> c.overTheLimit() | c.overTheLimit() | c.overTheLimit(), counter);
        Party last = after(CountedUp::loweredToTheNumber, counter);

        assertTrue(last.said(), "one is left");
        assertFalse(knows(last, first), "but the first may have come later");
    }

    @Test
    @DisplayName("a gauge only looked at, by adding nothing, orders nobody either")
    void aGaugeLookedAtOrdersNobody() throws InterruptedException {
        CountedUp counter = new CountedUp(2);
        after(c -> {
            c.equalToTheNumber();
            c.leave();
            return false;
        }, counter);
        Party first = after(c -> c.equalToTheNumber() | c.lookedAt(), counter);
        after(CountedUp::equalToTheNumber, counter);
        Party last = after(CountedUp::lookedAt, counter);

        assertTrue(last.said(), "two are in, and the total has reached two as well");
        assertFalse(knows(last, first), "but the first may have come later");
    }

    @Test
    @DisplayName("a comparison of something else with the same number orders nobody")
    void anotherComparisonOrdersNobody() throws InterruptedException {
        for (Predicate<CountedUp> arrive : List.<Predicate<CountedUp>>of(
                c -> c.notCompared(2), c -> c.anotherCompared(2))) {
            CountedUp counter = new CountedUp(2);
            Party first = after(arrive, counter);
            Party last = after(arrive, counter);

            assertTrue(last.said(), "the other number is N");
            assertFalse(knows(last, first), "the count itself was never looked at");
        }
    }

    @Test
    @DisplayName("a long count compared twice answers as the code would without the agent")
    void aLongComparisonKeepsItsAnswer() {
        CountedUp counter = new CountedUp(2);

        assertEquals(List.of(-1, 0, 1), List.of(counter.comparedBothWays(), counter.comparedBothWays(),
                counter.comparedBothWays()));
    }

    @Test
    @DisplayName("a count set back to zero counts the next round up")
    void theNextRoundIsCountedToo() throws InterruptedException {
        CountedUp counter = new CountedUp(2);
        after(CountedUp::equalToTheNumber, counter);
        after(c -> {
            boolean last = c.equalToTheNumber();
            c.startAgain();
            return last;
        }, counter);
        Party first = after(CountedUp::equalToTheNumber, counter);
        Party last = after(CountedUp::equalToTheNumber, counter);

        assertTrue(knows(last, first), "both parties of the second round had arrived");
    }

    /** One thread, what its step returned, its clock at what it wrote before the step, and after it. */
    private record Party(boolean said, long threadId, HappensBefore.Stamp wrote, HappensBefore.Stamp then) {
    }

    /** {@return a new thread that ran {@code step}, which only the counter could order after another} */
    private static Party after(Predicate<CountedUp> step, CountedUp counter) throws InterruptedException {
        AtomicReference<Party> party = new AtomicReference<>();
        Thread thread = new Thread(() -> {
            HappensBefore.Stamp wrote = HappensBefore.current();
            boolean said = step.test(counter);
            party.set(new Party(said, Thread.currentThread().threadId(), wrote, HappensBefore.current()));
        });
        thread.start();
        thread.join();
        return party.get();
    }

    private static boolean knows(Party later, Party earlier) {
        return ClockOrder.ordered(earlier.threadId(), earlier.wrote(), later.threadId(), later.then());
    }
}
