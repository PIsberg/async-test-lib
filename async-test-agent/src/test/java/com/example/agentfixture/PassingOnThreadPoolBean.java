package com.example.agentfixture;

import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * A {@code ThreadPoolExecutor} subclass with an {@code execute}, a {@code remove} and a
 * {@code shutdownNow} of its own, each passing on to the pool with a super call (#1238), as Dubbo's
 * eager pool does with {@code execute}. Woven, so each override must see the caller's tasks only.
 */
public final class PassingOnThreadPoolBean {

    /** One thread, two queue slots: a fourth task is refused. Keeps what each override saw. */
    public static class PassingOnPool extends ThreadPoolExecutor {
        public final List<Runnable> executed = new CopyOnWriteArrayList<>();
        public final List<Runnable> removed = new CopyOnWriteArrayList<>();
        public final List<Runnable> neverRan = new CopyOnWriteArrayList<>();

        public PassingOnPool() {
            super(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(2));
        }

        @Override
        public void execute(Runnable task) {
            executed.add(task);
            super.execute(task);
        }

        @Override
        public boolean remove(Runnable task) {
            removed.add(task);
            return super.remove(task);
        }

        @Override
        public List<Runnable> shutdownNow() {
            List<Runnable> left = super.shutdownNow();
            neverRan.addAll(left);
            return left;
        }
    }

    /** A second subclass, whose super call reaches the first one's override. */
    public static final class DeeperPool extends PassingOnPool {
        public final List<Runnable> deeper = new CopyOnWriteArrayList<>();

        @Override
        public void execute(Runnable task) {
            deeper.add(task);
            super.execute(task);
        }
    }

    /** Gives {@code task} to {@code pool} through a woven {@code execute}. */
    public void execute(ThreadPoolExecutor pool, Runnable task) {
        pool.execute(task);
    }

    /** {@return whether {@code task} was removed}, through a woven {@code remove} */
    public boolean remove(ThreadPoolExecutor pool, Runnable task) {
        return pool.remove(task);
    }

    /** {@return what never ran}, through a woven {@code shutdownNow} */
    public List<Runnable> shutdownNow(ThreadPoolExecutor pool) {
        return pool.shutdownNow();
    }
}
