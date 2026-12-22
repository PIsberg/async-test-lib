package se.deversity.asynctest;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A count that has to come to rest after a disruption (#1951). */
class AsyncAssertSettlesTest {

    /** A count that grows by one every {@code everyMillis}, at most {@code times} times. */
    private static LongSupplier growing(long everyMillis, long times) {
        long start = System.nanoTime();
        return () -> 7 + Math.min(times, (System.nanoTime() - start) / Duration.ofMillis(everyMillis).toNanos());
    }

    @Test
    void aCountThatComesToRestPassesAndSaysHowMuchItGrew() {
        long grew = AsyncAssert.assertSettles("reconnects", growing(20, 5), Duration.ofSeconds(1), Duration.ofSeconds(20));
        assertTrue(grew >= 4 && grew <= 5, "grew by " + grew); // one step may fall before the first read
    }

    @Test
    void aCountThatNeverMovesHasSettled() {
        assertEquals(0, AsyncAssert.assertSettles("reconnects", () -> 3, Duration.ofMillis(50), Duration.ofSeconds(20)));
    }

    @Test
    void aCountThatKeepsGrowingFailsWithBothEnds() {
        AssertionError e = assertThrows(AssertionError.class, () -> AsyncAssert.assertSettles("redeliveries",
                growing(20, Long.MAX_VALUE), Duration.ofSeconds(5), Duration.ofSeconds(6)));
        assertTrue(e.getMessage().matches("redeliveries did not settle within 6000 ms: from \\d+ to \\d+, still changing"
                + " after \\d+ changes, never the same for 5000 ms \\(longest \\d+ ms\\)"), e.getMessage());
    }

    @Test
    void anInterruptFailsAndKeepsTheFlag() {
        Thread.currentThread().interrupt();
        try {
            assertThrows(AssertionError.class, () -> AsyncAssert.assertSettles("reconnects", () -> 0,
                    Duration.ofSeconds(1), Duration.ofSeconds(2)));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void badArgumentsAreRefused() {
        AtomicLong count = new AtomicLong();
        Duration second = Duration.ofSeconds(1);
        assertThrows(IllegalArgumentException.class, () -> AsyncAssert.assertSettles(null, count::get, second, second));
        assertThrows(IllegalArgumentException.class, () -> AsyncAssert.assertSettles("x", null, second, second));
        assertThrows(IllegalArgumentException.class, () -> AsyncAssert.assertSettles("x", count::get, null, second));
        assertThrows(IllegalArgumentException.class, () -> AsyncAssert.assertSettles("x", count::get, Duration.ZERO, second));
        assertThrows(IllegalArgumentException.class, () -> AsyncAssert.assertSettles("x", count::get, second, null));
        assertThrows(IllegalArgumentException.class,
                () -> AsyncAssert.assertSettles("x", count::get, second, Duration.ofMillis(999)));
        assertThrows(IllegalArgumentException.class, () -> AsyncAssert.assertSettles("x", count::get, second, Duration.ofDays(2)));
    }
}
