package se.deversity.asynctest.diagnostics;

import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.jspecify.annotations.Nullable;

/**
 * Detects an {@link ExecutorService} that the code under test <em>created</em> and then failed to
 * shut down, or shut down without a subsequent {@code awaitTermination()}.
 *
 * <p><strong>Ownership is the whole rule, and you declare it.</strong> This detector reports only
 * executors passed to {@link #recordExecutorCreated}, and that call means "this scope created this
 * executor and is responsible for closing it". {@link #recordTaskSubmitted} on an executor that was
 * never declared is a no-op by design, so a shared static pool, an injected executor owned by the
 * caller, or a framework-managed one draws nothing.
 *
 * <p>That matters because the rule cannot tell the two apart on its own. Not shutting down an
 * executor you were handed is correct, and shutting one down is a bug; nothing in the event stream
 * distinguishes them, so the declaration is the only ownership signal there is. Declaring an
 * executor you did not create makes this detector report correct code.
 *
 * <p><strong>What the agent declares.</strong> With {@code collections=true} the agent weaves the
 * {@code Executors} factory methods and declares an executor a run thread creates through one of
 * them, which is the ownership signal this detector needs and the one place it is known
 * (<a href="https://github.com/PIsberg/async-test-lib/issues/387">#387</a>). An executor handed in
 * from outside the run is never declared, and neither is one built in a static initializer: a
 * static pool is shared by design and lives as long as its class. The woven {@code submit} and
 * {@code execute} count tasks. Analysis runs before the test's {@code @AfterEach} methods, so in a
 * class that declares one the runner holds the "never shut down" verdict
 * ({@link #holdUnclosedUntilTeardown()}) and asks again once they have run
 * ({@link #analyzeAfterTeardown()}): a pool closed in teardown is not reported (#996).
 *
 * <p><strong>Why it stays {@code PROMPT}.</strong> A finding is only as good as the declaration
 * behind it. Where a detector at {@code VERDICT} says the code is wrong, this one says the author
 * said they owned this executor and did not close it, which is worth reading and not worth failing
 * a merge on by itself.
 *
 * <p>Issues detected:
 * <ul>
 *   <li>a declared executor had tasks submitted and {@code shutdown()} was never called, so its
 *       threads outlive the test</li>
 *   <li>a declared executor was shut down without {@code awaitTermination()}, so submitted tasks
 *       may be abandoned or still running when the test finishes</li>
 * </ul>
 *
 * <p>Usage inside {@code @AsyncTest}:
 * <pre>{@code
 * @AsyncTest(threads = 4, includes = DetectorType.EXECUTOR_SHUTDOWN)
 * void testExecutorLifecycle() {
 *     ExecutorService ex = Executors.newFixedThreadPool(2);   // created here, so owned here
 *     AsyncTestContext.executorShutdownDetector().recordExecutorCreated(ex, "my-pool");
 *     ex.submit(() -> doWork());
 *     AsyncTestContext.executorShutdownDetector().recordTaskSubmitted(ex);
 *     // Missing: ex.shutdown() + awaitTermination -> will be detected
 * }
 * }</pre>
 */
public class ExecutorShutdownDetector {

    /** Labels for objects the test gave no name, numbered per kind within this detector (#860). */
    private final UnnamedLabels unnamedLabels = new UnnamedLabels();

    private static class ExecutorState {
        final String name;
        /**
         * The executor itself, held strongly for the life of the run like the rest of the
         * detector's state. Recorded calls say that a shutdown or an await happened, never how it
         * ended, and only the executor can say whether its tasks are still running (#568).
         */
        final ExecutorService executor;
        final AtomicInteger tasksSubmitted = new AtomicInteger(0);
        volatile boolean shutdownCalled = false;
        volatile boolean awaitTerminationCalled = false;
        /** Where the executor was declared created, for the report (#1727); null when not found. */
        final SiteCapture.@Nullable Site createdAt;

        ExecutorState(String name, ExecutorService executor, SiteCapture.@Nullable Site createdAt) {
            this.name = name;
            this.executor = executor;
            this.createdAt = createdAt;
        }
    }

