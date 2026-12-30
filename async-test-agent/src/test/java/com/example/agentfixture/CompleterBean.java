package com.example.agentfixture;

import java.util.concurrent.CountedCompleter;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinTask;

/** Work split into {@code CountedCompleter}s, and tasks that keep their result in a field, with and without the race (#2293). */
public class CompleterBean {

    /** What everybody updates. */
    private static final class Box {
        private int value;
    }

    private final Box box = new Box();

    /** How the parts of a sum say that they are done, and who adds them up. */
    public enum Way {
        /** The last part to try has its parent's {@code onCompletion} add. */
        ON_COMPLETION,
        /** The last part goes up the parents itself, as {@code firstComplete} and {@code nextComplete} say. */
        COMPLETION_LOOP,
        /** A part of one number hands it to {@code complete}. */
        COMPLETE,
        /** The same loop, with the pending counts read and swapped by hand. */
        COUNTED_BY_HAND
    }

    /** Adds up a range in halves, as the documentation of {@code CountedCompleter} does, with the sums in plain fields. */
    private static final class Sum extends CountedCompleter<Integer> {
        private final Way how;
        private final int from;
        private final int to;
        private transient Sum left;
        private transient Sum right;
        private int sum;

        Sum(CountedCompleter<?> parent, Way how, int from, int to) {
            super(parent);
            this.how = how;
            this.from = from;
            this.to = to;
        }

        @Override
        public void compute() {
            if (to - from > 1) {
                int middle = (from + to) >>> 1;
                left = new Sum(this, how, from, middle);
                right = new Sum(this, how, middle, to);
                setPendingCount(1);
                right.fork();
                left.compute();
            } else if (how == Way.COMPLETE) {
                complete(from);
            } else {
                sum = from;
                switch (how) {
                    case COMPLETION_LOOP -> {
                        for (CountedCompleter<?> done = firstComplete(); done != null; done = done.nextComplete()) {
                            ((Sum) done).add();
                        }
                    }
                    case COUNTED_BY_HAND -> goUp();
                    default -> tryComplete();
                }
            }
        }

        private void goUp() {
            CountedCompleter<?> at = this;
            while (at.getPendingCount() == 0 || at.decrementPendingCountUnlessZero() == 0) {
                ((Sum) at).add();
                if (at.getCompleter() == null) {
                    at.quietlyComplete();
                    return;
                }
                at = at.getCompleter();
            }
        }

        @Override
        public void onCompletion(CountedCompleter<?> last) {
            add();
        }

        private void add() {
            if (left != null) {
                sum = left.sum + right.sum;
            }
        }

        @Override
        public Integer getRawResult() {
            return sum;
        }

        @Override
        protected void setRawResult(Integer value) {
            if (value != null) {
                sum = value;
            }
        }
    }

    /** {@return whether the numbers below {@code count} add up, 1 for yes} */
    public int sum(ForkJoinPool pool, Way how, int count, boolean invokes) {
        Sum all = new Sum(null, how, 0, count);
        int sum = invokes ? pool.invoke(all) : pool.submit(all).join();
        return sum == count * (count - 1) / 2 && all.sum == sum ? 1 : -1;
    }

    /** What a part does. */
    private interface Body {
        void run(CountedCompleter<?> part);
    }

    /** Runs its body, which says itself when it is done. */
    private static final class Part extends CountedCompleter<Void> {
        private final transient Body body;
        private final transient Runnable onCompletion;

        Part(CountedCompleter<?> parent, Body body, Runnable onCompletion) {
            super(parent);
            this.body = body;
            this.onCompletion = onCompletion;
        }

        @Override
        public void compute() {
            body.run(this);
        }

        @Override
        public void onCompletion(CountedCompleter<?> last) {
            onCompletion.run();
        }
    }

    private static final Runnable NOTHING = () -> { };

    /** Has a part update between two updates of the thread that waits for the whole. */
    public int updateOnBothSides(ForkJoinPool pool) {
        box.value = 1;
        pool.invoke(new Part(null, whole -> {
            whole.addToPendingCount(1);
            new Part(whole, part -> {
                box.value++;
                part.propagateCompletion();
            }, NOTHING).fork();
            whole.tryComplete();
        }, NOTHING));
        return ++box.value;
    }

