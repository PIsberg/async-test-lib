package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import se.deversity.vibetags.annotations.AITestDriven;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Reports a {@link ThreadPoolExecutor} that keeps tasks waiting at its core size although it was
 * given a larger maximum, because its queue has no bound (#2234).
 *
 * <p>A {@code ThreadPoolExecutor} starts a thread beyond its core size only when the queue refuses a
 * task. An unbounded {@code LinkedBlockingQueue} never refuses one, so in
 * {@code new ThreadPoolExecutor(2, 50, 60, SECONDS, new LinkedBlockingQueue<>())} the 50 is never
 * used: the pool works with two threads, and with one when the core size is 0.
 *
 * <p>The configuration alone draws nothing. The finding is a task seen waiting in the queue while
 * every thread of the pool was busy, the pool stood at its core size, and it had never been larger.
 * The pool itself is asked, right after the submit.
 *
 * <p>Left out: a {@code ScheduledThreadPoolExecutor}, whose maximum is documented to have no effect,
 * any other pool class that overrides {@code execute}, and a queue class of your own, which may
 * refuse a task to make the pool grow, as Tomcat's does.
 *
 * <pre>{@code
 * @AsyncTest(threads = 8, includes = DetectorType.UNREACHABLE_MAX_POOL_SIZE)
 * void ordersAreHandled() {
 *     orders.submit(work);
 *     AsyncTestContext.unreachableMaxPoolSizeDetector().recordTaskSubmitted(orders, "orders");
 * }
 * }</pre>
 *
 * @since 1.17.0
 */
@AIThreadSafe(strategy = AIThreadSafe.Strategy.OTHER, note = "Per-pool state in the weakly keyed ConcurrentHashMap of AbstractInstanceDetector, created only for a pool with a finding; its sizes are final and the longest backlog is an atomic raised with accumulateAndGet.")
@AITestDriven(testLocation = "src/test/java/se/deversity/asynctest/diagnostics/UnreachableMaxPoolSizeDetectorTest.java", framework = {AITestDriven.Framework.JUNIT_5}, coverageGoal = 80)
public final class UnreachableMaxPoolSizeDetector
        extends AbstractInstanceDetector<UnreachableMaxPoolSizeDetector.State> {

    private static final String REMEDY = "if the pool should grow under load, give the queue a bound "
            + "(new ArrayBlockingQueue<>(n)) and decide what happens when both are full; if it should not, set the "
            + "core size to the number of threads you want and allowCoreThreadTimeOut(true) to let idle ones go.";

    /** One pool seen with tasks waiting at its core size. */
    static final class State {
        final String label;
        final int threads;
        final int maximum;
        final String queue;
        final AtomicInteger longestBacklog = new AtomicInteger();

        State(String label, int threads, int maximum, String queue) {
            this.label = label;
            this.threads = threads;
            this.maximum = maximum;
            this.queue = queue;
        }
    }

    /**
     * Looks at {@code pool} right after a task was handed to it.
     *
     * @param pool the pool, tracked by identity; {@code null} is ignored
     * @param name a label for the report, or {@code null}
     */
    public void recordTaskSubmitted(@Nullable ThreadPoolExecutor pool, @Nullable String name) {
        if (pool == null) {
            return;
        }
        int reachable = Math.max(1, pool.getCorePoolSize()); // a core size of 0 still starts one thread
        int maximum = pool.getMaximumPoolSize();
        if (maximum <= reachable || !ThreadPools.worksAsTheJdkDocuments(pool)
                || !ThreadPools.isUnbounded(pool.getQueue())) {
            return;
        }
        int waiting = pool.getQueue().size();
        int threads = pool.getPoolSize();
        if (waiting == 0 || threads < reachable || pool.getActiveCount() < threads
                || pool.getLargestPoolSize() > reachable) {
            return;
        }
        State s = stateFor(pool, name, "pool",
                label -> new State(label, threads, maximum, pool.getQueue().getClass().getSimpleName()));
        s.longestBacklog.accumulateAndGet(waiting, Math::max);
    }

    /**
     * Judges the pools recorded during the run.
     *
     * @return the pools whose maximum size their queue keeps out of reach
     */
    public Report analyze() {
        Report r = new Report();
        for (State s : states()) {
            int backlog = s.longestBacklog.get();
            if (backlog > 0) {
                ReportSections.addFinding(r.violations, r.structuredViolations, "UnreachableMaxPoolSize",
                        IssueSeverity.MEDIUM,
                        String.format("%s: %d task%s waited in the queue while all %d thread%s of the pool %s busy, "
                                        + "and the pool did not grow towards its maximum of %d. A ThreadPoolExecutor "
                                        + "starts a thread beyond its core size only when its queue refuses a task, "
                                        + "and this %s never does.",
                                s.label, backlog, backlog == 1 ? "" : "s", s.threads, s.threads == 1 ? "" : "s",
                                s.threads == 1 ? "was" : "were", s.maximum, s.queue),
                        Map.of("pool", s.label, "threads", s.threads, "maximumPoolSize", s.maximum,
                                "longestBacklog", backlog));
            }
        }
        return DetectorFailurePolicy.checkedReport(this, r);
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
            return ReportSections.findingsText("UNREACHABLE MAXIMUM POOL SIZE", violations, REMEDY);
        }
    }
}
