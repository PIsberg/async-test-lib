package se.deversity.asynctest.diagnostics;

import org.apiguardian.api.API;
import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import se.deversity.vibetags.annotations.AITestDriven;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadPoolExecutor;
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
@AIThreadSafe(strategy = AIThreadSafe.Strategy.SYNCHRONIZED, note = "The followed submissions are one list guarded by one monitor, so a submission is compared with exactly the ones recorded before it; whether any is followed is a volatile flag read without it, and each submission's flags are volatile and only ever set.")
@AITestDriven(testLocation = "src/test/java/se/deversity/asynctest/diagnostics/DiscardedTaskFutureDetectorTest.java", framework = {AITestDriven.Framework.JUNIT_5}, coverageGoal = 80)
public final class DiscardedTaskFutureDetector {

    /** The most submissions followed at once; one that completed is let go at the next record. */
    private static final int MAX_FOLLOWED = 1_024;

    /** How long {@link #analyze()} gives a worker that has taken a task to start or finish it. */
    private static final long SETTLE_NANOS = 500_000_000L;

    private static final String REMEDY = "let the pool say no: the default AbortPolicy throws, and CallerRunsPolicy "
            + "runs the task on the submitting thread. To shed load on purpose, use a handler that cancels the "
            + "dropped future, or execute() with no future to wait for.";

    /** Whether a pool class runs a command through the JDK's own {@code execute}. */
    private static final ClassValue<Boolean> JDK_EXECUTE = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                return type.getMethod("execute", Runnable.class).getDeclaringClass() == ThreadPoolExecutor.class;
            } catch (NoSuchMethodException e) {
                return false;
            }
        }
    };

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
        String policy = silentPolicy(pool.getRejectedExecutionHandler());
        if (policy == null || !JDK_EXECUTE.get(pool.getClass()) || !canFill(pool.getQueue())) {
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

    /** {@return whether {@code queue} is the JDK's, so asking it runs no user code, and has a bound to reach} */
    private static boolean canFill(BlockingQueue<Runnable> queue) {
        return queue.getClass().getName().startsWith("java.util.concurrent.")
                && queue.remainingCapacity() <= Integer.MAX_VALUE / 2;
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
     * Judges the submissions followed during the run.
     *
     * @return the futures no pool will ever complete
     */
    public Report analyze() {
        Report r = new Report();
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