    /** Updates once a part that updated has failed, which fails the whole. */
    public int updateAfterAFailure(ForkJoinPool pool, boolean byHand) {
        Part whole = new Part(null, root -> {
            root.setPendingCount(1);
            new Part(root, part -> {
                box.value++;
                if (byHand) {
                    part.completeExceptionally(new IllegalStateException("by hand"));
                } else {
                    throw new IllegalStateException("after the update");
                }
            }, NOTHING).fork();
        }, NOTHING);
        pool.execute(whole);
        whole.quietlyJoin();
        return whole.isCompletedAbnormally() ? ++box.value : -1;
    }

    /** Has one of two parts find what is looked for, and end the whole; {@code untilFound} has the other go on after that. */
    public int find(ForkJoinPool pool, Runnable untilRead, Runnable read, Runnable gone, Runnable untilGone, boolean otherWrites) {
        Box other = new Box();
        Part whole = new Part(null, root -> {
            root.setPendingCount(2);
            new Part(root, part -> {
                box.value = 1;
                part.quietlyCompleteRoot();
            }, NOTHING).fork();
            new Part(root, part -> {
                untilRead.run();
                (otherWrites ? box : other).value++;
                gone.run();
                part.tryComplete();
            }, NOTHING).fork();
        }, NOTHING);
        pool.execute(whole);
        whole.quietlyJoin();
        int found = box.value;
        read.run();
        untilGone.run();
        return found;
    }

    /** Has two parts update the same box; {@code meet} returns once both are there. */
    public int updateInTwoParts(ForkJoinPool pool, Runnable meet) {
        Body update = part -> {
            meet.run();
            box.value++;
            part.tryComplete();
        };
        pool.invoke(new Part(null, root -> {
            root.setPendingCount(2);
            new Part(root, update, NOTHING).fork();
            new Part(root, update, NOTHING).fork();
            root.tryComplete();
        }, NOTHING));
        return 1;
    }

    /** Has the whole read what a part it did not count updates. */
    public int completeTooEarly(ForkJoinPool pool, Runnable updated, Runnable untilUpdated) {
        int[] seen = new int[1];
        pool.invoke(new Part(null, root -> {
            new Part(root, part -> {
                box.value++;
                updated.run();
            }, NOTHING).fork();
            untilUpdated.run(); // the run hears the part's update as well, and nothing is ordered by this
            root.tryComplete();
        }, () -> seen[0] = ++box.value));
        return 1;
    }

    /** Keeps its result in a field, as a task that is no {@code RecursiveTask} has to, until it is asked for it. */
    private static final class Kept extends ForkJoinTask<Integer> {
        private final transient Runnable written;
        private int result;

        Kept(Runnable written) {
            this.written = written;
        }

        @Override
        public Integer getRawResult() {
            int given = result;
            result = 0;
            return given;
        }

        @Override
        protected void setRawResult(Integer value) {
            result += value;
        }

        @Override
        protected boolean exec() {
            result += 42;
            written.run();
            return true;
        }
    }

    /** How the result of such a task is asked for. */
    public enum Asking {
        JOIN, GET, INVOKE, POOL_INVOKE, COMPLETED_BY_HAND
    }

    /** {@return 1 when the task's result came through} */
    public int askForAKeptResult(ForkJoinPool pool, Asking how) throws Exception {
        Kept task = new Kept(NOTHING);
        int result = switch (how) {
            case JOIN -> pool.submit(task).join();
            case GET -> pool.submit(task).get();
            case INVOKE -> task.invoke();
            case POOL_INVOKE -> pool.invoke(task);
            case COMPLETED_BY_HAND -> {
                pool.execute(() -> task.complete(42));
                yield task.join();
            }
        };
        return result == 42 ? 1 : -1;
    }

    /** Reads the field of such a task that nobody has waited for. */
    public int readAKeptResultTooEarly(ForkJoinPool pool, Runnable written, Runnable untilWritten) {
        Kept task = new Kept(written);
        pool.execute(task);
        untilWritten.run();
        return ++task.result;
    }
}
