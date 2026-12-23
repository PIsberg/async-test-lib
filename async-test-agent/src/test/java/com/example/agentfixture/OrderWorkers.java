package com.example.agentfixture;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * A pool of one thread that may grow to four, on the queue it is given (#2234). It records nothing:
 * the woven execute and submit are the only feed.
 */
public final class OrderWorkers {

    private OrderWorkers() {
    }

    /** {@return how many threads the pool had once four orders were in it} */
    public static int threadsForFourOrders(BlockingQueue<Runnable> queue) throws InterruptedException {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 4, 1, TimeUnit.SECONDS, queue);
        CountDownLatch gate = new CountDownLatch(1);
        CountDownLatch running = new CountDownLatch(1);
        Runnable order = () -> {
            running.countDown();
            try {
                gate.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        try {
            pool.execute(order);
            running.await();
            pool.execute(order);
            pool.submit(order);
            pool.submit(order);
            return pool.getPoolSize();
        } finally {
            gate.countDown();
            pool.shutdown();
            pool.awaitTermination(10, TimeUnit.SECONDS);
        }
    }
}
