package se.deversity.asynctest.example;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Handles orders on a pool meant to grow from one thread to four under load.
 *
 * <p>{@link #unbounded} never grows: a {@link ThreadPoolExecutor} starts a thread beyond its core
 * size only when its queue refuses a task, and a {@code LinkedBlockingQueue} without a bound refuses
 * none. {@link #bounded} is the fix.
 */
public final class OrderPool implements AutoCloseable {

    /** Told after each order is handed over, so a test can watch. */
    public interface Probe {
        Probe NONE = pool -> { };

        void submitted(ThreadPoolExecutor pool);
    }

    private final ThreadPoolExecutor pool;
    private final Probe probe;

    private OrderPool(BlockingQueue<Runnable> queue, Probe probe) {
        this.pool = new ThreadPoolExecutor(1, 4, 30, TimeUnit.SECONDS, queue,
                new ThreadPoolExecutor.CallerRunsPolicy());
        this.probe = probe;
    }

    /** The bug: the maximum of four threads is never reached. */
    public static OrderPool unbounded(Probe probe) {
        return new OrderPool(new LinkedBlockingQueue<>(), probe);
    }

    /** The fix: two orders may wait, and the next ones start threads. */
    public static OrderPool bounded(Probe probe) {
        return new OrderPool(new ArrayBlockingQueue<>(2), probe);
    }

    public void handle(Runnable order) {
        pool.execute(order);
        probe.submitted(pool);
    }

    public int threads() {
        return pool.getPoolSize();
    }

    @Override
    public void close() throws InterruptedException {
        pool.shutdown();
        pool.awaitTermination(10, TimeUnit.SECONDS);
    }
}
