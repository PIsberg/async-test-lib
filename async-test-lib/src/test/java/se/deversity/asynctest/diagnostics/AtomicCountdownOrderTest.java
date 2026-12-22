package se.deversity.asynctest.diagnostics;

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
    }

    private static Stream<Named<Consumer<Pending>>> countdowns() {
        return Stream.of(
                Named.of("AtomicInteger.decrementAndGet", p -> TelemetryRegistry.decrementAndGetAtomicInteger(p.count)),
                Named.of("AtomicInteger.addAndGet", p -> TelemetryRegistry.addAndGetAtomicInteger(p.count, -1)),
                Named.of("AtomicInteger.updateAndGet",
                        p -> TelemetryRegistry.updateAndGetAtomicInteger(p.count, c -> c - 1)),
                Named.of("AtomicInteger.compareAndSet", p -> {
                    int seen = p.count.get();
                    assertTrue(TelemetryRegistry.compareAndSetAtomicInteger(p.count, seen, seen - 1));
                }),
                Named.of("AtomicLong.getAndAdd", p -> TelemetryRegistry.getAndAddAtomicLong(p.total, -1L)),
                Named.of("AtomicLong.compareAndSet", p -> {
                    long seen = p.total.get();
                    assertTrue(TelemetryRegistry.compareAndSetAtomicLong(p.total, seen, seen - 1L));
                }),
                Named.of("AtomicIntegerFieldUpdater.decrementAndGet",
                        p -> TelemetryRegistry.decrementAndGetIntUpdater(Pending.LEFT, p)),
                Named.of("AtomicLongFieldUpdater.decrementAndGet",
                        p -> TelemetryRegistry.decrementAndGetLongUpdater(Pending.LEFT_LONG, p)));
    }

    @TestFactory
    @DisplayName("the decrement that reaches zero is ordered after every earlier one, and no other is")
    Stream<DynamicTest> theLastOneOutKnowsTheOthers() {
        return DynamicTest.stream(countdowns(), countDown -> {
            Pending pending = new Pending();
            Party first = after(() -> countDown.accept(pending));
            Party second = after(() -> countDown.accept(pending));
            Party last = after(() -> countDown.accept(pending));

            assertFalse(knows(second, first), "a decrement that leaves some pending waited for nobody");
            assertTrue(knows(last, first), "the first was counted down before zero was reached");
            assertTrue(knows(last, second), "so was the second");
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
    @DisplayName("a countdown set again for the next batch is still one")
    void aCountdownSetAgainStillOrders() throws InterruptedException {
        AtomicInteger pending = new AtomicInteger(1);
        TelemetryRegistry.decrementAndGetAtomicInteger(pending);
        TelemetryRegistry.setAtomicInteger(pending, 2);
        Party first = after(() -> TelemetryRegistry.decrementAndGetAtomicInteger(pending));
        Party last = after(() -> TelemetryRegistry.decrementAndGetAtomicInteger(pending));

        assertTrue(knows(last, first), "every party of the second batch counted down before zero");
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
