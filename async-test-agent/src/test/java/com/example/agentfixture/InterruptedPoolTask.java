package com.example.agentfixture;

import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A body that hands its wait to a pool and reads the task's value, for
 * {@code TaskInterruptInjectionWeavingTest} (#2077). Woven, so the submit wraps the task and the
 * interrupt injection can reach the pool thread while the task sleeps in its own code.
 */
public final class InterruptedPoolTask {

    /** How many times a task here caught the interrupt, so a test sees the task path ran. */
    public static final AtomicInteger TASK_INTERRUPTS = new AtomicInteger();

    private InterruptedPoolTask() {
    }

    /** The task swallows an interrupt and returns its value as if it had slept. */
    public static String swallowing(ExecutorService pool) throws InterruptedException, ExecutionException {
        Callable<String> sleeper = () -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException swallowed) {
                TASK_INTERRUPTS.incrementAndGet(); // neither rethrown nor restored
            }
            return "slept";
        };
        Future<String> done = pool.submit(sleeper);
        return done.get();
    }

    /** The task restores the flag, so the interrupt is not lost with its value. */
    public static String restoring(ExecutorService pool) throws InterruptedException, ExecutionException {
        Callable<String> sleeper = () -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                TASK_INTERRUPTS.incrementAndGet();
                Thread.currentThread().interrupt();
            }
            return "slept";
        };
        Future<String> done = pool.submit(sleeper);
        return done.get();
    }

    /** The task lets the interrupt out, and the body lets the future's failure out in turn. */
    public static String lettingItOut(ExecutorService pool) throws InterruptedException, ExecutionException {
        Callable<String> sleeper = () -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                TASK_INTERRUPTS.incrementAndGet();
                throw e;
            }
            return "slept";
        };
        Future<String> done = pool.submit(sleeper);
        return done.get();
    }
}
