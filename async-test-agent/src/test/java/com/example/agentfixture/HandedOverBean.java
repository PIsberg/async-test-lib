package com.example.agentfixture;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * A plain field that work handed over in one of the less common ways touches (#2290). Woven by the e2e test that
 * drives it. The latches between the threads are the test's own, in code that is not woven, so they order nothing.
 */
public class HandedOverBean {

    /** The plain field the work and the caller update. */
    public static final class Box {
        int value;
    }

    /** How the work is handed over. */
    public enum Way {
        INVOKE_ALL, INVOKE_ALL_TIMED, INVOKE_ANY, INVOKE_ANY_TIMED, SCHEDULE_RUNNABLE, SCHEDULE_CALLABLE,
        COMPLETE_ASYNC, COMPLETE_ASYNC_ON_A_POOL, COMPLETION_SERVICE_CALLABLE, COMPLETION_SERVICE_RUNNABLE
    }

    private final Box box = new Box();

    /** Writes, hands over work that updates, waits for it in the way's own manner, and updates again. */
    public int updateOnBothSides(ScheduledExecutorService pool, Way how) throws Exception {
        box.value = 1;
        waitFor(pool, how, () -> ++box.value);
        return ++box.value == 3 ? 1 : -1;
    }

    private static void waitFor(ScheduledExecutorService pool, Way how, Callable<Integer> work) throws Exception {
        switch (how) {
            case INVOKE_ALL -> pool.invokeAll(List.of(work));
            case INVOKE_ALL_TIMED -> pool.invokeAll(List.of(work), 10, TimeUnit.SECONDS);
            case INVOKE_ANY -> pool.invokeAny(List.of(work));
            case INVOKE_ANY_TIMED -> pool.invokeAny(List.of(work), 10, TimeUnit.SECONDS);
            default -> handOver(pool, how, work).get();
        }
    }

    /** Hands one piece of work over in one of the ways that do not wait for it. */
    private static Future<?> handOver(ScheduledExecutorService pool, Way how, Callable<Integer> work)
            throws InterruptedException {
        return switch (how) {
            case SCHEDULE_RUNNABLE -> pool.schedule(() -> {
                run(work);
            }, 1, TimeUnit.MILLISECONDS);
            case SCHEDULE_CALLABLE -> pool.schedule(work, 0, TimeUnit.MILLISECONDS);
            case COMPLETE_ASYNC -> new CompletableFuture<Integer>().completeAsync(() -> run(work));
            case COMPLETE_ASYNC_ON_A_POOL -> new CompletableFuture<Integer>().completeAsync(() -> run(work), pool);
            case COMPLETION_SERVICE_CALLABLE -> {
                CompletionService<Integer> service = new ExecutorCompletionService<>(pool);
                service.submit(work);
                yield service.take();
            }
            case COMPLETION_SERVICE_RUNNABLE -> {
                ExecutorCompletionService<Integer> service = new ExecutorCompletionService<>(pool);
                service.submit(() -> {
                    run(work);
                }, 1);
                yield service.take();
            }
            default -> throw new IllegalArgumentException(how + " waits");
        };
    }

    private static Integer run(Callable<Integer> work) {
        try {
            return work.call();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Two pieces of work handed over in the given way update with nothing between them. {@code meet} returns once
     * both are there, so each has a thread of its own.
     */
    public int updateInTwoPieces(ScheduledExecutorService pool, Way how, Runnable meet) throws Exception {
        Callable<Integer> work = () -> {
            meet.run();
            return ++box.value;
        };
        switch (how) {
            case INVOKE_ALL -> pool.invokeAll(List.of(work, work));
            case INVOKE_ALL_TIMED -> pool.invokeAll(List.of(work, work), 10, TimeUnit.SECONDS);
            case INVOKE_ANY -> pool.invokeAny(List.of(work, work));
            case INVOKE_ANY_TIMED -> pool.invokeAny(List.of(work, work), 10, TimeUnit.SECONDS);
            case COMPLETION_SERVICE_CALLABLE, COMPLETION_SERVICE_RUNNABLE -> {
                CompletionService<Integer> service = new ExecutorCompletionService<>(pool);
                for (int i = 0; i < 2; i++) {
                    if (how == Way.COMPLETION_SERVICE_CALLABLE) {
                        service.submit(work);
                    } else {
                        service.submit(() -> {
                            run(work);
                        }, 1);
                    }
                }
                service.take().get();
                service.take().get();
            }
            default -> {
                Future<?> one = handOver(pool, how, work);
                Future<?> two = handOver(pool, how, work);
                one.get();
                two.get();
            }
        }
        return 1;
    }

    /** A timed {@code invokeAll} gives up on work that ignores the interrupt, writes later and says when it did. */
    public int updateAfterGivingUp(ScheduledExecutorService pool, Runnable gaveUp, Runnable waitUntilGivenUp,
                                   Runnable wrote, Runnable waitUntilWritten) throws InterruptedException {
        List<Future<Integer>> futures = pool.invokeAll(List.of(() -> {
            waitUntilGivenUp.run();
            box.value = 7;
            wrote.run();
            return 7;
        }), 50, TimeUnit.MILLISECONDS);
        gaveUp.run();
        waitUntilWritten.run();
        int updated = ++box.value;
        return futures.get(0).isCancelled() ? updated : -1;
    }

    /**
     * {@code invokeAny} returns what the first piece of work made while the second runs on, and writes later.
     * {@code meet} returns once both run.
     */
    public int updateBesideTheLoser(ScheduledExecutorService pool, Runnable meet, Runnable won, Runnable waitUntilWon,
                                    Runnable wrote, Runnable waitUntilWritten) throws Exception {
        String winner = pool.invokeAny(List.of(() -> {
            meet.run();
            return "won";
        }, () -> {
            meet.run();
            waitUntilWon.run();
            box.value = 7;
            wrote.run();
            return "lost";
        }));
        won.run();
        waitUntilWritten.run();
        int updated = ++box.value;
        return "won".equals(winner) ? updated : -1;
    }
}
