package se.deversity.asynctest.diagnostics;

import org.apiguardian.api.API;
import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import se.deversity.vibetags.annotations.AITestDriven;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.util.AbstractCollection;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

/**
 * Reports a future whose task a {@link ThreadPoolExecutor} dropped without telling anyone (#2232).
 *
 * <p>When the pool and its queue are full, {@link ThreadPoolExecutor.DiscardPolicy} returns from the
 * rejection as if nothing had happened, and {@link ThreadPoolExecutor.DiscardOldestPolicy} throws
 * away the head of the queue. {@code submit} hands back a future either way. Nothing completes or
 * cancels that future, so {@code get()} on it waits for ever.
 *
 * <p>A future counts as discarded when it was outside the pool's queue, was not handed back by
 * {@code shutdownNow()}, never completed, and there are more such futures than workers still running
 * a task. The pool, its queue and the future are asked; nothing is inferred from timing beyond
 * giving a worker that has just taken a task time to start it.
 *
 * <p>Left out, because the future's absence from the queue proves nothing there or the drop is
 * wanted: a future the caller never kept (with the agent), a pool class that overrides
 * {@code execute} or brings its own queue, a handler other than the two above, which may have parked the task elsewhere, and
 * a submit to a pool already shut down.
 *
 * <p>An untimed {@code invokeAll} hands its futures out only when it returns, which it never does once
 * the pool dropped one of its tasks. With the agent such a call is judged by its tasks instead: those
 * handed over that neither started nor are in the queue (#2240). A timed one cancels them and returns.
 *
 * <pre>{@code
 * @AsyncTest(threads = 8, includes = DetectorType.DISCARDED_TASK_FUTURE)
 * void rowsLoad() throws Exception {
 *     var d = AsyncTestContext.discardedTaskFutureDetector();
 *     Future<Row> row = pool.submit(load);
 *     d.recordSubmitted(pool, row, "loader");
 *     d.recordWait(row);
 *     row.get(5, TimeUnit.SECONDS);
 * }
 * }</pre>
 *
 * @since 1.17.0
 */
@AIThreadSafe(strategy = AIThreadSafe.Strategy.SYNCHRONIZED, note = "The followed submissions are one list guarded by one monitor, so a submission is compared with exactly the ones recorded before it; whether any is followed is a volatile flag read without it, and each submission's flags are volatile and only ever set. The invokeAll calls in progress are a second list under the same monitor; each counts its tasks in atomics that only grow.")
@AITestDriven(testLocation = "src/test/java/se/deversity/asynctest/diagnostics/DiscardedTaskFutureDetectorTest.java", framework = {AITestDriven.Framework.JUNIT_5}, coverageGoal = 80)
public final class DiscardedTaskFutureDetector {

    /** The most submissions followed at once; one that completed is let go at the next record. */
    private static final int MAX_FOLLOWED = 1_024;

    /** How long {@link #analyze()} gives a worker that has taken a task to start or finish it. */
    private static final long SETTLE_NANOS = 500_000_000L;

    private static final String REMEDY = "let the pool say no: the default AbortPolicy throws, and CallerRunsPolicy "
            + "runs the task on the submitting thread. To shed load on purpose, use a handler that cancels the "
            + "dropped future, or execute() with no future to wait for.";

    /** One task handed to a pool that may drop it, and the future its caller was given. */
    private static final class Submission {
        final ThreadPoolExecutor pool;
        final Runnable queued;
        final Future<?> future;
        final String name;
        final String policy;
        /** Seen outside the queue of a pool that was not shut down: running, done, or dropped. */
        volatile boolean outsideTheQueue;
        volatile boolean waited;

        Submission(ThreadPoolExecutor pool, Runnable queued, Future<?> future, String name, String policy) {
            this.pool = pool;
            this.queued = queued;
            this.future = future;
            this.name = name;
            this.policy = policy;
        }

        void lookInTheQueue() {
            // In this order: shutdownNow marks the pool before it drains the queue, so a task missing
            // from the queue of a pool not yet marked was not handed back to anyone.
            if (!outsideTheQueue && !pool.getQueue().contains(queued) && !pool.isShutdown()) {
                outsideTheQueue = true;
            }
        }
    }

