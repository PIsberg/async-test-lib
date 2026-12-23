package se.deversity.asynctest.diagnostics;

import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Detects misuse of Java 21+ {@code ScopedValue}.
 *
 * <p>{@code ScopedValue} is the preferred alternative to {@code ThreadLocal} for
 * virtual thread workloads. It provides immutable, inheritable, scope-bounded context
 * that works correctly with structured concurrency. Its API is safe by design —
 * a value is only accessible inside a {@code ScopedValue.where(sv, val).run(task)} block.
 *
 * <p><strong>Issues detected:</strong>
 * <ul>
 *   <li><b>Mutation attempt</b> — Attempting to re-bind an already-bound {@code ScopedValue}
 *       via nested {@code where().run()} with conflicting values (not always an error, but often
 *       unintentional in frameworks)</li>
 *   <li><b>Cross-scope leak</b> — A {@code ScopedValue} accessed in a scope where it was not
 *       bound; this throws {@code NoSuchElementException} at runtime if not guarded with
 *       {@code isBound()}</li>
 *   <li><b>Excessive bindings per task</b> — More than a configurable threshold of distinct
 *       ScopedValues bound in a single call chain (design smell)</li>
 *   <li><b>Unbound get() call</b> — {@code get()} called without a prior binding on this
 *       thread / scope, which will throw {@code NoSuchElementException}</li>
 * </ul>
 *
 * <p><strong>Usage:</strong>
 * <pre>{@code
 * private static final ScopedValue<String> USER_ID = ScopedValue.newInstance();
 *
 * @AsyncTest(threads = 10, useVirtualThreads = true, includes = DetectorType.SCOPED_VALUE)
 * void testScopedValueUsage() {
 *     var detector = AsyncTestContext.scopedValueMisuseDetector();
 *     String svName = "USER_ID";
 *
 *     detector.recordBindingEntered(svName, Thread.currentThread());
 *     ScopedValue.where(USER_ID, "user-" + Thread.currentThread().threadId()).run(() -> {
 *         detector.recordGetCalled(svName, Thread.currentThread());
 *         String userId = USER_ID.get(); // safe — we're inside the binding
 *         processRequest(userId);
 *         detector.recordBindingExited(svName, Thread.currentThread());
 *     });
 * }
 * }</pre>
 *
 * @since 0.7.0
 */
public class ScopedValueMisuseDetector implements RoundScoped {

    private static final int HIGH_BINDING_COUNT_THRESHOLD = 8;

    // Per-thread active binding set: threadId → Set<variableName>
    private final Map<Long, Map<String, Integer>> activeBindings = new ConcurrentHashMap<>();

    private final List<String> unboundGetReports  = Collections.synchronizedList(new ArrayList<>());
    private final List<String> rebindReports       = Collections.synchronizedList(new ArrayList<>());
    private final List<String> highBindingWarnings = Collections.synchronizedList(new ArrayList<>());

    private final AtomicInteger totalBindings  = new AtomicInteger(0);
    private final AtomicInteger totalGetCalls  = new AtomicInteger(0);
    private final AtomicInteger unboundGetCount = new AtomicInteger(0);

    /**
     * Ends the round's bindings. A binding whose round threw before it was exited stays recorded,
     * and a pooled platform worker reused in the next round carried it there, where its own
     * binding read as a nested rebind (#1419). The runner calls this once the previous round's
     * workers have finished.
     *
     * @since 1.14.4
     */
    @Override
    public void markInvocationStart() {
        activeBindings.clear();
    }

