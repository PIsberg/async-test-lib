package se.deversity.asynctest;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.LockOrderValidator;
import se.deversity.asynctest.diagnostics.WeakInstances;
import se.deversity.asynctest.telemetry.ControlledSchedule;
import se.deversity.asynctest.telemetry.Perturbation;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.util.Collection;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.RecursiveAction;
import java.util.concurrent.RecursiveTask;
import java.util.concurrent.TimeUnit;

/**
 * What a woven {@code fork}, {@code join} or {@code invoke} of a {@code ForkJoinTask} does beside the call itself, and
 * what a {@code RecursiveTask} or {@code RecursiveAction} does around its {@code compute()} (#2290).
 *
 * <p>The task cannot be wrapped as an executor's is: who joins it looks for that very object in its own queue, and
 * runs it itself if it is still there. So the hand-over is remembered by the task, and the woven {@code compute()}
 * asks for it: the thread then comes after whoever handed the task over, and works for that run until it returns or
 * throws. A task that calls another's {@code compute()} itself has handed nothing over. A {@code CountedCompleter}, a
 * task of {@code ForkJoinTask.adapt} and one that overrides {@code exec()} are not followed.
 *
 * <p>A task that {@code ForkJoinPool.submit} made of a lambda is followed by the submit; what is here orders whoever
 * joins it.
 *
 * <p>The tasks stay outside a controlled round, as the ones of an {@code invokeAll} do: who waits for one waits
 * inside the JDK.
 *
 * @since 1.17.0
 */
@API(status = Status.INTERNAL, since = "1.17.0")
public final class AgentForkJoinHooks {

    private AgentForkJoinHooks() {
    }

    /** What the thread that handed a task over left for the one that runs it. */
    private static final class HandOver {
        private final HappensBefore.Stamp submitted = HappensBefore.taskSubmitted();
        private final long token = AgentHandOffHooks.Handed.TOKENS.incrementAndGet();
        private final @Nullable AsyncTestContext submittedIn = AsyncTestContext.agentContext();
        private final @Nullable Object perturbed = Perturbation.submitting();
        /** Whose queue the task is in, {@code null} when it is in none. */
        private final @Nullable ForkJoinPool pool;

        private HandOver(@Nullable ForkJoinPool pool) {
            this.pool = pool;
        }
    }

    /** The tasks handed over that have not started. */
    private static final WeakInstances<HandOver> HANDED_OVER = new WeakInstances<>();

    /** A {@code compute()} the calling thread is in, one inside another. */
    private static final class Computing {
        private final @Nullable Computing outer;

        /** The task, {@code null} when its {@code compute()} was called by the program. */
        private final @Nullable ForkJoinTask<?> task;

        private HappensBefore.@Nullable Stamp outerLaunch;
        private @Nullable AsyncTestContext lentBefore;
        private @Nullable Object orderBefore;
        private @Nullable Object pausedBefore;
        private @Nullable ForkJoinPool pool;

        private Computing(@Nullable Computing outer, @Nullable ForkJoinTask<?> task) {
            this.outer = outer;
            this.task = task;
        }

        private void starts(HandOver handOver) {
            pool = handOver.pool;
            pausedBefore = Perturbation.taskStarting(handOver.perturbed);
            outerLaunch = HappensBefore.taskStarting(handOver.submitted);
            lentBefore = AsyncTestContext.lend(handOver.submittedIn);
            // Without the locks it was handed over under: who joins it may run it, and holds them itself then.
            orderBefore = LockOrderValidator.taskStarting(
                    handOver.submittedIn == null ? null : handOver.submittedIn.lockOrderValidator, null);
            TelemetryRegistry.taskStarted(handOver.token);
        }

        private void ends(ForkJoinTask<?> done) {
            // Before the JDK marks the task as done, so whoever finds it done finds this.
            HappensBefore.release(done);
            HappensBefore.release(pool); // for whoever waits until it is quiescent: that thread may be the one that ran this
            HappensBefore.taskEnding(outerLaunch);
            TelemetryRegistry.taskEnded();
            LockOrderValidator.taskEnded(orderBefore);
            AsyncTestContext.restoreLent(lentBefore);
            Perturbation.taskEnded(pausedBefore);
        }
    }

    private static final ThreadLocal<@Nullable Computing> COMPUTING = new ThreadLocal<>();