    private final Object lock = new Object();
    private final List<Submission> followed = new ArrayList<>();
    private volatile boolean following;
    /** The {@code invokeAll} calls that have not returned, under {@link #lock}. */
    private final List<InvokeAllCall<?>> inInvokeAll = new ArrayList<>();
    /** What a timed-out round's calls came to, kept because its interrupt ends them, under {@link #lock}. */
    private final List<LostInInvokeAll> lostInInvokeAll = new ArrayList<>();

    /** Tasks of one pool's {@code invokeAll} calls that it dropped. */
    private record LostInInvokeAll(String policy, int discarded) {
    }

    /**
     * Records that {@code future} is what {@code pool.submit} returned. Call it right after the submit.
     *
     * @param pool   the pool the task was submitted to
     * @param future what {@code submit} returned
     * @param name   a label for the report, or {@code null}
     */
    public void recordSubmitted(@Nullable ThreadPoolExecutor pool, @Nullable Future<?> future,
            @Nullable String name) {
        if (future instanceof Runnable queued) { // what submit returns is what the pool queues
            follow(pool, queued, future, name);
        }
    }

    /**
     * As {@link #recordSubmitted}, where the pool was handed {@code queued} and the caller a future
     * that is not it, as {@code CompletableFuture.supplyAsync} does.
     *
     * @param pool   the pool the task was handed to
     * @param queued what the pool was asked to execute
     * @param future the future the caller was given
     */
    @API(status = API.Status.INTERNAL)
    public void recordObservedSubmitted(@Nullable ThreadPoolExecutor pool, @Nullable Runnable queued,
            @Nullable Future<?> future) {
        follow(pool, queued, future, null);
    }

    private void follow(@Nullable ThreadPoolExecutor pool, @Nullable Runnable queued, @Nullable Future<?> future,
            @Nullable String name) {
        if (pool == null || queued == null || future == null) {
            return;
        }
        String policy = ThreadPools.worksAsTheJdkDocuments(pool) ? silentPolicy(pool.getRejectedExecutionHandler()) : null;
        if (policy == null || ThreadPools.isUnbounded(pool.getQueue())) {
            return;
        }
        Submission submission = new Submission(pool, queued, future, name == null ? "ThreadPoolExecutor" : name, policy);
        submission.lookInTheQueue();
        synchronized (lock) {
            followed.removeIf(s -> s.future.isDone());
            if ("DiscardOldestPolicy".equals(policy) && pool.getQueue().remainingCapacity() == 0) {
                lookForEvicted(pool);
            }
            if (followed.size() < MAX_FOLLOWED && !future.isDone()) {
                followed.add(submission);
                following = true;
            }
        }
    }

    /** {@return whether both are one object}; a pool and a future are known by identity */
    @SuppressWarnings("ReferenceEquality")
    private static boolean same(Object a, Object b) {
        return a == b; // NOPMD CompareObjectsWithEquals - identity is the question
    }

    /** {@return the simple name of a policy that drops a task in silence, or {@code null} for any other handler} */
    private static @Nullable String silentPolicy(RejectedExecutionHandler handler) {
        if (handler instanceof ThreadPoolExecutor.DiscardPolicy) {
            return "DiscardPolicy";
        }
        return handler instanceof ThreadPoolExecutor.DiscardOldestPolicy ? "DiscardOldestPolicy" : null;
    }

    private void lookForEvicted(ThreadPoolExecutor pool) {
        for (Submission s : followed) {
            if (same(s.pool, pool)) {
                s.lookInTheQueue();
            }
        }
    }

    /**
     * Records that a thread is about to wait for {@code future}, with {@code get} or {@code join}.
     *
     * @param future the future waited for; one no silent pool was given is ignored
     */
    public void recordWait(@Nullable Future<?> future) {
        if (future == null || !following) {
            return;
        }
        synchronized (lock) {
            for (Submission s : followed) {
                if (same(s.future, future)) {
                    s.waited = true;
                }
            }
        }
    }

    /**
     * Records that the caller kept no reference to {@code future}, so nobody can wait for it and
     * dropping its task is what the policy is for.
     *
     * @param future the future let go
     */
    public void recordResultDropped(@Nullable Future<?> future) {
        if (future == null || !following) {
            return;
        }
        synchronized (lock) {
            followed.removeIf(s -> same(s.future, future));
        }
    }

