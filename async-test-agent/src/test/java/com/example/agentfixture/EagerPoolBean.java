package com.example.agentfixture;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Pools that put a task {@code super.execute} refused into their queue themselves (#2229), as Dubbo's
 * {@code EagerThreadPoolExecutor} and Motan's {@code StandardThreadExecutor} do. Their queue says it is
 * full so that the pool grows first; here it always does, so every task but the first is refused.
 */
public final class EagerPoolBean {

    /** A queue that refuses the pool, and takes a task the pool insists on. */
    public static final class TaskQueue extends LinkedBlockingQueue<Runnable> {
        private static final long serialVersionUID = 1L;

        @Override
        public boolean offer(Runnable task) {
            return false;
        }

        boolean force(Runnable task) {
            return super.offer(task);
        }

        boolean retryOffer(Runnable task, long timeout, TimeUnit unit) throws InterruptedException {
            return super.offer(task, timeout, unit);
        }

        void insist(Runnable task) throws InterruptedException {
            super.put(task);
        }
    }

    /** Passes a task to the pool, and queues it itself when the pool refuses it. */
    public abstract static class EagerPool extends ThreadPoolExecutor {
        EagerPool() {
            super(1, 1, 0, TimeUnit.SECONDS, new TaskQueue());
        }

        @Override
        public void execute(Runnable task) {
            try {
                super.execute(task);
            } catch (RejectedExecutionException full) {
                try {
                    requeue(task);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        abstract void requeue(Runnable task) throws InterruptedException;
    }

    /** Dubbo's shape: the queue by a super call, and a timed offer. */
    public static final class RetryingPool extends EagerPool {
        @Override
        void requeue(Runnable task) throws InterruptedException {
            ((TaskQueue) super.getQueue()).retryOffer(task, 0, TimeUnit.MILLISECONDS);
        }
    }

    /** Motan's shape: the pool's own {@code getQueue}, cast to the queue class it was given. */
    public static final class ForcingPool extends EagerPool {
        @Override
        void requeue(Runnable task) {
            ((TaskQueue) getQueue()).force(task);
        }
    }

    /** The same cast, in another method than the one that read the queue. */
    public static final class PassingItsQueuePool extends EagerPool {
        @Override
        void requeue(Runnable task) {
            force(getQueue(), task);
        }

        private static void force(BlockingQueue<Runnable> queue, Runnable task) {
            ((TaskQueue) queue).force(task);
        }
    }

    /** The same cast, after an {@code instanceof}, and a queue method that waits for room. */
    public static final class InsistingPool extends EagerPool {
        @Override
        void requeue(Runnable task) throws InterruptedException {
            if (getQueue() instanceof TaskQueue tasks) {
                tasks.insist(task);
            }
        }
    }

    /** Needs no method of the queue class. */
    public static final class PuttingPool extends EagerPool {
        @Override
        void requeue(Runnable task) throws InterruptedException {
            getQueue().put(task);
        }
    }

    /** Puts a task of its own beside the caller's. */
    public static final class AddingItsOwnPool extends EagerPool {
        public final Runnable own = () -> { };

        @Override
        void requeue(Runnable task) throws InterruptedException {
            getQueue().put(own);
            getQueue().put(task);
        }
    }

    /**
     * Passes every task on to {@code super.execute}, with the JDK's {@code DiscardOldestPolicy}, which
     * evicts the head of the queue and hands the task it was given back to this {@code execute}.
     */
    public static final class DiscardingOldestPool extends ThreadPoolExecutor {
        public DiscardingOldestPool() {
            super(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1), new ThreadPoolExecutor.DiscardOldestPolicy());
        }

        @Override
        public void execute(Runnable task) {
            super.execute(task);
        }
    }

    /** {@return one pool of each shape that queues the caller's task alone} */
    public static List<EagerPool> pools() {
        return List.of(new RetryingPool(), new ForcingPool(), new InsistingPool(), new PuttingPool(),
                new PassingItsQueuePool());
    }

    /** Gives {@code task} to {@code pool} through a woven {@code execute}. */
    public void execute(ThreadPoolExecutor pool, Runnable task) {
        pool.execute(task);
    }

    /** {@return the tasks in the pool's queue}, through a woven {@code getQueue} */
    public List<Runnable> queued(ThreadPoolExecutor pool) {
        return new ArrayList<>(pool.getQueue());
    }

    /** {@return whether {@code task} was removed}, through a woven {@code remove} */
    public boolean remove(ThreadPoolExecutor pool, Runnable task) {
        return pool.remove(task);
    }
}