    /**
     * Record that a {@code ScopedValue.where(sv, val).run()} binding has been entered
     * on the current thread.
     *
     * @param variableName a descriptive name for the ScopedValue (e.g. field name)
     * @param thread       the current thread
     */
    public void recordBindingEntered(String variableName, Thread thread) {
        if (thread == null || variableName == null) return;
        long tid = thread.threadId();
        Map<String, Integer> bound = activeBindings.computeIfAbsent(tid, k -> new ConcurrentHashMap<>());

        // Detect re-binding (nested where().run() with the same variable)
        if (bound.containsKey(variableName)) {
            rebindReports.add(
                "Thread " + thread.getName() + " (id=" + tid + "): "
                + "ScopedValue '" + variableName + "' is being re-bound in a nested scope. "
                + "The inner binding shadows the outer one — ensure this is intentional."
            );
        }

        bound.merge(variableName, 1, Integer::sum);
        int count = bound.size();
        totalBindings.incrementAndGet();

        if (count > HIGH_BINDING_COUNT_THRESHOLD) {
            highBindingWarnings.add(
                "Thread " + thread.getName() + " (id=" + tid + "): "
                + count + " distinct ScopedValues bound simultaneously (threshold="
                + HIGH_BINDING_COUNT_THRESHOLD + "). "
                + "Consider consolidating into a context record."
            );
        }
    }

    /**
     * Record that a binding scope has been exited (the {@code run()} lambda returned).
     *
     * @param variableName a descriptive name for the ScopedValue
     * @param thread       the current thread
     */
    public void recordBindingExited(String variableName, Thread thread) {
        if (thread == null || variableName == null) return;
        long tid = thread.threadId();
        Map<String, Integer> bound = activeBindings.get(tid);
        if (bound != null) {
            // The innermost binding ends; an outer binding of the same name stays active.
            bound.computeIfPresent(variableName, (k, depth) -> depth > 1 ? depth - 1 : null);
        }
    }

    /**
     * Record that {@code ScopedValue.get()} (or {@code isBound()}) was called.
     * If the variable is not currently bound on this thread, an unbound-get issue is recorded.
     *
     * @param variableName a descriptive name for the ScopedValue
     * @param thread       the current thread
     */
    public void recordGetCalled(String variableName, Thread thread) {
        if (thread == null || variableName == null) return;
        totalGetCalls.incrementAndGet();
        long tid = thread.threadId();
        Map<String, Integer> bound = activeBindings.get(tid);
        boolean isBound = bound != null && bound.containsKey(variableName);

        if (!isBound) {
            unboundGetCount.incrementAndGet();
            unboundGetReports.add(
                "Thread " + thread.getName() + " (id=" + tid + "): "
                + "ScopedValue '" + variableName + "' accessed via get() but has no active binding "
                + "on this thread — this will throw NoSuchElementException at runtime."
            );
        }
    }

    /**
     * Analyze all recorded ScopedValue events for misuse patterns.
     *
     * @return a report describing detected issues
     */
    public ScopedValueMisuseReport analyze() {
        ScopedValueMisuseReport report801 = new ScopedValueMisuseReport(
            new ArrayList<>(unboundGetReports),
            new ArrayList<>(rebindReports),
            new ArrayList<>(highBindingWarnings),
            totalBindings.get(),
            totalGetCalls.get(),
            unboundGetCount.get()
        );
        report801.fillStructuredViolations();
        return DetectorFailurePolicy.checkedReport(this, report801);
    }

    /**
     * Report of ScopedValue misuse analysis.
     */
    public static class ScopedValueMisuseReport {
        private final List<String> unboundGetIssues;
        private final List<String> rebindIssues;
        /** The findings as Violations, at the severity this detector states. */
        public final List<Violation> structuredViolations = new ArrayList<>();

        /** Adds a Violation per finding (#801); called once by the detector before it returns the report. */
        void fillStructuredViolations() {
            if (!hasIssues()) {
                return;
            }
            // Stated here, never read back from the text, which holds names and messages of the test (#2259).
            IssueSeverity severity = severity();
                for (String finding : unboundGetIssues) {
                    structuredViolations.add(new Violation("ScopedValue", severity,
                            finding, List.of(), Map.of(), Instant.now()));
                }
                for (String finding : rebindIssues) {
                    structuredViolations.add(new Violation("ScopedValue", severity,
                            finding, List.of(), Map.of(), Instant.now()));
                }
        }

        private final List<String> highBindingWarnings;
        private final int totalBindings;
        private final int totalGetCalls;
        private final int unboundGetCount;

