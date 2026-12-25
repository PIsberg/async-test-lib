package se.deversity.asynctest;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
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

    /** Called before {@code thread} is interrupted. */
    static void comingTo(@Nullable Thread thread) {
        HappensBefore.releaseVolatile(thread, INTERRUPTED);
    }

    /** Called before a cancel that is to interrupt the thread that runs the task of {@code future}. */
    static void comingToTheTaskOf(Future<?> future) {
        if (future instanceof CompletableFuture) {
            return; // which interrupts nobody
        }
        HappensBefore.releaseVolatile(FinishedFutures.workBehind(future), INTERRUPTED);
        for (Thread runner : FutureTaskRuns.runnersOf(future)) {
            comingTo(runner);
        }
    }

    /** Called before {@code pool} interrupts the threads that run its tasks. */
    static void comingToTheTasksOf(ExecutorService pool) {
        HappensBefore.releaseVolatile(AgentConcurrencyUtilHooks.endedInto(pool), INTERRUPTED);
    }

    /** The calling thread found that {@code thread} was interrupted. */
    @SuppressWarnings("ReferenceEquality") // the calling thread itself
    static void foundOn(Thread thread) {
        HappensBefore.acquireVolatile(thread, INTERRUPTED);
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
        HappensBefore.acquireVolatile(work, INTERRUPTED);
        HappensBefore.acquireVolatile(AgentConcurrencyUtilHooks.endedInto(pool), INTERRUPTED);
    }
}
