package se.deversity.asynctest;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.RaceConditionDetector;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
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

    /** {@return how many threads {@code stamp} knows}, read through the package's own accessor. */
    private static int stampSize(HappensBefore.Stamp stamp) {
        try {
            java.lang.reflect.Method size = HappensBefore.Stamp.class.getDeclaredMethod("size");
            size.setAccessible(true);
            return (int) size.invoke(stamp);
        } catch (ReflectiveOperationException e) {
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
            size.set(stampSize(HappensBefore.current()));
        });
        reader.start();
        reader.join();
        // Every body starts a new helper, so the field's clock gained an entry per body ever run:
        // up to THREADS * ROUNDS (240) here. Retired at the next round's start, one round's are left.
        assertTrue(size.get() <= 4 * THREADS, "the reader's clock knows " + size.get()
                + " threads; one round has " + THREADS + " workers and as many helpers");
    }

    @Test
    @DisplayName("what a helper did is ordered before what the body does after joining it, in every round")
    void aHelpersJoinEdgeIsKeptInItsRound() throws Throwable {
        RaceConditionDetector detector = new RaceConditionDetector();
        AsyncTestRunner.run(config(), () -> {
            Box box = new Box();
            Thread helper = new Thread(() -> {
                box.value = 1;
                detector.recordFieldWrite(box, "value");
            });
            AsyncTestContext.threadSpawned(helper);
            HappensBefore.fork(helper);
            helper.start();
            try {
                helper.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
            HappensBefore.join(helper); // as the woven Thread.join records it
            detector.recordFieldRead(box, "value");
        });
        assertFalse(detector.analyzeRaceConditions().hasIssues(),
                "the join orders the helper's write before the body's read through the helper's own "
                        + "entry, which a helper keeps for the round it ran in");
    }

    @Test
    @DisplayName("only a started thread that has ended is taken for retirement, once")
    void onlyEndedThreadsAreTaken() throws InterruptedException {
        AsyncTestContext context = new AsyncTestContext(AsyncTestConfig.builder().threads(1).build());
        java.util.concurrent.CountDownLatch hold = new java.util.concurrent.CountDownLatch(1);
        Thread unstarted = new Thread(() -> { });
        Thread running = new Thread(() -> {
            try {
                hold.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        Thread ended = new Thread(() -> { });
        Thread announcer = new Thread(() -> {
            AsyncTestContext.install(context);
            try {
                AsyncTestContext.threadSpawned(unstarted);
                AsyncTestContext.threadSpawned(running);
                AsyncTestContext.threadSpawned(ended);
                AsyncTestContext.threadSpawned(ended); // a second announcement adds nothing
            } finally {
                AsyncTestContext.uninstall();
            }
        });
        announcer.start();
        announcer.join();
        running.start();
        ended.start();
        ended.join();
        try {
            assertArrayEquals(new long[] {ended.threadId()}, context.takeEndedSpawnedThreads(),
                    "a thread not yet started, or still running, may still record in this round");
            assertArrayEquals(new long[0], context.takeEndedSpawnedThreads(), "an ended thread is taken once");
        } finally {
            hold.countDown();
            running.join();
        }
        assertArrayEquals(new long[] {running.threadId()}, context.takeEndedSpawnedThreads(),
                "once it has ended, the running one is taken too");
    }
}
