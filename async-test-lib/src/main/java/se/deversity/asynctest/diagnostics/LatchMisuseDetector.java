package se.deversity.asynctest.diagnostics;

import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import java.time.Instant;
import java.util.List;
import java.util.ArrayList;
import org.jspecify.annotations.Nullable;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Detects CountDownLatch-style misuse such as missing or extra countdowns.
 *
 * <p>Reachable from a test via {@code AsyncTestContext.latchMisuseDetector()} when
 * {@link se.deversity.asynctest.DetectorType#LATCH_MISUSE} is enabled.
 *
 * <h2>The weaving boundary</h2>
 *
 * <p>This detector counts what it was told about. Without the agent that is what the test called
 * explicitly; with it, what the agent wove. A latch counted down inside code the agent never
 * transformed - a third-party executor's task, a class outside the instrumented packages -
 * contributes no {@link #recordCountDown}, so the recorded total falls short of the starting
 * count while the latch itself reached zero.
 *
 * <p>{@link #recordAwaitReturned} is what keeps that from becoming a finding: {@code await()}
 * returns only at zero, so one returned await proves the latch was fully counted down whatever
 * this detector saw. The missing-countdown finding therefore needs an await that was recorded and
 * never came back. The remaining blind spot is a latch nobody ever awaits through a woven call
 * site, where there is nothing to observe in either direction.
 */
public class LatchMisuseDetector extends AbstractInstanceDetector<LatchMisuseDetector.LatchState> {

    static final class LatchState {
        final String name;
        // The count the latch started from: declared by registerLatch, or inferred by
        // observeLatch as the largest count anything has seen the latch hold. Mutable because the
        // inference only converges as observations arrive.
        final AtomicInteger initialCount;
        final AtomicInteger countDownCalls = new AtomicInteger();
        final AtomicInteger awaitCalls = new AtomicInteger();
        /**
         * Awaits that came back. {@code await()} returns only once the latch has reached zero, so
         * one of these is proof the latch was fully counted down whatever this detector managed
         * to see (#499).
         */
        final AtomicInteger awaitReturns = new AtomicInteger();
        /**
         * The latch itself, weakly, so analysis can ask whether it reached zero (#1501); {@code null}
         * for a subject that is not a {@code CountDownLatch}.
         */
        final java.lang.ref.@Nullable WeakReference<CountDownLatch> latch;

        LatchState(String name, int initialCount, @Nullable CountDownLatch latch) {
            this.name = name;
            this.initialCount = new AtomicInteger(initialCount);
            this.latch = latch == null ? null : new java.lang.ref.WeakReference<>(latch);
        }

        /** {@return whether the latch is known to be at zero now, which proves it was counted down} */
        boolean atZero() {
            CountDownLatch counted = latch == null ? null : latch.get();
            return counted != null && counted.getCount() == 0L;
        }
    }

    /**
     * Registers latch for tracking.
     *
     * @param latch the latch being recorded, tracked by identity
     * @param name a label identifying the latch in the report
     * @param initialCount the count the latch was created with
     */
    public void registerLatch(Object latch, String name, int initialCount) {
        if (latch == null) {
            return;
        }
        stateFor(latch, name == null || name.isBlank() ? null : name, "CountDownLatch",
                label -> new LatchState(label, initialCount,
                        latch instanceof CountDownLatch counted ? counted : null));
    }

    /**
     * Registers a latch nobody instrumented, reading its starting count off the latch itself.
     *
     * <p>Called by the agent's woven {@code countDown} and {@code await} hooks <em>before</em> the
     * operation runs, which is what makes the inference sound. {@code getCount()} never increases,
     * and every count-down the run performs is preceded, on that same thread, by one of these
     * observations. So the globally first count-down is preceded by an observation that no
     * count-down has yet touched, and that observation reads the latch's starting count exactly.
     * Taking the maximum over all observations therefore recovers it, whatever order the threads
     * arrived in.
     *
     * <p>The maximum is also what keeps an explicit {@link #registerLatch} authoritative: a
     * declared count is the true starting count, and no later reading can exceed it.
     *
     * <p>Anything that is not a {@link CountDownLatch} is ignored, because the count is the only
     * thing here worth inferring and nothing else carries one.
     *
     * @param latch the latch the woven call site is about to operate on
     * @since 1.11.1
     */
    public void observeLatch(Object latch) {
        if (!(latch instanceof CountDownLatch countDownLatch)) {
            return;
        }
        int observed = (int) Math.min(countDownLatch.getCount(), Integer.MAX_VALUE);
        LatchState state = trackedState(latch);
        if (state == null) {
            state = stateFor(latch, null, "CountDownLatch",
                    label -> new LatchState(label, observed, countDownLatch));
        }
        state.initialCount.accumulateAndGet(observed, Math::max);
    }
    /**
     * Records await so it can be analysed at the end of the run.
     *
     * @param latch the latch being recorded, tracked by identity
     */
    public void recordAwait(Object latch) {
        LatchState state = stateFor(latch);
        if (state != null) {
            state.awaitCalls.incrementAndGet();
        }
    }

    /**
     * Withdraws one recorded await on {@code latch}: a timed await that timed out and whose
     * caller branched on the timeout, as a stop-latch poll does on every pass until it is
     * stopped. Such a caller was not waiting for the latch to reach zero, so the await is not
     * evidence of a missing {@code countDown()}. The agent calls this right after the await it
     * withdraws; a timeout the caller discarded keeps its await (#1501).
     *
     * @param latch the latch, tracked by identity
     * @since 1.15.0
     */
    public void recordTimedAwaitHandled(Object latch) {
        LatchState state = stateFor(latch);
        if (state != null) {
            state.awaitCalls.updateAndGet(n -> n > 0 ? n - 1 : 0);
        }
    }
    /**
     * Records count down so it can be analysed at the end of the run.
     *
     * @param latch the latch being recorded, tracked by identity
     */
    public void recordCountDown(Object latch) {
        LatchState state = stateFor(latch);
        if (state != null) {
            state.countDownCalls.incrementAndGet();
        }
    }

    /**
     * Records the {@code times}-th count down of one run of a periodic task, which found the latch at zero. Whoever waits for
     * the first few runs lets the later ones count down too, and zero may come in the middle of a run: that is no misuse, until
     * one run counts down more often than the latch was made for (#2290).
     *
     * @param latch the latch being recorded, tracked by identity
     * @param times how often the run has counted it down by now
     * @since 1.17.0
     */
    public void recordSpentCountDown(Object latch, int times) {
        LatchState state = stateFor(latch);
        if (state != null && times > state.initialCount.get()) {
            state.countDownCalls.incrementAndGet();
        }
    }

    /**
     * Records that an {@code await()} came back, which it can only do at zero.
     *
     * <p>Call this after the await returns - the agent's woven hooks do, and for the timed
     * overload only when it returned {@code true}. It is what separates a latch nobody counted
     * down from a latch counted down where this detector could not see it: countdowns performed
     * in unwoven code, an executor task the agent never transformed, are invisible here, and
     * without this the shortfall read as CRITICAL "missing countDown()" on a run that worked.
     *
     * @param latch the latch being recorded, tracked by identity
     * @since 1.11.2
     */
    public void recordAwaitReturned(Object latch) {
        LatchState state = stateFor(latch);
        if (state != null) {
            state.awaitReturns.incrementAndGet();
        }
    }

    private @Nullable LatchState stateFor(Object latch) {
        return latch == null ? null : trackedState(latch);
    }
    /**
     * Analyses what has been recorded about the observation and builds the report for it.
     *
     * @return the findings this detector collected during the run
     */
    public LatchMisuseReport analyze() {
        LatchMisuseReport report = new LatchMisuseReport();

        for (LatchState state : states()) {
            // An await that returned settles it: the latch reached zero, so a shortfall in what
            // this detector recorded is a gap in observation rather than a missing countDown().
            // So does the latch being at zero now, which a timed await that returned too early
            // never shows (#1501).
            if (state.awaitCalls.get() > 0 && state.awaitReturns.get() == 0
                    && state.countDownCalls.get() < state.initialCount.get() && !state.atZero()) {
                report.missingCountDowns.add(String.format(
                    "%s: awaited %d time(s) but only %d/%d countDown() calls were recorded",
                    state.name,
                    state.awaitCalls.get(),
                    state.countDownCalls.get(),
                    state.initialCount.get()
                ));
            }
            // At zero countDown() does nothing, so counting a latch of one down from several places
            // is correct, and it cannot open too early. Only a latch of two or more can (#1767).
            if (state.initialCount.get() > 1 && state.countDownCalls.get() > state.initialCount.get()) {
                report.extraCountDowns.add(String.format(
                    "%s: countDown() called %d times for initial count %d",
                    state.name,
                    state.countDownCalls.get(),
                    state.initialCount.get()
                ));
            }
        }

        if (report.hasIssues()) {
            // Stated here, never read back from the text, which holds names and messages of the test (#2259).
            IssueSeverity severity = report.missingSeverity();
            for (String finding : report.missingCountDowns) {
                report.structuredViolations.add(new Violation("LatchMisuse", severity,
                        finding, List.of(), Map.of(), Instant.now()));
            }
            for (String finding : report.extraCountDowns) {
                report.structuredViolations.add(new Violation("LatchMisuse", EXTRA_SEVERITY,
                        finding, List.of(), Map.of(), Instant.now()));
            }
        }
        return DetectorFailurePolicy.checkedReport(this, report);
    }

    /** An extra countDown() may open the latch early, and may be harmless, so it ranks below a missing one. */
    private static final IssueSeverity EXTRA_SEVERITY = IssueSeverity.HIGH;

    public static class LatchMisuseReport implements GradedFindings {
        /** Latches never counted down to zero. */
        public final Set<String> missingCountDowns = new HashSet<>();
        /** The findings as Violations, at the severity this detector states. */
        public final List<Violation> structuredViolations = new ArrayList<>();
        /** Latches of two or more counted down more times than they were created for. */
        public final Set<String> extraCountDowns = new HashSet<>();

        private IssueSeverity missingSeverity() {
            return IssueSeverity.CRITICAL;
        }

        /**
         * One grade per finding, in the order {@link #toString()} lists them. A latch that was
         * awaited and never reached zero is a verdict. Extra countdowns are a prompt: the counts
         * cannot tell one arrival counted twice, which opens the latch early, from a signal sent
         * from several places, which {@code CountDownLatch} allows (#1767).
         */
        @Override
        public List<GradedFindings.Grade> grades() {
            List<GradedFindings.Grade> out = new ArrayList<>();
            for (String finding : missingCountDowns) {
                out.add(new GradedFindings.Grade(missingSeverity(), TrustTier.VERDICT, finding,
                        DetectorTrust.Evidence.OBSERVED));
            }
            for (String finding : extraCountDowns) {
                out.add(new GradedFindings.Grade(EXTRA_SEVERITY, TrustTier.PROMPT, finding,
                        DetectorTrust.Evidence.HEURISTIC));
            }
            return List.copyOf(out);
        }

        /**
         * {@return whether there are issues}
         */
        public boolean hasIssues() {
            return !missingCountDowns.isEmpty() || !extraCountDowns.isEmpty();
        }

        @Override
        public String toString() {
            if (!hasIssues()) {
                return "No latch misuse detected.";
            }

            StringBuilder sb = new StringBuilder("LATCH MISUSE DETECTED:\n");
            for (String issue : missingCountDowns) {
                sb.append("  - ").append(issue).append('\n');
            }
            for (String issue : extraCountDowns) {
                sb.append("  - ").append(issue).append('\n');
            }
            sb.append("""
  Why: If countDown() is called fewer times than await() needs, the latch count never reaches zero
       and await() blocks indefinitely — the test or downstream logic hangs silently.
       Extra countDown() calls do nothing once the latch is at zero. They are a bug
       only if each call stands for one arrival: then await() may have returned too early.
  Fix:
    - Ensure every thread that participates in the latch calls countDown() exactly once, even on exception paths
    - Use try/finally to guarantee countDown() is called: try { doWork(); } finally { latch.countDown(); }
    - Prefer CompletableFuture or CyclicBarrier when the one-shot guarantee of CountDownLatch is not needed\
""");
            return sb.toString();
        }
    }
}
