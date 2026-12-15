package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import se.deversity.vibetags.annotations.AITestDriven;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;

/**
 * Detects a task that writes shared state after the deadline its caller waited on has passed
 * (#2169).
 *
 * <p>{@code orTimeout}, {@code completeOnTimeout} and a timed {@code Future.get} bound the caller's
 * wait and nothing else: the attempt keeps running. The caller moves on to its fallback, rollback
 * or retry while the timed-out attempt finishes in the background and writes the map, the ledger
 * or the database row anyway, so a retry and its zombie predecessor both commit. Ignite 3's commit
 * after a timeout (async-findings #1917) and OpenFeign's async retry racing its cancel (#2025) are
 * this shape. The cancellation-propagation detector sees only {@code cancel()}, which none of these
 * calls make.
 *
 * <p>Name each attempt by an object of its own (the attempt, its request, its context). Hand the
 * deadline-bound future to {@link #watch(CompletableFuture, Object)}; for a timed {@code get} that
 * threw {@code TimeoutException}, or a {@code completeOnTimeout} that substituted its value, call
 * {@link #recordDeadlineExpired(Object)}. Inside the attempt, call {@link #recordMutation(Object,
 * String)} where it writes state other threads see. A write is reported when, at the moment it is
 * recorded, the attempt's deadline has expired: recorded as expired, or its watched future
 * completed with a {@code TimeoutException}. The watched future is read at the write, not on its
 * completion, so the verdict does not depend on which of the future's dependents ran first.
 *
 * <p>One finding per written target, {@code mutationAfterDeadline} ({@code HIGH}), with the number
 * of late writes and of attempts that made them. It errs toward silence: an attempt that finishes
 * before its deadline, or that checks the deadline (a cooperative flag, {@code isDone()} on its
 * bounded future, an interrupt from {@code cancel(true)}) and stops before writing, records no late
 * write. A {@code completeOnTimeout} cannot be told from an in-time completion by its value, so it
 * counts only when {@link #recordDeadlineExpired(Object)} says so.
 *
 * <p>With the agent attached ({@code collections=true}, {@code fields=true} for field writes) the
 * common shape needs no recording (#2186): a woven {@code orTimeout}, {@code completeOnTimeout} or
 * timed-out {@code get} puts the deadline on the task a woven {@code supplyAsync} or
 * {@code runAsync} handed over, and the woven writes it makes afterwards reach
 * {@link #recordMutation} when their target is state the task was handed: a static field, or an
 * object its function captured or reaches within three references. What the task allocates for
 * itself is never judged.
 *
 * <p>Usage inside {@code @AsyncTest(includes = DetectorType.DEADLINE_OUTLIVED_MUTATION)}:
 * <pre>{@code
 * var d = AsyncTestContext.deadlineOutlivedMutationDetector();
 * Attempt attempt = new Attempt(request);
 * CompletableFuture<Receipt> bounded = d.watch(
 *         CompletableFuture.supplyAsync(() -> {
 *             Receipt r = remote.charge(request);
 *             d.recordMutation(attempt, "ledger");   // where it writes shared state
 *             ledger.add(r);
 *             return r;
 *         }).orTimeout(2, SECONDS), attempt);
 * }</pre>
 *
 * @since 1.16.0
 */
@AIThreadSafe(strategy = AIThreadSafe.Strategy.OTHER,
    note = "Per-attempt state in the weakly keyed ConcurrentHashMap of AbstractInstanceDetector, its "
        + "expiry and watched future changed under the state's own monitor; late writes are tallied "
        + "per target in a ConcurrentHashMap, each tally under its own monitor.")
