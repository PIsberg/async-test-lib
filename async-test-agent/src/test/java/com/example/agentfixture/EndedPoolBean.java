package com.example.agentfixture;

import java.util.List;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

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

    /** A pool whose handler, written as a class or as a lambda, updates the box itself and tells nobody. */
    public ThreadPoolExecutor withAHandler(Box box, boolean lambda) {
        class Updating implements RejectedExecutionHandler {
            @Override
            public void rejectedExecution(Runnable task, ThreadPoolExecutor pool) {
                box.value++;
            }
        }
        return new ThreadPoolExecutor(1, 1, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
                lambda ? (task, pool) -> box.value++ : new Updating());
    }

    /** Gives {@code pool} a task once {@code waitUntilShutDown} is over, which says nothing of who did it. */
    public int executeOnceItIsShutDown(ThreadPoolExecutor pool, Box box, Runnable waitUntilShutDown) {
        waitUntilShutDown.run();
        pool.execute(() -> { });
        return ++box.value;
    }

    /** As {@link #executeOnceItIsShutDown}, of a completion service in front of the pool, which passes the refusal on. */
    public int submitOnceItIsShutDown(ThreadPoolExecutor pool, Box box, boolean value, Runnable waitUntilShutDown) {
        waitUntilShutDown.run();
        CompletionService<Integer> service = new ExecutorCompletionService<>(pool);
        try {
            Future<Integer> taken = value ? service.submit(() -> { }, 1) : service.submit(() -> 1);
            return taken.isDone() ? 0 : -1;
        } catch (RejectedExecutionException refused) {
            return ++box.value;
        }
    }

    private volatile Future<?> repeated;

    /** Schedules a task through a wrapper that nobody has once this returns, and shuts the pool down after an update. */
    public int scheduleAndEnd(Box box, Consumer<Object> made) {
        ScheduledExecutorService wrapper = Executors.newSingleThreadScheduledExecutor();
        made.accept(wrapper);
        repeated = wrapper.scheduleAtFixedRate(() -> { }, 1, 1, TimeUnit.DAYS); // which publishes no update yet
        box.value++;
        wrapper.shutdown();
        return 1;
    }

    /** Updates once the task of {@link #scheduleAndEnd}, looked at no sooner than {@code collected} returns, was cancelled. */
    public int updateOnceItWasCancelled(Box box, Runnable collected) {
        collected.run();
        return repeated.isCancelled() ? ++box.value : 0;
    }

    /** Shuts {@code pool} down, then waits for it in vain, and stops it after an update. */
    public int endInTwoSteps(ThreadPoolExecutor pool, Box box, Runnable shutDown) throws InterruptedException {
        pool.shutdown();
        shutDown.run();
        if (!pool.awaitTermination(10, TimeUnit.MILLISECONDS)) {
            box.value++;
            pool.shutdownNow();
        }
        return 1;
    }

    /** Updates once the pool has ended. */
    public int updateOnceItHasEnded(ThreadPoolExecutor pool, Box box, boolean ask) throws InterruptedException {
        while (!(ask ? pool.isTerminated() : pool.awaitTermination(10, TimeUnit.SECONDS))) {
            Thread.onSpinWait();
        }
        return ++box.value;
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