    /**
     * An untimed {@code invokeAll} on a pool that may drop its tasks in silence (#2240). It counts the
     * tasks the pool was handed, and those that started and finished.
     *
     * @param <T> what the tasks return
     */
    @API(status = API.Status.INTERNAL)
    public static final class InvokeAllCall<T> {
        private final ThreadPoolExecutor pool;
        private final String policy;
        private final Collection<? extends @Nullable Callable<T>> given;
        private final AtomicInteger started = new AtomicInteger();
        private final AtomicInteger finished = new AtomicInteger();
        private volatile int handedOver;
        /** What the pool had begun, and what it had queued, before it was handed the first task. */
        private final long begunBefore;
        private final Set<Runnable> queuedBefore = Collections.newSetFromMap(new IdentityHashMap<>());

        private InvokeAllCall(ThreadPoolExecutor pool, String policy, Collection<? extends @Nullable Callable<T>> tasks) {
            this.pool = pool;
            this.policy = policy;
            this.given = tasks;
            this.queuedBefore.addAll(pool.getQueue());
            // Twice, for the lower: a task ending between a worker's two bookkeeping steps counts double.
            this.begunBefore = Math.min(begun(pool), begun(pool));
        }

        /** Static: a task that runs on holds neither the call nor, through it, the other tasks. */
        private static <T> Callable<T> counted(Callable<T> task, AtomicInteger started, AtomicInteger finished) {
            return () -> {
                started.incrementAndGet();
                try {
                    return task.call();
                } finally {
                    finished.incrementAndGet();
                }
            };
        }

        /**
         * {@return the tasks to call {@code invokeAll} with} The pool executes one before it asks the
         * iterator whether there is another, which is when it counts as handed over. Each is read when the pool
         * asks for it, as from the collection given: that may make its tasks as they are read, or throw.
         */
        public Collection<Callable<T>> tasks() {
            return new AbstractCollection<>() {
                @Override
                public Iterator<Callable<T>> iterator() {
                    Iterator<? extends @Nullable Callable<T>> asked = given.iterator();
                    return new Iterator<>() {
                        private int read;

                        @Override
                        public boolean hasNext() {
                            handedOver = read;
                            return asked.hasNext();
                        }

                        @Override
                        @SuppressWarnings("NullAway") // a null task is the pool's to refuse, with its own exception
                        public Callable<T> next() {
                            Callable<T> task = asked.next();
                            read++;
                            return task == null ? null : counted(task, started, finished);
                        }
                    };
                }

                @Override
                public int size() {
                    return given.size();
                }
            };
        }
    }

    /**
     * Follows an untimed {@code invokeAll} the calling thread is about to make. Only a plain
     * {@code ThreadPoolExecutor} is followed: a subclass may make its own futures of the tasks.
     *
     * @param pool  the pool, or {@code null} for an executor that is none
     * @param tasks the tasks it is called with
     * @param <T>   what they return
     * @return the call, whose {@link InvokeAllCall#tasks()} go to the pool, or {@code null} when the
     *         pool tells its callers what it refuses
     */
    @API(status = API.Status.INTERNAL)
    public <T> @Nullable InvokeAllCall<T> invokeAllStarts(@Nullable ThreadPoolExecutor pool,
            @Nullable Collection<? extends Callable<T>> tasks) {
        if (pool == null || tasks == null || pool.getClass() != ThreadPoolExecutor.class) {
            return null;
        }
        String policy = ThreadPools.worksAsTheJdkDocuments(pool) ? silentPolicy(pool.getRejectedExecutionHandler()) : null;
        if (policy == null || ThreadPools.isUnbounded(pool.getQueue())) {
            return null;
        }
        synchronized (lock) { // around the count too: the first call in the list has the earliest one
            InvokeAllCall<T> call = new InvokeAllCall<>(pool, policy, tasks);
            inInvokeAll.add(call);
            return call;
        }
    }

    /**
     * The call returned or threw, so nobody waits in it any more.
     *
     * @param call what {@link #invokeAllStarts} returned
     */
    @API(status = API.Status.INTERNAL)
    public void invokeAllEnded(InvokeAllCall<?> call) {
        synchronized (lock) {
            inInvokeAll.remove(call);
        }
    }

    /**
     * Judges the {@code invokeAll} calls still in progress when a round timed out, before the runner
     * interrupts their threads: the interrupt cancels their tasks, which then leave the queue unrun.
     */
    @API(status = API.Status.INTERNAL)
    public void markRoundTimedOut() {
        List<LostInInvokeAll> lost = judgeInvokeAll();
        synchronized (lock) {
            lostInInvokeAll.addAll(lost);
        }
    }

