package se.deversity.asynctest;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.WeakInstances;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Orders whoever finds a {@code FutureTask} of the program's own done after the run that made it so (#1307, #2290).
 *
 * <p>Nobody made such a task for the program, so no wrapper goes with it: the program may run it itself, start a thread
 * for it, or hand it to an executor that knows nothing of the future its caller asks. The one that runs it releases into
 * the task, and a woven {@code get} or {@code isDone} that found it done acquires that. The JDK lets a {@code get} return
 * before the task's {@code done()} runs, so the release belongs before that: the agent calls {@link #done} at the start of
 * every {@code done()} it weaves. A task without one says it at the end of its run, and its reader waits for that.
 *
 * <p>The task is asked nothing the program did not write for the agent to ask, and is told from others by identity: its
 * {@code hashCode} is the program's.
 */
final class FutureTaskRuns {

    /** What is known of each task somebody ran. */
    private static final WeakInstances<FutureTaskRuns> RUNS = new WeakInstances<>();

    /** Whether there ever was one. Every executor's future is a {@code FutureTask} too, and a get on one looks nothing up until then. */
    private static volatile boolean any;

    /** How long a reader waits for a run that made the task done to say so. */
    private static final long WAIT_NANOS = TimeUnit.MILLISECONDS.toNanos(100);

    /** The threads that are in the task's {@code run()} now, all but one of them for nothing. Replaced, never changed. */
    private volatile List<Thread> inside = List.of();

    /** Whether the thread that made the task done said so before it went on to {@code done()}. */
    private volatile boolean told;

    /** Whether a reader waited in vain, since the run had more to do. The next one, a loop that polls say, does not wait again. */
    private volatile boolean waitedInVain;

    private FutureTaskRuns() {
    }

    private static FutureTaskRuns of(Object task) {
        FutureTaskRuns known = RUNS.get(task);
        any = true;
        return known != null ? known : RUNS.computeIfAbsent(task, FutureTaskRuns::new);
    }

    /** Runs {@code work}, for whoever reads it should it be a {@code FutureTask}. */
    static void runAny(Runnable work) {
        if (work instanceof FutureTask<?> task) {
            run(task);
        } else {
            work.run();
        }
    }

    /**
     * Runs {@code task}, and releases into it what the thread did when that made it done. A run that finds it done, or in
     * another thread's hands, does nothing and says nothing. Nor does one that leaves it to be run again, or that somebody
     * cancelled: its reader hears the cancel, not a run that went on (#2288).
     */
    static void run(FutureTask<?> task) {
        if (FinishedFutures.isKnownDone(task)) {
            task.run();
            return;
        }
        FutureTaskRuns runs = of(task);
        Thread self = Thread.currentThread();
        boolean late = true;
        try {
            runs.enter(self);
            late = FinishedFutures.isKnownDone(task);
            task.run();
        } finally {
            if (!late && !runs.told && !FinishedFutures.isKnownUndone(task) && !FinishedFutures.isCancelled(task)) {
                HappensBefore.release(task);
            }
            runs.leave(self);
        }
    }

    /**
     * The start of a woven {@code done()}, in the thread that made {@code task} done, or cancelled it. What {@code done()}
     * does from here on comes before nobody, and one that calls {@code super.done()} has said it already.
     */
    static void done(FutureTask<?> task) {
        if (!FinishedFutures.isKnownUndone(task)) { // which the program would have to call itself
            of(task).tell(task);
        }
    }

    /** {@return the threads that may be running {@code future}, where that is a task the program runs, or has run, itself} */
    static List<Thread> runnersOf(Object future) {
        if (!(future instanceof FutureTask)) {
            return List.of();
        }
        Thread started = AgentThreadHooks.runnerOf(future);
        FutureTaskRuns runs = any ? RUNS.get(future) : null;
        List<Thread> inside = runs == null ? List.of() : runs.inside;
        return started == null ? inside : Stream.concat(inside.stream(), Stream.of(started)).toList();
    }

    private synchronized void tell(Object task) {
        if (!told) {
            HappensBefore.release(task);
            told = true;
        }
    }

    private synchronized void enter(Thread thread) {
        List<Thread> more = new ArrayList<>(inside);
        more.add(thread);
        inside = List.copyOf(more);
    }

    @SuppressWarnings("ReferenceEquality") // this very thread
    private synchronized void leave(Thread thread) {
        List<Thread> fewer = new ArrayList<>(inside);
        for (int i = fewer.size() - 1; i >= 0; i--) {
            if (fewer.get(i) == thread) { // NOPMD CompareObjectsWithEquals - identity
                fewer.remove(i);
                break;
            }
        }
        inside = List.copyOf(fewer);
    }

    /**
     * Orders the calling thread, which found {@code task} done and not cancelled, after the run that made it so.
     *
     * <p>That run may be between making the task done and saying so, where nothing of the task's runs, or a thread a woven
     * class constructed around it may still be leaving {@code Thread.run} (#1350). Both are waited for, briefly: a run of
     * the program's own class may have more to do after it. A thread that asks from inside the run is not kept waiting.
     */
    @SuppressWarnings("ReferenceEquality") // this very thread
    static void observed(FutureTask<?> task) {
        Thread started = AgentThreadHooks.runnerOf(task);
        if (started == Thread.currentThread()) { // NOPMD CompareObjectsWithEquals - identity
            started = null; // its own done(), say
        }
        if (started == null && !any) {
            return;
        }
        FutureTaskRuns runs = RUNS.get(task);
        if ((runs == null || !runs.waitedInVain) && isUnderWay(task, started)) {
            long deadline = System.nanoTime() + WAIT_NANOS;
            do {
                if (System.nanoTime() - deadline >= 0) {
                    of(task).waitedInVain = true;
                    break;
                }
                Thread.onSpinWait();
            } while (isUnderWay(task, started));
        }
        HappensBefore.acquire(task);
        runs = RUNS.get(task);
        if (started != null && (runs == null || !runs.told)) {
            HappensBefore.join(started); // which orders nothing while it lives
        }
    }

    /** {@return whether some other thread is in a run that may have made {@code task} done and did not say so yet} */
    @SuppressWarnings("ReferenceEquality") // this very thread
    private static boolean isUnderWay(Object task, @Nullable Thread started) {
        FutureTaskRuns runs = RUNS.get(task);
        if (runs != null && runs.told) {
            return false;
        }
        List<Thread> inside = runs == null ? List.of() : runs.inside;
        if (inside.isEmpty()) {
            return started != null && started.isAlive();
        }
        for (Thread thread : inside) {
            if (thread == Thread.currentThread()) { // NOPMD CompareObjectsWithEquals - identity
                return false;
            }
        }
        return true;
    }
}
