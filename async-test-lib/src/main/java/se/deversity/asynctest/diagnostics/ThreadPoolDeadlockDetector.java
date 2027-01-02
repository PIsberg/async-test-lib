package se.deversity.asynctest.diagnostics;

import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Detects thread pool deadlock scenarios.
 *
 * <p>Thread pool deadlocks occur when tasks submitted to a pool attempt to submit
 * more tasks to the same pool, and all threads become blocked waiting for the
 * submitted tasks to complete. This is a common mistake with fixed-size thread pools.
 *
 * <p><strong>Common scenario:</strong>
 * <pre>{@code
 * ExecutorService pool = Executors.newFixedThreadPool(2);
 *
 * // Task 1: submits another task and waits for it
 * pool.submit(() -> {
 *     Future<?> f = pool.submit(() -> { }); // Deadlock!
 *     f.get(); // Waits forever - no free threads
 * });
 * }</pre>
 *
 * <p><strong>Usage:</strong>
 * <pre>{@code
 * @AsyncTest(threads = 4, includes = DetectorType.THREAD_POOL_DEADLOCK)
 * void testThreadPool() {
 *     ExecutorService pool = Executors.newFixedThreadPool(4);
 *
 *     AsyncTestContext.threadPoolDeadlockDetector()
 *         .registerPool(pool, "my-pool");
 *
 *     pool.submit(() -> {
 *         // Detector tracks nested submissions
 *         AsyncTestContext.threadPoolDeadlockDetector()
 *             .recordNestedSubmission(pool, "my-pool");
 *     });
 *
 *     ThreadPoolDeadlockReport report = AsyncTestContext
 *         .threadPoolDeadlockDetector().analyze();
 *     if (report.hasDeadlockRisk()) {
 *         // Handle potential deadlock
 *     }
 * }
 * }</pre>
 *
 * <p><strong>Report includes:</strong>
 * <ul>
 *   <li>Pool name and size</li>
 *   <li>Number of nested submissions detected</li>
 *   <li>Stack traces showing where nested submissions occurred</li>
 *   <li>Recommendations to avoid deadlock</li>
 * </ul>
 *
 * @since 1.2.0
 */
public class ThreadPoolDeadlockDetector extends AbstractInstanceDetector<ThreadPoolDeadlockDetector.PoolState> {

    static final class PoolState {
        final String name;
        final int poolSize;
        final AtomicInteger activeTaskCount = new AtomicInteger(0);
        final AtomicInteger nestedSubmissionCount = new AtomicInteger(0);
        /** This pool's share of the detector-wide deadlockRiskCount, so analyze can total what it lists. */
        final AtomicInteger deadlockRisks = new AtomicInteger(0);
        final List<NestedSubmissionEvent> nestedSubmissions = Collections.synchronizedList(new ArrayList<>());

        PoolState(String name, int poolSize) {
            this.name = name;
            this.poolSize = poolSize;
        }
    }

    static class NestedSubmissionEvent {
        final String poolName;
        final StackTraceElement[] stackTrace;
        final int activeTasksAtTime;

        NestedSubmissionEvent(String poolName, int activeTasks) {
            this.poolName = poolName;
            this.activeTasksAtTime = activeTasks;
            this.stackTrace = SiteCapture.stackOf(Thread.currentThread());
        }
    }

    private final AtomicInteger deadlockRiskCount = new AtomicInteger(0);
    private volatile boolean enabled = true;

    /**
     * Register an ExecutorService for deadlock monitoring.
     *
     * @param pool the executor service to monitor
     * @param name a descriptive name for reporting
     */
    public void registerPool(ExecutorService pool, String name) {
        // First registration wins: re-registering a subject must not discard what has
        // been observed about it. An @AsyncTest body runs once per thread, so a consumer
        // registering inside it registers once per worker.
        if (!enabled || pool == null) {
            return;
        }

        stateFor(pool, name, "pool", label -> new PoolState(label, estimatePoolSize(pool)));
    }

