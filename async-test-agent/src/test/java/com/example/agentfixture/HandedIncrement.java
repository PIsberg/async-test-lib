package com.example.agentfixture;

import java.util.concurrent.ExecutorService;

/**
 * Hands {@link DirectFieldMutationBean#increment()} to another thread: one the caller starts, or a
 * pool task. Here rather than in the test so the {@code Thread.start}, the {@code submit} and the
 * increment are all woven, as they are in the program under test ({@code PerturbationAdoptionTest},
 * #2073).
 */
public final class HandedIncrement {

    private HandedIncrement() {
    }

    /** Increments {@code bean} on a thread this starts, after spinning {@code lagNanos}, and waits for it. */
    public static void onThread(DirectFieldMutationBean bean, long lagNanos) throws InterruptedException {
        Thread thread = new Thread(() -> {
            lag(lagNanos);
            bean.increment();
        });
        thread.start();
        thread.join();
    }

    /** Increments {@code bean} in a task on {@code pool}, after spinning {@code lagNanos}, and waits for it. */
    public static void onPool(ExecutorService pool, DirectFieldMutationBean bean, long lagNanos) throws Exception {
        pool.submit(() -> {
            lag(lagNanos);
            bean.increment();
        }).get();
    }

    private static void lag(long nanos) {
        long until = System.nanoTime() + nanos;
        while (System.nanoTime() < until) {
            Thread.onSpinWait();
        }
    }
}