    /**
     * The start of the {@code compute()} of a {@code RecursiveTask} or {@code RecursiveAction}. Each is followed by one
     * {@link #computeEnded}, however it ends.
     *
     * @param task the task
     */
    public static void computeStarting(ForkJoinTask<?> task) {
        HandOver handOver = HANDED_OVER.remove(task);
        Computing computing = new Computing(COMPUTING.get(), handOver == null ? null : task);
        if (handOver != null) {
            computing.starts(handOver);
        }
        COMPUTING.set(computing);
    }

    /** The end of the {@code compute()} the calling thread entered last, by a return or an exception. */
    public static void computeEnded() {
        Computing computing = COMPUTING.get();
        if (computing == null) {
            return; // its start did not get as far as this
        }
        if (computing.outer == null) {
            COMPUTING.remove();
        } else {
            COMPUTING.set(computing.outer);
        }
        if (computing.task != null) {
            computing.ends(computing.task);
        }
    }

    /** Called before the calling thread forks {@code task}, into the pool it is in or else the common one. */
    private static void forking(@Nullable ForkJoinTask<?> task) {
        ForkJoinPool mine = ForkJoinTask.getPool();
        handing(task, mine == null ? ForkJoinPool.commonPool() : mine);
    }

    /** Called before {@code task} is handed to {@code pool}: another thread may run it before the call returns. */
    private static void handing(@Nullable ForkJoinTask<?> task, @Nullable ForkJoinPool pool) {
        if (task instanceof RecursiveTask || task instanceof RecursiveAction) {
            HandOver handOver = new HandOver(pool);
            HANDED_OVER.put(task, handOver);
            TelemetryRegistry.taskSubmitted(handOver.token);
        }
    }

    /** The pool did not take {@code task}. */
    private static void refused(@Nullable ForkJoinTask<?> task) {
        if (task != null) {
            HANDED_OVER.remove(task);
        }
    }

    /** The calling thread has seen {@code task} done, unless it only gave up waiting: it comes after the task. */
    private static void waited(@Nullable ForkJoinTask<?> task) {
        if (task != null && task.isDone()) {
            AgentConcurrencyUtilHooks.observed(task, AgentHandOffHooks.Submissions.forget(task));
        }
    }

    /**
     * Weaves {@code ForkJoinTask.fork()}.
     *
     * @param receiver the task
     * @return the task
     */
    public static ForkJoinTask<Object> fork(ForkJoinTask<Object> receiver) {
        ControlledSchedule.point();
        forking(receiver);
        boolean taken = false;
        try {
            ForkJoinTask<Object> forked = receiver.fork();
            taken = true;
            return forked;
        } finally {
            if (!taken) {
                refused(receiver);
            }
        }
    }

    /**
     * Weaves {@code ForkJoinTask.join()}: whoever it returns or throws to comes after the task.
     *
     * @param receiver the task
     * @return its result
     */
    public static @Nullable Object join(ForkJoinTask<Object> receiver) {
        ControlledSchedule.point();
        try {
            return receiver.join();
        } finally {
            waited(receiver);
        }
    }

    /**
     * Weaves {@code ForkJoinTask.quietlyJoin()}, as {@link #join}.
     *
     * @param receiver the task
     */
    public static void quietlyJoin(ForkJoinTask<?> receiver) {
        ControlledSchedule.point();
        receiver.quietlyJoin();
        waited(receiver);
    }

    /**
     * Weaves {@code ForkJoinTask.quietlyJoin(long, TimeUnit)}, as {@link #join} when the task was done in time.
     *
     * @param receiver the task
     * @param timeout  how long to wait
     * @param unit     the unit of {@code timeout}
     * @return whether it was done in time
     * @throws InterruptedException if interrupted while waiting
     */
    public static boolean quietlyJoin(ForkJoinTask<?> receiver, long timeout, TimeUnit unit) throws InterruptedException {
        ControlledSchedule.point();
        boolean done = receiver.quietlyJoin(timeout, unit);
        waited(done ? receiver : null);
        return done;
    }

    /**
     * Weaves {@code ForkJoinTask.quietlyJoinUninterruptibly(long, TimeUnit)}, as {@link #quietlyJoin(ForkJoinTask, long, TimeUnit)}.
     *
     * @param receiver the task
     * @param timeout  how long to wait
     * @param unit     the unit of {@code timeout}
     * @return whether it was done in time
     */
    public static boolean quietlyJoinUninterruptibly(ForkJoinTask<?> receiver, long timeout, TimeUnit unit) {
        ControlledSchedule.point();
        boolean done = receiver.quietlyJoinUninterruptibly(timeout, unit);
        waited(done ? receiver : null);
        return done;
    }

