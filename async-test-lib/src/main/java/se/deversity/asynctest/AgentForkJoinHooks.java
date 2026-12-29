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

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.ref.WeakReference;
import java.lang.reflect.UndeclaredThrowableException;
import java.util.AbstractCollection;
import java.util.Collection;
import java.util.Iterator;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CountedCompleter;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * What a woven {@code fork}, {@code join} or {@code invoke} of a {@code ForkJoinTask} does beside the call itself, and
 * what a {@code RecursiveTask} or {@code RecursiveAction} does around its {@code compute()} (#2290), and a
 * {@code CountedCompleter} there, or another {@code ForkJoinTask} around its {@code exec()} (#2293).
 *
 * <p>The task cannot be wrapped as an executor's is: who joins it looks for that very object in its own queue, and
 * runs it itself if it is still there. So the hand-over is remembered by the task, and the woven {@code compute()}
 * asks for it: the thread then comes after whoever handed the task over, and works for that run until it returns or
 * throws. A task that calls another's {@code compute()} itself has handed nothing over. One of {@code ForkJoinTask.adapt}
 * has neither method in a woven class, so what it runs is wrapped where it is made.
 *
 * <p>A {@code CountedCompleter} is not done when its {@code compute()} returns. Whoever counts one down comes before the one
 * that finds nothing pending and completes it, and that one before whoever finds the topmost done.
 *
 * <p>A task that {@code ForkJoinPool.submit} made of a lambda is followed by the submit; what is here orders whoever
 * joins it.
 *
 * <p>The tasks stay outside a controlled round, as the ones of an {@code invokeAll} do: who waits for one waits
 * inside the JDK.
 *
 * <p>A pool thread that waits inside a task runs others meanwhile, and those may be nobody's that is followed. So what
 * the thread does for a run is set aside for the wait ({@link #waitStarting}); a task handed over in a run brings its own.
 *
 * @since 1.17.0
 */
@API(status = Status.INTERNAL, since = "1.17.0")
public final class AgentForkJoinHooks {

    /**
     * Names what the thread that made a task done released into it. The task itself stands for who put it into a collection,
     * and a thread that takes it out of one has not found it done (#2298).
     */
    private static final String DONE = "#done";

    /** Names what the threads that counted a {@code CountedCompleter} down released into it, for the one that completes it (#2293). */
    private static final String PENDING = "#pending";

    private AgentForkJoinHooks() {
    }

    /** What the thread that handed a task over left for the one that runs it. */
    private static final class HandOver {
        private final HappensBefore.Stamp submitted = HappensBefore.taskSubmitted();
        private final long token = AgentHandOffHooks.Handed.TOKENS.incrementAndGet();
        /** Weakly: a task that never runs stays in {@link #HANDED_OVER} for as long as the program keeps it. */
        private final @Nullable WeakReference<AsyncTestContext> submittedIn = here();
        private final @Nullable Object perturbed = Perturbation.submitting();

        private static @Nullable WeakReference<AsyncTestContext> here() {
            AsyncTestContext context = AsyncTestContext.agentContext();
            return context == null ? null : context.weakly();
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

        private Computing(@Nullable Computing outer, @Nullable ForkJoinTask<?> task) {
            this.outer = outer;
            this.task = task;
        }

        private void starts(HandOver handOver) {
            AsyncTestContext submittedIn = handOver.submittedIn == null ? null : handOver.submittedIn.get();
            pausedBefore = Perturbation.taskStarting(handOver.perturbed);
            outerLaunch = HappensBefore.taskStarting(handOver.submitted);
            lentBefore = AsyncTestContext.lend(submittedIn);
            // Without the locks it was handed over under: who joins it may run it, and holds them itself then.
            orderBefore = LockOrderValidator.taskStarting(submittedIn == null ? null : submittedIn.lockOrderValidator, null);
            TelemetryRegistry.taskStarted(handOver.token);
        }

        /** @param done whether the JDK marks the task as done next, and does not leave that to somebody else */
        private void ends(ForkJoinTask<?> ended, boolean done) {
            if (done) { // before the JDK does so, and whoever finds it done finds this
                HappensBefore.releaseVolatile(ended, DONE);
                failingAbove(ended); // a CountedCompleter is done here only when it threw
            }
            endsInItsPool();
            HappensBefore.taskEnding(outerLaunch);
            TelemetryRegistry.taskEnded();
            LockOrderValidator.taskEnded(orderBefore);
            AsyncTestContext.restoreLent(lentBefore);
            Perturbation.taskEnded(pausedBefore);
        }
    }

    private static final ThreadLocal<@Nullable Computing> COMPUTING = new ThreadLocal<>();

    /**
     * Orders whoever finds the pool of the calling thread quiescent after the task that ends on it. A thread outside of
     * a pool, which helps one or runs a task itself, is none of those a pool waits for.
     */
    static void endsInItsPool() {
        HappensBefore.release(ForkJoinTask.getPool());
    }

    /** What {@link #waitStarting} set aside: whether the accesses were a run's, whose hooks' run it was, and its lock order. */
    private record SetAside(boolean task, @Nullable AsyncTestContext lent, @Nullable Object order) {
    }

    /**
     * Notes that the calling thread is about to wait inside the JDK: a pool thread runs others' tasks meanwhile, which
     * are not part of the run it works for just now. Those that were handed over in a run say so themselves.
     *
     * @param done whether what it waits for is done already, and so not waited for
     * @return what to hand {@link #waitEnded}
     */
    static @Nullable Object waitStarting(boolean done) {
        if (done || !(Thread.currentThread() instanceof ForkJoinWorkerThread)) {
            return null;
        }
        boolean task = TelemetryRegistry.taskSetAside();
        AsyncTestContext lent = AsyncTestContext.setLoanAside();
        return task || lent != null ? new SetAside(task, lent, LockOrderValidator.taskStarting(null, null)) : null;
    }

    /**
     * Ends what {@link #waitStarting} began.
     *
     * @param before what it returned
     */
    static void waitEnded(@Nullable Object before) {
        if (before instanceof SetAside aside) {
            LockOrderValidator.taskEnded(aside.order);
            if (aside.lent != null) {
                AsyncTestContext.restoreLent(aside.lent);
            }
            if (aside.task) {
                TelemetryRegistry.taskEnded();
            }
        }
    }

    /**
     * The start of the {@code compute()} of a {@code RecursiveTask} or {@code RecursiveAction}, or of the {@code exec()} of
     * another task. Each is followed by one {@link #computeEnded} or {@link #execEnded}, however it ends.
     *
     * @param task whose {@code compute()} or {@code exec()} it is
     */
    public static void computeStarting(ForkJoinTask<?> task) {
        HandOver handOver = HANDED_OVER.remove(task);
        Computing computing = new Computing(COMPUTING.get(), handOver == null ? null : task);
        if (handOver != null) {
            computing.starts(handOver);
        }
        COMPUTING.set(computing);
    }

    /** The end of the {@code compute()} the calling thread entered last, by a return or an exception, or of an {@code exec()} by one. */
    public static void computeEnded() {
        execEnded(true);
    }

    /**
     * The end of the {@code exec()} the calling thread entered last, by a return.
     *
     * @param done what it returns: whether the task is done. One that is not is completed by somebody who need not have
     *             waited for this, so whoever finds it done then does not come after it
     */
    public static void execEnded(boolean done) {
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
            computing.ends(computing.task, done);
        }
    }

    /** The end of the {@code compute()} of a {@code CountedCompleter}, by a return: it is done once nothing is pending. */
    public static void partEnded() {
        execEnded(false);
    }

    /** Whether a {@code CountedCompleter} of the class does something of its own once nothing is pending. */
    private static final ClassValue<Boolean> COMPLETES = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                return type.getMethod("onCompletion", CountedCompleter.class).getDeclaringClass() != CountedCompleter.class;
            } catch (NoSuchMethodException | LinkageError unreadable) {
                return true;
            }
        }
    };

    /**
     * Called before the calling thread counts {@code task} down: whoever completes it comes after that. When its class has no
     * {@code onCompletion} of its own, nothing says when the JDK completes it on the way to the one above, so that one
     * is told as well.
     */
    private static void countingDown(@Nullable CountedCompleter<?> task) {
        for (CountedCompleter<?> at = task; at != null; at = at.getCompleter()) {
            HappensBefore.releaseVolatile(at, PENDING);
            if (COMPLETES.get(at.getClass())) {
                return;
            }
            if (at.getCompleter() == null) {
                completing(at);
            }
        }
    }

    /**
     * Counts {@code task} down as the JDK does, unless nothing is pending.
     *
     * @param task the one whose pending count goes down by one
     * @return what was pending; when that is 0 the calling thread comes after all that counted the task down
     */
    private static int countDown(CountedCompleter<?> task) {
        while (true) {
            int pending = task.getPendingCount();
            if (pending == 0) {
                HappensBefore.acquireVolatile(task, PENDING);
                return 0;
            }
            countingDown(task);
            if (task.compareAndSetPendingCount(pending, pending - 1)) {
                return pending;
            }
        }
    }

    /**
     * Weaves {@code CountedCompleter.tryComplete()}, going up the completers as the JDK does: each {@code onCompletion}
     * comes after all that counted its task down.
     *
     * @param receiver the task
     */
    public static void tryComplete(CountedCompleter<?> receiver) {
        ControlledSchedule.point();
        CountedCompleter<?> caller = receiver;
        for (CountedCompleter<?> at = receiver; countDown(at) == 0; at = at.getCompleter()) {
            at.onCompletion(caller);
            caller = at;
            if (at.getCompleter() == null) {
                completing(at);
                at.quietlyComplete();
                return;
            }
        }
    }

    /**
     * Weaves {@code CountedCompleter.propagateCompletion()}, as {@link #tryComplete} without any {@code onCompletion}.
     *
     * @param receiver the task
     */
    public static void propagateCompletion(CountedCompleter<?> receiver) {
        ControlledSchedule.point();
        for (CountedCompleter<?> at = receiver; countDown(at) == 0; at = at.getCompleter()) {
            if (at.getCompleter() == null) {
                completing(at);
                at.quietlyComplete();
                return;
            }
        }
    }

    /**
     * Weaves {@code CountedCompleter.firstComplete()}, as {@link #tryComplete} for the one task.
     *
     * @param receiver the task
     * @return the task when nothing was pending, else {@code null}
     */
    public static @Nullable CountedCompleter<?> firstComplete(CountedCompleter<?> receiver) {
        ControlledSchedule.point();
        return countDown(receiver) == 0 ? receiver : null;
    }

    /**
     * Weaves {@code CountedCompleter.nextComplete()}: {@link #firstComplete} of the one above, or the end of the topmost.
     *
     * @param receiver the task
     * @return the task above when nothing was pending there, else {@code null}
     */
    public static @Nullable CountedCompleter<?> nextComplete(CountedCompleter<?> receiver) {
        ControlledSchedule.point();
        CountedCompleter<?> above = receiver.getCompleter();
        if (above == null) {
            completing(receiver);
            receiver.quietlyComplete();
            return null;
        }
        return countDown(above) == 0 ? above : null;
    }

    /**
     * Weaves {@code CountedCompleter.quietlyCompleteRoot()}: whoever finds the topmost task done comes after the calling thread,
     * and not after the parts that are still at it.
     *
     * @param receiver the task
     */
    public static void quietlyCompleteRoot(CountedCompleter<?> receiver) {
        ControlledSchedule.point();
        completing(receiver.getRoot());
        receiver.quietlyCompleteRoot();
    }

    /**
     * Weaves {@code CountedCompleter.getPendingCount()}: a 0 orders the calling thread after all that counted the task down.
     *
     * @param receiver the task
     * @return its count
     */
    public static int getPendingCount(CountedCompleter<?> receiver) {
        ControlledSchedule.point();
        int pending = receiver.getPendingCount();
        if (pending == 0) {
            HappensBefore.acquireVolatile(receiver, PENDING);
        }
        return pending;
    }

    /**
     * Weaves {@code CountedCompleter.decrementPendingCountUnlessZero()}, as {@link #firstComplete}.
     *
     * @param receiver the task
     * @return what its count was
     */
    public static int decrementPendingCountUnlessZero(CountedCompleter<?> receiver) {
        ControlledSchedule.point();
        return countDown(receiver);
    }

    /**
     * Weaves {@code CountedCompleter.addToPendingCount(int)}: one that lowers the count comes before who completes the task.
     *
     * @param receiver the task
     * @param delta    what to add
     */
    public static void addToPendingCount(CountedCompleter<?> receiver, int delta) {
        ControlledSchedule.point();
        if (delta < 0) {
            countingDown(receiver);
        }
        receiver.addToPendingCount(delta);
    }

    /**
     * Weaves {@code CountedCompleter.compareAndSetPendingCount(int, int)}, as {@link #addToPendingCount}.
     *
     * @param receiver the task
     * @param expected what the count has to be
     * @param count    what it is to be
     * @return whether it was
     */
    public static boolean compareAndSetPendingCount(CountedCompleter<?> receiver, int expected, int count) {
        ControlledSchedule.point();
        if (count < expected) {
            countingDown(receiver);
        }
        return receiver.compareAndSetPendingCount(expected, count);
    }

    /**
     * Weaves {@code CountedCompleter.helpComplete(int)}: the calling thread may run other tasks, as in {@link #helpQuiesce}.
     *
     * @param receiver the task
     * @param maxTasks how many
     */
    public static void helpComplete(CountedCompleter<?> receiver, int maxTasks) {
        ControlledSchedule.point();
        Object aside = waitStarting(false);
        try {
            receiver.helpComplete(maxTasks);
        } finally {
            waitEnded(aside);
        }
    }

    /** An {@code onCompletion} or a {@code setRawResult} the calling thread is in, one inside another. */
    private record Settling(@Nullable Settling outer, ForkJoinTask<?> task) {
    }

    private static final ThreadLocal<@Nullable Settling> SETTLING = new ThreadLocal<>();

    /**
     * The start of the {@code onCompletion} of a woven class. The JDK calls it too, from {@code complete}, and where it goes on
     * from there no hook sees.
     *
     * @param task the task, with nothing pending
     */
    public static void completionStarting(CountedCompleter<?> task) {
        HappensBefore.acquireVolatile(task, PENDING);
        resultStarting(task);
    }

    /**
     * The start of the {@code setRawResult} of a woven class, which {@code complete} calls before it makes the task done.
     * It and {@link #completionStarting} are each followed by one {@link #settled}, however they end.
     *
     * @param task the one about to get its result, not done yet
     */
    public static void resultStarting(ForkJoinTask<?> task) {
        SETTLING.set(new Settling(SETTLING.get(), task));
    }

    /**
     * The start of the {@code getRawResult} of a woven class. A {@code join} calls it before it returns, so whoever reads the
     * result there comes after the task already.
     *
     * @param task the one being asked, done or still running
     */
    public static void resultAsked(ForkJoinTask<?> task) {
        if (task.isDone()) {
            observed(task);
        }
    }

    /** The end of what {@link #completionStarting} or {@link #resultStarting} began last: the JDK may complete the task next, and count the one above down. */
    public static void settled() {
        Settling settling = SETTLING.get();
        if (settling == null) {
            return; // its start did not get as far as this
        }
        if (settling.outer == null) {
            SETTLING.remove();
        } else {
            SETTLING.set(settling.outer);
        }
        completing(settling.task);
        if (settling.task instanceof CountedCompleter<?> part) {
            countingDown(part.getCompleter());
        }
    }

    /** Called before {@code task} fails, which makes the ones above a {@code CountedCompleter} fail too. */
    private static void failingAbove(ForkJoinTask<?> task) {
        if (task instanceof CountedCompleter<?> part) {
            for (CountedCompleter<?> at = part.getCompleter(); at != null; at = at.getCompleter()) {
                completing(at);
            }
        }
    }

    /** Called before {@code task} is handed over: another thread may run it before the call returns. */
    private static void handing(@Nullable ForkJoinTask<?> task) {
        if (task != null) {
            HandOver handOver = new HandOver();
            HANDED_OVER.put(task, handOver);
            TelemetryRegistry.taskSubmitted(handOver.token);
        }
    }

    /**
     * Called with what a {@code pollTask}, {@code pollNextLocalTask} or {@code pollSubmission} returned: the calling thread
     * took it out of a queue, and so comes after the one that put it there.
     *
     * @param task the task taken, {@code null} for none
     */
    public static void polled(@Nullable ForkJoinTask<?> task) {
        HandOver handOver = task == null ? null : HANDED_OVER.get(task);
        if (handOver != null) {
            HappensBefore.receive(handOver.submitted);
        }
    }

    /** Whether a pool of the class takes its tasks out by the JDK's {@code drainTasksTo}, which only adds to a collection. */
    private static final ClassValue<Boolean> DRAINS_AS_THE_JDK = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            for (Class<?> c = type; c != null; c = c.getSuperclass()) {
                try {
                    return c.getDeclaredMethod("drainTasksTo", Collection.class).getDeclaringClass() == ForkJoinPool.class;
                } catch (NoSuchMethodException inherited) { // NOPMD EmptyCatchBlock - then a superclass has it
                } catch (LinkageError unreadable) {
                    return false;
                }
            }
            return false;
        }
    };

    /**
     * Called with the pool and the collection that a {@code drainTasksTo} is about to be called with.
     *
     * @param pool  the receiver
     * @param tasks the collection
     * @return what to call it with instead: {@code tasks} itself, unless the JDK's own method is to fill it
     */
    public static @Nullable Collection<Object> collecting(@Nullable Object pool, @Nullable Collection<Object> tasks) {
        return pool instanceof ForkJoinPool ? collecting(tasks, pool.getClass()) : tasks;
    }

    /**
     * Called with the collection that a {@code super.drainTasksTo} is about to be called with. The thread that calls it comes
     * after the ones that put the tasks into the pool, which the JDK's own method hands out. One of the program's, in a class
     * between, may do anything with the collection, and calls the JDK's in turn if it does.
     *
     * @param tasks the collection
     * @param by    the class whose method it is, or inherits
     * @return what to call it with instead, as {@link #collecting(Object, Collection)}
     */
    public static @Nullable Collection<Object> collecting(@Nullable Collection<Object> tasks, Class<?> by) {
        return tasks == null || !DRAINS_AS_THE_JDK.get(by) ? tasks : new Collecting(tasks);
    }

    /**
     * Adds what is added to it to a collection of the program's, which is asked for nothing else: others may use it meanwhile, and
     * it need not be one that can be walked.
     */
    private static final class Collecting extends AbstractCollection<Object> {
        private final Collection<Object> tasks;

        Collecting(Collection<Object> tasks) {
            super();
            this.tasks = tasks;
        }

        @Override
        public boolean add(Object task) {
            if (task instanceof ForkJoinTask<?> drained) {
                polled(drained);
            }
            return tasks.add(task);
        }

        @Override
        public Iterator<Object> iterator() {
            return tasks.iterator();
        }

        @Override
        public int size() {
            return tasks.size();
        }
    }

    /** What {@code ForkJoinTask.adapt} is given in the place of the program's own, to say when the task starts and ends. */
    private abstract static class Adapted {
        private final Object given;
        private @Nullable ForkJoinTask<?> task;

        Adapted(Object given) {
            this.given = given;
        }

        /** {@return {@code adapted}, the task made of this, which nobody else has yet} */
        final <T> ForkJoinTask<T> in(ForkJoinTask<T> adapted) {
            task = adapted;
            return adapted;
        }

        final void starting() {
            if (task != null) {
                computeStarting(task);
            }
        }

        final void ended() {
            if (task != null) {
                computeEnded();
            }
        }

        /** The adapted task's own {@code toString()} names what it runs. */
        @Override
        public final String toString() {
            return given.toString();
        }
    }

    /** One that is run. */
    private static final class AdaptedRunnable extends Adapted implements Runnable {
        private final Runnable body;

        AdaptedRunnable(Runnable body) {
            super(body);
            this.body = FutureTaskRuns.toRun(body);
        }

        @Override
        public void run() {
            starting();
            try {
                body.run();
            } finally {
                ended();
            }
        }
    }

    /** One that is called. */
    private static final class AdaptedCallable<T> extends Adapted implements Callable<T> {
        private final Callable<? extends T> body;

        AdaptedCallable(Callable<? extends T> body) {
            super(body);
            this.body = body;
        }

        @Override
        public T call() throws Exception {
            starting();
            try {
                return body.call();
            } finally {
                ended();
            }
        }
    }

    /**
     * Weaves {@code ForkJoinTask.adapt(Runnable)}: the task is followed as one of a woven class is (#2293).
     *
     * @param task what the task is to run
     * @return the task
     */
    public static ForkJoinTask<?> adapt(Runnable task) {
        AdaptedRunnable adapted = new AdaptedRunnable(Objects.requireNonNull(task)); // as the JDK does
        return adapted.in(ForkJoinTask.adapt(adapted));
    }

    /**
     * Weaves {@code ForkJoinTask.adapt(Runnable, Object)}, as {@link #adapt(Runnable)}.
     *
     * @param task   what the task is to run
     * @param result its result
     * @return the task
     */
    public static ForkJoinTask<Object> adapt(Runnable task, @Nullable Object result) {
        AdaptedRunnable adapted = new AdaptedRunnable(Objects.requireNonNull(task)); // as the JDK does
        return adapted.in(ForkJoinTask.adapt(adapted, result));
    }

    /**
     * Weaves {@code ForkJoinTask.adapt(Callable)}, as {@link #adapt(Runnable)}.
     *
     * @param task what the task is to call
     * @return the task
     */
    public static ForkJoinTask<Object> adapt(Callable<Object> task) {
        AdaptedCallable<Object> adapted = new AdaptedCallable<>(Objects.requireNonNull(task));
        return adapted.in(ForkJoinTask.adapt(adapted));
    }

    /**
     * Weaves {@code ForkJoinTask.adaptInterruptible(Callable)}, as {@link #adapt(Runnable)}.
     *
     * @param task what the task is to call
     * @return the task
     */
    public static ForkJoinTask<Object> adaptInterruptible(Callable<Object> task) {
        AdaptedCallable<Object> adapted = new AdaptedCallable<>(Objects.requireNonNull(task));
        return adapted.in(ForkJoinTask.adaptInterruptible(adapted));
    }

    /**
     * Weaves {@code ForkJoinTask.adaptInterruptible(Runnable)}, as {@link #adapt(Runnable)}. JDK 22 added it and the library compiles
     * for 21, so it is called through a handle; on an older JDK no call site has this descriptor.
     *
     * @param task what the task is to run
     * @return the task
     * @since 1.18.0
     */
    public static ForkJoinTask<?> adaptInterruptible(Runnable task) {
        return adaptInterruptible(task, null); // which is what the JDK makes of it
    }

    /**
     * Weaves {@code ForkJoinTask.adaptInterruptible(Runnable, Object)}, as {@link #adaptInterruptible(Runnable)}.
     *
     * @param task   what the task is to run
     * @param result its result
     * @return the task
     * @since 1.18.0
     */
    public static ForkJoinTask<Object> adaptInterruptible(Runnable task, @Nullable Object result) {
        MethodHandle adapt = ADAPT_INTERRUPTIBLE;
        if (adapt == null) {
            throw new UnsupportedOperationException("ForkJoinTask.adaptInterruptible(Runnable) needs JDK 22");
        }
        AdaptedRunnable adapted = new AdaptedRunnable(Objects.requireNonNull(task)); // as the JDK does
        try {
            @SuppressWarnings("unchecked")
            ForkJoinTask<Object> made = (ForkJoinTask<Object>) adapt.invokeExact((Runnable) adapted, result);
            return adapted.in(made);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) { // NOPMD AvoidCatchingThrowable - a handle declares it, the method throws nothing checked
            throw new UndeclaredThrowableException(t);
        }
    }

    /** {@code ForkJoinTask.adaptInterruptible(Runnable, Object)}, or {@code null} before JDK 22. */
    private static final @Nullable MethodHandle ADAPT_INTERRUPTIBLE = interruptibleAdapter();

    private static @Nullable MethodHandle interruptibleAdapter() {
        try {
            return MethodHandles.publicLookup().findStatic(ForkJoinTask.class, "adaptInterruptible",
                    MethodType.methodType(ForkJoinTask.class, Runnable.class, Object.class));
        } catch (NoSuchMethodException | IllegalAccessException beforeJdk22) {
            return null;
        }
    }

    /** {@code task} was not taken, or is over and done with: nobody will ask for its hand-over. */
    private static void refused(@Nullable ForkJoinTask<?> task) {
        if (task != null) {
            HANDED_OVER.remove(task);
        }
    }

    /** {@code pool} did not take {@code task}, and threw {@code thrown}. */
    private static void refused(@Nullable ForkJoinTask<?> task, ForkJoinPool pool, Throwable thrown) {
        refused(task);
        EndedPools.refusedBy(pool, thrown);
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
        handing(receiver);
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
        Object aside = waitStarting(receiver.isDone());
        try {
            return receiver.join();
        } finally {
            waitEnded(aside);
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
        Object aside = waitStarting(receiver.isDone());
        try {
            receiver.quietlyJoin();
        } finally {
            waitEnded(aside);
        }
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
        Object aside = waitStarting(receiver.isDone());
        boolean done;
        try {
            done = receiver.quietlyJoin(timeout, unit);
        } finally {
            waitEnded(aside);
        }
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
        Object aside = waitStarting(receiver.isDone());
        boolean done;
        try {
            done = receiver.quietlyJoinUninterruptibly(timeout, unit);
        } finally {
            waitEnded(aside);
        }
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
        handing(receiver);
        try {
            return receiver.invoke();
        } finally {
            refused(receiver); // unless it ran, when there is nothing left to forget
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
        handing(receiver);
        try {
            receiver.quietlyInvoke();
        } finally {
            refused(receiver);
        }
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
        handing(one);
        handing(other);
        Object aside = waitStarting(false);
        try {
            ForkJoinTask.invokeAll(one, other);
        } finally {
            waitEnded(aside);
            waited(one);
            waited(other);
        }
    }

    /**
     * Weaves {@code ForkJoinTask.invokeAll(ForkJoinTask...)}, as {@link #invokeAll(ForkJoinTask, ForkJoinTask)}.
     *
     * @param tasks run by the calling thread or by others
     */
    public static void invokeAll(ForkJoinTask<?>... tasks) {
        ControlledSchedule.point();
        invokeEach(tasks);
    }

    /**
     * Weaves {@code ForkJoinTask.invokeAll(Collection)}, as {@link #invokeAll(ForkJoinTask, ForkJoinTask)}.
     *
     * @param tasks run by the calling thread or by others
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
            handing(task);
        }
        Object aside = waitStarting(false);
        try {
            ForkJoinTask.invokeAll(tasks);
        } finally {
            waitEnded(aside);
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
        if (receiver instanceof CountedCompleter<?> part) {
            countingDown(part.getCompleter());
        }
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
        failingAbove(receiver);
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
            HappensBefore.releaseVolatile(task, DONE);
        }
    }

    /** Orders the calling thread, which found {@code task} done, after its {@code compute()}, or whoever completed it. */
    static void observed(ForkJoinTask<?> task) {
        HappensBefore.acquireVolatile(task, DONE);
    }

    /**
     * Weaves {@code ForkJoinTask.helpQuiesce()}: the calling thread comes after the tasks the pool has run.
     */
    public static void helpQuiesce() {
        ControlledSchedule.point();
        Object aside = waitStarting(false);
        try {
            ForkJoinTask.helpQuiesce();
        } finally {
            waitEnded(aside);
        }
        ForkJoinPool pool = ForkJoinTask.getPool();
        HappensBefore.acquire(pool == null ? ForkJoinPool.commonPool() : pool);
    }

    /**
     * Weaves {@code ForkJoinPool.isQuiescent()}: a {@code true} orders the calling thread as {@link #helpQuiesce} does.
     *
     * @param receiver the pool
     * @return whether it has nothing to do
     */
    public static boolean isQuiescent(ForkJoinPool receiver) {
        ControlledSchedule.point();
        boolean quiescent = receiver.isQuiescent();
        HappensBefore.acquire(quiescent ? receiver : null);
        return quiescent;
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
        Object aside = waitStarting(false);
        boolean quiescent;
        try {
            quiescent = receiver.awaitQuiescence(timeout, unit);
        } finally {
            waitEnded(aside);
        }
        HappensBefore.acquire(quiescent ? receiver : null);
        return quiescent;
    }

    /**
     * Weaves {@code ForkJoinPool.invoke(ForkJoinTask)}: a submit and a join.
     *
     * @param receiver the pool
     * @param task     what the pool is to run
     * @return its result
     */
    public static @Nullable Object poolInvoke(ForkJoinPool receiver, ForkJoinTask<Object> task) {
        ControlledSchedule.point();
        handing(task);
        Object aside = waitStarting(false);
        try {
            return receiver.invoke(task);
        } catch (RejectedExecutionException e) {
            if (!task.isDone()) { // else it is what the task threw
                EndedPools.refusedBy(receiver, e);
            }
            throw e;
        } finally {
            waitEnded(aside);
            refused(task);
            waited(task);
        }
    }

    /**
     * Weaves {@code ForkJoinPool.submit(ForkJoinTask)}, as {@link #fork}.
     *
     * @param receiver the pool
     * @param task     what the pool is to run
     * @return the task
     */
    public static ForkJoinTask<Object> poolSubmit(ForkJoinPool receiver, ForkJoinTask<Object> task) {
        ControlledSchedule.point();
        handing(task);
        try {
            return receiver.submit(task);
        } catch (RuntimeException | Error e) {
            refused(task, receiver, e);
            throw e;
        }
    }

    /**
     * Weaves {@code ForkJoinPool.lazySubmit(ForkJoinTask)}, as {@link #fork}.
     *
     * @param receiver the pool
     * @param task     what the pool is to run
     * @return the task
     */
    public static ForkJoinTask<Object> poolLazySubmit(ForkJoinPool receiver, ForkJoinTask<Object> task) {
        ControlledSchedule.point();
        handing(task);
        try {
            return receiver.lazySubmit(task);
        } catch (RuntimeException | Error e) {
            refused(task, receiver, e);
            throw e;
        }
    }

    /**
     * Weaves {@code ForkJoinPool.externalSubmit(ForkJoinTask)}, as {@link #fork}.
     *
     * @param receiver the pool
     * @param task     what the pool is to run
     * @return the task
     */
    public static ForkJoinTask<Object> poolExternalSubmit(ForkJoinPool receiver, ForkJoinTask<Object> task) {
        ControlledSchedule.point();
        handing(task);
        try {
            return receiver.externalSubmit(task);
        } catch (RuntimeException | Error e) {
            refused(task, receiver, e);
            throw e;
        }
    }

    /**
     * Weaves {@code ForkJoinPool.execute(ForkJoinTask)}, as {@link #fork}.
     *
     * @param receiver the pool
     * @param task     what the pool is to run
     */
    public static void poolExecute(ForkJoinPool receiver, ForkJoinTask<?> task) {
        ControlledSchedule.point();
        handing(task);
        try {
            receiver.execute(task);
        } catch (RuntimeException | Error e) {
            refused(task, receiver, e);
            throw e;
        }
    }
}
