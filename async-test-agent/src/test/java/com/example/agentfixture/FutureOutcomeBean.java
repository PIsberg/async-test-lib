package com.example.agentfixture;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A plain field a task writes and the submitter updates once a future made of the task's says it is done
 * (#2288). Woven by the e2e test that drives it, so every call on a future below goes through the agent's hook.
 */
public class FutureOutcomeBean {

    /** The plain field the task writes and the submitter updates. */
    public static final class Box {
        int value;
    }

    private final Box box = new Box();

    /** Writes in the task and cancels its own future there; updates once the future is done. */
    public int updateAfterTheTaskCancelledItself(ExecutorService pool) throws InterruptedException {
        AtomicReference<Future<?>> self = new AtomicReference<>();
        self.set(pool.submit(() -> {
            while (self.get() == null) {
                Thread.onSpinWait();
            }
            box.value = 7;
            self.get().cancel(false);
        }));
        while (!self.get().isDone()) {
            Thread.sleep(1);
        }
        return ++box.value;
    }

    /** Joins behind a handler of failures there are none of, as most code that handles them does. */
    public int updateAfterASkippedHandler(ExecutorService pool) {
        CompletableFuture.supplyAsync(() -> box.value = 7, pool).exceptionally(failure -> 0).join();
        return ++box.value;
    }

    /** Joins behind a stage the failure of the task skips. */
    public int updateAfterASkippedStage(ExecutorService pool) {
        try {
            CompletableFuture.runAsync(() -> {
                box.value = 7;
                throw new IllegalStateException("the task's own");
            }, pool).thenApply(nothing -> 1).join();
        } catch (CompletionException expected) {
            return ++box.value;
        }
        return -1;
    }

    /** Completes an {@code allOf} by hand while its task runs; updates after the task has ended all the same. */
    public int updateAfterAnAbandonedAllOf(ExecutorService pool, Runnable abandoned, Runnable waitForIt)
            throws InterruptedException {
        CompletableFuture<Void> all = CompletableFuture.allOf(CompletableFuture.runAsync(() -> {
            waitForIt.run();
            box.value = 7;
        }, pool));
        all.complete(null);
        abandoned.run();
        pool.shutdown();
        while (!terminated(pool)) {
            Thread.sleep(1);
        }
        all.join();
        return ++box.value;
    }

    /** A way to ask a future for its outcome without waiting for it. */
    public enum Poll { GET_NOW, GET_NOW_EQUAL_TO_ITS_DEFAULT, RESULT_NOW, EXCEPTION_NOW, STATE, FAILED, CANCELLED }

    /** Writes in a task, polls its future in the given way until it is done, then updates. */
    public int updateAfterPolling(ExecutorService pool, Poll how) throws InterruptedException {
        CompletableFuture<Integer> cancelled = new CompletableFuture<>();
        CompletableFuture<Integer> task = CompletableFuture.supplyAsync(() -> {
            box.value = 7;
            if (how == Poll.EXCEPTION_NOW || how == Poll.FAILED) {
                throw new IllegalStateException("the task's own");
            }
            cancelled.cancel(false);
            return 7;
        }, pool);
        switch (how) {
            case GET_NOW -> {
                while (task.getNow(null) == null) {
                    Thread.sleep(1);
                }
            }
            case GET_NOW_EQUAL_TO_ITS_DEFAULT -> {
                untilItSaysSo(task);
                task.getNow(7);
            }
            case RESULT_NOW -> {
                untilItSaysSo(task);
                task.resultNow();
            }
            case EXCEPTION_NOW -> {
                untilItSaysSo(task);
                task.exceptionNow();
            }
            case STATE -> {
                while (task.state() == Future.State.RUNNING) {
                    Thread.sleep(1);
                }
            }
            case FAILED -> {
                while (!task.isCompletedExceptionally()) {
                    Thread.sleep(1);
                }
            }
            case CANCELLED -> {
                while (!cancelled.isCancelled()) {
                    Thread.sleep(1);
                }
            }
        }
        return ++box.value;
    }

    /** Polls a future in the given way while its task runs, and updates after the task has ended all the same. */
    public int updateAfterPollingTooEarly(ExecutorService pool, Poll how, Runnable polled, Runnable waitForThePoll)
            throws InterruptedException {
        CompletableFuture<Integer> task = CompletableFuture.supplyAsync(() -> {
            waitForThePoll.run();
            box.value = 7;
            return 7;
        }, pool);
        boolean early = switch (how) {
            case GET_NOW, GET_NOW_EQUAL_TO_ITS_DEFAULT -> task.getNow(9) == 9;
            case RESULT_NOW, EXCEPTION_NOW -> refuses(task, how);
            case STATE -> task.state() == Future.State.RUNNING;
            case FAILED -> !task.isCompletedExceptionally();
            case CANCELLED -> !task.isCancelled();
        };
        polled.run();
        untilItSaysSo(task);
        int updated = ++box.value;
        return early ? updated : -1;
    }

    private static boolean refuses(Future<Integer> task, Poll how) {
        try {
            return how == Poll.RESULT_NOW ? task.resultNow() == null : task.exceptionNow() == null;
        } catch (IllegalStateException tooEarly) {
            return true;
        }
    }

    /** Waits for the task without a woven call on its future. */
    private static void untilItSaysSo(CompletableFuture<?> task) throws InterruptedException {
        while (task.toString().contains("Not completed")) {
            Thread.sleep(1);
        }
    }

    /** Asks without {@code isTerminated}, which is woven and would order the task before the caller. */
    private static boolean terminated(ExecutorService pool) {
        return pool.toString().contains("Terminated");
    }

    /** A loop of asynchronous steps, each composed onto the one before; {@code -1} when it ended early. */
    public int loop(int steps) {
        return (int) step(0, steps).orTimeout(30, TimeUnit.SECONDS).join() == steps ? 1 : -1;
    }

    private static CompletableFuture<Integer> step(int done, int steps) {
        return done == steps ? CompletableFuture.completedFuture(done)
                : CompletableFuture.completedFuture(done).thenComposeAsync(value -> step(value + 1, steps));
    }
}