    /**
     * Weaves {@code ForkJoinTask.invoke()}: the calling thread runs the task, unless another has begun with it.
     *
     * @param receiver the task
     * @return its result
     */
    public static @Nullable Object invoke(ForkJoinTask<Object> receiver) {
        ControlledSchedule.point();
        handing(receiver, null);
        try {
            return receiver.invoke();
        } finally {
            waited(receiver);
        }
    }

    /**
     * Weaves {@code ForkJoinTask.quietlyInvoke()}, as {@link #invoke(ForkJoinTask)}.
     *
     * @param receiver the task
     */
    public static void quietlyInvoke(ForkJoinTask<?> receiver) {
        ControlledSchedule.point();
        handing(receiver, null);
        receiver.quietlyInvoke();
        waited(receiver);
    }

    /**
     * Weaves {@code ForkJoinTask.invokeAll(ForkJoinTask, ForkJoinTask)}: a fork of one, a call of the other, and a join.
     *
     * @param one   a task
     * @param other a task
     */
    public static void invokeAll(ForkJoinTask<?> one, ForkJoinTask<?> other) {
        ControlledSchedule.point();
        forking(one);
        forking(other);
        try {
            ForkJoinTask.invokeAll(one, other);
        } finally {
            waited(one);
            waited(other);
        }
    }

    /**
     * Weaves {@code ForkJoinTask.invokeAll(ForkJoinTask...)}, as {@link #invokeAll(ForkJoinTask, ForkJoinTask)}.
     *
     * @param tasks the tasks
     */
    public static void invokeAll(ForkJoinTask<?>... tasks) {
        ControlledSchedule.point();
        invokeEach(tasks);
    }

    /**
     * Weaves {@code ForkJoinTask.invokeAll(Collection)}, as {@link #invokeAll(ForkJoinTask, ForkJoinTask)}.
     *
     * @param tasks the tasks
     * @return {@code tasks}
     */
    public static Collection<ForkJoinTask<?>> invokeAll(Collection<ForkJoinTask<?>> tasks) {
        ControlledSchedule.point();
        // As the JDK does with any collection but a List of random access, which it reads one by one.
        invokeEach(tasks.toArray(new ForkJoinTask<?>[0]));
        return tasks;
    }

    private static void invokeEach(ForkJoinTask<?>[] tasks) {
        ForkJoinTask<?>[] given = tasks.clone(); // the program may change its own meanwhile
        for (ForkJoinTask<?> task : given) {
            forking(task);
        }
        try {
            ForkJoinTask.invokeAll(tasks);
        } finally {
            for (ForkJoinTask<?> task : given) {
                waited(task);
            }
        }
    }

    /**
     * Weaves {@code ForkJoinTask.isCompletedNormally()}: a {@code true} read the end of the task.
     *
     * @param receiver the task
     * @return whether it completed without an exception
     */
    public static boolean isCompletedNormally(ForkJoinTask<?> receiver) {
        ControlledSchedule.point();
        boolean completed = receiver.isCompletedNormally();
        waited(completed ? receiver : null);
        return completed;
    }

    /**
     * Weaves {@code ForkJoinTask.isCompletedAbnormally()}, as {@link #isCompletedNormally}.
     *
     * @param receiver the task
     * @return whether it failed or was cancelled
     */
    public static boolean isCompletedAbnormally(ForkJoinTask<?> receiver) {
        ControlledSchedule.point();
        boolean failed = receiver.isCompletedAbnormally();
        waited(failed ? receiver : null);
        return failed;
    }

    /**
     * Weaves {@code ForkJoinTask.getException()}: one that there is was thrown before the end of the task.
     *
     * @param receiver the task
     * @return what it failed with, {@code null} when it has not
     */
    public static @Nullable Throwable getException(ForkJoinTask<?> receiver) {
        ControlledSchedule.point();
        Throwable failure = receiver.getException();
        waited(failure == null ? null : receiver);
        return failure;
    }

    /**
     * Weaves {@code ForkJoinTask.complete(Object)}: whoever finds the task done comes after the calling thread.
     *
     * @param receiver the task
     * @param value    its result
     */
    public static void complete(ForkJoinTask<Object> receiver, @Nullable Object value) {
        ControlledSchedule.point();
        completing(receiver);
        receiver.complete(value);
    }

    /**
     * Weaves {@code ForkJoinTask.completeExceptionally(Throwable)}, as {@link #complete}.
     *
     * @param receiver the task
     * @param failure  what it fails with
     */
    public static void completeExceptionally(ForkJoinTask<?> receiver, Throwable failure) {
        ControlledSchedule.point();
        completing(receiver);
        receiver.completeExceptionally(failure);
    }

