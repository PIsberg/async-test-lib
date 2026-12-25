package se.deversity.asynctest.diagnostics;

import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import java.time.Instant;
import java.util.List;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Detects CountDownLatch misuse patterns:
 * - Latch timeout (await with timeout expiring)
 * - Missing countDown (latch never reaches zero)
 * - Extra countDown (more countDown() calls than an initial count of two or more; a latch of one
 *   cannot open too early, so counting it down again is correct, #1771)
 * - Latch reuse (attempting to reuse single-use latch)
 */
public class CountDownLatchDetector {

    /** An extra countDown() may open the latch early, and may be harmless, so it ranks below a timeout. */
    private static final IssueSeverity EXTRA_SEVERITY = IssueSeverity.HIGH;

    private final Map<CountDownLatch, LatchInfo> latchRegistry = new ConcurrentHashMap<>();
    /** Timeouts per latch, less those the caller handled (#1501): a count, not a flag, so one
     *  thread's handled poll cannot withdraw another thread's unhandled timeout. */
    private final Map<CountDownLatch, AtomicInteger> timeouts = new ConcurrentHashMap<>();
    private final Set<CountDownLatch> succeededLatches = ConcurrentHashMap.newKeySet();
    private final Set<CountDownLatch> extraCountDownLatches = ConcurrentHashMap.newKeySet();

    /**
     * Register a CountDownLatch for monitoring.
     *
     * @param latch the latch being recorded, tracked by identity
     * @param name a label identifying the latch in the report
     * @param initialCount the count the latch was created with
     */
    public void registerLatch(CountDownLatch latch, String name, int initialCount) {
        if (latch == null) return;
        // First registration wins: re-registering a subject must not discard what has
        // been observed about it. An @AsyncTest body runs once per thread, so a consumer
        // registering inside it registers once per worker.
        latchRegistry.putIfAbsent(latch, new LatchInfo(name, initialCount));
    }

    /**
     * Record a countDown() call.
     *
     * @param latch the latch being recorded, tracked by identity
     */
    public void recordCountDown(CountDownLatch latch) {
        if (latch == null) return;
        LatchInfo info = latchRegistry.get(latch);
        if (info != null) {
            boolean extra = info.countDown();
            if (extra) {
                extraCountDownLatches.add(latch);
            }
        }
    }

    /**
     * Record the {@code times}-th countDown() call of one run of a periodic task, which found the latch at zero. It counts
     * when the run alone counts down more often than the latch was made for: the runs after the last that somebody waits for
     * count down too, and zero may come in the middle of one (#2290).
     *
     * @param latch the latch being recorded, tracked by identity
     * @param times how often the run has counted it down by now
     * @since 1.17.0
     */
    public void recordSpentCountDown(CountDownLatch latch, int times) {
        if (latch == null) return;
        LatchInfo info = latchRegistry.get(latch);
        if (info != null && times > info.initialCount) {
            recordCountDown(latch);
        }
    }

    /**
     * Record an await() call that timed out.
     *
     * @param latch the latch being recorded, tracked by identity
     */
    public void recordTimeout(CountDownLatch latch) {
        if (latch == null) return;
        AtomicInteger count = timeouts.get(latch);
        if (count == null) {
            count = timeouts.computeIfAbsent(latch, k -> new AtomicInteger());
        }
        count.incrementAndGet();
    }

    /**
     * Withdraw one timeout recorded against {@code latch}, because the caller branched on it.
     *
     * <p>A stop-latch poll, {@code while (!stop.await(1, MILLISECONDS))}, times out by design on
     * every pass until it is stopped, and {@code if (!latch.await(...))} handles its timeout in
     * the branch. The agent calls this for such a caller right after recording the timeout, so
     * only a timeout the caller discarded, stored or passed on stays a finding (#1501).
     *
     * @param latch the latch whose last timeout was handled, tracked by identity
     * @since 1.15.0
     */
    public void recordTimeoutHandled(CountDownLatch latch) {
        if (latch == null) return;
        AtomicInteger count = timeouts.get(latch);
        if (count != null) {
            count.updateAndGet(n -> n > 0 ? n - 1 : 0);
        }
    }

    /**
     * Record an await() call that returned because the latch reached zero.
     *
     * <p>This is what clears a timeout already recorded against the same latch. A
     * {@code CountDownLatch} only counts down, and once it is at zero every later await returns
     * at once, so it cannot succeed and then start timing out again: a success proves the latch
     * did reach zero, which makes an earlier timeout a wait that started too early rather than a
     * {@code countDown()} that never came. Reporting the latter is an accusation against code
     * that worked.
     *
     * <p>Recorded against the latch rather than against its registry entry, because the agent's
     * {@code AgentConcurrencyUtilHooks} records timeouts and successes without ever calling
     * {@link #registerLatch}, and that is where most of these records come from.
     *
     * @param latch the latch being recorded, tracked by identity
     */
    public void recordAwaitSuccess(CountDownLatch latch) {
        if (latch == null) return;
        succeededLatches.add(latch);
    }

    /**
     * Analyze latch usage and return report.
     *
     * @return the findings this detector collected during the run
     */
    public CountDownLatchReport analyze() {
        Set<CountDownLatch> unresolvedTimeouts = new HashSet<>();
        timeouts.forEach((latch, count) -> {
            if (count.get() > 0) {
                unresolvedTimeouts.add(latch);
            }
        });
        unresolvedTimeouts.removeAll(succeededLatches);
        // A latch at zero has had every countDown() it was waiting for, wherever they came from:
        // a timeout on it was a poll that came too early, not a missing countDown() (#1501). It
        // only counts down, so zero now proves zero was reached.
        unresolvedTimeouts.removeIf(latch -> latch.getCount() == 0L);
        CountDownLatchReport report = new CountDownLatchReport(
            latchRegistry,
            unresolvedTimeouts,
            extraCountDownLatches
        );
        report.fillStructuredViolations();
        return DetectorFailurePolicy.checkedReport(this, report);
    }

    /**
     * Report class for CountDownLatch analysis.
     */
    public static class CountDownLatchReport implements GradedFindings {
        private final Map<CountDownLatch, LatchInfo> latchRegistry;
        private final Set<CountDownLatch> timedOutLatches;
        private final Set<CountDownLatch> extraCountDownLatches;
        /** The findings as Violations, at the severity this detector states. */
        public final List<Violation> structuredViolations = new ArrayList<>();
        /**
         * Creates a CountDownLatchReport.
         *
         * @param latchRegistry every registered latch and what was observed on it
         * @param timedOutLatches the latches whose await timed out
         * @param extraCountDownLatches the latches counted down more times than they were created for
         */
        public CountDownLatchReport(
            Map<CountDownLatch, LatchInfo> latchRegistry,
            Set<CountDownLatch> timedOutLatches,
            Set<CountDownLatch> extraCountDownLatches
        ) {
            this.latchRegistry = Collections.unmodifiableMap(new HashMap<>(latchRegistry));
            this.timedOutLatches = Collections.unmodifiableSet(new HashSet<>(timedOutLatches));
            this.extraCountDownLatches = Collections.unmodifiableSet(new HashSet<>(extraCountDownLatches));
        }

        /** Adds a Violation per finding, worded as its text line (#801); once, from {@code analyze()}. */
        void fillStructuredViolations() {
            if (hasIssues()) {
                // Stated here, never read back from the text, which holds names and messages of the test (#2259).
                for (CountDownLatch latch : this.timedOutLatches) {
                    structuredViolations.add(new Violation("CountDownLatch", timeoutSeverity(),
                            timeoutText(latch), List.of(), Map.of(), Instant.now()));
                }
                for (CountDownLatch latch : this.extraCountDownLatches) {
                    structuredViolations.add(new Violation("CountDownLatch", EXTRA_SEVERITY,
                            extraText(latch), List.of(), Map.of(), Instant.now()));
                }
            }
        }

        private IssueSeverity timeoutSeverity() {
            return IssueSeverity.CRITICAL;
        }

        private String timeoutText(CountDownLatch latch) {
            LatchInfo info = infoFor(latch);
            return info.name + " (expected " + info.initialCount + " countDown() calls, but await() timed out)";
        }

        private String extraText(CountDownLatch latch) {
            LatchInfo info = infoFor(latch);
            return info.name + " (initial count: " + info.initialCount + ", but countDown() called more times)";
        }

        /**
         * One grade per finding, in the order {@link #toString()} lists them. A latch whose await
         * timed out and that never reached zero is a verdict. Extra countdowns are a prompt: the
         * counts cannot tell one arrival counted twice, which opens the latch early, from a signal
         * sent from several places, which {@code CountDownLatch} allows (#1771).
         */
        @Override
        public List<GradedFindings.Grade> grades() {
            List<GradedFindings.Grade> out = new ArrayList<>();
            for (CountDownLatch latch : timedOutLatches) {
                out.add(new GradedFindings.Grade(timeoutSeverity(), TrustTier.VERDICT, timeoutText(latch),
                        DetectorTrust.Evidence.OBSERVED));
            }
            for (CountDownLatch latch : extraCountDownLatches) {
                out.add(new GradedFindings.Grade(EXTRA_SEVERITY, TrustTier.PROMPT, extraText(latch),
                        DetectorTrust.Evidence.HEURISTIC));
            }
            return List.copyOf(out);
        }

        /**
         * {@return whether there are issues}
         */
        public boolean hasIssues() {
            return !timedOutLatches.isEmpty() || !extraCountDownLatches.isEmpty();
        }

        /**
         * Registry lookup that always yields a non-null {@code LatchInfo}.
         *
         * <p>Nothing requires a {@code record*} call's subject to have been passed to the matching
         * {@code register*} first — no precondition, no runtime check — and the two are written at
         * different places in a test. When the registration is missed the lookup returns
         * {@code null} and dereferencing it threw out of {@code toString()}. That NPE never reached
         * the user: {@code DetectorRegistry.ifIssue} catches it so one detector cannot discard the
         * whole sweep, so the finding was simply dropped and the report the user needed never
         * appeared. A placeholder keeps the finding and says plainly which subject was not
         * registered.
         */
        private LatchInfo infoFor(CountDownLatch latch) {
            LatchInfo info = latchRegistry.get(latch);
            return info != null ? info : new LatchInfo("<unregistered latch>", 0);
        }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder();
            sb.append("COUNTDOWNLATCH ISSUES DETECTED:\n");

            if (!timedOutLatches.isEmpty()) {
                sb.append("  Timed Out Latches:\n");
                for (CountDownLatch latch : timedOutLatches) {
                    sb.append("    - ").append(timeoutText(latch)).append('\n');
                }
                sb.append("  Why: If countDown() is not called enough times the latch count never reaches zero and await() blocks forever;\n");
                sb.append("       the test or application hangs waiting for threads that never signal completion.\n");
                sb.append("  Fix: Ensure every participating thread calls countDown() exactly once — even on exception paths (use try/finally)\n");
            }

            if (!extraCountDownLatches.isEmpty()) {
                sb.append("  Extra countDown() Calls:\n");
                for (CountDownLatch latch : extraCountDownLatches) {
                    sb.append("    - ").append(extraText(latch)).append('\n');
                }
                sb.append("  Why: Extra countDown() calls do nothing once the latch is at zero. They are a bug\n");
                sb.append("       only if each call stands for one arrival: then await() may have returned too early.\n");
                sb.append("  Fix: Verify countDown() is called exactly once per thread — track with an AtomicInteger if needed\n");
            }

            if (!hasIssues()) {
                sb.append("  No CountDownLatch issues detected.\n");
            }

            return sb.toString();
        }
    }

    /**
     * Internal latch information.
     */
    static class LatchInfo {
        final String name;
        final int initialCount;
        int currentCount;

        LatchInfo(String name, int initialCount) {
            this.name = name;
            this.initialCount = initialCount;
            this.currentCount = initialCount;
        }

        /** Decrements count. Returns true if it dropped below zero on a latch of two or more (#1771). */
        synchronized boolean countDown() {
            currentCount--;
            return currentCount < 0 && initialCount > 1;
        }
    }
}
