package com.example.agentfixture;

import java.util.List;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Pools that note why they were shut down, in overrides of their own, for whoever finds them so (#2290). */
public class EndedPoolBean {

    /** What everybody updates. */
    public static final class Box {
        private int value;
    }

    /** Updates before the pool is shut down, or, when it is {@code late}, once that is done. */
    public static class NotingPool extends ThreadPoolExecutor {
        private final Box box;
        private final boolean late;

        public NotingPool(Box box, boolean late) {
            super(1, 1, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
            this.box = box;
            this.late = late;
        }

        @Override
        public void shutdown() {
            if (!late) {
                box.value++;
            }
            super.shutdown();
            if (late) {
                box.value++;
            }
        }

        @Override
        public List<Runnable> shutdownNow() {
            box.value++;
            return super.shutdownNow();
        }
    }

    /** As {@link NotingPool}, of the pool with overrides of the JDK's own in between. */
    public static class NotingScheduler extends ScheduledThreadPoolExecutor {
        private final Box box;

        public NotingScheduler(Box box) {
            super(1);
            this.box = box;
        }

        @Override
        public void shutdown() {
            box.value++;
            super.shutdown();
        }

        @Override
        public List<Runnable> shutdownNow() {
            box.value++;
            return super.shutdownNow();
        }
    }

    /** Shuts {@code pool} down, after an update of its own unless the pool makes one. */
    public int end(ThreadPoolExecutor pool, Box box, boolean now, boolean update) {
        if (update) {
            box.value++;
        }
        if (now) {
            pool.shutdownNow();
        } else {
            pool.shutdown();
        }
        return 1;
    }

    /** Updates once the pool says that it was shut down. */
    public int updateOnceItIsShutDown(ThreadPoolExecutor pool, Box box) {
        while (!pool.isShutdown()) {
            Thread.onSpinWait();
        }
        return ++box.value;
    }

    /** Updates once the pool says that it is ending, or has. */
    public int updateOnceItEnds(ThreadPoolExecutor pool, Box box) {
        while (!pool.isTerminating()) {
            Thread.onSpinWait();
        }
        return ++box.value;
    }

    /** As {@link #end}, of a fork/join pool that has work left. */
    public int end(ForkJoinPool pool, Box box) {
        box.value++;
        pool.shutdownNow();
        return 1;
    }

    /** As {@link #updateOnceItEnds(ThreadPoolExecutor, Box)}. */
    public int updateOnceItEnds(ForkJoinPool pool, Box box) {
        while (!pool.isTerminating()) {
            Thread.onSpinWait();
        }
        return ++box.value;
    }
}
