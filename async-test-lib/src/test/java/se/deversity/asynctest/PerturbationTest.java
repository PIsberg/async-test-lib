package se.deversity.asynctest;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code perturb = true} widens race windows by pausing a worker at a few of its scheduling points
 * while the other workers run on (#2042): a check-then-act whose window is one point wide, which a
 * plain round rarely splits, is split in most rounds.
 *
 * <p>The points here are explicit {@link AsyncTestContext#schedulePoint()} calls, so no agent is
 * needed; with the agent every woven access is one.
 */
class PerturbationTest {

    private static final int ROUNDS = 100;

    /**
     * Two workers per round each read a counter, cross one scheduling point, and write back what
     * they read plus one; returns in how many rounds an update was lost.
     */
    private static int roundsThatLostAnUpdate(boolean perturb, boolean locked) throws Throwable {
        AtomicInteger counter = new AtomicInteger();
        AtomicInteger lost = new AtomicInteger();
        AtomicInteger bodies = new AtomicInteger();
        Object lock = new Object();
        AsyncTestRunner.run(AsyncTestConfig.builder().threads(2).invocations(ROUNDS).useVirtualThreads(false)
                .perturb(perturb).timeoutMs(60_000).licenseMockMode(true).build(), () -> {
            boolean lead = bodies.getAndIncrement() % 2 == 0;
            if (locked) {
                synchronized (lock) {
                    int seen = counter.get();
                    AsyncTestContext.schedulePoint();
                    counter.set(seen + 1);
                }
            } else {
                int seen = counter.get();
                AsyncTestContext.schedulePoint(); // the whole window: one point wide
                counter.set(seen + 1);
            }
            AsyncTestContext.rendezvous(); // both have written
            if (lead) {
                if (counter.get() != 2) {
                    lost.incrementAndGet();
                }
                counter.set(0);
            }
            AsyncTestContext.rendezvous(); // the next round starts from 0
        });
        return lost.get();
    }

    @Test
    void aWindowOnePointWideIsSplitInMostRounds() throws Throwable {
        int lost = roundsThatLostAnUpdate(true, false);
        assertTrue(lost >= ROUNDS / 2, "perturbation split the window in only " + lost + " of " + ROUNDS + " rounds");
    }

    @Test
    void codeThatHoldsALockAcrossTheWindowStaysExact() throws Throwable {
        assertEquals(0, roundsThatLostAnUpdate(true, true));
    }

    @Test
    void perturbationAndAControlledScheduleCannotBeCombined() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> AsyncTestConfig.builder()
                .perturb(true).controlledSchedule(true).build());
        assertTrue(e.getMessage().contains("perturb"), e.getMessage());
    }

    @Test
    void theAnnotationReachesTheConfig() throws NoSuchMethodException {
        AsyncTest ann = Annotated.class.getDeclaredMethod("perturbed").getAnnotation(AsyncTest.class);
        assertTrue(AsyncTestConfig.from(ann).perturb);
        assertTrue(!AsyncTestConfig.builder().build().perturb, "off by default");
    }

    static final class Annotated {
        @AsyncTest(perturb = true)
        void perturbed() {
            // only the annotation is read
        }
    }
}
