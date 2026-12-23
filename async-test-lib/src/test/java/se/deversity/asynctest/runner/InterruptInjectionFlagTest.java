package se.deversity.asynctest.runner;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.InterruptInjectionWaits;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The flag a body restored after an injected interrupt is cleared when the body leaves, on the
 * worker's own thread (#2149 review). Through the runner this cannot be seen: a pool worker's flag is
 * cleared between tasks by the pool itself, so a later body finds it clear either way.
 */
class InterruptInjectionFlagTest {

    @Test
    void aRestoredFlagIsClearedWhenTheBodyLeaves() {
        InterruptInjection injection = new InterruptInjection(1, worker -> { }, tasks -> { });
        InterruptInjection.RoundInjection round = injection.open(42L, 1); // no body timed yet: no delay
        try {
            long start = System.nanoTime();
            round.enter(0, start);
            assertTrue(InterruptInjectionWaits.sleepRestoringTheFlag(10_000), "the injector interrupted the wait");
            assertTrue(Thread.currentThread().isInterrupted(), "the body restored the flag");
            assertNull(round.leave(0, start, null), "a body that restored the flag passed the interrupt on");
            assertFalse(Thread.currentThread().isInterrupted(),
                    "leave() cleared the flag, so a later body on this thread does not inherit it");
            assertEquals(1, injection.delivered());
        } finally {
            round.close();
            Thread.interrupted();
        }
    }
}
