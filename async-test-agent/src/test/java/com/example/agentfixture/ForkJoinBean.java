package com.example.agentfixture;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.RecursiveAction;
import java.util.concurrent.RecursiveTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/** Work split into fork/join tasks, with and without the race (#2290). */
public class ForkJoinBean {

    /** What everybody updates. */
    private static final class Box {
        private int value;
    }

    private final Box box = new Box();

    /** Updates the box, and maybe fails after that. */
    private static final class Update extends RecursiveTask<Integer> {
        private final transient Box box;
        private final transient Runnable first;
        private final boolean fails;

        Update(Box box, Runnable first, boolean fails) {
            this.box = box;
            this.first = first;
            this.fails = fails;
        }

        @Override
        protected Integer compute() {
            first.run();
            int now = ++box.value;
            if (fails) {
                throw new IllegalStateException("after the update");
            }
            return now;
        }
    }

    /** What a task of the pool does. */
    private interface Body {
        int run() throws Exception;
    }

    /** Runs its body in the pool, for the calls that a task makes. */
    private static final class Root extends RecursiveTask<Integer> {
        private final transient Body body;

        Root(Body body) {
            this.body = body;
        }

        /** {@return a task somebody put into the pool from outside} Only a task may ask for one. */
        static ForkJoinTask<?> taken() {
            return pollSubmission();
        }

