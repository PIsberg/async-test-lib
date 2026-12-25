package se.deversity.asynctest;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.WeakInstances;

import java.lang.ref.WeakReference;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.RunnableScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * Orders whoever finds a pool shut down, stopped or ended after the threads that shut it down and stopped it, and after its
 * tasks (#1266, #2290).
 *
 * <p>Nothing here asks a pool anything that the program answers itself: that may do whatever it likes, and ask the pool in turn.
 */
final class EndedPools {

    /** What a pool's end is made of, each step the clock of the threads that took it. */
    private static final class End {

        /** What the threads that shut the pool down had done before. */
        private final Object shutDown = new Object();

        /** The same for the threads that stopped it, with a {@code shutdownNow()}: only its end tells of them, not {@code isShutdown()}. */
        private final Object stopped = new Object();

        /** Whether a thread has stopped it. */
        private volatile boolean isStopped;
    }

    private static final WeakInstances<End> ENDS = new WeakInstances<>();

    /**
     * Wrappers a woven {@code Executors.unconfigurable*} call made, to the executor each forwards
     * to (#1107). Weak on the wrapper, which the executor behind it never references.
     */
    static final Map<Executor, Executor> UNCONFIGURABLE =
            Collections.synchronizedMap(new WeakHashMap<>());

    /** The pool that was open still when it last called a rejection handler on this thread that tells so ({@link #refusing}). */
    private static final ThreadLocal<@Nullable WeakReference<ThreadPoolExecutor>> OPEN_WHEN_IT_REFUSED = new ThreadLocal<>();

    private EndedPools() {
    }

    /**
     * A call that shuts a pool down. What the calling thread did before is published while it runs, since others may find the
     * pool shut down before it returns.
     */
    static final class Ending {

        private final ExecutorService pool;
        private final HappensBefore.@Nullable Withdrawable shutDown;
        private HappensBefore.@Nullable Withdrawable stopped;
        private HappensBefore.@Nullable Withdrawable interrupts;
        private boolean stops;

        private Ending(ExecutorService pool, HappensBefore.@Nullable Withdrawable shutDown) {
            this.pool = pool;
            this.shutDown = shutDown;
        }

        /**
         * Called once the call is over: one of the program's own may do nothing, or say that it is not supported, and then
         * comes before nobody.
         */
        void over() {
            if (isKnownOpen(pool)) {
                HappensBefore.withdraw(shutDown);
                HappensBefore.withdraw(stopped);
                HappensBefore.withdraw(interrupts);
                if (stops) {
                    endOf(pool).isStopped = false;
                }
            }
        }
    }

    private static End endOf(ExecutorService pool) {
        Object behind = endedInto(pool);
        return ENDS.computeIfAbsent(behind == null ? pool : behind, End::new);
    }

    /**
     * Called before a call that shuts {@code pool} down. One that finds it shut down already comes after the thread that did
     * so, and changes nothing by which another could tell that it was made. Of two at once both count.
     */
    static Ending shuttingDown(ExecutorService pool) {
        if (pool != null && !isKnownShutDown(pool)) {
            return new Ending(pool, HappensBefore.releaseWithdrawable(endOf(pool).shutDown));
        }
        if (pool != null) {
            foundShutDown(pool);
        }
        return new Ending(pool, null);
    }

    /**
     * Called before a {@code shutdownNow()} of {@code pool}. After a {@code shutdown()} that is a step of its own: the pool ends
     * by it, and its periodic tasks are cancelled. So whoever finds that comes after the first thread that stopped it (#2290).
     */
    static Ending stopping(ExecutorService pool) {
        Ending ending = shuttingDown(pool);
        if (pool == null) {
            return ending;
        }
        End end = endOf(pool);
        if (!end.isStopped && !isKnownToHaveEnded(pool)) {
            ending.stopped = HappensBefore.releaseWithdrawable(end.stopped);
            ending.stops = true;
            end.isStopped = true;
        }
        ending.interrupts = Interrupts.comingToTheTasksOf(pool);
        return ending;
    }

    /** {@return the pool behind {@code pool} if it is one that leaves the answer to {@code question} to the JDK, or {@code null}} */
    private static @Nullable ExecutorService askable(@Nullable ExecutorService pool, String question) {
        return endedInto(pool) instanceof ExecutorService asked && ranWrappedTasks(asked)
                && FinishedFutures.isTheJdks(asked.getClass(), question) ? asked : null;
    }

    /** {@return whether nothing can stop {@code pool} any more, asked of the JDK's own code alone} */
    private static boolean isKnownToHaveEnded(ExecutorService pool) {
        ExecutorService asked = askable(pool, "isTerminated");
        return asked != null && asked.isTerminated();
    }

    /** {@return whether {@code pool} is shut down, asked of the JDK's own code alone} */
    static boolean isKnownShutDown(ExecutorService pool) {
        ExecutorService asked = askable(pool, "isShutdown");
        return asked != null && asked.isShutdown();
    }

    /** {@return whether {@code pool} takes tasks still, asked of the JDK's own code alone} */
    static boolean isKnownOpen(@Nullable ExecutorService pool) {
        ExecutorService asked = askable(pool, "isShutdown");
        return asked != null && !asked.isShutdown();
    }

    /**
     * Orders the calling thread, whose task {@code executor} did not take, after the thread that shut the executor down, if
     * it is shut down and refused the task.
     *
     * <p>A pool that has been shut down by now may have refused the task because it was full. A handler of the program's own
     * can take its time over that, so it says itself what it found ({@link AgentConcurrencyUtilHooks#refusing}). None of the
     * JDK's throws but the {@code AbortPolicy}, which does so at once: with a {@code CallerRunsPolicy} it was the task. And an
     * {@code execute} of the program's own may refuse a task without asking the pool (#2290).
     *
     * @param thrown what the call threw
     */
    static void refusedBy(@Nullable Object executor, Throwable thrown) {
        if (thrown instanceof RejectedExecutionException && executor instanceof ExecutorService pool && isKnownShutDown(pool)
                && (!(endedInto(pool) instanceof ThreadPoolExecutor threads) || wasShutDownWhenItRefused(threads, thrown))) {
            foundShutDown(pool);
        }
    }

    /** {@return whether {@code pool}, which is shut down by now, was so when it refused the task} */
    private static boolean wasShutDownWhenItRefused(ThreadPoolExecutor pool, Throwable thrown) {
        if (!FinishedFutures.isTheJdks(thrown.getClass(), "getStackTrace")) {
            return false;
        }
        String handler = "";
        for (StackTraceElement frame : thrown.getStackTrace()) {
            String type = frame.getClassName();
            if (isTheRefusal(type, frame.getMethodName())) {
                return handler.equals(ThreadPoolExecutor.AbortPolicy.class.getName())
                        || (!handler.startsWith(ThreadPoolExecutor.class.getName()) && !wasOpen(pool));
            }
            if (type.equals(AgentConcurrencyUtilHooks.class.getName())) {
                return false; // the call itself: what is before that is not of this pool
            }
            handler = type;
        }
        return false;
    }

    /** {@return whether a method is the one by which a {@code ThreadPoolExecutor} calls its rejection handler} */
    private static boolean isTheRefusal(String type, String method) {
        return "reject".equals(method) && type.equals(ThreadPoolExecutor.class.getName());
    }

    private static boolean wasOpen(ThreadPoolExecutor pool) {
        WeakReference<ThreadPoolExecutor> open = OPEN_WHEN_IT_REFUSED.get();
        return open != null && open.refersTo(pool);
    }

    /**
     * What {@link AgentConcurrencyUtilHooks#refusing} does. Any method that takes a task and a pool last calls it, since a
     * method reference can make a handler of each: only one that the pool called was told that the pool refused the task.
     */
    static void refusing(@Nullable ThreadPoolExecutor pool) {
        if (pool == null) {
            return;
        }
        if (!isKnownShutDown(pool)) {
            if (!wasOpen(pool)) {
                OPEN_WHEN_IT_REFUSED.set(new WeakReference<>(pool));
            }
            return;
        }
        OPEN_WHEN_IT_REFUSED.remove();
        if (StackWalker.getInstance().walk(frames -> frames
                .dropWhile(frame -> frame.getClassName().equals(EndedPools.class.getName())
                        || frame.getClassName().equals(AgentConcurrencyUtilHooks.class.getName()))
                .skip(1) // the handler, which one that takes many forms may have been called by
                .dropWhile(frame -> "rejectedExecution".equals(frame.getMethodName()))
                .findFirst().filter(frame -> isTheRefusal(frame.getClassName(), frame.getMethodName())).isPresent())) {
            foundShutDown(pool);
        }
    }

    /** Orders the calling thread, which found {@code pool} shut down, after the threads that did so. */
    static void foundShutDown(ExecutorService pool) {
        HappensBefore.acquire(endOf(pool).shutDown);
    }

    /**
     * Orders the calling thread, which found that {@code pool} has cancelled {@code task}, after the threads that made it do so.
     * A shutdown does unless the pool was told to go on with such tasks, and then it is the stop.
     */
    static void foundCancelled(ExecutorService pool, Object task) {
        foundShutDown(pool);
        if (!(endedInto(pool) instanceof ScheduledThreadPoolExecutor scheduler) || !cancelsOnceShutDown(scheduler, task)) {
            HappensBefore.acquire(endOf(pool).stopped);
        }
    }

    private static boolean cancelsOnceShutDown(ScheduledThreadPoolExecutor pool, Object task) {
        if (!(task instanceof RunnableScheduledFuture<?> scheduled) || !FinishedFutures.isTheJdks(task.getClass(), "isPeriodic")) {
            return false;
        }
        if (scheduled.isPeriodic()) {
            return FinishedFutures.isTheJdks(pool.getClass(), "getContinueExistingPeriodicTasksAfterShutdownPolicy")
                    && !pool.getContinueExistingPeriodicTasksAfterShutdownPolicy();
        }
        return FinishedFutures.isTheJdks(pool.getClass(), "getExecuteExistingDelayedTasksAfterShutdownPolicy")
                && !pool.getExecuteExistingDelayedTasksAfterShutdownPolicy();
    }

    /** Orders the calling thread, which found that {@code pool} has ended, after its tasks and the threads that ended it. */
    static void foundEnded(ExecutorService pool) {
        HappensBefore.acquire(endedInto(pool));
        foundShutDown(pool);
        HappensBefore.acquire(endOf(pool).stopped);
    }

    /**
     * The acquire half of a pool's termination: what every wrapped task released into
     * {@code pool} as it ended, when the pool reports itself terminated. Asked of the JDK's
     * executors and of a {@code ThreadPoolExecutor} subclass only, whose tasks are the only ones
     * wrapped, so no user executor is asked anything its caller did not ask. The common pool never
     * terminates, so its {@code close}, which waits for nothing, and its {@code awaitTermination},
     * which only waits for quiet, acquire nothing.
     */
    static void poolTerminated(ExecutorService pool) {
        if (endedInto(pool) instanceof ExecutorService asked && ranWrappedTasks(asked) && hasEnded(asked)) {
            foundEnded(pool);
        }
    }

    /**
     * {@return whether {@code pool}, which a call just waited for, has ended} An {@code isTerminated()} of the program's own is
     * not asked: it may ask by the very call that asks here, and would never end. The call is believed then, unless the pool
     * is open or on its way down still, by what it leaves to the JDK (#2290).
     */
    private static boolean hasEnded(ExecutorService pool) {
        if (FinishedFutures.isTheJdks(pool.getClass(), "isTerminated")) {
            return pool.isTerminated();
        }
        return !isKnownOpen(pool) && !(pool instanceof ThreadPoolExecutor threads
                && FinishedFutures.isTheJdks(pool.getClass(), "isTerminating") && threads.isTerminating());
    }

    /**
     * {@return what the tasks of {@code pool} release into as they end} The pool itself behind the wrappers of
     * {@code Executors}: a program may hand its tasks to the one and wait for the end of the other (#2290).
     */
    static @Nullable Object endedInto(@Nullable Object pool) {
        Executor behind = pool instanceof Executor executor ? behind(executor) : null;
        return behind == null ? pool : behind;
    }

    /** {@return the executor that the wrappers an {@code Executors} factory put around it forward to, or {@code null}
     * if it cannot be read} One that is not wrapped is its own answer. */
    static @Nullable Executor behind(Executor executor) {
        @Nullable Executor behind = executor;
        // Nested wrappers resolve as executesInvisibly resolves them; the depth bounds a cycle.
        for (int depth = 0; depth < 8 && behind != null
                && behind.getClass().getName().startsWith("java.util.concurrent.Executors$"); depth++) {
            Executor unwrapped = UNCONFIGURABLE.get(behind);
            behind = unwrapped != null ? unwrapped : AgentConcurrencyUtilHooks.delegate(behind);
        }
        return behind;
    }

    /** {@return whether {@code pool} is of a kind whose tasks are wrapped, and release into it as they end} */
    static boolean ranWrappedTasks(ExecutorService pool) {
        return pool instanceof ThreadPoolExecutor
                || pool.getClass().getName().startsWith("java.util.concurrent.");
    }
}