@AITestDriven(
    framework = {AITestDriven.Framework.JUNIT_5},
    coverageGoal = 80,
    testLocation = "src/test/java/se/deversity/asynctest/diagnostics/DeadlineOutlivedMutationDetectorTest.java"
)
public final class DeadlineOutlivedMutationDetector
        extends AbstractInstanceDetector<DeadlineOutlivedMutationDetector.AttemptState> {

    private static final String REMEDY = "Stop the attempt when its caller stops waiting: cancel the "
            + "future on timeout and check for it (isDone(), Thread.interrupted(), a shared flag) "
            + "before every write, or make the write idempotent and keyed by the request so a retry "
            + "and its timed-out predecessor cannot both apply.";

    /** One attempt: whether its deadline has passed, and the future that would say so. */
    static final class AttemptState {
        boolean expired;
        @Nullable WeakReference<CompletableFuture<?>> watched;
        final Set<String> lateTargets = new HashSet<>();
    }

    /** Late writes to one target; guarded by its own monitor. */
    static final class Tally {
        final String target;
        int count;
        int attempts;
        @Nullable String last;

        Tally(String target) {
            this.target = target;
        }
    }

    private final Map<String, Tally> tallies = new ConcurrentHashMap<>();

    @Override
    AttemptState newState(Object instance, String label) {
        return new AttemptState();
    }

    /**
     * Watches {@code deadlineBound}, the future an {@code orTimeout} returned, as {@code task}'s
     * deadline: once it has completed with a {@code TimeoutException}, every later write the task
     * records is late.
     *
     * @param deadlineBound the bounded future; {@code null} is returned as it is
     * @param task          the attempt it bounds; {@code null} watches nothing
     * @param <T>           the future's value type
     * @return {@code deadlineBound}, for chaining
     */
    public <T> @Nullable CompletableFuture<T> watch(@Nullable CompletableFuture<T> deadlineBound,
                                                    @Nullable Object task) {
        if (deadlineBound != null && task != null) {
            AttemptState s = stateFor(task, null);
            synchronized (s) {
                s.watched = new WeakReference<>(deadlineBound);
            }
        }
        return deadlineBound;
    }

    /**
     * Records that the caller stopped waiting for {@code task}: a timed {@code get} threw
     * {@code TimeoutException}, or a {@code completeOnTimeout} substituted its value.
     *
     * @param task the attempt; {@code null} records nothing
     */
    public void recordDeadlineExpired(@Nullable Object task) {
        if (task == null) {
            return;
        }
        AttemptState s = stateFor(task, null);
        synchronized (s) {
            s.expired = true;
        }
    }

    /**
     * Records that {@code task} wrote {@code target}, state other threads see.
     *
     * @param task   the attempt writing; {@code null}, or one with no deadline recorded, records nothing
     * @param target what it wrote, for the report; {@code null} reads as "shared state"
     */
    public void recordMutation(@Nullable Object task, @Nullable String target) {
        if (task == null) {
            return;
        }
        AttemptState s = trackedState(task);
        if (s == null) {
            return;
        }
        String what = target == null ? "shared state" : target;
        boolean firstForAttempt;
        synchronized (s) {
            if (!s.expired && !timedOut(s.watched)) {
                return;
            }
            s.expired = true;
            firstForAttempt = s.lateTargets.add(what);
        }
        Tally t = tallies.computeIfAbsent(what, Tally::new);
        String last = String.format("thread '%s' wrote %s after the attempt's deadline had passed",
                Thread.currentThread().getName(), what);
        synchronized (t) {
            t.count++;
            if (firstForAttempt) {
                t.attempts++;
            }
            t.last = last;
        }
    }

    private static boolean timedOut(@Nullable WeakReference<CompletableFuture<?>> watched) {
        CompletableFuture<?> f = watched == null ? null : watched.get();
        if (f == null || !f.isCompletedExceptionally() || f.isCancelled()) {
            return false;
        }
        return f.exceptionNow() instanceof TimeoutException;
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
            int attempts;
            String last;
            synchronized (t) {
                count = t.count;
                attempts = t.attempts;
                last = t.last;
            }
            if (count == 0 || last == null) {
                continue;
            }
            String msg = String.format("Mutation after deadline on %s: %d timed-out attempt(s) went on "
                    + "to write it after their caller stopped waiting, so a retry or fallback and the "
                    + "zombie attempt both apply (%d write(s), last: %s).", t.target, attempts, count, last);
            Map<String, Object> attributes = new LinkedHashMap<>();
            attributes.put("issue", "mutationAfterDeadline");
            attributes.put("target", t.target);
            attributes.put("count", count);
            attributes.put("attempts", attempts);
            attributes.put("last", last);
            ReportSections.addFinding(r.violations, r.structuredViolations, "DeadlineOutlivedMutation",
                    IssueSeverity.HIGH, msg, attributes);
        }
        return DetectorFailurePolicy.checkedReport(this, r);
    }

    /** Clears every attempt and finding. */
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
            return ReportSections.findingsText("DEADLINE OUTLIVED MUTATION", violations, REMEDY);
        }
    }
}
