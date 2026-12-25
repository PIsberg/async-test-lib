package se.deversity.asynctest;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.diagnostics.HappensBefore;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * Orders whoever finds a pool shut down, stopped or ended after the threads that shut it down and stopped it, and after its
 * tasks (#1266, #2290).
 *
 * <p>Nothing here asks a pool anything that the program answers itself: that may do whatever it likes, and ask the pool in turn.
 */
final class EndedPools {

    /** The name under which {@link HappensBefore} keeps what the threads that shut a pool down had done before. */
    private static final String SHUT_DOWN = "shut down";

    /** The same for the threads that stopped it, with a {@code shutdownNow()}: only its end tells of them, not {@code isShutdown()}. */
    private static final String STOPPED = "stopped";

    /**
     * Wrappers a woven {@code Executors.unconfigurable*} call made, to the executor each forwards
     * to (#1107). Weak on the wrapper, which the executor behind it never references.
     */
    static final Map<Executor, Executor> UNCONFIGURABLE =
            Collections.synchronizedMap(new WeakHashMap<>());

    /**
     * Whether a class of rejection handler throws when a pool is full or shut down alike, and does not tell
     * {@link AgentConcurrencyUtilHooks#refusing}.
     */
    private static final ClassValue<Boolean> SAYS_NOT_WHY = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                Class<?> refuses = type.getMethod("rejectedExecution", Runnable.class, ThreadPoolExecutor.class).getDeclaringClass();
                return refuses == ThreadPoolExecutor.AbortPolicy.class || !AgentConcurrencyUtilHooks.handlerSeesNoWrapper(type);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unreadable) { // NOPMD - believed, as a class of the JDK is
                return true;
            }
        }
    };

    private EndedPools() {
    }

    /**
     * Called before a call that shuts {@code pool} down. One that finds it shut down already comes after the thread that did
     * so, and changes nothing by which another could tell that it was made. Of two at once both count.
     *
     * @return whether it was open still
     */
    static boolean shuttingDown(ExecutorService pool) {
        if (isKnownShutDown(pool)) {
            foundShutDown(pool);
            return false;
        }
        HappensBefore.releaseAttempted(endedInto(pool), SHUT_DOWN, 1);
        return true;
    }

    /**
     * Called after a {@code shutdown()} of {@code pool}: one of the program's own may do nothing, or say that it is not
     * supported, and then comes before nobody.
     */
    static void leftOpen(ExecutorService pool) {
        if (endedInto(pool) instanceof ExecutorService asked && ranWrappedTasks(asked)
                && FinishedFutures.isTheJdks(asked.getClass(), "isShutdown") && !asked.isShutdown()) {
            HappensBefore.withdrawVolatile(asked, SHUT_DOWN);
        }
    }

    /**
     * Called before a {@code shutdownNow()} of {@code pool}. After a {@code shutdown()} that is a step of its own: the pool ends
     * by it, and its periodic tasks are cancelled. So whoever finds that comes after the first thread that stopped it (#2290).
     */
    static void stopping(ExecutorService pool) {
        shuttingDown(pool);
        Object ended = endedInto(pool);
        if (!HappensBefore.hasReleased(ended, STOPPED) && !isKnownToHaveEnded(pool)) {
            HappensBefore.releaseVolatile(ended, STOPPED);
        }
        Interrupts.comingToTheTasksOf(pool);
    }

    /** {@return whether nothing can stop {@code pool} any more, asked of the JDK's own code alone} */
    private static boolean isKnownToHaveEnded(ExecutorService pool) {
        return ranWrappedTasks(pool) && FinishedFutures.isTheJdks(pool.getClass(), "isTerminated") && pool.isTerminated();
    }

    /** {@return whether {@code pool} is shut down, asked of the JDK's own code alone} */
    static boolean isKnownShutDown(ExecutorService pool) {
        return endedInto(pool) instanceof ExecutorService asked && ranWrappedTasks(asked)
                && FinishedFutures.isTheJdks(asked.getClass(), "isShutdown") && asked.isShutdown();
    }

    /**
     * Orders the calling thread, whose task {@code executor} did not take, after the thread that shut the executor down, if
     * it is shut down and refused the task.
     *
     * <p>A pool that has been shut down by now may have refused the task because it was full. A handler of the program's own
     * can take its time over that, so it says itself what it found ({@link AgentConcurrencyUtilHooks#refusing}). None of the
     * JDK's throws but the {@code AbortPolicy}, which does so at once: with a {@code CallerRunsPolicy} it was the task (#2290).
     *
     * @param thrown what the call threw
     */
    static void refusedBy(@Nullable Object executor, Throwable thrown) {
        if (thrown instanceof RejectedExecutionException && executor instanceof ExecutorService pool && isKnownShutDown(pool)
                && (!(endedInto(pool) instanceof ThreadPoolExecutor threads)
                        || SAYS_NOT_WHY.get(threads.getRejectedExecutionHandler().getClass()))) {
            foundShutDown(pool);
        }
    }

    /** What {@link AgentConcurrencyUtilHooks#refusing} does. */
    static void refusing(@Nullable ThreadPoolExecutor pool) {
        if (pool != null && isKnownShutDown(pool)) {
            foundShutDown(pool);
        }
    }

    /** Orders the calling thread, which found {@code pool} shut down, after the threads that did so. */
    static void foundShutDown(ExecutorService pool) {
        HappensBefore.acquireVolatile(endedInto(pool), SHUT_DOWN);
    }

    /** Orders the calling thread, which found that {@code pool} is done with its tasks, after the threads that saw to that. */
    static void foundStopped(ExecutorService pool) {
        foundShutDown(pool);
        HappensBefore.acquireVolatile(endedInto(pool), STOPPED);
    }

    /** Orders the calling thread, which found that {@code pool} has ended, after its tasks as well. */
    static void foundEnded(ExecutorService pool) {
        HappensBefore.acquire(endedInto(pool));
        foundStopped(pool);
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
        if (ranWrappedTasks(pool) && hasEnded(pool)) {
            foundEnded(pool);
        }
    }

    /**
     * {@return whether {@code pool}, which a call just waited for, has ended} An {@code isTerminated()} of the program's own is
     * not asked, and the call believed: it may ask by the very call that asks here, and would never end (#2290).
     */
    private static boolean hasEnded(ExecutorService pool) {
        return !FinishedFutures.isTheJdks(pool.getClass(), "isTerminated") || pool.isTerminated();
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
