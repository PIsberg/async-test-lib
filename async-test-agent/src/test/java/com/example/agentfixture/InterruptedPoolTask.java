package com.example.agentfixture;

import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;

/**
 * A body that hands its wait to a pool and waits for the result, for
 * {@code TaskInterruptInjectionWeavingTest} (#2077). Woven, so the submit wraps the task and the
 * interrupt injection can reach the pool thread while the task sleeps in its own code.
 */
public final class InterruptedPoolTask {

    private InterruptedPoolTask() {
    }

    /** The task swallows an interrupt: its future completes normally, as if nothing happened. */
    public static void swallowing(ExecutorService pool) throws InterruptedException, ExecutionException {
        Future<?> done = pool.submit(() -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException swallowed) {
                // neither rethrown nor restored
            }
        });
        done.get();
    }

    /** The task restores the flag, so whoever cancelled it can still see it. */
    public static void restoring(ExecutorService pool) throws InterruptedException, ExecutionException {
        Future<?> done = pool.submit(() -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        done.get();
    }

    /** The task lets the interrupt out; the body reads the future's failure as an interrupted call. */
    public static void lettingItOut(ExecutorService pool) throws InterruptedException {
        Callable<Object> sleeper = () -> {
            Thread.sleep(300);
            return "slept";
        };
        Future<Object> done = pool.submit(sleeper);
        try {
            done.get();
        } catch (ExecutionException e) {
            if (!(e.getCause() instanceof InterruptedException)) {
                throw new IllegalStateException(e);
            }
        }
    }
}
