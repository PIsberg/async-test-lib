package se.deversity.asynctest;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.concurrent.Future;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.diagnostics.HappensBefore;

/**
 * Orders whoever finds a thread interrupted, by an {@code InterruptedException} or by its flag, after what the thread that
 * interrupted it did before (JLS 17.4.4).
 *
 * <p>A cancel or a {@code shutdownNow} interrupts a thread the caller does not know. So it leaves what it did with the task
 * or the pool, and the interrupted thread, which knows both, looks there. That is only asked of a thread that is interrupted:
 * one that is not, and finds its future cancelled, say, has other edges for it.
 */
final class Interrupts {

    /** No name a field of the program's can have. */
    private static final String INTERRUPTED = "interrupted by";

    private Interrupts() {
    }

    /**
     * Whether a future of the class has the thread that runs its task interrupted when it is cancelled. A {@code CompletableFuture}
     * knows no such thread. Of the tasks of a {@code ForkJoinPool} only those do whose class says so by its name: on JDK 21 the
     * ones of {@code adaptInterruptible}, on a later JDK also what a {@code submit} made of a {@code Callable} or {@code Runnable}.
     */
    private static final ClassValue<Boolean> INTERRUPTS = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            boolean interrupts = !CompletableFuture.class.isAssignableFrom(type) && !ForkJoinTask.class.isAssignableFrom(type);
            for (Class<?> c = type; c != null && !interrupts; c = c.getSuperclass()) {
                interrupts = c.getName().startsWith("java.util.concurrent.ForkJoinTask$") && c.getName().contains("Interruptible");
            }
            return interrupts;
        }
    };

    /** Called before {@code thread} is interrupted. */
    static void comingTo(@Nullable Thread thread) {
        HappensBefore.release(by(thread));
    }

    /**
     * Called before a cancel that is to interrupt the thread that runs the task of {@code future}.
     *
     * @return what to {@link HappensBefore#withdraw} when the cancel answers that it came too late, and has interrupted nobody
     */
    static List<HappensBefore.Withdrawable> comingToTheTaskOf(Future<?> future) {
        if (!INTERRUPTS.get(future.getClass())) {
            return List.of();
        }
        List<HappensBefore.Withdrawable> releases = new ArrayList<>();
        addTo(releases, FinishedFutures.workBehind(future));
        for (Thread runner : FutureTaskRuns.runnersOf(future)) {
            addTo(releases, runner);
        }
        return releases;
    }

    private static void addTo(List<HappensBefore.Withdrawable> releases, @Nullable Object interrupted) {
        HappensBefore.Withdrawable release = HappensBefore.releaseWithdrawable(by(interrupted));
        if (release != null) {
            releases.add(release);
        }
    }

    /** {@return what the threads that interrupt {@code interrupted}, a thread, a task or a pool, release into} */
    private static @Nullable Object by(@Nullable Object interrupted) {
        return interrupted == null ? null : HappensBefore.fieldKey(interrupted, INTERRUPTED);
    }

    /**
     * Called before {@code pool} interrupts the threads that run its tasks.
     *
     * @return what to {@link HappensBefore#withdraw} when it turns out that it has not
     */
    static HappensBefore.@Nullable Withdrawable comingToTheTasksOf(ExecutorService pool) {
        return HappensBefore.releaseWithdrawable(by(EndedPools.endedInto(pool)));
    }

    /** The calling thread found that {@code thread} was interrupted. */
    @SuppressWarnings("ReferenceEquality") // the calling thread itself
    static void foundOn(Thread thread) {
        HappensBefore.acquire(by(thread));
        if (thread != Thread.currentThread()) { // NOPMD CompareObjectsWithEquals - identity
            return; // what that one runs is its own to know
        }
        AgentHandOffHooks.HandedTask running = AgentConcurrencyUtilHooks.RUNNING_HANDED.get();
        if (running != null) {
            foundIn(running.outcome, running.pool());
        }
        AgentHandOffHooks.RepeatedTask repeated = AgentHandOffHooks.runningRepeated();
        if (repeated != null) {
            foundIn(repeated.outcome(), repeated.pool());
        }
        if (thread instanceof ForkJoinWorkerThread worker) {
            foundIn(null, worker.getPool());
        }
    }

    private static void foundIn(@Nullable Object work, @Nullable Object pool) {
        HappensBefore.acquire(by(work));
        HappensBefore.acquire(by(EndedPools.endedInto(pool)));
    }
}
