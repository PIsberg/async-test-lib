package se.deversity.asynctest.runner;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.InterruptInjectionWaits;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A pool may start a worker's task only after the round's interrupt went to the worker, which was
 * waiting for that task. The run has handed a task to a pool all the same, so later even rounds aim at
 * a task and leave the waiting worker alone (#2077).
 */
class InterruptInjectionLateTaskTest {

    @Test
    void aTaskThatStartsAfterTheInterruptCountsAsHandedOver() throws InterruptedException {
        AtomicReference<@Nullable Function<Thread, @Nullable Consumer<@Nullable Throwable>>> following =
                new AtomicReference<>();
        InterruptInjection injection = new InterruptInjection(1, worker -> { }, following::set);
        Thread worker = Thread.currentThread();

        InterruptInjection.RoundInjection first = injection.open(42L, 0); // no body timed yet: no delay
        try {
            long start = System.nanoTime();
            first.enter(0, start);
            assertTrue(InterruptInjectionWaits.sleepRestoringTheFlag(10_000), "no task was handed over yet");
            assertNull(first.leave(0, start, null));
            startTask(following.get(), worker);
        } finally {
            first.close();
            Thread.interrupted();
        }

        InterruptInjection.RoundInjection third = injection.open(43L, 2);
        try {
            long start = System.nanoTime();
            third.enter(0, start);
            assertFalse(InterruptInjectionWaits.sleepRestoringTheFlag(300), "an even round now looks for a task only");
            assertNull(third.leave(0, start, null));
        } finally {
            third.close();
            Thread.interrupted();
        }
        assertEquals(1, injection.delivered());
    }

    @Test
    void aTaskItsWorkerRunsItselfDoesNotCount() {
        AtomicReference<@Nullable Function<Thread, @Nullable Consumer<@Nullable Throwable>>> following =
                new AtomicReference<>();
        InterruptInjection injection = new InterruptInjection(1, worker -> { }, following::set);

        InterruptInjection.RoundInjection first = injection.open(42L, 0);
        try {
            Function<Thread, @Nullable Consumer<@Nullable Throwable>> follows = following.get();
            assertNotNull(follows);
            assertNull(follows.apply(Thread.currentThread()), "a full pool's CallerRunsPolicy: the body runs its task");
        } finally {
            first.close();
        }

        InterruptInjection.RoundInjection third = injection.open(43L, 2);
        try {
            long start = System.nanoTime();
            third.enter(0, start);
            assertTrue(InterruptInjectionWaits.sleepRestoringTheFlag(10_000), "no pool has a task, so the worker is interrupted");
            assertNull(third.leave(0, start, null));
        } finally {
            third.close();
            Thread.interrupted();
        }
        assertEquals(1, injection.delivered());
    }

    /** Runs on a pool's thread what the agent calls there right before a task of {@code worker}'s. */
    private static void startTask(@Nullable Function<Thread, @Nullable Consumer<@Nullable Throwable>> following,
                                  Thread worker) throws InterruptedException {
        assertNotNull(following);
        AtomicReference<@Nullable Consumer<@Nullable Throwable>> told = new AtomicReference<>();
        Thread pool = new Thread(() -> told.set(following.apply(worker)), "pool");
        pool.start();
        pool.join();
        assertNull(told.get(), "the round has sent its interrupt, so it follows no task");
    }
}
