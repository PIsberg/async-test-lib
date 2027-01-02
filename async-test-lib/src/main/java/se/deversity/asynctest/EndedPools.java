package se.deversity.asynctest;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.WeakInstances;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ForkJoinPool;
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

        /** The same for the threads that told it to cancel its tasks once it is shut down, whether that was before or after. */
        private final Object toldToCancel = new Object();

        /** Whether a thread has stopped it. */
        private volatile boolean isStopped;

        /** The thread that is in a call that stops it: a method of the pool's own may do more before it does so ({@link #stoppingItself}). */
        private volatile @Nullable Thread stopping;

        /** The threads that wait in a {@code close()} for its tasks, and stop it when they are interrupted (#2301). */
        private final List<Interrupts.Waiting> closing = new CopyOnWriteArrayList<>();
    }

    private static final WeakInstances<End> ENDS = new WeakInstances<>();

    /**
     * Wrappers a woven {@code Executors.unconfigurable*} call made, to the executor each forwards
     * to (#1107). Weak on the wrapper, which the executor behind it never references.
     */
    static final WeakInstances<Executor> UNCONFIGURABLE = new WeakInstances<>();

    /** What a thread knows of the last pool that it asked to take a task. */
    private static final class Asked {

        /** That pool, when it was shut down before ({@link #handing}). */
        private @Nullable WeakReference<Object> shutDownBefore;

        /** A pool that was open still when it called a rejection handler on this thread that tells so ({@link #refusing}). */
        private @Nullable WeakReference<Object> openWhenItRefused;

        /** What the call threw for a task that was not taken: a call around that one may throw it on. */
        private @Nullable WeakReference<Object> refusal;
    }

    private static final ThreadLocal<Asked> ASKED = ThreadLocal.withInitial(Asked::new);

    /** The calls that hand a pool a task. */
    private static final Set<String> TAKING = Set.of("execute", "submit", "schedule", "scheduleAtFixedRate",
            "scheduleWithFixedDelay", "invokeAll", "invokeAny");

    /** What a class of pool leaves to the JDK, which may be asked without running anything of the program's. */
    private record LeftToTheJdk(boolean isShutdown, boolean isTerminated, boolean isTerminating, boolean taking, boolean superExecute) {

        static LeftToTheJdk by(Class<?> type) {
            int ownExecutes = 0;
            boolean taking = true;
            try {
                for (Class<?> c = type; c != null && c.getClassLoader() != null; c = c.getSuperclass()) {
                    boolean executes = false;
                    for (Method own : c.getDeclaredMethods()) {
                        taking &= !TAKING.contains(own.getName());
                        executes |= "execute".equals(own.getName());
                    }
                    ownExecutes += executes ? 1 : 0;
                }
            } catch (LinkageError | SecurityException unknown) {
                return new LeftToTheJdk(false, false, false, false, false);
            }
            return new LeftToTheJdk(FinishedFutures.isTheJdks(type, "isShutdown"), FinishedFutures.isTheJdks(type, "isTerminated"),
                    FinishedFutures.isTheJdks(type, "isTerminating"), taking, ownExecutes < 2);
        }
    }

    private static final ClassValue<LeftToTheJdk> LEFT = new ClassValue<>() {
        @Override
        protected LeftToTheJdk computeValue(Class<?> type) {
            return LeftToTheJdk.by(type);
        }
    };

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
        private Interrupts.@Nullable Waiting waits;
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
            if (stops) {
                endOf(pool).stopping = null;
            }
            if (waits != null) {
                endOf(pool).closing.remove(waits); // the tasks have ended
            }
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
            end.stopping = Thread.currentThread();
        }
        ending.interrupts = Interrupts.comingToTheTasksOf(pool);
        return ending;
    }

    /**
     * The same before the {@code super.shutdownNow()} of a pool with one of its own, which does the stopping. What that did
     * since it was called comes before the end of the pool too, though it may have shut the pool down first (#2294).
     */
    @SuppressWarnings("ReferenceEquality") // this very thread
    static void stoppingItself(ThreadPoolExecutor pool) {
        End end = endOf(pool);
        if (end.stopping == Thread.currentThread()) { // NOPMD CompareObjectsWithEquals - this very thread
            HappensBefore.release(end.stopped);
        }
        stopping(pool);
    }

    /**
     * Called once a pool's own {@code terminated()} is over, by the thread that found nothing left of the pool. Only then does
     * the pool say that it has ended, so what the method did comes before whoever finds that (#2294).
     */
    static void terminating(ThreadPoolExecutor pool) {
        HappensBefore.release(endedInto(pool));
    }

    /**
     * Called before a {@code close()} of {@code pool}, which shuts it down and waits for its end. The JDK's stops the pool when
     * the caller is interrupted, at once when it is so already (#2290), and otherwise after whoever does that while it waits
     * (#2301). In a pool that was stopped before, the tasks have been interrupted already.
     */
    static Ending closing(ExecutorService pool) {
        return closing(pool, pool != null && FinishedFutures.isTheJdks(pool.getClass(), "close"));
    }

    /** @param byTheJdks whether the call is one of the JDK's {@code close()}, as a {@code super.close()} is */
    private static Ending closing(ExecutorService pool, boolean byTheJdks) {
        if (!byTheJdks || endOf(pool).isStopped) {
            return shuttingDown(pool);
        }
        if (Thread.currentThread().isInterrupted()) {
            return stopping(pool);
        }
        Ending ending = shuttingDown(pool);
        ending.waits = new Interrupts.Waiting();
        endOf(pool).closing.add(ending.waits);
        return ending;
    }

    /** {@return the threads that wait in a {@code close()} of {@code pool}, the one behind any wrapper} */
    static List<Interrupts.Waiting> waitingFor(ExecutorService pool) {
        End end = ENDS.get(pool);
        return end == null ? List.of() : end.closing;
    }

    /**
     * The same before the {@code super.close()} of a pool with one of its own: what that did before comes before whoever finds
     * the pool shut down (#2294).
     */
    static Ending closingItself(ThreadPoolExecutor pool) {
        return closing(pool, true);
    }

    /** {@return the pool behind {@code pool} if it is of a kind that can be asked for what it leaves to the JDK, or {@code null}} */
    private static @Nullable ExecutorService askable(@Nullable Object pool) {
        return endedInto(pool) instanceof ExecutorService asked && ranWrappedTasks(asked) ? asked : null;
    }

    /**
     * {@return whether a hand-over to {@code executor} may throw since that is shut down} The common pool never is, and a
     * {@code CompletableFuture} looks whether it was given that one.
     */
    @SuppressWarnings("ReferenceEquality") // the one there is
    static boolean canRefuse(@Nullable Executor executor) {
        return executor != ForkJoinPool.commonPool() && askable(executor) != null; // NOPMD CompareObjectsWithEquals - identity
    }

    /** {@return whether nothing can stop {@code pool} any more, asked of the JDK's own code alone} */
    private static boolean isKnownToHaveEnded(ExecutorService pool) {
        ExecutorService asked = askable(pool);
        return asked != null && LEFT.get(asked.getClass()).isTerminated() && asked.isTerminated();
    }

    /** {@return whether {@code pool} is shut down, asked of the JDK's own code alone} */
    static boolean isKnownShutDown(@Nullable Object pool) {
        ExecutorService asked = askable(pool);
        return asked != null && isBeyondOpen(asked, false);
    }

    /** {@return whether {@code pool} takes tasks still, asked of the JDK's own code alone} */
    static boolean isKnownOpen(@Nullable ExecutorService pool) {
        ExecutorService asked = askable(pool);
        return asked != null && !isBeyondOpen(asked, true);
    }

    /**
     * {@return whether {@code pool} is shut down} A {@code ThreadPoolExecutor} with an {@code isShutdown()} of its own is on its
     * way down or has ended when it is, and may leave those answers to the JDK (#2290).
     *
     * @param otherwise the answer for one that leaves none of them
     */
    private static boolean isBeyondOpen(ExecutorService pool, boolean otherwise) {
        LeftToTheJdk left = LEFT.get(pool.getClass());
        if (left.isShutdown()) {
            return pool.isShutdown();
        }
        if (pool instanceof ThreadPoolExecutor threads && left.isTerminating() && left.isTerminated()) {
            return threads.isTerminating() || threads.isTerminated();
        }
        return otherwise;
    }

    /**
     * Called before a call that asks {@code executor} to take a task. One that is shut down finds that it is, so whatever
     * then says that the task was refused comes after the shutdown, and nobody has to look how it came to say so.
     */
    static void handing(@Nullable Object executor) {
        ExecutorService pool = askable(executor);
        if (pool != null) {
            asking(pool, LEFT.get(pool.getClass()).taking());
        }
    }

    /** The same for the {@code super.execute} of a pool, unless a class between it and the JDK's has an {@code execute} too. */
    static void handingOn(ThreadPoolExecutor pool) {
        asking(pool, LEFT.get(pool.getClass()).superExecute());
    }

    /**
     * What earlier calls noted of the pool is forgotten: one that took a task and dropped it said nothing of the shutdown.
     *
     * @param next whether the JDK's code is what looks at the task next
     */
    private static void asking(ExecutorService pool, boolean next) {
        Asked asked = ASKED.get();
        if (isNoted(asked.openWhenItRefused, pool)) { // one that calls a handler, and that asks another pool, has said so of itself
            asked.openWhenItRefused = null;
        }
        if (!next || !isBeyondOpen(pool, false)) {
            asked.shutDownBefore = null;
        } else if (!isNoted(asked.shutDownBefore, pool)) {
            asked.shutDownBefore = new WeakReference<>(pool);
        }
    }

    private static boolean isNoted(@Nullable WeakReference<Object> noted, @Nullable Object what) {
        return noted != null && noted.refersTo(what);
    }

    /**
     * Orders the calling thread, whose task {@code executor} did not take, after the thread that shut the executor down, if
     * it is shut down and refused the task.
     *
     * <p>One that was shut down before the call did ({@link #handing}). One that has been shut down since may have refused the
     * task because it was full. A handler of the program's own can take its time over that, so it says itself what it found
     * ({@link AgentConcurrencyUtilHooks#refusing}). None of the JDK's throws but the {@code AbortPolicy}, which does so at
     * once: with a {@code CallerRunsPolicy} it was the task. And an {@code execute} of the program's own may refuse a task
     * without asking the pool, and a handler or a task may throw on what another pool threw at it (#2290).
     *
     * @param thrown what the call threw
     */
    static void refusedBy(@Nullable Object executor, Throwable thrown) {
        if (!(thrown instanceof RejectedExecutionException) || !(executor instanceof ExecutorService pool)) {
            return;
        }
        Asked asked = ASKED.get();
        boolean again = isNoted(asked.refusal, thrown);
        if (!again) {
            asked.refusal = new WeakReference<>(thrown);
        }
        Object behind = endedInto(pool);
        if (isKnownShutDown(pool) && (isNoted(asked.shutDownBefore, behind) || (!again && (!(behind instanceof ThreadPoolExecutor)
                || wasShutDownWhenItRefused(thrown, isNoted(asked.openWhenItRefused, behind)))))) {
            foundShutDown(pool);
        }
    }

    /**
     * {@return whether a pool that was shut down after it was asked to take a task was so when it refused that}
     *
     * @param wasOpen what a method said that took a task and the pool on this thread, which may have been its handler or not
     */
    private static boolean wasShutDownWhenItRefused(Throwable thrown, boolean wasOpen) {
        StackTraceElement[] trace = FinishedFutures.isTheJdks(thrown.getClass(), "getStackTrace") ? thrown.getStackTrace()
                : new StackTraceElement[0];
        String handler = "";
        String called = "";
        for (StackTraceElement frame : trace) {
            String type = frame.getClassName();
            if (type.equals(AgentConcurrencyUtilHooks.class.getName())) {
                break; // the call itself: what is before that is not of this pool
            }
            if (isTheRefusal(type, frame.getMethodName())) {
                handler = called; // the last one is this pool's: its handler may ask another
            }
            called = type;
        }
        return handler.equals(ThreadPoolExecutor.AbortPolicy.class.getName())
                || (!wasOpen && !handler.isEmpty() && !handler.startsWith(ThreadPoolExecutor.class.getName()));
    }

    /** {@return whether a method is the one by which a {@code ThreadPoolExecutor} calls its rejection handler} */
    private static boolean isTheRefusal(String type, String method) {
        return "reject".equals(method) && type.equals(ThreadPoolExecutor.class.getName());
    }

    /**
     * What {@link AgentConcurrencyUtilHooks#refusing} does. Any method that takes a task and a pool last calls it, since a
     * method reference can make a handler of each: only one that the pool called was told that the pool refused the task.
     */
    static void refusing(@Nullable ThreadPoolExecutor pool) {
        if (pool == null) {
            return;
        }
        Asked asked = ASKED.get();
        if (!isKnownShutDown(pool)) {
            if (!isNoted(asked.openWhenItRefused, pool)) {
                asked.openWhenItRefused = new WeakReference<>(pool);
            }
            return;
        }
        asked.openWhenItRefused = null;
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
     * A shutdown does unless the pool was told to go on with such tasks, and then it is the stop. Of one that was told not to,
     * the shutdown reads that in a volatile field or whoever says so finds the pool shut down, so both come before (#2294).
     */
    static void foundCancelled(ExecutorService pool, Object task) {
        foundShutDown(pool);
        HappensBefore.acquire(endedInto(pool) instanceof ScheduledThreadPoolExecutor scheduler && cancelsOnceShutDown(scheduler, task)
                ? endOf(pool).toldToCancel : endOf(pool).stopped);
    }

    /** Called before a call that tells {@code pool} whether to go on with some of its tasks once it is shut down. */
    static void telling(@Nullable ScheduledThreadPoolExecutor pool, boolean goesOn) {
        if (pool != null && !goesOn) {
            HappensBefore.release(endOf(pool).toldToCancel);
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
        LeftToTheJdk left = LEFT.get(pool.getClass());
        if (left.isTerminated()) {
            return pool.isTerminated();
        }
        return !isKnownOpen(pool) && !(pool instanceof ThreadPoolExecutor threads && left.isTerminating() && threads.isTerminating());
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
            behind = unwrapped != null ? unwrapped : PoolParts.delegate(behind);
        }
        return behind;
    }

    /** {@return whether {@code pool} is of a kind whose tasks are wrapped, and release into it as they end} */
    static boolean ranWrappedTasks(ExecutorService pool) {
        return pool instanceof ThreadPoolExecutor
                || pool.getClass().getName().startsWith("java.util.concurrent.");
    }
}
