package com.example.agentfixture;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RunnableScheduledFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Tasks given to schedulers of the program's own, as most libraries build them, with and without the race (#2294). */
public class OwnSchedulerBean {

    /** What everybody updates. */
    private static final class Box {
        private int value;
    }

    private final Box box = new Box();
    private volatile Future<?> farOff;

    /** What a scheduler does of its own. */
    public enum Kind {
        /** It has a constructor, which says what becomes of its tasks once it is shut down. */
        NOTHING,
        /** It looks at what a task has thrown, as the ones of Hadoop, Hazelcast and Ignite do. */
        AFTER_EXECUTE,
        /** It is asked for the future of each task, as the one behind Spring's {@code ThreadPoolTaskScheduler} is. */
        DECORATES,
        /** It schedules each task itself, as Netty's {@code UnorderedThreadPoolEventExecutor} does. */
        SCHEDULES
    }

    /** What the overrides below were handed. */
    private static final List<Object> GIVEN = new CopyOnWriteArrayList<>();

    private static class Plain extends ScheduledThreadPoolExecutor {
        Plain() {
            super(2);
            setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        }
    }

    private static final class Looking extends Plain {
        @Override
        protected void afterExecute(Runnable task, Throwable thrown) {
            super.afterExecute(task, thrown);
            if (thrown == null && task instanceof Future<?> future && future.isDone()) {
                try {
                    future.get();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } catch (ExecutionException | CancellationException told) {
                    GIVEN.add(told);
                }
            }
        }
    }

    private static final class Decorating extends Plain {
        @Override
        protected <V> RunnableScheduledFuture<V> decorateTask(Runnable task, RunnableScheduledFuture<V> future) {
            GIVEN.add(task);
            return super.decorateTask(task, future);
        }

        @Override
        protected <V> RunnableScheduledFuture<V> decorateTask(Callable<V> task, RunnableScheduledFuture<V> future) {
            GIVEN.add(task);
            return future;
        }
    }

    private static final class Scheduling extends Plain {
        @Override
        public ScheduledFuture<?> schedule(Runnable task, long delay, TimeUnit unit) {
            GIVEN.add(task);
            return super.schedule(task, delay, unit);
        }

        @Override
        public <V> ScheduledFuture<V> schedule(Callable<V> task, long delay, TimeUnit unit) {
            GIVEN.add(task);
            return super.schedule(task, delay, unit);
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(Runnable task, long delay, long period, TimeUnit unit) {
            GIVEN.add(task);
            return super.scheduleAtFixedRate(task, delay, period, unit);
        }
    }

    /** {@return a new scheduler of the kind, with two threads} */
    public static ScheduledExecutorService scheduler(Kind kind) {
        return switch (kind) {
            case NOTHING -> new Plain();
            case AFTER_EXECUTE -> new Looking();
            case DECORATES -> new Decorating();
            case SCHEDULES -> new Scheduling();
        };
    }

    /** How a task is given to a scheduler. */
    public enum Way { SCHEDULE, SCHEDULE_CALLABLE, AT_FIXED_RATE, WITH_FIXED_DELAY, SUBMIT, SUBMIT_CALLABLE, EXECUTE }

    /** {@return the future of {@code task}, which runs once within a day, {@code null} when there is none} */
    private static Future<?> give(ScheduledExecutorService pool, Way way, long delay, Runnable task) {
        Callable<Integer> answering = () -> {
            task.run();
            return 1;
        };
        return switch (way) {
            case SCHEDULE -> pool.schedule(task, delay, TimeUnit.DAYS);
            case SCHEDULE_CALLABLE -> pool.schedule(answering, delay, TimeUnit.DAYS);
            case AT_FIXED_RATE -> pool.scheduleAtFixedRate(task, delay, 1, TimeUnit.DAYS);
            case WITH_FIXED_DELAY -> pool.scheduleWithFixedDelay(task, delay, 1, TimeUnit.DAYS);
            case SUBMIT -> pool.submit(task);
            case SUBMIT_CALLABLE -> pool.submit(answering);
            case EXECUTE -> {
                pool.execute(task);
                yield null;
            }
        };
    }

    /** Has two tasks update the same box; {@code meet} returns once both are there. */
    public int updateInTwoTasks(ScheduledExecutorService pool, Way way, Runnable meet) throws InterruptedException {
        CountDownLatch done = new CountDownLatch(2);
        Runnable update = () -> {
            meet.run();
            box.value++;
            done.countDown();
        };
        give(pool, way, 0, update);
        give(pool, way, 0, update);
        done.await();
        return 1;
    }

    /** Has a task update between two updates of the thread that gives it to the scheduler, and waits for it. */
    public int updateOnBothSides(ScheduledExecutorService pool, Way way) throws InterruptedException, ExecutionException {
        CountDownLatch done = new CountDownLatch(1);
        boolean periodic = way == Way.AT_FIXED_RATE || way == Way.WITH_FIXED_DELAY;
        box.value = 1;
        Future<?> future = give(pool, way, 0, () -> {
            box.value++;
            done.countDown();
        });
        if (future == null || periodic) {
            done.await();
        } else {
            future.get();
        }
        return ++box.value;
    }

    /** Shuts the scheduler down, which cancels a task that waits for its time, before or after an update. */
    public int shutDownWithATaskLeft(ScheduledExecutorService pool, Way way, boolean late) {
        farOff = give(pool, way, 1, () -> { }); // which publishes no update yet
        if (!late) {
            box.value++;
        }
        pool.shutdown();
        if (late) {
            box.value++;
        }
        return 1;
    }

    /** Shuts a scheduler down that goes on with the task it has, and then tells it not to, before or after an update. */
    public int tellToCancelTheTaskLeft(ScheduledThreadPoolExecutor pool, Way way, boolean late) {
        boolean periodic = way == Way.AT_FIXED_RATE || way == Way.WITH_FIXED_DELAY;
        pool.setContinueExistingPeriodicTasksAfterShutdownPolicy(true);
        farOff = give(pool, way, 1, () -> { });
        pool.shutdown();
        if (!late) {
            box.value++;
        }
        if (periodic) {
            pool.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
        } else {
            pool.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        }
        if (late) {
            box.value++;
        }
        return 1;
    }

    /** Updates once the task of one of the two above was cancelled. */
    public int updateOnceItIsCancelled() {
        while (farOff == null || !farOff.isCancelled()) {
            Thread.onSpinWait();
        }
        return ++box.value;
    }

    /** {@return whether the overrides of a scheduler are handed {@code task} itself, each way it can be given} */
    public static List<Object> givenTo(ScheduledExecutorService pool, Runnable task, Callable<Integer> answering)
            throws InterruptedException, ExecutionException {
        GIVEN.clear();
        pool.schedule(task, 0, TimeUnit.DAYS).get();
        pool.schedule(answering, 0, TimeUnit.DAYS).get();
        pool.scheduleAtFixedRate(task, 1, 1, TimeUnit.DAYS);
        return List.copyOf(GIVEN);
    }
}