    /**
     * Keyed by identity. A bare {@code System.identityHashCode} key merged two executors whose
     * hashes collided, and with {@code computeIfAbsent} the second one - a fresh pool per body,
     * leaked - inherited the first one's shutdown and went unreported (#564).
     */
    private final Map<ExecutorService, ExecutorState> executors =
            Collections.synchronizedMap(new IdentityHashMap<>());

    /**
     * Declare that this scope created {@code executor} and owns shutting it down.
     *
     * <p>This is the detector's only ownership signal, and everything it reports is gated on it:
     * an executor never passed here is not tracked, and {@link #recordTaskSubmitted} for it does
     * nothing. Pass an executor you were handed rather than created and this detector will report
     * you for not closing something that is not yours to close.
     *
     * @param executor the executor this scope created (null-safe)
     * @param name     a descriptive label for reports; if null the report numbers it, {@code executor@1}
     */
    public void recordExecutorCreated(ExecutorService executor, @Nullable String name) {
        if (executor == null || executors.containsKey(executor)) return;
        String resolved = name != null ? name : unnamedLabels.of(executor, "executor");
        // Read once per executor, before the map, whose own frames would come first (#1727).
        SiteCapture.@Nullable Site createdAt = SiteCapture.capture().orElse(null);
        // computeIfAbsent, not put: re-declaring an executor already tracked would reset
        // tasksSubmitted and shutdownCalled, and analyze() gates on both.
        executors.computeIfAbsent(executor, k -> new ExecutorState(resolved, executor, createdAt));
    }

    /**
     * Record a task submission ({@code submit}, {@code execute}, {@code invokeAll}, etc.).
     *
     * @param executor the executor tasks were submitted to
     */
    public void recordTaskSubmitted(ExecutorService executor) {
        if (executor == null) return;
        ExecutorState state = executors.get(executor);
        if (state != null) state.tasksSubmitted.incrementAndGet();
    }

    /**
     * Record that {@code shutdown()} or {@code shutdownNow()} was called.
     *
     * @param executor               the executor being shut down
     * @param withAwaitTermination   {@code true} if {@code awaitTermination()} is called
     *                               immediately after in the same block (convenience shortcut)
     */
    public void recordShutdownCalled(ExecutorService executor, boolean withAwaitTermination) {
        if (executor == null) return;
        ExecutorState state = executors.get(executor);
        if (state != null) {
            state.shutdownCalled = true;
            if (withAwaitTermination) state.awaitTerminationCalled = true;
        }
    }

    /**
     * Record that {@code awaitTermination()} was called on the executor.
     *
     * @param executor the executor being awaited
     */
    public void recordAwaitTerminationCalled(ExecutorService executor) {
        if (executor == null) return;
        ExecutorState state = executors.get(executor);
        if (state != null) state.awaitTerminationCalled = true;
    }

    /**
     * Executors whose "never shut down" verdict {@link #analyze()} held back, for
     * {@link #analyzeAfterTeardown()}. Filled on the runner's thread; later read and trimmed by the
     * teardown checks, which JUnit runs one after the other, after @AfterEach and after @AfterAll (#2080).
     */
    private final List<ExecutorState> heldUntilTeardown = new ArrayList<>();

    /** Whether {@link #analyze()} holds "never shut down" verdicts until teardown has run. */
    private volatile boolean holdUntilTeardown;

    /**
     * Internal: makes {@link #analyze()} hold back the "never shut down" verdict for
     * {@link #analyzeAfterTeardown()}, because a test class may close the pool in
     * {@code @AfterEach}, which JUnit runs after the test method and so after analysis (#996). The
     * runner calls it only where something will call {@link #analyzeAfterTeardown()}.
     *
     * @since 1.13.2
     */
    public void holdUnclosedUntilTeardown() {
        holdUntilTeardown = true;
    }