    /**
     * Record a nested submission to a registered pool.
     *
     * <p>Call this when a task submits another task to the same pool.
     *
     * @param pool the pool being submitted to
     * @param name the pool name used in registration
     */
    public void recordNestedSubmission(ExecutorService pool, String name) {
        if (!enabled || pool == null) {
            return;
        }

        PoolState state = trackedState(pool);
        if (state != null) {
            int activeTasks = state.activeTaskCount.incrementAndGet();
            state.nestedSubmissionCount.incrementAndGet();

            NestedSubmissionEvent event = new NestedSubmissionEvent(name, activeTasks);
            state.nestedSubmissions.add(event);

            // Check for deadlock risk: active tasks >= pool size
            if (activeTasks >= state.poolSize) {
                state.deadlockRisks.incrementAndGet();
                deadlockRiskCount.incrementAndGet();
            }
        }
    }

    /**
     * Record that a task has completed.
     *
     * @param pool the pool the task was submitted to
     */
    public void recordTaskCompleted(ExecutorService pool) {
        if (!enabled || pool == null) {
            return;
        }

        PoolState state = trackedState(pool);
        if (state != null) {
            state.activeTaskCount.decrementAndGet();
        }
    }

    /**
     * Analyze for thread pool deadlock risks.
     *
     * @return report containing deadlock risk analysis
     */
    public ThreadPoolDeadlockReport analyze() {
        if (!enabled) {
            ThreadPoolDeadlockReport report801 = new ThreadPoolDeadlockReport(Collections.emptyList(), 0);
            report801.fillStructuredViolations();
            return DetectorFailurePolicy.checkedReport(this, report801);
        }

        // The total comes from the pools this pass lists, not from deadlockRiskCount read after the
        // loop: a submission recorded between the two made the report claim an issue it listed no
        // pool for. Risks are read before the nested count, which recordNestedSubmission raises
        // first, so a pool with a risk always makes the list.
        List<PoolDeadlockRisk> risks = new ArrayList<>();
        int totalRisks = 0;
        for (PoolState state : states()) {
            int poolRisks = state.deadlockRisks.get();
            int nested = state.nestedSubmissionCount.get();
            if (nested > 0) {
                totalRisks += poolRisks;
                risks.add(new PoolDeadlockRisk(
                    state.name,
                    state.poolSize,
                    nested,
                    state.activeTaskCount.get(),
                    new ArrayList<>(state.nestedSubmissions)
                ));
            }
        }

        ThreadPoolDeadlockReport report801 = new ThreadPoolDeadlockReport(risks, totalRisks);
        report801.fillStructuredViolations();
        return DetectorFailurePolicy.checkedReport(this, report801);
    }

    /**
     * Check if there are any deadlock risks.
     *
     * @return true if nested submissions were detected
     */
    public boolean hasDeadlockRisk() {
        return enabled && deadlockRiskCount.get() > 0;
    }

    /**
     * Get the number of pools with deadlock risks.
     *
     * @return count of risky pools
     */
    public int getDeadlockRiskCount() {
        return deadlockRiskCount.get();
    }

    /**
     * Enable or disable monitoring.
     *
     * @param enabled true to enable, false to disable
     */
    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    /**
     * Clear all registered pools and events.
     */
    public void clear() {
        clearStates();
        deadlockRiskCount.set(0);
    }

    /**
     * Estimate the pool size using reflection if possible.
     */
    private int estimatePoolSize(ExecutorService pool) {
        if (pool instanceof java.util.concurrent.ThreadPoolExecutor tpe) {
            try {
                return tpe.getCorePoolSize(); // one of the program's own is taken at its word, and may throw (#2367)
            } catch (RuntimeException e) { // NOPMD - a pool that will not say is one of unknown size
                return 1;
            }
        }
        if (pool instanceof java.util.concurrent.ForkJoinPool fjp) {
            return fjp.getParallelism();
        }
        // Executors.newSingleThreadExecutor() and newSingleThreadScheduledExecutor() hand out a
        // delegating wrapper, not a ThreadPoolExecutor, and a size of 1 is the classic
        // self-deadlock shape. A pool of unknown type is assumed to be that size too: the
        // former guess of 4 made every nested submission into such a pool invisible, which is
        // the wrong direction for a detector that prompts a check.
        return 1;
    }

