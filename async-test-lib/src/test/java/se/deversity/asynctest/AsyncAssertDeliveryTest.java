package se.deversity.asynctest;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A delivery timed before and after a disruption (#1948). */
class AsyncAssertDeliveryTest {

    private static final Duration BOUND = Duration.ofMillis(300);

    /** A delivery that arrives the given number of milliseconds after it is sent. */
    private static AsyncAssert.Delivery arrivingAfter(long... millis) {
        return attempt -> {
            long due = System.nanoTime() + Duration.ofMillis(millis[attempt]).toNanos();
            return () -> System.nanoTime() >= due;
        };
    }

    @Test
    void aDeliveryThatRecoversPassesAndReturnsTheTimeAfter() {
        Duration after = AsyncAssert.assertDeliveryRecovers("the event", Duration.ofSeconds(2), () -> { }, arrivingAfter(0, 40));
        assertTrue(after.toMillis() >= 40 && after.toMillis() < 2_000, after.toString());
    }

    @Test
    void aLateDeliveryAfterTheDisruptionFailsWithBothTimesInTheirPlaces() {
        AssertionError e = assertThrows(AssertionError.class,
                () -> AsyncAssert.assertDeliveryRecovers("the event", Duration.ofMillis(500), () -> { }, arrivingAfter(0, 1_200)));
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "^the event sent after the disruption arrived after (\\d+) ms, over the bound of 500 ms;"
                        + " sent before the disruption it arrived after (\\d+) ms$").matcher(e.getMessage());
        assertTrue(m.matches(), e.getMessage());
        assertTrue(Long.parseLong(m.group(1)) >= 1_200, "the time after: " + e.getMessage());
        assertTrue(Long.parseLong(m.group(2)) < 500, "the time before: " + e.getMessage());
    }

    @Test
    void aBaselineThatNeverArrivesFailsBeforeTheDisruption() {
        List<String> calls = new ArrayList<>();
        AssertionError e = assertThrows(AssertionError.class,
                () -> AsyncAssert.assertDeliveryRecovers("the event", Duration.ofMillis(50), () -> calls.add("disrupt"),
                        attempt -> () -> false));
        assertTrue(e.getMessage().startsWith("the event sent before the disruption did not arrive within 500 ms"), e.getMessage());
        assertEquals(List.of(), calls);
    }

    @Test
    void anInterruptWhileWaitingFailsAndKeepsTheFlag() {
        Thread.currentThread().interrupt();
        try {
            AssertionError e = assertThrows(AssertionError.class,
                    () -> AsyncAssert.assertDeliveryRecovers("the event", BOUND, () -> { }, attempt -> () -> false));
            assertTrue(e.getMessage().contains("interrupted"), e.getMessage());
            assertTrue(Thread.currentThread().isInterrupted(), "the interrupt flag was cleared");
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void aCheckThatThrewOnceAndThenJustNeverArrivedIsNotBlamedOnTheThrow() {
        AtomicLong calls = new AtomicLong();
        AssertionError e = assertThrows(AssertionError.class,
                () -> AsyncAssert.assertDeliveryRecovers("the event", Duration.ofMillis(50), () -> { },
                        attempt -> () -> {
                            if (calls.incrementAndGet() == 1) {
                                throw new IllegalStateException("once");
                            }
                            return false;
                        }));
        assertTrue(!e.getMessage().contains("threw"), e.getMessage());
        assertEquals(null, e.getCause());
    }

    @Test
    void aDeliveryThatNeverArrivesAfterTheDisruptionFailsAfterTenTimesTheBound() {
        long start = System.nanoTime();
        AssertionError e = assertThrows(AssertionError.class,
                () -> AsyncAssert.assertDeliveryRecovers("the event", BOUND, () -> { },
                        attempt -> () -> attempt == 0));
        long waited = (System.nanoTime() - start) / 1_000_000;
        String m = e.getMessage();
        assertTrue(m.startsWith("the event sent after the disruption did not arrive within 3000 ms"), m);
        assertTrue(waited >= 3_000, "gave up after " + waited + " ms");
    }

    @Test
    void aSlowDeliveryBeforeTheDisruptionFailsAsABoundThatMeasuresNothing() {
        List<String> calls = new ArrayList<>();
        AssertionError e = assertThrows(AssertionError.class,
                () -> AsyncAssert.assertDeliveryRecovers("the event", BOUND, () -> calls.add("disrupt"), arrivingAfter(900, 10)));
        String m = e.getMessage();
        assertTrue(m.startsWith("the event sent before the disruption arrived after "), m);
        assertTrue(m.contains("already over the bound of 300 ms"), m);
        assertEquals(List.of(), calls, "the disruption ran although the baseline had already failed");
    }

    @Test
    void theDisruptionRunsOnceBetweenTheTwoDeliveries() {
        List<String> calls = new ArrayList<>();
        AsyncAssert.assertDeliveryRecovers("the event", BOUND, () -> calls.add("disrupt"), attempt -> {
            calls.add("send " + attempt);
            return () -> {
                calls.add("arrived? " + attempt);
                return true;
            };
        });
        assertEquals(List.of("send 0", "arrived? 0", "disrupt", "send 1", "arrived? 1"), calls);
    }

    @Test
    void anArrivalCheckThatThrowsIsNotYetArrivedAndIsNamedWhenTheWaitEnds() {
        AtomicLong calls = new AtomicLong();
        AssertionError e = assertThrows(AssertionError.class,
                () -> AsyncAssert.assertDeliveryRecovers("the event", Duration.ofMillis(50), () -> { },
                        attempt -> () -> {
                            calls.incrementAndGet();
                            throw new IllegalStateException("not connected");
                        }));
        assertTrue(e.getMessage().contains("did not arrive within 500 ms"), e.getMessage());
        assertTrue(e.getCause() instanceof IllegalStateException, String.valueOf(e.getCause()));
        assertTrue(calls.get() > 1, "polled " + calls.get() + " times");
    }

    @Test
    void aDisruptionOrSendThatThrowsFailsNamingWhichStep() {
        AssertionError disrupt = assertThrows(AssertionError.class,
                () -> AsyncAssert.assertDeliveryRecovers("the event", BOUND, () -> {
                    throw new java.io.IOException("link down");
                }, arrivingAfter(0, 0)));
        assertTrue(disrupt.getMessage().startsWith("the disruption threw"), disrupt.getMessage());
        assertTrue(disrupt.getCause() instanceof java.io.IOException);
        AssertionError send = assertThrows(AssertionError.class,
                () -> AsyncAssert.assertDeliveryRecovers("the event", BOUND, () -> { }, attempt -> {
                    if (attempt == 1) {
                        throw new java.io.IOException("refused");
                    }
                    return () -> true;
                }));
        assertTrue(send.getMessage().startsWith("the event sent after the disruption could not be sent"), send.getMessage());
    }

    @Test
    void nullArgumentsAreRefused() {
        assertThrows(IllegalArgumentException.class, () -> AsyncAssert.assertDeliveryRecovers(null, BOUND, () -> { }, arrivingAfter(0, 0)));
        assertThrows(IllegalArgumentException.class, () -> AsyncAssert.assertDeliveryRecovers("x", null, () -> { }, arrivingAfter(0, 0)));
        assertThrows(IllegalArgumentException.class, () -> AsyncAssert.assertDeliveryRecovers("x", Duration.ZERO, () -> { }, arrivingAfter(0, 0)));
        assertThrows(IllegalArgumentException.class, () -> AsyncAssert.assertDeliveryRecovers("x", Duration.ofMillis(-5), () -> { }, arrivingAfter(0, 0)));
        assertThrows(IllegalArgumentException.class, () -> AsyncAssert.assertDeliveryRecovers("x", Duration.ofNanos(500_000), () -> { }, arrivingAfter(0, 0)));
        assertThrows(IllegalArgumentException.class, () -> AsyncAssert.assertDeliveryRecovers("x", Duration.ofSeconds(Long.MAX_VALUE), () -> { }, arrivingAfter(0, 0)));
        assertThrows(IllegalArgumentException.class, () -> AsyncAssert.assertDeliveryRecovers("x", BOUND, null, arrivingAfter(0, 0)));
        assertThrows(IllegalArgumentException.class, () -> AsyncAssert.assertDeliveryRecovers("x", BOUND, () -> { }, null));
        assertThrows(IllegalArgumentException.class, () -> AsyncAssert.assertDeliveryRecovers("x", BOUND, () -> { }, attempt -> null));
    }
}
