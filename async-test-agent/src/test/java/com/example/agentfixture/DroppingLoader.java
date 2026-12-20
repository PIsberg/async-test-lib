package com.example.agentfixture;

import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Loads a value on a pool whose one worker and one queue slot are taken (#2232). What becomes of the
 * load is up to the rejection handler it is built with. It records nothing: the woven submit,
 * supplyAsync, invokeAll, get and join are the only feed.
 */
public final class DroppingLoader implements AutoCloseable {

    private final CountDownLatch gate = new CountDownLatch(1);
    private final ThreadPoolExecutor pool;

    public DroppingLoader(RejectedExecutionHandler handler) throws InterruptedException {
        pool = new ThreadPoolExecutor(1, 1, 1, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1), handler);
        CountDownLatch running = new CountDownLatch(1);
        pool.execute(() -> {
            running.countDown();
            try {
                gate.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        running.await();
        pool.execute(() -> { });
    }

    /** {@return the value, or {@code null} when it did not come in time} */
    public String submitAndWait() throws InterruptedException, ExecutionException {
        Future<String> value = pool.submit(() -> "value");
        return within(value);
    }

    /** {@return the value, or {@code null} when it did not come in time} */
    public String supplyAndWait() throws InterruptedException, ExecutionException {
        return within(CompletableFuture.supplyAsync(() -> "value", pool));
    }

    /**
     * {@return the values, if the pool ran every task}; a pool that dropped one keeps the caller here
     * (#2240). There are three, since the busy worker and the queued task may each stand for one of them.
     */
    public List<Future<String>> loadAll() throws InterruptedException {
        return pool.invokeAll(List.<Callable<String>>of(() -> "one", () -> "two", () -> "three"));
    }

    /** Warms a cache and keeps no future, which is what a discarding policy is for. */
    public void warmUp() {
        pool.submit(() -> "value");
    }

    private static String within(Future<String> value) throws InterruptedException, ExecutionException {
        try {
            return value.get(20, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            return null;
        }
    }

    @Override
    public void close() throws InterruptedException {
        gate.countDown();
        pool.shutdown();
        pool.awaitTermination(10, TimeUnit.SECONDS);
    }
}
