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
 * what is known of the task, and a woven {@code get} or {@code isDone} that found it done acquires that; the task itself stands
 * for who put it into a collection (#2298). The JDK lets a {@code get} return
 * before the task's {@code done()} runs, so the release belongs before that: the agent calls {@link #done} at the start of
 * every {@code done()} it weaves, and after every {@code super.run()}, {@code set} or {@code setException} of such a class
 * a {@link Settling} does (#2299). A task without any says it at the end of its run, and its reader waits for that.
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

    /** Whether two threads were in it at once, so that the one that leaves first need not be the one that made it done. */
    private boolean crowded;

    /** Whether a reader waited in vain, since the run had more to do. The next one, a loop that polls say, does not wait again. */
    private volatile boolean waitedInVain;

    private FutureTaskRuns() {
    }

    private static FutureTaskRuns of(Object task) {
        FutureTaskRuns known = RUNS.get(task);
        any = true;
        return known != null ? known : RUNS.computeIfAbsent(task, FutureTaskRuns::new);
    }

    /** A task of the program's own that a method of the JDK, which is not woven, is given to run. */
    private record Run(FutureTask<?> task) implements Runnable {
        @Override
        public void run() {
            FutureTaskRuns.run(task);
        }

        @Override
        public String toString() {
            return task.toString();
        }
    }

    /** {@return what to give the JDK in the place of {@code work}, which runs it as {@link #runAny} does} */
    static Runnable toRun(Runnable work) {
        return work instanceof FutureTask<?> task ? new Run(task) : work;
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
     * Runs {@code task}, and releases what the thread did when that made it done. A run that finds it done, or in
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
                HappensBefore.release(runs);
            }
            runs.leave(self);
        }
    }

    /**
     * A call by which a task may be made done, while it is made: its own {@code super.run()}, {@code set},
     * {@code setException} or {@code runAndReset}, or the {@code Thread.run} it is the target of. What the thread did up to the end of that comes
     * before whoever finds the task done, and what it goes on to do does not (#2299).
     */
    static final class Settling {
        private final FutureTask<?> task;
        /** {@code null} for a call that found the task done. */
        private final @Nullable FutureTaskRuns runs;

        private Settling(FutureTask<?> task, @Nullable FutureTaskRuns runs) {
            this.task = task;
            this.runs = runs;
        }

        /** Called once the call has returned or thrown. */
        void over() {
            if (runs != null) {
                Thread self = Thread.currentThread();
                if (!FinishedFutures.isKnownUndone(task) && !FinishedFutures.isCancelled(task)) {
                    runs.made(task, self);
                }
                runs.leave(self);
            }
        }
    }

    /** {@return what to tell once the call that is about to be made is over} One that finds the task done says nothing, as in {@link #run}. */
    static Settling settling(FutureTask<?> task) {
        if (FinishedFutures.isKnownDone(task)) {
            return new Settling(task, null);
        }
        FutureTaskRuns runs = of(task);
        Thread self = Thread.currentThread();
        runs.enter(self);
        if (FinishedFutures.isKnownDone(task)) { // before it could tell whoever asks that it is in there
            runs.leave(self);
            return new Settling(task, null);
        }
        return new Settling(task, runs);
    }

    /**
     * The start of a woven {@code done()}, in the thread that made {@code task} done, or cancelled it. What {@code done()}
     * does from here on comes before nobody, and one that calls {@code super.done()} has said it already.
     */
    static void done(FutureTask<?> task) {
        if (!FinishedFutures.isKnownUndone(task)) { // which the program would have to call itself
            of(task).tell();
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

    private synchronized void tell() {
        if (!told) {
            HappensBefore.release(this);
            told = true;
        }
    }

    /**
     * The calling thread was in the task when that was made done. Unless another was there too, it is the one that did it,
     * and says so for good. Of two, each says what it did, and the one that leaves first does not speak for the other.
     */
    @SuppressWarnings("ReferenceEquality") // this very thread
    private synchronized void made(FutureTask<?> task, Thread self) {
        Thread started = AgentThreadHooks.runnerOf(task);
        if (crowded || (started != null && started != self)) { // NOPMD CompareObjectsWithEquals - identity
            if (!told) {
                HappensBefore.release(this);
            }
        } else {
            tell();
        }
    }

    @SuppressWarnings("ReferenceEquality") // this very thread
    private synchronized void enter(Thread thread) {
        for (Thread other : inside) {
            crowded |= other != thread; // NOPMD CompareObjectsWithEquals - identity
        }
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
        runs = RUNS.get(task);
        HappensBefore.acquire(runs);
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
