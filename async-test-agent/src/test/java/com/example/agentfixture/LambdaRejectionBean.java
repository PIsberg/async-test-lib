package com.example.agentfixture;

import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Pools whose rejection handler is a lambda or a method reference, each of which keeps the task it
 * was handed (#1238). One worker and one queue slot, so the third task is refused.
 */
public class LambdaRejectionBean {

    /** The tasks this bean's own handlers were handed. */
    public final List<Runnable> refused = new CopyOnWriteArrayList<>();

    /** A handler written as a lambda that captures this bean and a two-slot value. */
    public ThreadPoolExecutor withLambda(long tag) {
        return pool((task, pool) -> {
            if (tag > 0) {
                refused.add(task);
            }
        });
    }

    /** A handler that makes room and queues the task it was handed itself, as many "wait for room" ones do. */
    public ThreadPoolExecutor withRequeueing() {
        return pool((task, pool) -> {
            refused.add(task);
            pool.getQueue().poll();
            if (!pool.getQueue().offer(task)) {
                throw new IllegalStateException("there was room");
            }
        });
    }

    /** {@return the tasks in the pool's queue}, through a woven {@code getQueue} */
    public List<Runnable> queued(ThreadPoolExecutor pool) {
        return List.copyOf(pool.getQueue());
    }

    /** A handler written as a reference to a private method of this class. */
    public ThreadPoolExecutor withPrivateReference() {
        return pool(this::keep);
    }

    /** A handler written as a reference to a method a subclass may override, in a class nobody wove. */
    public ThreadPoolExecutor withOverridableReference() {
        return pool(this::keepOverridable);
    }

    /** A handler somebody else built, set on the pool afterwards. */
    public ThreadPoolExecutor withHandler(RejectedExecutionHandler handler) {
        ThreadPoolExecutor pool = pool(new ThreadPoolExecutor.AbortPolicy());
        pool.setRejectedExecutionHandler(handler);
        return pool;
    }

    private void keep(Runnable task, ThreadPoolExecutor pool) {
        refused.add(task);
    }

    /** Keeps the task; not final, so what runs here is the subclass's choice. */
    protected void keepOverridable(Runnable task, ThreadPoolExecutor pool) {
        refused.add(task);
    }

    /** Submits from woven code. */
    public void execute(ThreadPoolExecutor pool, Runnable task) {
        pool.execute(task);
    }

    /** Submits from woven code, to whatever executor stands in front of the pool. */
    public void execute(Executor executor, Runnable task) {
        executor.execute(task);
    }

    private static ThreadPoolExecutor pool(RejectedExecutionHandler handler) {
        return new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1), handler);
    }
}
