package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import se.deversity.vibetags.annotations.AITestDriven;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Detects request, tenant or trace context that a task reads on its worker thread and finds
 * missing, or holding another request's value, after an unstructured hand-off (#2175).
 *
 * <p>A thread that has a tenant in a {@code ThreadLocal}, a trace id in SLF4J's {@code MDC} or a
 * user in a {@code ScopedValue} and hands work to {@code Executor.execute}, {@code submit} or a
 * {@code CompletableFuture.*Async} does not hand the context with it. On the worker the
 * {@code ThreadLocal} is empty, {@code MDC.get("tenantId")} returns {@code null}, a
 * {@code ScopedValue} is unbound and {@code orElse} quietly picks the default tenant. An
 * {@code InheritableThreadLocal} is worse: a pre-started pool worker inherited the value of the
 * thread that created it, minutes and requests ago. {@code MDC_CONTEXT_LEAK} and the
 * {@code ThreadLocal} detectors look for what a task leaves behind; nothing compared what the
 * submitter had with what the task sees.
 *
 * <p>On the submitting thread, call {@link #recordHandOff(Object, String, Object)} with the task
 * and each context key's current value; inside the task, call {@link #recordRead(Object, String,
 * Object)} with what the task observes for the key. For a {@code ThreadLocal},
 * {@link #recordThreadLocalHandOff} and {@link #recordThreadLocalRead} read it on each side
 * themselves. A read reports {@code contextLost} when the submitter had a value and the task sees
 * none, and {@code contextStale} when it sees a different one ({@code equals}); both are
 * {@code HIGH}, grouped per key. A propagating executor wrapper, or {@code StructuredTaskScope}
 * for a {@code ScopedValue}, restores the value before the task reads it, so the same probes stay
 * silent.
 *
 * <p>With the agent attached ({@code collections=true}) the MDC, {@code InheritableThreadLocal} and
 * {@code ScopedValue} shapes need no recording (#2187): a woven executor hand-off records the
 * submitter's MDC, the inheritable thread-locals it set and the scoped values it bound through a
 * woven {@code where}, and a woven {@code MDC.get}, {@code InheritableThreadLocal.get} or
 * {@code ScopedValue} read inside the task is the read. A key the task writes itself first is no longer judged, and a plain
 * {@code ThreadLocal} is left to the recording API, since a per-thread cache differs per thread by
 * design.
 *
 * <p>It errs toward silence: a key the submitter did not have, and a task that never reads a key,
 * are not reported. The report names keys and threads and never a value, since tenant and user
 * ids are exactly what it would print.
 *
 * <p>Usage inside {@code @AsyncTest(includes = DetectorType.ASYNC_CONTEXT_PROPAGATION_LOSS)}:
 * <pre>{@code
 * var d = AsyncTestContext.asyncContextPropagationLossDetector();
 * Object handOff = new Object();                      // names this one hand-off
 * d.recordHandOff(handOff, "tenantId", MDC.get("tenantId"));
 * executor.execute(() -> {
 *     d.recordRead(handOff, "tenantId", MDC.get("tenantId"));
 *     audit(MDC.get("tenantId"));
 * });
 * }</pre>
 *
 * @since 1.16.0
 */
@AIThreadSafe(strategy = AIThreadSafe.Strategy.OTHER,
    note = "Per-task state in the weakly keyed ConcurrentHashMap of AbstractInstanceDetector, its "
        + "hand-off snapshot and read keys changed under the state's own monitor; findings are "
        + "tallied per key and issue in a ConcurrentHashMap, each tally under its own monitor.")
@AITestDriven(
    framework = {AITestDriven.Framework.JUNIT_5},
    coverageGoal = 80,
    testLocation = "src/test/java/se/deversity/asynctest/diagnostics/AsyncContextPropagationLossDetectorTest.java"
)
public final class AsyncContextPropagationLossDetector
        extends AbstractInstanceDetector<AsyncContextPropagationLossDetector.TaskState> {

    private static final String REMEDY = "Hand the context over with the task: capture it on the "
            + "submitting thread and restore it around the task (a context-propagating executor "
            + "wrapper, MDC.getCopyOfContextMap()/setContextMap, Micrometer context propagation), or "
            + "pass it as an argument. For a ScopedValue, fork inside StructuredTaskScope, which "
            + "inherits the bindings. Never rely on an InheritableThreadLocal in a pooled executor.";

    private static final String LOST = "contextLost";
    private static final String STALE = "contextStale";

    /** One task: the submitter's values at hand-off, and the keys already judged wrong. */
    static final class TaskState {
        final Map<String, Object> handedOff = new HashMap<>();
        final Set<String> reported = new HashSet<>();
    }

    /** Findings for one key and issue; guarded by its own monitor. */
    static final class Tally {
        final String issue;
        final String key;
        int count;
        int tasks;
        @Nullable String last;

        Tally(String issue, String key) {
            this.issue = issue;
            this.key = key;
        }
    }

    private final Map<String, Tally> tallies = new ConcurrentHashMap<>();

    @Override
    TaskState newState(Object instance, String label) {
        return new TaskState();
    }

    /**
     * Records the submitting thread's value for {@code key} as it hands {@code task} off.
     *
     * @param task  the task handed off; {@code null} records nothing
     * @param key   the context key (an MDC key, a ScopedValue's name); {@code null} records nothing
     * @param value the submitter's value; {@code null} means it had none, and the key is not judged
     */
    public void recordHandOff(@Nullable Object task, @Nullable String key, @Nullable Object value) {
        if (task == null || key == null || value == null) {
            return;
        }
        TaskState s = stateFor(task, null);
        synchronized (s) {
            s.handedOff.put(key, value);
        }
    }

    /**
     * Records the submitting thread's value of {@code local} as it hands {@code task} off.
     *
     * @param task  the task handed off; {@code null} records nothing
     * @param key   a name for the context, for the report; {@code null} records nothing
     * @param local the thread local, read on the calling thread; {@code null} records nothing
     */
    public void recordThreadLocalHandOff(@Nullable Object task, @Nullable String key,
                                         @Nullable ThreadLocal<?> local) {
        if (local != null) {
            recordHandOff(task, key, local.get());
        }
    }

    /**
     * Records what the task observed for {@code key} on the thread running it.
     *
     * @param task     the task reading; {@code null}, or one never handed off, records nothing
     * @param key      the context key; {@code null} records nothing
     * @param observed what the task sees; {@code null} means nothing is bound
     */
    public void recordRead(@Nullable Object task, @Nullable String key, @Nullable Object observed) {
        if (task == null || key == null) {
            return;
        }
        TaskState s = trackedState(task);
        if (s == null) {
            return;
        }
        String issue;
        boolean firstForTask;
        synchronized (s) {
            Object expected = s.handedOff.get(key);
            if (expected == null || Objects.equals(expected, observed)) {
                return;
            }
            issue = observed == null ? LOST : STALE;
            firstForTask = s.reported.add(key);
        }
        Tally t = tallies.computeIfAbsent(issue + '|' + key, k -> new Tally(issue, key));
        String last = String.format("a task on thread '%s' read %s and found %s",
                Thread.currentThread().getName(), key,
                LOST.equals(issue) ? "nothing bound" : "another value than its submitter had");
        synchronized (t) {
            t.count++;
            if (firstForTask) {
                t.tasks++;
            }
            t.last = last;
        }
    }

    /**
     * Records what the task observes in {@code local} on the thread running it.
     *
     * @param task  the task reading; {@code null}, or one never handed off, records nothing
     * @param key   the name its hand-off used; {@code null} records nothing
     * @param local the thread local, read on the calling thread; {@code null} records nothing
     */
    public void recordThreadLocalRead(@Nullable Object task, @Nullable String key,
                                      @Nullable ThreadLocal<?> local) {
        if (local != null) {
            recordRead(task, key, local.get());
        }
    }

    /**
     * Analyses what has been recorded and builds the report.
     *
     * @return the findings this detector collected during the run
     */
    public Report analyze() {
        Report r = new Report();
        for (Tally t : tallies.values()) {
            int count;
            int tasks;
            String last;
            synchronized (t) {
                count = t.count;
                tasks = t.tasks;
                last = t.last;
            }
            if (count == 0 || last == null) {
                continue;
            }
            boolean lost = LOST.equals(t.issue);
            String msg = String.format("%s for %s: %d task(s) handed off with a value for it %s on "
                            + "the thread that ran them (%d read(s), last: %s).",
                    lost ? "Context lost" : "Stale context", t.key, tasks,
                    lost ? "found none" : "found another request's value", count, last);
            Map<String, Object> attributes = new LinkedHashMap<>();
            attributes.put("issue", t.issue);
            attributes.put("key", t.key);
            attributes.put("count", count);
            attributes.put("tasks", tasks);
            attributes.put("last", last);
            ReportSections.addFinding(r.violations, r.structuredViolations, "AsyncContextPropagationLoss",
                    IssueSeverity.HIGH, msg, attributes);
        }
        return DetectorFailurePolicy.checkedReport(this, r);
    }

    /** Clears every task and finding. */
    public void reset() {
        clearStates();
        tallies.clear();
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
            return ReportSections.findingsText("ASYNC CONTEXT PROPAGATION LOSS", violations, REMEDY);
        }
    }
}