        @Override
        protected Integer compute() {
            try {
                return body.run();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** How a task runs another, and how it knows that the other is done. */
    public enum Way {
        FORK_AND_JOIN, FORK_AND_GET, FORK_AND_TIMED_GET, FORK_AND_QUIETLY_JOIN, FORK_AND_IS_DONE, FORK_AND_COMPLETED_NORMALLY,
        FORK_AND_HELP_QUIESCE, INVOKE, QUIETLY_INVOKE, INVOKE_ALL_OF_TWO, INVOKE_ALL_OF_AN_ARRAY, INVOKE_ALL_OF_A_LIST,
        POOL_INVOKE, POOL_SUBMIT, POOL_EXECUTE
    }

    private static void runs(ForkJoinPool pool, Way how, Update... updates)
            throws InterruptedException, ExecutionException, TimeoutException {
        switch (how) {
            case INVOKE -> {
                for (Update update : updates) {
                    update.invoke();
                }
            }
            case QUIETLY_INVOKE -> {
                for (Update update : updates) {
                    update.quietlyInvoke();
                }
            }
            case INVOKE_ALL_OF_TWO -> ForkJoinTask.invokeAll(updates[0], updates[1]);
            case INVOKE_ALL_OF_AN_ARRAY -> ForkJoinTask.invokeAll(updates);
            case INVOKE_ALL_OF_A_LIST -> ForkJoinTask.invokeAll(List.of(updates));
            case POOL_INVOKE -> {
                for (Update update : updates) {
                    pool.invoke(update);
                }
            }
            case POOL_SUBMIT -> {
                for (Update update : updates) {
                    pool.submit(update);
                }
                for (Update update : updates) {
                    update.join();
                }
            }
            case POOL_EXECUTE -> {
                for (Update update : updates) {
                    pool.execute(update);
                }
                for (Update update : updates) {
                    update.join();
                }
            }
            default -> {
                for (Update update : updates) {
                    update.fork();
                }
                for (Update update : updates) {
                    awaits(update, how);
                }
            }
        }
    }

    private static void awaits(Update update, Way how) throws InterruptedException, ExecutionException, TimeoutException {
        switch (how) {
            case FORK_AND_GET -> update.get();
            case FORK_AND_TIMED_GET -> update.get(10, TimeUnit.SECONDS);
            case FORK_AND_QUIETLY_JOIN -> update.quietlyJoin();
            case FORK_AND_HELP_QUIESCE -> ForkJoinTask.helpQuiesce();
            case FORK_AND_IS_DONE -> {
                while (!update.isDone()) {
                    Thread.onSpinWait();
                }
            }
            case FORK_AND_COMPLETED_NORMALLY -> {
                while (!update.isCompletedNormally()) {
                    Thread.onSpinWait();
                }
            }
            default -> update.join();
        }
    }

    /** Updates before the tasks and after them; those that run beside each other have a box each. */
    public int updateOnBothSides(ForkJoinPool pool, Way how) {
        Box other = new Box();
        return pool.invoke(new Root(() -> {
            box.value = 1;
            other.value = 1;
            runs(pool, how, new Update(box, () -> { }, false), new Update(other, () -> { }, false));
            return ++box.value + ++other.value;
        }));
    }

    /** Has two tasks update the same box; {@code meet} returns once both are there. */
    public int updateInTwoTasks(ForkJoinPool pool, Way how, Runnable meet) {
        return pool.invoke(new Root(() -> {
            runs(pool, how, new Update(box, meet, false), new Update(box, meet, false));
            return 1;
        }));
    }

    /** Updates beside the task it has forked. */
    public int updateBesideAForkedTask(ForkJoinPool pool, Runnable meet) {
        return pool.invoke(new Root(() -> {
            ForkJoinTask<Integer> forked = new Update(box, meet, false).fork();
            meet.run();
            box.value++;
            return forked.join();
        }));
    }

    /** How a task fails, or is ended, and who hears of it. */
    public enum Ending {
        FAILS_JOIN, FAILS_INVOKE, FAILS_INVOKE_ALL, FAILS_GET_EXCEPTION, FAILS_COMPLETED_ABNORMALLY, FAILS_POOL_INVOKE,
        COMPLETED_BY_HAND, FAILED_BY_HAND
    }

    /** Updates once the task that updated has failed, or was completed by the thread that updated. */
    public int updateAfterTheEnd(ForkJoinPool pool, Ending how) {
        return pool.invoke(new Root(() -> {
            Update failing = new Update(box, () -> { }, true);
            try {
                switch (how) {
                    case FAILS_JOIN -> failing.fork().join();
                    case FAILS_INVOKE -> failing.invoke();
                    case FAILS_INVOKE_ALL -> ForkJoinTask.invokeAll(new Update(new Box(), () -> { }, false), failing);
                    case FAILS_POOL_INVOKE -> new ForkJoinPool(1).invoke(failing);
                    case FAILS_GET_EXCEPTION -> {
                        failing.fork();
                        while (failing.getException() == null) {
                            Thread.onSpinWait();
                        }
                    }
                    case FAILS_COMPLETED_ABNORMALLY -> {
                        failing.fork();
                        while (!failing.isCompletedAbnormally()) {
                            Thread.onSpinWait();
                        }
                    }
                    case COMPLETED_BY_HAND, FAILED_BY_HAND -> {
                        Update never = new Update(box, () -> { }, false);
                        ForkJoinTask<Integer> other = new Root(() -> {
                            ++box.value;
                            if (how == Ending.FAILED_BY_HAND) {
                                never.completeExceptionally(new IllegalStateException("by hand"));
                            } else {
                                never.complete(1);
                            }
                            return 1;
                        }).fork();
                        never.join();
                        ++box.value;
                        return other.join();
                    }
                }
            } catch (IllegalStateException expected) {
                return ++box.value;
            }
            return ++box.value;
        }));
    }

    /** Updates although the task it has cancelled is still at it. */
    public int updateBesideACancelledTask(ForkJoinPool pool, Runnable begun, Runnable waitUntilBegun, Runnable waitUntilUpdated,
                                          Runnable updated, Runnable ended, Runnable waitUntilEnded) {
        return pool.invoke(new Root(() -> {
            ForkJoinTask<Integer> task = new Root(() -> {
                begun.run();
                waitUntilUpdated.run();
                box.value++;
                ended.run();
                return 1;
            }).fork();
            waitUntilBegun.run();
            task.cancel(false);
            task.quietlyJoin();
            box.value++;
            updated.run();
            waitUntilEnded.run(); // the run hears the task's update as well, and nothing is ordered by this
            return 1;
        }));
    }

    /** Updates, and puts a task into {@code pool} that does so too. */
    public int updateAndSubmit(ForkJoinPool pool, Runnable submitted) {
        box.value++;
        given = new Update(box, () -> { }, false);
        pool.execute(given);
        submitted.run();
        return 1;
    }

    private volatile Update given;

    /** Takes the task of {@link #updateAndSubmit} out of the pool's queue, on the pool's one thread, and runs it. */
    public int updateInATaskTakenOut(ForkJoinPool pool, Runnable begun, Runnable waitUntilSubmitted) {
        return pool.invoke(new Root(() -> {
            begun.run();
            waitUntilSubmitted.run();
            ForkJoinTask<?> taken = Root.taken();
            taken.invoke();
            box.value++;
            return taken == given ? 1 : 0;
        }));
    }

    /** Adds up in halves, as the documentation of {@code RecursiveTask} does, and keeps the sums in fields. */
    private static final class Halves extends RecursiveAction {
        private final transient Box sum = new Box();
        private final int from;
        private final int to;

        Halves(int from, int to) {
            this.from = from;
            this.to = to;
        }

        @Override
        protected void compute() {
            if (to - from <= 4) {
                for (int i = from; i < to; i++) {
                    sum.value += i;
                }
                return;
            }
            Halves left = new Halves(from, (from + to) >>> 1);
            Halves right = new Halves((from + to) >>> 1, to);
            if (from % 3 == 0) {
                invokeAll(left, right);
            } else if (from % 3 == 1) {
                left.fork();
                right.compute();
                left.join();
            } else {
                List<Halves> both = new ArrayList<>(List.of(left, right));
                both.forEach(ForkJoinTask::fork);
                both.forEach(ForkJoinTask::join);
            }
            sum.value = left.sum.value + right.sum.value;
        }
    }

    /** {@return whether the numbers below {@code count} add up} */
    public int sumInHalves(ForkJoinPool pool, int count) {
        Halves all = new Halves(0, count);
        pool.execute(all);
        all.join();
        return all.sum.value == count * (count - 1) / 2 ? 1 : -1;
    }

    /** Updates once the pool that ran the task has nothing to do, or has ended. */
    public int updateOnceThePoolIsQuiet(ForkJoinPool pool, boolean ends) throws InterruptedException {
        pool.execute(new Update(box, () -> { }, false));
        if (ends) {
            pool.shutdown();
            return pool.awaitTermination(10, TimeUnit.SECONDS) ? ++box.value : -1;
        }
        return pool.awaitQuiescence(10, TimeUnit.SECONDS) ? ++box.value : -1;
    }

    /** Updates once the pool says that it has nothing to do. */
    public int updateOnceThePoolSaysSo(ForkJoinPool pool) {
        pool.execute(new Update(box, () -> { }, false));
        while (!pool.isQuiescent()) {
            Thread.onSpinWait();
        }
        return ++box.value;
    }

    /** Does nothing, and has nothing to say about the stack its class file needs. */
    private static final class Nothing extends RecursiveAction {
        @Override
        protected void compute() {
        }

        private static int update(Box box) {
            return ++box.value;
        }
    }

    /** Has two threads race in a class whose {@code compute()} is empty. */
    public int raceBesideAnEmptyCompute(ForkJoinPool pool, Runnable meet) {
        new Nothing().invoke();
        return pool.invoke(new Root(() -> {
            ForkJoinTask<Integer> forked = new Root(() -> {
                meet.run();
                return Nothing.update(box);
            }).fork();
            meet.run();
            return Nothing.update(box) + forked.join();
        }));
    }

    /**
     * Has the thread that waits for one task run what that task forked: an update in a task that is not followed, after
     * one the task made itself. {@code forked} says that both are, and {@code untilForked} waits for that.
     *
     * @return whether that thread ran it, 1 for yes
     */
    public int updateInAnUnfollowedTask(ForkJoinPool pool, Runnable forked, Runnable untilForked, Consumer<ForkJoinTask<?>> untilDone) {
        Thread[] ran = new Thread[1];
        return pool.invoke(new Root(() -> {
            ForkJoinTask<Integer> left = new Root(() -> {
                box.value++;
                ForkJoinTask<?> unfollowed = ForkJoinTask.adapt(() -> {
                    ran[0] = Thread.currentThread();
                    box.value++;
                }).fork();
                forked.run();
                untilDone.accept(unfollowed);
                unfollowed.join();
                return ++box.value;
            }).fork();
            untilForked.run();
            left.join();
            return ran[0] == Thread.currentThread() ? 1 : 2;
        }));
    }

    /** Forks from outside of any pool, and helps the common one until it has nothing to do. */
    public int updateOnceTheCommonPoolIsQuiet() {
        box.value = 1;
        new Update(box, () -> { }, false).fork();
        return ForkJoinPool.commonPool().awaitQuiescence(10, TimeUnit.SECONDS) ? ++box.value : -1;
    }

    /** Forks a task that fails and hears of it. */
    public int failInThePool(ForkJoinPool pool) {
        Update failing = new Update(new Box(), () -> { }, true);
        pool.execute(failing);
        failing.quietlyJoin();
        return failing.isCompletedAbnormally() ? 1 : -1;
    }

    /** Updates the box, whoever calls. */
    public int update() {
        return ++box.value;
    }
}