    /**
     * Weaves {@code ForkJoinTask.quietlyComplete()}, as {@link #complete}.
     *
     * @param receiver the task
     */
    public static void quietlyComplete(ForkJoinTask<?> receiver) {
        ControlledSchedule.point();
        completing(receiver);
        receiver.quietlyComplete();
    }

    private static void completing(ForkJoinTask<?> task) {
        if (!task.isDone()) {
            HappensBefore.release(task);
        }
    }

    /**
     * Weaves {@code ForkJoinTask.helpQuiesce()}: the calling thread comes after the tasks the pool has run.
     */
    public static void helpQuiesce() {
        ControlledSchedule.point();
        ForkJoinTask.helpQuiesce();
        ForkJoinPool pool = ForkJoinTask.getPool();
        HappensBefore.acquire(pool == null ? ForkJoinPool.commonPool() : pool);
    }

    /**
     * Weaves {@code ForkJoinPool.awaitQuiescence(long, TimeUnit)}, as {@link #helpQuiesce} when the pool was quiescent in time.
     *
     * @param receiver the pool
     * @param timeout  how long to wait
     * @param unit     the unit of {@code timeout}
     * @return whether it was quiescent in time
     */
    public static boolean awaitQuiescence(ForkJoinPool receiver, long timeout, TimeUnit unit) {
        ControlledSchedule.point();
        boolean quiescent = receiver.awaitQuiescence(timeout, unit);
        HappensBefore.acquire(quiescent ? receiver : null);
        return quiescent;
    }

    /**
     * Weaves {@code ForkJoinPool.invoke(ForkJoinTask)}: a submit and a join.
     *
     * @param receiver the pool
     * @param task     the task
     * @return its result
     */
    public static @Nullable Object poolInvoke(ForkJoinPool receiver, ForkJoinTask<Object> task) {
        ControlledSchedule.point();
        handing(task, receiver);
        try {
            return receiver.invoke(task);
        } finally {
            refused(task); // unless it ran, when there is nothing left to forget
            waited(task);
        }
    }

    /**
     * Weaves {@code ForkJoinPool.submit(ForkJoinTask)}, as {@link #fork}.
     *
     * @param receiver the pool
     * @param task     the task
     * @return the task
     */
    public static ForkJoinTask<Object> poolSubmit(ForkJoinPool receiver, ForkJoinTask<Object> task) {
        ControlledSchedule.point();
        handing(task, receiver);
        boolean taken = false;
        try {
            ForkJoinTask<Object> submitted = receiver.submit(task);
            taken = true;
            return submitted;
        } finally {
            if (!taken) {
                refused(task);
            }
        }
    }

    /**
     * Weaves {@code ForkJoinPool.lazySubmit(ForkJoinTask)}, as {@link #fork}.
     *
     * @param receiver the pool
     * @param task     the task
     * @return the task
     */
    public static ForkJoinTask<Object> poolLazySubmit(ForkJoinPool receiver, ForkJoinTask<Object> task) {
        ControlledSchedule.point();
        handing(task, receiver);
        boolean taken = false;
        try {
            ForkJoinTask<Object> submitted = receiver.lazySubmit(task);
            taken = true;
            return submitted;
        } finally {
            if (!taken) {
                refused(task);
            }
        }
    }

    /**
     * Weaves {@code ForkJoinPool.externalSubmit(ForkJoinTask)}, as {@link #fork}.
     *
     * @param receiver the pool
     * @param task     the task
     * @return the task
     */
    public static ForkJoinTask<Object> poolExternalSubmit(ForkJoinPool receiver, ForkJoinTask<Object> task) {
        ControlledSchedule.point();
        handing(task, receiver);
        boolean taken = false;
        try {
            ForkJoinTask<Object> submitted = receiver.externalSubmit(task);
            taken = true;
            return submitted;
        } finally {
            if (!taken) {
                refused(task);
            }
        }
    }

    /**
     * Weaves {@code ForkJoinPool.execute(ForkJoinTask)}, as {@link #fork}.
     *
     * @param receiver the pool
     * @param task     the task
     */
    public static void poolExecute(ForkJoinPool receiver, ForkJoinTask<?> task) {
        ControlledSchedule.point();
        handing(task, receiver);
        boolean taken = false;
        try {
            receiver.execute(task);
            taken = true;
        } finally {
            if (!taken) {
                refused(task);
            }
        }
    }
}