    /**
     * Report of thread pool deadlock analysis.
     */
    public static class ThreadPoolDeadlockReport {
        private final List<PoolDeadlockRisk> risks;
        private final int totalDeadlockRisks;

        ThreadPoolDeadlockReport(List<PoolDeadlockRisk> risks, int totalDeadlockRisks) {
            this.risks = risks;
            this.totalDeadlockRisks = totalDeadlockRisks;
        }

        /**
         * Returns the per-pool deadlock risk entries found during analysis.
         *
         * @return list of pool-specific deadlock risks
         */
        public List<PoolDeadlockRisk> getRisks() {
            return Collections.unmodifiableList(risks);
        }

        /**
         * Returns the aggregate count of deadlock risk scenarios across all registered pools.
         *
         * @return total number of deadlock risk scenarios detected
         */
        public int getTotalDeadlockRisks() {
            return totalDeadlockRisks;
        }

        /**
         * {@return whether this report should surface as a finding}
         *
         * <p>The canonical predicate the report path binds to ({@code DetectorRegistry.ifIssue}, and
         * until 1.13.0 the SPI bridge {@code LegacyDetectorAdapter}). Without it the bridge
         * adapter resolved {@code analyze()}, found no {@code hasIssues()} on the returned report,
         * and emitted an empty violation list on every call — leaving this detector registered,
         * addressable and structurally silent. Pinned by {@code DetectorFiringContractTest}.
         *
         * @since 1.9.2
         */
        public boolean hasIssues() {
            // The registry binds this, so it must apply the detector's own threshold (active tasks
            // reached the pool size) rather than fire on any nested submission into a wide pool.
            return totalDeadlockRisks > 0;
        }

        /**
         * Indicates whether at least one pool exhibited deadlock risk behavior.
         *
         * @return true if any deadlock risks were detected
         */

        public boolean hasDeadlockRisk() {
            return !risks.isEmpty();
        }

        /** The findings as Violations, at the severity this detector states. */
        public final List<Violation> structuredViolations = new ArrayList<>();

        /** Adds a Violation per finding, worded as its text line (#801); called once before the report is returned. */
        void fillStructuredViolations() {
            if (!hasIssues()) {
                return;
            }
            // Stated here, never read back from the text, which holds names and messages of the test (#2259).
            IssueSeverity severity = IssueSeverity.HIGH;
            for (PoolDeadlockRisk risk : risks) {
                structuredViolations.add(new Violation("ThreadPoolDeadlock", severity,
                        risk.poolName + ": " + risk.nestedSubmissionCount
                                + " nested submission(s) into a pool of " + risk.poolSize,
                        List.of(), Map.of(), Instant.now()));
            }
        }

        @Override
        public String toString() {
            if (risks.isEmpty()) {
                return "ThreadPoolDeadlockReport: No deadlock risks detected - thread pool usage appears safe";
            }

            StringBuilder sb = new StringBuilder();
            sb.append(IssueSeverity.HIGH.format())
              .append(": ")
              .append(risks.size())
              .append(" pool(s) with potential deadlock scenarios — tasks that submit more work to the same bounded executor and then wait for it will deadlock when all pool threads are occupied and the queue is full\n");

            for (int i = 0; i < risks.size(); i++) {
                PoolDeadlockRisk risk = risks.get(i);
                sb.append("\n  [").append(i + 1).append("] Pool: ").append(risk.poolName)
                  .append("\n      Pool size: ").append(risk.poolSize)
                  .append("\n      Nested submissions: ").append(risk.nestedSubmissionCount)
                  .append("\n      Peak active tasks: ").append(risk.peakActiveTasks);

                if (risk.peakActiveTasks >= risk.poolSize) {
                    sb.append(" ⚠️  DEADLOCK RISK - active tasks reached pool capacity!");
                }

                // Show up to 3 nested submission stack traces
                List<NestedSubmissionSnapshot> snapshots = risk.getNestedSubmissions();
                for (int j = 0; j < Math.min(3, snapshots.size()); j++) {
                    NestedSubmissionSnapshot snapshot = snapshots.get(j);
                    sb.append("\n      Nested submission #").append(j + 1)
                      .append(" (active tasks: ").append(snapshot.activeTasksAtTime).append("):");
                    for (StackTraceElement frame : SiteCapture.userFrames(snapshot.stackTrace, 3)) {
                        sb.append("\n        at ").append(frame);
                    }
                }
            }

            // Add learning content and auto-fix
            sb.append("\n\n").append("=".repeat(60));
            sb.append("\n").append(LearningContent.getThreadPoolDeadlockExplanation());
            sb.append(AutoFix.getThreadPoolDeadlockFix());
            sb.append("=".repeat(60));

            return sb.toString();
        }
    }