    /** {@return what each pool dropped of the calls in progress}, which are then not looked at again */
    private List<LostInInvokeAll> judgeInvokeAll() {
        List<InvokeAllCall<?>> calls;
        synchronized (lock) {
            calls = new ArrayList<>(inInvokeAll);
        }
        List<LostInInvokeAll> lost = new ArrayList<>();
        long deadline = System.nanoTime() + SETTLE_NANOS;
        while (!calls.isEmpty()) {
            ThreadPoolExecutor pool = calls.get(0).pool;
            List<InvokeAllCall<?>> ofThisPool = new ArrayList<>(calls);
            ofThisPool.removeIf(call -> !same(call.pool, pool));
            calls.removeAll(ofThisPool);
            int discarded = discarded(pool, ofThisPool);
            while (discarded > 0 && System.nanoTime() - deadline < 0) {
                LockSupport.parkNanos(5_000_000L);
                discarded = discarded(pool, ofThisPool);
            }
            synchronized (lock) {
                if (discarded > 0 && inInvokeAll.containsAll(ofThisPool)) { // else one ended meanwhile
                    inInvokeAll.removeAll(ofThisPool);
                    lost.add(new LostInInvokeAll(ofThisPool.get(0).policy, discarded));
                }
            }
        }
        return lost;
    }

    /**
     * {@return how many tasks of {@code calls} the pool has neither started, nor queued, nor may be
     * about to start}
     *
     * <p>The reads are in this order so that a task on its way from the queue to its worker is always
     * seen somewhere: it has left the queue, then its worker is active, then it has started.
     */
    private static int discarded(ThreadPoolExecutor pool, List<InvokeAllCall<?>> calls) {
        long begunNow = begun(pool); // before what the calls started, so a start between is not counted twice
        int queued = pool.getQueue().size();
        int active = pool.getActiveCount();
        int finished = 0;
        for (InvokeAllCall<?> call : calls) {
            finished += call.finished.get();
        }
        int started = 0;
        int handedOver = 0;
        for (InvokeAllCall<?> call : calls) {
            handedOver += call.handedOver;
            started += call.started.get();
        }
        if (pool.isShutdown()) {
            return 0; // shutdownNow may have handed the tasks back
        }
        int aboutToStart = Math.max(0, active - (started - finished));
        int lost = handedOver - started - queued - aboutToStart;
        // Each call with those after it is a bound of its own, so a busy pool does not let an older
        // call's baseline hide what a later one lost (#2244 review).
        int handedSince = 0;
        int startedSince = 0;
        for (int i = calls.size() - 1; i >= 0; i--) {
            InvokeAllCall<?> call = calls.get(i);
            handedSince += call.handedOver;
            startedSince += call.started.get();
            lost = Math.max(lost, handedSince - takenSince(pool, call, begunNow - startedSince));
        }
        return lost;
    }

    /**
     * {@return how many tasks {@code pool} took, at most, since {@code call} started} It counts every
     * caller's, so the rest of what was handed over is a drop even while other tasks keep the pool busy
     * (#2244). A task that waited in the queue before the call is left out only while it is still there:
     * one that is gone ran, was evicted or was removed, and the pool does not say which. Asked of each
     * call in progress, with the calls after it.
     *
     * @param begunByOthers what the pool has begun, less what {@code call} and the calls after it started
     */
    private static int takenSince(ThreadPoolExecutor pool, InvokeAllCall<?> call, long begunByOthers) {
        // A worker the pool started without a task is active until its thread first unlocks it, so the
        // baseline can count tasks never begun (after prestartAllCoreThreads, say). Every task of these
        // calls that started began after this one did, so what was begun less those is a bound too.
        long before = Math.min(call.begunBefore, begunByOthers);
        long taken = pool.getTaskCount() - before; // before the queue is read, or a task leaving it is missed
        for (Runnable queued : pool.getQueue()) {
            if (call.queuedBefore.contains(queued)) {
                taken--;
            }
        }
        return (int) Math.max(0, Math.min(Integer.MAX_VALUE, taken));
    }

    /**
     * {@return the tasks {@code pool} has begun, roughly} A task that ends between the two reads is
     * missed; one whose worker is between counting it complete and unlocking counts twice; and a worker
     * started without a task counts as one until its thread first unlocks it.
     */
    private static long begun(ThreadPoolExecutor pool) {
        return pool.getCompletedTaskCount() + pool.getActiveCount();
    }

