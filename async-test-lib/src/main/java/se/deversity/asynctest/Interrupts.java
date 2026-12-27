package se.deversity.asynctest;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.concurrent.Future;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.AgentHandOffHooks.HandedTask;
import se.deversity.asynctest.diagnostics.HappensBefore;

/**
 * Orders whoever finds a thread interrupted, by an {@code InterruptedException} or by its flag, after what the thread that
 * interrupted it did before (JLS 17.4.4).
 *
 * <p>A cancel or a {@code shutdownNow} interrupts a thread the caller does not know. So it leaves what it did with the task
 * or the pool, and the interrupted thread, which knows both, looks there. That is only asked of a thread that is interrupted:
 * one that is not, and finds its future cancelled, say, has other edges for it.
 *
 * <p>Some of these calls the JDK makes itself, for a thread that waits in it: an {@code invokeAny} cancels the tasks it no longer
 * needs, and a {@code close()} whose thread is interrupted stops the pool. So the task looks at its batch ({@link HandedBatch})
 * and at who waits for the pool ({@link Waiting}) as well (#2301).
 */
final class Interrupts {

    /** No name a field of the program's can have. */
    private static final String INTERRUPTED = "interrupted by";

    /**
     * The pool that the calling thread is one of, once it ran something handed to that: a thread of a pool stays its own. A stage
     * function without an executor runs there too, after the task that made its stage complete. Weakly, since the pool may be a
     * wrapper that stops its threads when it is collected.
     */
    private static final ThreadLocal<@Nullable WeakReference<Object>> WORKS_IN = new ThreadLocal<>();

    private Interrupts() {
    }

    /**
     * Called when the calling thread, which runs nothing else that was handed to a pool, starts to run what was handed to
     * {@code pool}, and not by itself in the call that hands it over.
     */
    static void worksIn(@Nullable Object pool) {
        Object behind = EndedPools.endedInto(pool);
        WeakReference<Object> known = WORKS_IN.get();
        if (behind != null && (known == null || !known.refersTo(behind))) {
            WORKS_IN.set(new WeakReference<>(behind));
        }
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
        for (HandedTask running = AgentConcurrencyUtilHooks.RUNNING_HANDED.get(); running != null; running = running.outer()) {
            HandedBatch.foundInterrupted(running);
        }
        for (Object interrupted : runBy(thread)) {
            HappensBefore.acquire(by(interrupted));
            if (interrupted instanceof ExecutorService pool) {
                EndedPools.waitingFor(pool).forEach(Waiting::passOn);
            }
        }
    }

    /**
     * {@return what the calling thread {@code current} is interrupted with: the work it runs, a task inside another one that it
     * runs for its caller too, and the pools it is a thread of}
     */
    private static List<Object> runBy(Thread current) {
        List<Object> all = new ArrayList<>();
        for (HandedTask running = AgentConcurrencyUtilHooks.RUNNING_HANDED.get(); running != null; running = running.outer()) {
            add(all, running.outcome);
            add(all, EndedPools.endedInto(running.threadOf()));
        }
        AgentHandOffHooks.RepeatedTask repeated = AgentHandOffHooks.runningRepeated();
        if (repeated != null) {
            add(all, repeated.outcome());
            add(all, EndedPools.endedInto(repeated.pool()));
        }
        WeakReference<Object> known = WORKS_IN.get();
        add(all, known == null ? null : known.get());
        if (current instanceof ForkJoinWorkerThread worker) {
            add(all, worker.getPool());
        }
        return all;
    }

    @SuppressWarnings("ReferenceEquality") // the same one, not an equal one: the program's classes are not asked
    private static void add(List<Object> all, @Nullable Object interrupted) {
        if (interrupted != null && all.stream().noneMatch(one -> one == interrupted)) { // NOPMD CompareObjectsWithEquals - identity
            all.add(interrupted);
        }
    }

    /**
     * A thread that waits in a call of the JDK's which interrupts others once that thread is interrupted: a {@code close()} stops its
     * pool, and an {@code invokeAll} or {@code invokeAny} cancels its tasks. Those come after whoever interrupted the thread
     * while it waited (#2301).
     */
    static final class Waiting {

        private final List<@Nullable Object> interrupted = new ArrayList<>();
        private final List<HappensBefore.@Nullable Stamp> before;

        /** What had been published when the call was over, {@code null} while it is not. */
        private volatile @Nullable List<HappensBefore.@Nullable Stamp> after;

        /** Called by the thread, before it waits. */
        Waiting() {
            Thread current = Thread.currentThread();
            interrupted.add(by(current));
            for (Object one : runBy(current)) {
                interrupted.add(by(one));
            }
            before = published();
        }

        /** Called once the thread is back: an interrupt from now on is its own. */
        void over() {
            after = published();
        }

        private List<HappensBefore.@Nullable Stamp> published() {
            List<HappensBefore.@Nullable Stamp> published = new ArrayList<>();
            for (Object one : interrupted) {
                published.add(HappensBefore.released(one));
            }
            return published;
        }

        /** Orders the calling thread, which found itself interrupted, after whoever interrupted the one that waits. */
        @SuppressWarnings("ReferenceEquality") // the same stamp: nothing was released in between
        void passOn() {
            List<HappensBefore.@Nullable Stamp> now = after;
            if (now == null) {
                now = published();
            }
            for (int i = 0; i < now.size(); i++) {
                if (now.get(i) != before.get(i)) { // NOPMD CompareObjectsWithEquals - identity
                    HappensBefore.receive(now.get(i));
                }
            }
        }
    }
}
