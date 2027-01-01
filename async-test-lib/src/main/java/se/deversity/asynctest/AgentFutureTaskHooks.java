package se.deversity.asynctest;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.telemetry.ControlledSchedule;

import java.lang.invoke.MethodHandle;
import java.util.concurrent.FutureTask;

/**
 * What the agent calls in a {@code FutureTask} subclass it wove, and in a {@code Thread} subclass, which may run such a task
 * inside the JDK: whoever finds the task done comes after what made it so, and not after what the class goes on to do (#1307,
 * #2299).
 *
 * <p>The agent's {@code FutureTaskDoneWeaver} inserts {@link #futureTaskDone} and puts the others in the place of the calls
 * they perform, with the method called as a handle. They are named there, so neither a name nor a signature here changes
 * without it, and each throws what the method it performs throws.
 *
 * @since 1.17.0
 */
@API(status = Status.INTERNAL, since = "1.17.0")
public final class AgentFutureTaskHooks {

    private AgentFutureTaskHooks() {
    }

    /**
     * What the agent calls at the start of each {@code done()} of a {@code FutureTask} subclass it weaves: what the thread
     * did so far comes before whoever finds the task done, what the {@code done()} does need not (#1307).
     *
     * @param task the task that is done
     * @since 1.17.0
     */
    public static void futureTaskDone(FutureTask<?> task) {
        FutureTaskRuns.done(task);
    }

    /**
     * Performs the {@code super.run()} of a {@code FutureTask} subclass the agent wove: what the thread did by its end comes
     * before whoever finds the task done, what the subclass does after it need not (#2299). Not a schedule point: the call
     * of {@code run()} that led here was one.
     *
     * @param task     the task, {@code this} in the subclass
     * @param original the super method itself, taking the task
     * @throws Throwable what the super method throws, unchanged
     * @since 1.17.0
     */
    public static void superTaskRun(FutureTask<?> task, MethodHandle original) throws Throwable {
        FutureTaskRuns.Settling settling = FutureTaskRuns.settling(task);
        try {
            original.invoke(task);
        } finally {
            settling.over();
        }
    }

    /**
     * Performs the {@code super.cancel(boolean)} of a {@code FutureTask} subclass the agent wove. The call of {@code cancel}
     * that led here published what the thread had done before it; this publishes what the subclass did since, for whoever
     * finds the task cancelled and for the thread it interrupts (#2301). Not a schedule point: that call was one.
     *
     * @param task                  the task, {@code this} in the subclass
     * @param mayInterruptIfRunning whether to interrupt the thread that runs it
     * @param original              the super method itself, taking the task and the flag
     * @return what the super method answered
     * @throws Throwable what the super method throws, unchanged
     * @since 1.17.0
     */
    public static boolean superTaskCancel(FutureTask<?> task, boolean mayInterruptIfRunning, MethodHandle original)
            throws Throwable {
        FinishedFutures.Completion cancel = FinishedFutures.Completion.cancelling(task, mayInterruptIfRunning);
        boolean cancelled = false;
        try {
            cancelled = (boolean) original.invoke(task, mayInterruptIfRunning);
        } finally {
            cancel.returned(cancelled);
        }
        return cancelled;
    }

    /**
     * What the agent calls right before a {@code super.interrupt()} in a {@code Thread} subclass it wove: what the subclass
     * did so far in its {@code interrupt()} comes before whoever finds the thread interrupted (#2301). Not a schedule point: the
     * call of {@code interrupt()} that led here was one.
     *
     * @param thread the thread about to be interrupted, {@code this} in the subclass
     * @since 1.17.0
     */
    public static void superThreadInterrupt(Thread thread) {
        Interrupts.comingTo(thread);
    }

    /**
     * Performs a {@code set(value)} or {@code super.set(value)} in a {@code FutureTask} subclass the agent wove, as
     * {@link #superTaskRun} does its {@code super.run()}. Any thread may make one (#2299).
     *
     * @param task     the task to settle
     * @param value    its value
     * @param original the method itself, taking the task and the value
     * @throws Throwable what the method throws, unchanged
     * @since 1.17.0
     */
    public static void taskSet(FutureTask<?> task, @Nullable Object value, MethodHandle original) throws Throwable {
        ControlledSchedule.point();
        FutureTaskRuns.Settling settling = FutureTaskRuns.settling(task);
        try {
            original.invoke(task, value);
        } finally {
            settling.over();
        }
    }

    /**
     * Performs a {@code setException(thrown)} or {@code super.setException(thrown)}, as {@link #taskSet} (#2299).
     *
     * @param task     the task to settle
     * @param thrown   what its {@code get} is to throw
     * @param original the method itself, taking the task and the exception
     * @throws Throwable what the method throws, unchanged
     * @since 1.17.0
     */
    public static void taskSetException(FutureTask<?> task, @Nullable Throwable thrown, MethodHandle original) throws Throwable {
        ControlledSchedule.point();
        FutureTaskRuns.Settling settling = FutureTaskRuns.settling(task);
        try {
            original.invoke(task, thrown);
        } finally {
            settling.over();
        }
    }

    /**
     * Performs a {@code runAndReset()} or {@code super.runAndReset()}, as {@link #taskSet} (#2299). One whose work fails makes
     * the task done; one that succeeds leaves it to be run again, and says nothing.
     *
     * @param task     the task to run
     * @param original the method itself, taking the task
     * @return whether the task can be run again, as the method answered
     * @throws Throwable what the method throws, unchanged
     * @since 1.18.0
     */
    public static boolean taskRunAndReset(FutureTask<?> task, MethodHandle original) throws Throwable {
        ControlledSchedule.point();
        FutureTaskRuns.Settling settling = FutureTaskRuns.settling(task);
        try {
            return (boolean) original.invoke(task);
        } finally {
            settling.over();
        }
    }

    /**
     * Performs the {@code super.run()} of a {@code Thread} subclass the agent wove. That runs the {@code FutureTask} a woven
     * class constructed the thread around, if it did, inside the JDK: what the subclass does after it comes before nobody
     * who finds the task done (#2299). Not a schedule point: the thread has just started.
     *
     * @param thread   the thread, {@code this} in the subclass
     * @param original the super method itself, taking the thread
     * @throws Throwable what the super method throws, unchanged
     * @since 1.17.0
     */
    public static void superThreadRun(Thread thread, MethodHandle original) throws Throwable {
        FutureTask<?> task = AgentThreadHooks.taskOf(thread);
        if (task == null) {
            original.invoke(thread);
            return;
        }
        FutureTaskRuns.Settling settling = FutureTaskRuns.settling(task);
        try {
            original.invoke(thread);
        } finally {
            settling.over();
        }
    }
}