    /**
     * Internal: the "never shut down" findings {@link #analyze()} held back, for the executors
     * still not shut down now that the test's {@code @AfterEach} methods have run (#996). A pool
     * teardown shut down is given up to {@value #TEARDOWN_GRACE_MILLIS} ms in all to terminate first,
     * and the pools it reports stay held, so a later call, once the class's {@code @AfterAll}
     * methods have run, asks about those again (#2080).
     *
     * @return report of the executors that teardown did not close either
     * @since 1.13.2
     */
    public ExecutorShutdownReport analyzeAfterTeardown() {
        ExecutorShutdownReport report = new ExecutorShutdownReport();
        // A pool teardown shut down without awaitTermination winds down for a moment; give it the
        // grace the thread detectors give a stopped thread before calling its tasks outliving (#2080).
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TEARDOWN_GRACE_MILLIS);
        for (ExecutorState state : heldUntilTeardown) {
            awaitWindDown(state.executor, deadline);
        }
        // What it reports stays held, so a call after the class's @AfterAll asks again (#2080).
        for (ExecutorState state : List.copyOf(heldUntilTeardown)) {
            Phase phase = phaseOf(state.executor);
            if (phase == Phase.TERMINATED || phase == Phase.UNKNOWN) {
                heldUntilTeardown.remove(state);
            } else if (phase == Phase.OPEN) {
                report.add(report.notShutDown, neverShutDown(state)
                        + ", not in the test's teardown either", state.createdAt);
            } else {
                report.add(report.stillRunning, String.format(
                    "%s: shut down in teardown but still running when it ended — "
                    + "its tasks outlive the test%s",
                    state.name, state.awaitTerminationCalled
                            ? " although awaitTermination() was called, so the wait timed out"
                            : ""), state.createdAt);
            }
        }
        holdUntilTeardown = false;
        report.fillStructuredViolations();
        return DetectorFailurePolicy.checkedReport(this, report);
    }

    /** How long {@link #analyzeAfterTeardown()} waits, in all, for pools teardown shut down to terminate. */
    private static final long TEARDOWN_GRACE_MILLIS = 200;

    private static void awaitWindDown(ExecutorService executor, long deadline) {
        long remaining = deadline - System.nanoTime();
        if (remaining > 0 && phaseOf(executor) == Phase.WINDING_DOWN) {
            try {
                executor.awaitTermination(remaining, TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** How far an executor is, as it says itself. */
    private enum Phase { OPEN, WINDING_DOWN, TERMINATED, UNKNOWN }

    /** {@return how far {@code executor} is, unknown if its own code throws}, which cost every other executor its report (#2367) */
    private static Phase phaseOf(ExecutorService executor) {
        try {
            if (!executor.isShutdown()) {
                return Phase.OPEN;
            }
            return executor.isTerminated() ? Phase.TERMINATED : Phase.WINDING_DOWN;
        } catch (RuntimeException e) { // NOPMD - one that will not say is not judged
            return Phase.UNKNOWN;
        }
    }

    private static String neverShutDown(ExecutorState state) {
        return String.format("%s: %d task(s) submitted but shutdown() never called — threads will leak",
                state.name, state.tasksSubmitted.get());
    }

    /**
     * Analyze registered executors for shutdown issues.
     *
     * @return report describing any issues found
     */
    public ExecutorShutdownReport analyze() {
        ExecutorShutdownReport report = new ExecutorShutdownReport();
        List<ExecutorState> states;
        synchronized (executors) {
            states = new ArrayList<>(executors.values());
        }
        for (ExecutorState state : states) {
            // What the executor did outranks what was recorded about it, in both directions. A
            // pool closed by try-with-resources records no shutdown and is shut down all the same;
            // an awaitTermination that gave up is recorded like one that succeeded and leaves the
            // tasks running. The records still decide for a body that declares calls it does not
            // make, which is how the recording API has always been usable (#568).
            Phase phase = phaseOf(state.executor);
            if (phase == Phase.UNKNOWN) {
                continue;
            }
            if (phase == Phase.WINDING_DOWN) {
                report.add(report.stillRunning, String.format(
                    "%s: shut down but still running when the test ended — "
                    + "its tasks outlive the test%s",
                    state.name, state.awaitTerminationCalled
                            ? " although awaitTermination() was called, so the wait timed out"
                            : ""), state.createdAt);
            } else if (state.tasksSubmitted.get() > 0 && !state.shutdownCalled && phase == Phase.OPEN) {
                if (holdUntilTeardown) {
                    heldUntilTeardown.add(state);
                } else {
                    report.add(report.notShutDown, neverShutDown(state), state.createdAt);
                }
            } else if (state.shutdownCalled && !state.awaitTerminationCalled && phase == Phase.OPEN) {
                report.add(report.noAwaitTermination, String.format(
                    "%s: shutdown() called but awaitTermination() never called — "
                    + "in-flight tasks may be abandoned when the test ends",
                    state.name), state.createdAt);
            }
        }
        report.fillStructuredViolations();
        return DetectorFailurePolicy.checkedReport(this, report);
    }

    /** Report produced by {@link #analyze()}. */
    public static class ExecutorShutdownReport {
        final List<String> notShutDown       = new ArrayList<>();
        /** The findings as Violations, at the severity this detector states. */
        public final List<Violation> structuredViolations = new ArrayList<>();

        final List<String> noAwaitTermination = new ArrayList<>();
        final List<String> stillRunning       = new ArrayList<>();
        /**
         * Where each finding's executor was created, by the finding's text object (#1727). By
         * identity, so two executors with the same name and counts keep their own places.
         */
        // Declared as IdentityHashMap so no reader takes it for an equals map (Error Prone IdentityHashMapUsage).
        @SuppressWarnings("PMD.LooseCoupling")
        private final IdentityHashMap<String, SiteCapture.Site> createdAt = new IdentityHashMap<>();

        /** Adds {@code finding} to {@code kind}, and remembers where its executor was created. */
        void add(List<String> kind, String finding, SiteCapture.@Nullable Site created) {
            kind.add(finding);
            if (created != null) {
                createdAt.put(finding, created);
            }
        }

        private List<SiteCapture.Site> sitesOf(String finding) {
            SiteCapture.Site site = createdAt.get(finding);
            return site == null ? List.of() : List.of(site);
        }

        private void print(StringBuilder sb, List<String> kind) {
            for (String issue : kind) {
                sb.append("  - ").append(issue).append('\n');
                SiteCapture.Site site = createdAt.get(issue);
                if (site != null) {
                    sb.append("    ").append(SiteCapture.REPORT_LINE).append("created ")
                            .append(site.render()).append('\n');
                }
            }
        }

        /** Adds a Violation per finding, at the severity the text resolves to (#801). */
        void fillStructuredViolations() {
            if (!hasIssues()) {
                return;
            }
            // Stated here, never read back from the text, which holds names and messages of the test (#2259).
            IssueSeverity severity = IssueSeverity.MEDIUM;
            for (List<String> findings : List.of(notShutDown, noAwaitTermination, stillRunning)) {
                for (String finding : findings) {
                    structuredViolations.add(new Violation("ExecutorShutdown", severity,
                            finding, sitesOf(finding), Map.of(), Instant.now()));
                }
            }
        }

        /**
         * {@return whether there are issues}
         */
        public boolean hasIssues() {
            return !notShutDown.isEmpty() || !noAwaitTermination.isEmpty() || !stillRunning.isEmpty();
        }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder("EXECUTOR SHUTDOWN ISSUES DETECTED:\n");
            print(sb, stillRunning);
            print(sb, notShutDown);
            print(sb, noAwaitTermination);
            sb.append("""
  Why: An executor that is never shut down keeps its worker threads alive indefinitely. Those threads
       are non-daemon by default, so they prevent JVM exit and consume OS thread resources. Without
       awaitTermination(), in-flight tasks may be interrupted mid-execution when the test ends, causing
       partial writes, corrupted state, or misleading test failures.
  Fix:
    - Always call shutdown() then awaitTermination(timeout, unit) in a finally block
    - Java 19+: ExecutorService implements AutoCloseable — use try-with-resources for automatic shutdown
    - Use shutdownNow() only when you need to cancel in-flight tasks; handle the returned pending-task list\
""");
            return sb.toString();
        }
    }
}