    /**
     * Judges the submissions followed during the run.
     *
     * @return the futures no pool will ever complete
     */
    public Report analyze() {
        Report r = new Report();
        List<LostInInvokeAll> lost = judgeInvokeAll();
        synchronized (lock) {
            lostInInvokeAll.addAll(lost);
            lostInInvokeAll.forEach(l -> addInvokeAll(r, l));
        }
        long deadline = System.nanoTime() + SETTLE_NANOS;
        for (List<Submission> submissions : byPool()) {
            judge(r, submissions, deadline);
        }
        return DetectorFailurePolicy.checkedReport(this, r);
    }

    /** {@return the followed submissions, the evicted ones marked, one list per pool} */
    private List<List<Submission>> byPool() {
        List<List<Submission>> pools = new ArrayList<>();
        synchronized (lock) {
            for (Submission s : followed) {
                if ("DiscardOldestPolicy".equals(s.policy)) {
                    s.lookInTheQueue();
                }
                List<Submission> ofThisPool = null;
                for (List<Submission> pool : pools) {
                    if (same(pool.get(0).pool, s.pool)) {
                        ofThisPool = pool;
                    }
                }
                if (ofThisPool == null) {
                    ofThisPool = new ArrayList<>();
                    pools.add(ofThisPool);
                }
                ofThisPool.add(s);
            }
        }
        return pools;
    }

    private static void judge(Report r, List<Submission> submissions, long deadline) {
        ThreadPoolExecutor pool = submissions.get(0).pool;
        List<Submission> lost = undone(submissions);
        while (!lost.isEmpty() && !pool.isTerminated() && System.nanoTime() - deadline < 0) {
            LockSupport.parkNanos(5_000_000L);
            lost = undone(submissions);
        }
        int running = pool.isTerminated() ? 0 : pool.getActiveCount();
        int discarded = lost.size() - running; // each running worker can still complete one of them
        if (discarded <= 0) {
            return;
        }
        int waited = (int) lost.stream().filter(s -> s.waited).count();
        Submission first = lost.get(0);
        boolean someoneWaits = waited > running;
        String message = String.format(
                "%s: %d submitted task%s never ran and never will. The pool was full and its %s dropped %s in "
                        + "silence, leaving the future incomplete%s.",
                first.name, discarded, discarded == 1 ? "" : "s", first.policy, discarded == 1 ? "it" : "them",
                someoneWaits ? "; a thread waited for one, and such a wait ends only by its own timeout"
                        : ", so a get() on it would wait for ever");
        ReportSections.addFinding(r.violations, r.structuredViolations, "DiscardedTaskFuture",
                someoneWaits ? IssueSeverity.HIGH : IssueSeverity.MEDIUM, message,
                Map.of("issue", someoneWaits ? "waitOnDiscardedTask" : "discardedTask", "pool", first.name,
                        "policy", first.policy, "discarded", String.valueOf(discarded)));
    }

    private static void addInvokeAll(Report r, LostInInvokeAll lost) {
        int discarded = lost.discarded();
        ReportSections.addFinding(r.violations, r.structuredViolations, "DiscardedTaskFuture", IssueSeverity.HIGH,
                String.format("ThreadPoolExecutor: %d task%s handed over by invokeAll never ran and never will. The "
                                + "pool was full and its %s dropped %s in silence; invokeAll waits for every task, so "
                                + "it never returned.",
                        discarded, discarded == 1 ? "" : "s", lost.policy(), discarded == 1 ? "it" : "them"),
                Map.of("issue", "waitOnDiscardedTask", "pool", "ThreadPoolExecutor", "policy", lost.policy(),
                        "discarded", String.valueOf(discarded)));
    }

    private static List<Submission> undone(List<Submission> submissions) {
        List<Submission> undone = new ArrayList<>();
        for (Submission s : submissions) {
            if (s.outsideTheQueue && !s.future.isDone()) {
                undone.add(s);
            }
        }
        return undone;
    }

    /** What {@link #analyze()} found. */
    public static final class Report {
        /** Findings as human-readable lines, for the text report. */
        public final List<String> violations = new ArrayList<>();
        /** The same findings as {@link Violation} objects, for machine-readable reports. */
        public final List<Violation> structuredViolations = new ArrayList<>();

        /**
         * {@return whether there are issues}
         */
        public boolean hasIssues() {
            return !violations.isEmpty();
        }

        @Override
        public String toString() {
            return ReportSections.findingsText("FUTURES OF DISCARDED TASKS", violations, REMEDY);
        }
    }
}