        ScopedValueMisuseReport(
                List<String> unboundGetIssues,
                List<String> rebindIssues,
                List<String> highBindingWarnings,
                int totalBindings,
                int totalGetCalls,
                int unboundGetCount) {
            this.unboundGetIssues = unboundGetIssues;
            this.rebindIssues = rebindIssues;
            this.highBindingWarnings = highBindingWarnings;
            this.totalBindings = totalBindings;
            this.totalGetCalls = totalGetCalls;
            this.unboundGetCount = unboundGetCount;
        }

        /**
         * {@return true if any ScopedValue misuse issues were detected}
         */
        public boolean hasIssues() {
            return !unboundGetIssues.isEmpty() || !rebindIssues.isEmpty();
        }

        /**
         * {@return the unbound get issues}
         */
        public List<String> getUnboundGetIssues()     { return Collections.unmodifiableList(unboundGetIssues); }
        /**
         * {@return the rebind issues}
         */
        public List<String> getRebindIssues()          { return Collections.unmodifiableList(rebindIssues); }
        /**
         * {@return the high binding warnings}
         */
        public List<String> getHighBindingWarnings()   { return Collections.unmodifiableList(highBindingWarnings); }
        /**
         * {@return the total bindings}
         */
        public int          getTotalBindings()          { return totalBindings; }
        /**
         * {@return the total get calls}
         */
        public int          getTotalGetCalls()          { return totalGetCalls; }
        /**
         * {@return the unbound get count}
         */
        public int          getUnboundGetCount()        { return unboundGetCount; }

        /** {@return how bad the worst finding here is}, for its Violations and the report's label alike */
        private IssueSeverity severity() {
            if (!unboundGetIssues.isEmpty()) {
                return IssueSeverity.CRITICAL;
            }
            return rebindIssues.isEmpty() ? IssueSeverity.LOW : IssueSeverity.MEDIUM;
        }

        @Override
        public String toString() {
            if (!hasIssues() && highBindingWarnings.isEmpty()) {
                return "ScopedValueMisuseReport: No ScopedValue misuse detected";
            }

            StringBuilder sb = new StringBuilder();

            if (!unboundGetIssues.isEmpty()) {
                sb.append(severity().format())
                  .append(": ScopedValue get() called without active binding (will throw at runtime)\n");
            } else if (!rebindIssues.isEmpty()) {
                sb.append(severity().format())
                  .append(": ScopedValue re-binding detected\n");
            } else {
                sb.append(severity().format())
                  .append(": ScopedValue usage warnings\n");
            }

            sb.append("  Bindings=").append(totalBindings)
              .append(", Gets=").append(totalGetCalls)
              .append(", UnboundGets=").append(unboundGetCount).append("\n");

            ReportSections.appendSection(sb, "Unbound get() calls (NoSuchElementException risk)", unboundGetIssues);
            ReportSections.appendSection(sb, "Re-binding the same ScopedValue in nested scope", rebindIssues);
            ReportSections.appendSection(sb, "High concurrent binding count (design smell)", highBindingWarnings);

            sb.append("\n\n").append("=".repeat(60));
            sb.append("\n").append(getLearningContent());
            sb.append("=".repeat(60));

            return sb.toString();
        }

        private static String getLearningContent() {
            return """
                📚 LEARNING: ScopedValue (Java 21+)

                ScopedValue is the recommended alternative to ThreadLocal for virtual threads.
                It is immutable, inheritable, and automatically scoped to the duration of a call.

                Correct usage:
                  static final ScopedValue<String> USER = ScopedValue.newInstance();

                  // Bind and run
                  ScopedValue.where(USER, "alice").run(() -> {
                      String u = USER.get(); // ← safe, "alice"
                      ScopedValue.where(USER, "bob").run(() -> {
                          String u2 = USER.get(); // ← "bob" in inner scope, "alice" in outer
                      });
                  });
                  // USER.get() here throws NoSuchElementException — binding is gone

                Common mistakes:
                  ✗ Calling get() outside a where().run() block → NoSuchElementException
                  ✗ Assuming a binding set in one task is visible in an unrelated task
                  ✗ Using ScopedValue like a mutable global (it's immutable per scope)

                When to use ScopedValue vs ThreadLocal:
                  • ScopedValue — structured concurrency, virtual threads, read-only context
                  • ThreadLocal — legacy code, mutable per-thread state, non-virtual threads
                """;
        }
    }
}