    /**
     * Deadlock risk for a specific pool.
     */
    public static class PoolDeadlockRisk {
        private final String poolName;
        private final int poolSize;
        private final int nestedSubmissionCount;
        private final int peakActiveTasks;
        private final List<NestedSubmissionSnapshot> nestedSubmissions;

        @SuppressWarnings("ExposedPrivateType") // NestedSubmissionEvent is unnameable outside this file regardless;
        // narrowing to `private` breaks japicmp (CLASS_NOW_NOT_EXTENDABLE) for no real API-surface gain
        PoolDeadlockRisk(String poolName, int poolSize, int nestedSubmissionCount,
                         int peakActiveTasks, List<NestedSubmissionEvent> events) {
            this.poolName = poolName;
            this.poolSize = poolSize;
            this.nestedSubmissionCount = nestedSubmissionCount;
            this.peakActiveTasks = peakActiveTasks;
            this.nestedSubmissions = new ArrayList<>();
            for (NestedSubmissionEvent event : events) {
                this.nestedSubmissions.add(new NestedSubmissionSnapshot(
                    event.poolName, event.activeTasksAtTime, event.stackTrace));
            }
        }

        /**
         * Returns the registered name of the executor service.
         *
         * @return pool name
         */
        public String getPoolName() {
            return poolName;
        }

        /**
         * Returns the configured thread-pool size used to evaluate saturation.
         *
         * @return pool size
         */
        public int getPoolSize() {
            return poolSize;
        }

        /**
         * Returns how many times a task submitted new work to the same pool while holding a slot.
         *
         * @return number of nested submissions
         */
        public int getNestedSubmissionCount() {
            return nestedSubmissionCount;
        }

        /**
         * Returns the highest observed number of concurrently active tasks in this pool.
         *
         * @return peak number of active tasks
         */
        public int getPeakActiveTasks() {
            return peakActiveTasks;
        }

        /**
         * Returns snapshots of each nested-submission event recorded for this pool.
         *
         * @return list of nested submission snapshots
         */
        public List<NestedSubmissionSnapshot> getNestedSubmissions() {
            return Collections.unmodifiableList(nestedSubmissions);
        }
    }

    /**
     * Snapshot of a nested submission event.
     */
    public static class NestedSubmissionSnapshot {
        private final String poolName;
        private final int activeTasksAtTime;
        private final StackTraceElement[] stackTrace;

        NestedSubmissionSnapshot(String poolName, int activeTasks, StackTraceElement[] stackTrace) {
            this.poolName = poolName;
            this.activeTasksAtTime = activeTasks;
            this.stackTrace = stackTrace;
        }

        /**
         * Returns the name of the pool in which the nested submission occurred.
         *
         * @return pool name
         */
        public @Nullable String getPoolName() {
            return poolName;
        }

        /**
         * Returns how many tasks were active in the pool at the moment of the nested submission.
         *
         * @return number of active tasks when submission occurred
         */
        public int getActiveTasksAtTime() {
            return activeTasksAtTime;
        }

        /**
         * Returns the call stack captured when the nested submission was recorded.
         *
         * @return stack trace at submission point
         */
        public StackTraceElement[] getStackTrace() {
            return stackTrace.clone();
        }
    }
}
