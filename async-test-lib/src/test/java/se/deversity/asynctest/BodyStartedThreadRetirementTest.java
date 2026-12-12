package se.deversity.asynctest;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.RaceConditionDetector;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A thread the test body starts is retired from the happens-before clocks once it has ended, at
 * the next round's start, as the runner's own workers are (#1861, after #1857).
 *
 * <p>The body announces each helper the way the agent's woven {@code Thread.start} does
 * ({@link AsyncTestContext#threadSpawned} and the fork), so the test does not depend on the agent
 * weaving this class.
 */
class BodyStartedThreadRetirementTest {

    static final class Box {
        int value;
    }

    private static final int THREADS = 4;
    private static final int ROUNDS = 60;

    private static AsyncTestConfig config() {
        return AsyncTestConfig.builder()
                .threads(THREADS).invocations(ROUNDS).useVirtualThreads(false)
                .includes(new DetectorType[] {DetectorType.RACE_CONDITIONS})
                .timeoutMs(60_000).licenseMockMode(true).build();
    }

    /** Starts {@code task} on a new thread as woven code does, and waits for it. */
    private static void startAndJoin(Runnable task) {
        Thread helper = new Thread(task);
        AsyncTestContext.threadSpawned(helper);
        HappensBefore.fork(helper);
        helper.start();
        try {
            helper.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    @Test
    @DisplayName("a field each body's own helper thread passes along remembers one round's helpers, not every body's (#1861)")
    void aSharedClockForgetsTheHelpersOfFinishedRounds() throws Throwable {
        Object hub = new Object();
        AsyncTestRunner.run(config(), () -> startAndJoin(() -> {
            HappensBefore.acquireVolatile(hub, "Hub.value");
            HappensBefore.releaseVolatile(hub, "Hub.value");
        }));
        AtomicInteger size = new AtomicInteger();
        Thread reader = new Thread(() -> {
            HappensBefore.acquireVolatile(hub, "Hub.value");
            size.set(HappensBefore.current().size());
        });
        reader.start();
        reader.join();
        // Every body starts a new helper, so the field's clock gained an entry per body ever run:
        // up to THREADS * ROUNDS (240) here. Retired at the next round's start, one round's are left.
        assertTrue(size.get() <= 4 * THREADS, "the reader's clock knows " + size.get()
                + " threads; one round has " + THREADS + " workers and as many helpers");
    }

    @Test
    @DisplayName("what a body did before starting its helper is still ordered before the helper, in every round")
    void aHelpersForkEdgeIsKeptInItsRound() throws Throwable {
        RaceConditionDetector detector = new RaceConditionDetector();
        AsyncTestRunner.run(config(), () -> {
            Box box = new Box();
            box.value = 1;
            detector.recordFieldWrite(box, "value");
            startAndJoin(() -> {
                detector.recordFieldRead(box, "value");
                box.value++;
                detector.recordFieldWrite(box, "value");
            });
        });
        assertFalse(detector.analyzeRaceConditions().hasIssues(),
                "the body wrote the box and then started the helper that used it: the start orders "
                        + "the two in every round, retired helpers of earlier rounds or not");
    }
}
