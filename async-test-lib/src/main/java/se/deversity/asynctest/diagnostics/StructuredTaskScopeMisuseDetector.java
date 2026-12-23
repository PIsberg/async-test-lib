package se.deversity.asynctest.diagnostics;

import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import org.jspecify.annotations.Nullable;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Detects misuse of the {@code StructuredTaskScope} API (JEP 505/525 —
 * Structured Concurrency; fifth preview in JDK 25, sixth preview in JDK 26).
 *
 * <p>The JDK 26 sixth preview adds {@code Joiner.onTimeout()} (fires when
 * {@code join()} hits its configured deadline; throws {@code TimeoutException}
 * by default but can be overridden to return a fallback), renames
 * {@code anySuccessfulResultOrThrow()} to {@code anySuccessfulOrThrow()}, and
 * switches {@code allSuccessfulOrThrow()}/{@code allUntil(...)} from streams to
 * lists.
 *
 * <p>The JDK 25+ API reshapes structured concurrency around a single factory and
 * a pluggable {@code Joiner}:
 * <pre>{@code
 * try (var scope = StructuredTaskScope.open(Joiner.<String>allSuccessfulOrThrow())) {
 *     Subtask<String> a = scope.fork(() -> fetchA());
 *     Subtask<String> b = scope.fork(() -> fetchB());
 *     scope.join();                 // wait for the policy to be satisfied
 *     return combine(a.get(), b.get());
 * }
 * }</pre>
 *
 * <p>The structure enforces a strict lifecycle. Breaking it does not merely
 * produce a bad result — it throws, leaks subtasks, or silently returns a value
 * read from an incomplete subtask. This detector models the lifecycle as a small
 * state machine per scope and flags the transitions that the runtime rejects:
 *
 * <p><strong>Issues detected:</strong>
 * <ul>
 *   <li><b>Fork after join</b> — {@code fork(...)} called after {@code join()} on
 *       the same scope. The runtime throws {@code IllegalStateException}; the scope
 *       is no longer accepting work.</li>
 *   <li><b>Result before join</b> — {@code Subtask.get()} called before {@code join()}
 *       completes, or while the subtask state is not {@code SUCCESS}. Throws
 *       {@code IllegalStateException} and, if it didn't, would read an
 *       unpublished / partial result.</li>
 *   <li><b>Owner-confinement violation</b> — {@code fork()} / {@code join()} invoked
 *       from a thread other than the one that opened the scope. The runtime throws
 *       {@code WrongThreadException} (or {@code StructureViolationException}); a scope
 *       is confined to its owning thread.</li>
 *   <li><b>Missing join</b> — the scope is closed without {@code join()} having been
 *       called after at least one {@code fork()}. Closing cancels the still-running
 *       subtasks; their work (and any side effects) is abandoned.</li>
 *   <li><b>Result read after timeout</b> (JDK 26) — {@code Subtask.get()} after
 *       {@code join()} timed out. The subtask was cancelled and is not in
 *       {@code SUCCESS} state; {@code get()} throws. An {@code onTimeout()}
 *       fallback must not read per-subtask results.</li>
 *   <li><b>Timeout swallowed</b> (JDK 26, warning) — a custom
 *       {@code Joiner.onTimeout()} returned a fallback while forked subtasks were
 *       cancelled mid-flight; their side effects may be half-applied.</li>
 * </ul>
 *
 * <p><strong>Usage:</strong>
 * <pre>{@code
 * @AsyncTest(threads = 8, useVirtualThreads = true,
 *            includes = DetectorType.STRUCTURED_TASK_SCOPE_MISUSE)
 * void testStructuredFanOut() {
 *     var detector = AsyncTestContext.structuredTaskScopeMisuseDetector();
 *     String scopeId = "fanout";
 *     Thread owner = Thread.currentThread();
 *
 *     detector.recordScopeOpened(scopeId, owner);
 *     detector.recordFork(scopeId, "a", owner);
 *     detector.recordJoin(scopeId, owner);
 *     detector.recordResultRead(scopeId, "a", owner);
 *     detector.recordScopeClosed(scopeId, owner);
 * }
 * }</pre>
 *
 * <p><strong>Scope ids.</strong> A constant id is safe while every scope stays on the thread that
 * opened it: each thread that opens a scope under an id owns a scope of its own there, so the
 * eight workers above do not collide. When a scope is handed to another thread, give each open
 * its own id (for example {@code "fanout-" + Thread.currentThread().threadId()}). Under a shared
 * id a call resolves to the caller's own scope first, so a scope handed to a thread that opened
 * one under the same id is read as that thread's own and the off-owner use is not reported; and
 * with several other owners an off-owner call is attributed to any one of them, so a
 * {@code join()} marks that arbitrary scope joined (#943).
 *
 * @since 1.7.0
 */
public class StructuredTaskScopeMisuseDetector {

    private static final class ScopeState {
        final long ownerThreadId;
        final String ownerThreadName;
        volatile boolean joined = false;
        volatile boolean timedOut = false;
        volatile boolean closed = false;
        final AtomicInteger forkCount = new AtomicInteger(0);

        ScopeState(long ownerThreadId, String ownerThreadName) {
            this.ownerThreadId = ownerThreadId;
            this.ownerThreadName = ownerThreadName;
        }
    }

    // Per-scope lifecycle state, keyed by the caller-supplied scope id and then by the owner's
    // thread id. An @AsyncTest body runs on every worker at once, so a constant id (the class
    // javadoc's own "fanout") names one scope per worker; keyed by id alone, the second open
    // replaced the first and every worker's correct fork and join read as a CRITICAL violation.
    private final Map<String, Map<Long, ScopeState>> scopes = new ConcurrentHashMap<>();

    private final List<String> forkAfterJoinReports   = Collections.synchronizedList(new ArrayList<>());
    private final List<String> resultBeforeJoinReports = Collections.synchronizedList(new ArrayList<>());
    private final List<String> confinementReports      = Collections.synchronizedList(new ArrayList<>());
    private final List<String> missingJoinReports      = Collections.synchronizedList(new ArrayList<>());
    private final List<String> resultAfterTimeoutReports = Collections.synchronizedList(new ArrayList<>());
    private final List<String> timeoutSwallowedWarnings  = Collections.synchronizedList(new ArrayList<>());

    private final AtomicInteger totalForks = new AtomicInteger(0);
    private final AtomicInteger totalScopes = new AtomicInteger(0);

    /**
     * Record that a {@code StructuredTaskScope.open(...)} returned a new scope,
     * confined to the opening (owner) thread.
     *
     * @param scopeId correlates the calls belonging to one scope across its lifecycle; each
     *                thread that opens a scope under the same id owns a scope of its own, so a
     *                constant id in an {@code @AsyncTest} body is safe while each scope stays on
     *                its opening thread; a scope handed to another thread needs an id of its
     *                own (see the class javadoc)
     * @param owner the thread currently holding it
     */
    public void recordScopeOpened(String scopeId, Thread owner) {
        if (scopeId == null || owner == null) return;
        totalScopes.incrementAndGet();
        scopes.computeIfAbsent(scopeId, k -> new ConcurrentHashMap<>())
              .put(owner.threadId(), new ScopeState(owner.threadId(), owner.getName()));
    }

    /**
     * The scope {@code thread} acts on: its own scope under {@code scopeId} when it opened one,
     * else one opened by another thread, which makes the call off-owner.
     */
    private @Nullable ScopeState scope(String scopeId, Thread thread) {
        Map<Long, ScopeState> owners = scopes.get(scopeId);
        if (owners == null) return null;
        ScopeState own = owners.get(thread.threadId());
        if (own != null) return own;
        // An open scope is the one another thread can reach; an earlier round's, joined and
        // closed, made its fork read as fork-after-join (#1419).
        return owners.values().stream().filter(s -> !s.closed).findFirst()
                .orElseGet(() -> owners.values().stream().findFirst().orElse(null));
    }

    /**
     * Record a {@code scope.fork(task)} call. Flags fork-after-join and
     * owner-confinement violations.
     *
     * @param scopeId correlates the calls belonging to one scope across its lifecycle
     * @param subtaskId correlates the calls belonging to one subtask
     * @param thread the thread performing the operation
     */
    public void recordFork(String scopeId, String subtaskId, Thread thread) {
        if (scopeId == null || subtaskId == null || thread == null) return;
        totalForks.incrementAndGet();
        ScopeState s = scope(scopeId, thread);
        if (s == null) return;

        if (thread.threadId() != s.ownerThreadId) {
            confinementReports.add(
                "Thread " + thread.getName() + " (id=" + thread.threadId() + "): "
                + "fork() on scope '" + scopeId + "' from a non-owner thread (owner='"
                + s.ownerThreadName + "', id=" + s.ownerThreadId + "). A StructuredTaskScope "
                + "is confined to its owner; this throws WrongThreadException."
            );
        }
        if (s.joined) {
            forkAfterJoinReports.add(
                "Thread " + thread.getName() + " (id=" + thread.threadId() + "): "
                + "fork() of subtask '" + subtaskId + "' on scope '" + scopeId + "' after join() "
                + "had already returned. The scope no longer accepts work; this throws "
                + "IllegalStateException."
            );
        }
        s.forkCount.incrementAndGet();
    }

    /**
     * Record a {@code scope.join()} call. Flags owner-confinement violations and
     * marks the scope as joined.
     *
     * @param scopeId correlates the calls belonging to one scope across its lifecycle
     * @param thread the thread performing the operation
     */
    public void recordJoin(String scopeId, Thread thread) {
        if (scopeId == null || thread == null) return;
        ScopeState s = scope(scopeId, thread);
        if (s == null) return;

        if (thread.threadId() != s.ownerThreadId) {
            confinementReports.add(
                "Thread " + thread.getName() + " (id=" + thread.threadId() + "): "
                + "join() on scope '" + scopeId + "' from a non-owner thread (owner='"
                + s.ownerThreadName + "', id=" + s.ownerThreadId + "). join() must be called "
                + "by the owning thread; this throws WrongThreadException."
            );
        }
        s.joined = true;
    }

    /**
     * Record a {@code Subtask.get()} call. Flags reads that happen before the
     * scope has been joined, and reads that happen after {@code join()} timed out
     * (the subtask state is not {@code SUCCESS}, so {@code get()} throws).
     *
     * @param scopeId correlates the calls belonging to one scope across its lifecycle
     * @param subtaskId correlates the calls belonging to one subtask
     * @param thread the thread performing the operation
     */
    public void recordResultRead(String scopeId, String subtaskId, Thread thread) {
        if (scopeId == null || subtaskId == null || thread == null) return;
        ScopeState s = scope(scopeId, thread);
        if (s == null) return;

        if (s.timedOut) {
            resultAfterTimeoutReports.add(
                "Thread " + thread.getName() + " (id=" + thread.threadId() + "): "
                + "Subtask.get() for '" + subtaskId + "' on scope '" + scopeId + "' after join() "
                + "timed out. The subtask was cancelled by the timeout and is not in SUCCESS "
                + "state — get() throws IllegalStateException; an onTimeout() fallback must not "
                + "read per-subtask results."
            );
        } else if (!s.joined) {
            resultBeforeJoinReports.add(
                "Thread " + thread.getName() + " (id=" + thread.threadId() + "): "
                + "Subtask.get() for '" + subtaskId + "' on scope '" + scopeId + "' before join() "
                + "completed. The subtask may not have finished; this throws IllegalStateException "
                + "rather than returning a partial result."
            );
        }
    }

    /**
     * Record that {@code scope.join()} hit its configured deadline (JDK 26 sixth
     * preview: the {@code Joiner.onTimeout()} hook fires; the default
     * implementation throws {@code TimeoutException}). Still-running subtasks are
     * cancelled. Marks the scope as no longer accepting result reads.
     *
     * @since 1.7.0
     *
     * @param scopeId correlates the calls belonging to one scope across its lifecycle
     * @param thread the thread performing the operation
     */
    public void recordJoinTimeout(String scopeId, Thread thread) {
        if (scopeId == null || thread == null) return;
        ScopeState s = scope(scopeId, thread);
        if (s == null) return;

        if (thread.threadId() != s.ownerThreadId) {
            confinementReports.add(
                "Thread " + thread.getName() + " (id=" + thread.threadId() + "): "
                + "join() timeout observed on scope '" + scopeId + "' from a non-owner thread "
                + "(owner='" + s.ownerThreadName + "', id=" + s.ownerThreadId + "). join() must "
                + "be called by the owning thread; this throws WrongThreadException."
            );
        }
        s.timedOut = true;
        s.joined = true;   // join() returned (exceptionally) — the scope accepts no more work
    }

    /**
     * Record that a custom {@code Joiner.onTimeout()} override returned a fallback
     * result instead of throwing (JDK 26 sixth preview). Legitimate, but recorded
     * as a warning when subtasks were cancelled mid-flight: their side effects may
     * be half-applied, and the fallback must not depend on their state.
     *
     * @since 1.7.0
     *
     * @param scopeId correlates the calls belonging to one scope across its lifecycle
     * @param thread the thread performing the operation
     */
    public void recordTimeoutSwallowed(String scopeId, Thread thread) {
        if (scopeId == null || thread == null) return;
        ScopeState s = scope(scopeId, thread);
        if (s == null) return;

        s.timedOut = true;
        s.joined = true;
        int pending = s.forkCount.get();
        if (pending > 0) {
            timeoutSwallowedWarnings.add(
                "Scope '" + scopeId + "' (owner='" + s.ownerThreadName + "'): a custom "
                + "Joiner.onTimeout() returned a fallback result while " + pending
                + " forked subtask(s) were cancelled mid-flight. Their side effects may be "
                + "half-applied — make sure the fallback does not depend on subtask state, "
                + "and that cancelled subtasks are idempotent."
            );
        }
    }

    /**
     * Record that the scope was closed (the try-with-resources block ended).
     * Flags a scope that forked subtasks but was never joined.
     *
     * @param scopeId correlates the calls belonging to one scope across its lifecycle
     * @param thread the thread performing the operation
     */
    public void recordScopeClosed(String scopeId, Thread thread) {
        if (scopeId == null || thread == null) return;
        ScopeState s = scope(scopeId, thread);
        if (s == null) return;
        s.closed = true;

        if (s.forkCount.get() > 0 && !s.joined) {
            missingJoinReports.add(
                "Scope '" + scopeId + "' (owner='" + s.ownerThreadName + "') was closed after "
                + s.forkCount.get() + " fork(s) without ever calling join(). Closing cancels the "
                + "still-running subtasks and discards their work — call join() before leaving the "
                + "try-with-resources block."
            );
        }
    }

    /**
     * Analyze all recorded StructuredTaskScope events for misuse patterns.
     *
     * @return a report describing detected issues
     */
    public StructuredTaskScopeMisuseReport analyze() {
        StructuredTaskScopeMisuseReport report801 = new StructuredTaskScopeMisuseReport(
            new ArrayList<>(forkAfterJoinReports),
            new ArrayList<>(resultBeforeJoinReports),
            new ArrayList<>(confinementReports),
            new ArrayList<>(missingJoinReports),
            new ArrayList<>(resultAfterTimeoutReports),
            new ArrayList<>(timeoutSwallowedWarnings),
            totalScopes.get(),
            totalForks.get()
        );
        report801.fillStructuredViolations();
        return DetectorFailurePolicy.checkedReport(this, report801);
    }

    /**
     * Report of StructuredTaskScope misuse analysis.
     */
    public static class StructuredTaskScopeMisuseReport {
        private final List<String> forkAfterJoinIssues;
        private final List<String> resultBeforeJoinIssues;
        private final List<String> confinementIssues;
        private final List<String> missingJoinIssues;
        private final List<String> resultAfterTimeoutIssues;
        /** The findings as Violations, at the severity this detector states. */
        public final List<Violation> structuredViolations = new ArrayList<>();

        /** Adds a Violation per finding (#801); called once by the detector before it returns the report. */
        void fillStructuredViolations() {
            if (!hasIssues()) {
                return;
            }
            // Stated here, never read back from the text, which holds names and messages of the test (#2259).
            IssueSeverity severity = severity();
                for (String finding : forkAfterJoinIssues) {
                    structuredViolations.add(new Violation("StructuredTaskScopeMisuse", severity,
                            finding, List.of(), Map.of(), Instant.now()));
                }
                for (String finding : resultBeforeJoinIssues) {
                    structuredViolations.add(new Violation("StructuredTaskScopeMisuse", severity,
                            finding, List.of(), Map.of(), Instant.now()));
                }
                for (String finding : confinementIssues) {
                    structuredViolations.add(new Violation("StructuredTaskScopeMisuse", severity,
                            finding, List.of(), Map.of(), Instant.now()));
                }
                for (String finding : missingJoinIssues) {
                    structuredViolations.add(new Violation("StructuredTaskScopeMisuse", severity,
                            finding, List.of(), Map.of(), Instant.now()));
                }
                for (String finding : resultAfterTimeoutIssues) {
                    structuredViolations.add(new Violation("StructuredTaskScopeMisuse", severity,
                            finding, List.of(), Map.of(), Instant.now()));
                }
        }

        private final List<String> timeoutSwallowedWarnings;
        private final int totalScopes;
        private final int totalForks;

        StructuredTaskScopeMisuseReport(
                List<String> forkAfterJoinIssues,
                List<String> resultBeforeJoinIssues,
                List<String> confinementIssues,
                List<String> missingJoinIssues,
                List<String> resultAfterTimeoutIssues,
                List<String> timeoutSwallowedWarnings,
                int totalScopes,
                int totalForks) {
            this.forkAfterJoinIssues = forkAfterJoinIssues;
            this.resultBeforeJoinIssues = resultBeforeJoinIssues;
            this.confinementIssues = confinementIssues;
            this.missingJoinIssues = missingJoinIssues;
            this.resultAfterTimeoutIssues = resultAfterTimeoutIssues;
            this.timeoutSwallowedWarnings = timeoutSwallowedWarnings;
            this.totalScopes = totalScopes;
            this.totalForks = totalForks;
        }

        /**
         * {@return true if any StructuredTaskScope misuse was detected}
         */
        public boolean hasIssues() {
            return !forkAfterJoinIssues.isEmpty()
                || !resultBeforeJoinIssues.isEmpty()
                || !confinementIssues.isEmpty()
                || !missingJoinIssues.isEmpty()
                || !resultAfterTimeoutIssues.isEmpty();
        }

        /**
         * {@return the fork after join issues}
         */
        public List<String> getForkAfterJoinIssues()      { return Collections.unmodifiableList(forkAfterJoinIssues); }
        /**
         * {@return the result before join issues}
         */
        public List<String> getResultBeforeJoinIssues()   { return Collections.unmodifiableList(resultBeforeJoinIssues); }
        /**
         * {@return the confinement issues}
         */
        public List<String> getConfinementIssues()        { return Collections.unmodifiableList(confinementIssues); }
        /**
         * {@return the missing join issues}
         */
        public List<String> getMissingJoinIssues()        { return Collections.unmodifiableList(missingJoinIssues); }
        /**
         * Get result after timeout issues.
         *
         * @since 1.7.0
         *
         * @return the recorded cases where a subtask result was read after the scope timed out
         */
        public List<String> getResultAfterTimeoutIssues() { return Collections.unmodifiableList(resultAfterTimeoutIssues); }
        /**
         * Get timeout swallowed warnings.
         *
         * @since 1.7.0
         *
         * @return the recorded cases where a scope timeout was caught and discarded
         */
        public List<String> getTimeoutSwallowedWarnings() { return Collections.unmodifiableList(timeoutSwallowedWarnings); }
        /**
         * {@return the total scopes}
         */
        public int          getTotalScopes()              { return totalScopes; }
        /**
         * {@return the total forks}
         */
        public int          getTotalForks()               { return totalForks; }

        /** {@return how bad the worst finding here is}, for its Violations and the report's label alike */
        private IssueSeverity severity() {
            if (!confinementIssues.isEmpty() || !forkAfterJoinIssues.isEmpty()
                    || !resultBeforeJoinIssues.isEmpty() || !resultAfterTimeoutIssues.isEmpty()) {
                return IssueSeverity.CRITICAL;
            }
            return missingJoinIssues.isEmpty() ? IssueSeverity.LOW : IssueSeverity.HIGH;
        }

        @Override
        public String toString() {
            if (!hasIssues() && timeoutSwallowedWarnings.isEmpty()) {
                return "StructuredTaskScopeMisuseReport: No StructuredTaskScope misuse detected";
            }

            StringBuilder sb = new StringBuilder();

            if (!confinementIssues.isEmpty()
                || !forkAfterJoinIssues.isEmpty()
                || !resultBeforeJoinIssues.isEmpty()
                || !resultAfterTimeoutIssues.isEmpty()) {
                sb.append(severity().format())
                  .append(": StructuredTaskScope lifecycle violated (will throw at runtime)\n");
            } else if (!missingJoinIssues.isEmpty()) {
                sb.append(severity().format())
                  .append(": StructuredTaskScope subtasks abandoned (missing join)\n");
            } else {
                sb.append(severity().format())
                  .append(": StructuredTaskScope timeout-handling warnings\n");
            }

            sb.append("  Scopes=").append(totalScopes)
              .append(", Forks=").append(totalForks).append("\n");

            ReportSections.appendSection(sb, "Fork after join (IllegalStateException)", forkAfterJoinIssues);
            ReportSections.appendSection(sb, "Subtask.get() before join (IllegalStateException)", resultBeforeJoinIssues);
            ReportSections.appendSection(sb, "Owner-confinement violation (WrongThreadException)", confinementIssues);
            ReportSections.appendSection(sb, "Scope closed without join (subtasks cancelled)", missingJoinIssues);
            ReportSections.appendSection(sb, "Subtask.get() after join timeout (subtask cancelled, not SUCCESS)", resultAfterTimeoutIssues);
            ReportSections.appendSection(sb, "onTimeout() fallback with cancelled subtasks (side effects half-applied)", timeoutSwallowedWarnings);

            sb.append("\n\n").append("=".repeat(60));
            sb.append("\n").append(getLearningContent());
            sb.append("=".repeat(60));

            return sb.toString();
        }

        private static String getLearningContent() {
            return """
                📚 LEARNING: StructuredTaskScope (Java 25/26, JEP 505/525)

                Structured concurrency ties the lifetime of concurrent subtasks to a
                lexical scope, so a fan-out cannot outlive the method that started it.

                Correct usage:
                  try (var scope = StructuredTaskScope.open(Joiner.<T>allSuccessfulOrThrow())) {
                      Subtask<T> a = scope.fork(() -> taskA());
                      Subtask<T> b = scope.fork(() -> taskB());
                      scope.join();              // ← wait first
                      return combine(a.get(), b.get());  // ← then read results
                  }

                Lifecycle rules (all enforced by the runtime):
                  ✗ fork() after join()        → IllegalStateException
                  ✗ Subtask.get() before join() → IllegalStateException (partial result)
                  ✗ fork()/join() off-owner    → WrongThreadException (scope is confined)
                  ✗ close() without join()     → running subtasks are cancelled, work lost
                  ✗ Subtask.get() after a join timeout → subtask cancelled, get() throws

                Timeouts (JDK 26 sixth preview):
                  join() with a deadline fires Joiner.onTimeout() — TimeoutException by
                  default. An override may return a fallback, but cancelled subtasks'
                  side effects may be half-applied and their results are unreadable.

                Order is always: open → fork* → join → get* → close (try-with-resources).
                """;
        }
    }
}
