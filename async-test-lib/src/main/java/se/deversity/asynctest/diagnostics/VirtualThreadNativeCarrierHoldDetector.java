package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import se.deversity.vibetags.annotations.AITestDriven;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Detects virtual threads that hold their carrier inside native calls (#2168).
 *
 * <p>A virtual thread that blocks in Java parks and gives its carrier back. One that blocks inside
 * native code, a JNI method or an FFM downcall waiting in {@code sqlite3_step}, {@code rocksdb_get},
 * {@code fsync} or {@code flock}, never parks: it keeps the carrier for as long as the call takes.
 * {@code jdk.VirtualThreadPinned} is emitted only when a virtual thread parks with a native frame on
 * its stack, so {@code VIRTUAL_THREAD_PINNING} does not see it, and the time is spent off-CPU, so
 * {@code VIRTUAL_THREAD_CPU_BOUND} does not either. With as many such calls in flight as there are
 * carriers, every other virtual thread waits.
 *
 * <p>Call {@link #recordNativeEnter(String)} before a native call and {@link #recordNativeExit(String)}
 * after it, in a {@code finally}. Calls on platform threads are ignored: running them there, on a
 * bounded executor, is the fix. Two findings:
 * <ul>
 *   <li>{@code nativeCarrierExhaustion} ({@code HIGH}): when a long hold returned, it and the virtual
 *       threads that had been inside native calls for {@value #LONG_HOLD_MILLIS} ms or more were as
 *       many as the scheduler has carriers ({@code jdk.virtualThreadScheduler.parallelism}, or the
 *       processor count). Fast calls never count, however many run at once;</li>
 *   <li>{@code longNativeHold} ({@code MEDIUM}): native calls on virtual threads that took
 *       {@value #LONG_HOLD_MILLIS} ms or more, per call name. In a run of more than one round they
 *       must recur in at least two rounds, so a library load or symbol lookup in the first round
 *       alone stays silent.</li>
 * </ul>
 * A third finding is graded {@link TrustTier#ADVISORY} ({@link GradedFindings}), a note on throughput
 * rather than a fault: {@code repeatedNativeHolds} ({@code LOW}), native calls of
 * {@value #ADVISORY_HOLD_MILLIS} ms up to {@value #LONG_HOLD_MILLIS} ms that recur, at least
 * {@value #ADVISORY_MIN_CALLS} times per call name and, in a run of more than one round, in two
 * rounds. Each one holds a carrier for milliseconds; none is long on its own.
 *
 * <p>The hold is wall time: the CPU time of a virtual thread is not available
 * ({@code ThreadMXBean} answers -1 for a virtual thread on JDK 21, 25 and 27, measured for #2195), so
 * a long CPU-bound native computation is reported the same way, and it holds the carrier just as
 * long.
 *
 * <p>With the agent attached and {@code collections=true}, nothing needs recording (#2195): every
 * call a woven class makes to a {@code native} method, and every call through a downcall handle a
 * woven {@code Linker.downcallHandle} made, is bracketed by the library ({@code AgentNativeHooks}).
 * A native method reached through a virtual call to a method the caller's view of the type does not
 * declare native, and the JDK's own native methods, are not.
 *
 * <p>Usage inside {@code @AsyncTest(includes = DetectorType.VIRTUAL_THREAD_NATIVE_CARRIER_HOLD)}:
 * <pre>{@code
 * var d = AsyncTestContext.virtualThreadNativeCarrierHoldDetector();
 * d.recordNativeEnter("sqlite3_step");
 * try {
 *     rc = (int) sqlite3Step.invokeExact(stmt);
 * } finally {
 *     d.recordNativeExit("sqlite3_step");
 * }
 * }</pre>
 *
 * @since 1.16.0
 */
@AIThreadSafe(strategy = AIThreadSafe.Strategy.OTHER,
    note = "The start of a thread's native call lives in a ThreadLocal, touched only by that thread; "
        + "the virtual threads inside native calls are a ConcurrentHashMap, counted when a long hold "
        + "returns, and the peak of that count is raised with a CAS loop; long holds are tallied per call name in a ConcurrentHashMap, each tally "
        + "under its own monitor; the round number is an AtomicInteger.")
@AITestDriven(
    framework = {AITestDriven.Framework.JUNIT_5},
    coverageGoal = 80,
    testLocation = "src/test/java/se/deversity/asynctest/diagnostics/VirtualThreadNativeCarrierHoldDetectorTest.java"
)
public final class VirtualThreadNativeCarrierHoldDetector implements RoundScoped {

    /** A native call on a virtual thread that takes this long or longer is a long hold. */
    static final long LONG_HOLD_MILLIS = 10;

    /** A native call on a virtual thread that takes this long or longer, but is not long, is a short hold. */
    static final long ADVISORY_HOLD_MILLIS = 2;

    /** Short holds of one call name needed for the advisory note. */
    static final int ADVISORY_MIN_CALLS = 10;

    private static final String REMEDY = "Run blocking native calls on a bounded platform-thread "
            + "executor (Executors.newFixedThreadPool) and have the virtual thread wait for its "
            + "result, or bound the virtual threads that may enter them with a Semaphore smaller "
            + "than the carrier count.";

    /** Long holds of one call name; guarded by its own monitor. */
    static final class Tally {
        final String call;
        int count;
        long longestNanos;
        int rounds;
        int lastRound = -1;

        Tally(String call) {
            this.call = call;
        }
    }

    private final int carriers;
    private final ThreadLocal<long[]> entered = ThreadLocal.withInitial(() -> new long[] {0L, 0L});
    /** The virtual threads inside a native call now, each with its {@code entered} pair. */
    private final Map<Thread, long[]> inside = new ConcurrentHashMap<>();
    private final AtomicInteger peak = new AtomicInteger();
    private final AtomicReference<@Nullable String> peakCall = new AtomicReference<>();
    private final AtomicInteger round = new AtomicInteger();
    private final AtomicInteger roundsSeen = new AtomicInteger();
    private final Map<String, Tally> tallies = new ConcurrentHashMap<>();
    /** Short holds per call name: multi-millisecond, below {@link #LONG_HOLD_MILLIS}. */
    private final Map<String, Tally> shortTallies = new ConcurrentHashMap<>();

    /** Judges against the virtual-thread scheduler's carrier count. */
    public VirtualThreadNativeCarrierHoldDetector() {
        this(Integer.getInteger("jdk.virtualThreadScheduler.parallelism",
                Runtime.getRuntime().availableProcessors()));
    }

    /** @param carriers the carrier count to judge against */
    VirtualThreadNativeCarrierHoldDetector(int carriers) {
        this(carriers, System::nanoTime);
    }

    /**
     * @param carriers the carrier count to judge against
     * @param clock    where hold times are read, {@code System::nanoTime} outside tests: a test that
     *                 spins for a short hold measures the machine's load, not the rule
     */
    VirtualThreadNativeCarrierHoldDetector(int carriers, java.util.function.LongSupplier clock) {
        this.carriers = Math.max(1, carriers);
        this.clock = clock;
    }

    /** Where hold times are read. */
    private final java.util.function.LongSupplier clock;

    @Override
    public void markInvocationStart() {
        round.incrementAndGet();
        roundsSeen.incrementAndGet();
    }

    /**
     * Records that the calling thread is entering a native call.
     *
     * @param call the native function, for the report; {@code null} reads as "native call"
     */
    public void recordNativeEnter(@Nullable String call) {
        if (!Thread.currentThread().isVirtual()) {
            return;
        }
        long[] e = entered.get();
        e[1]++;
        if (e[1] > 1) {
            return;                                   // nested: the outer call is the hold
        }
        e[0] = clock.getAsLong();
        inside.put(Thread.currentThread(), e);
    }

    /**
     * Records that the calling thread's native call returned or threw.
     *
     * @param call the native function its enter named; {@code null} reads as "native call"
     */
    public void recordNativeExit(@Nullable String call) {
        if (!Thread.currentThread().isVirtual()) {
            return;
        }
        long[] e = entered.get();
        if (e[1] == 0) {
            return;                                   // no enter
        }
        e[1]--;
        if (e[1] > 0) {
            return;                                   // still inside the outer call
        }
        long now = clock.getAsLong();
        long held = now - e[0];
        long longHold = TimeUnit.MILLISECONDS.toNanos(LONG_HOLD_MILLIS);
        String name = call == null ? "native call" : call;
        if (held < longHold) {
            inside.remove(Thread.currentThread());
            if (held >= TimeUnit.MILLISECONDS.toNanos(ADVISORY_HOLD_MILLIS)) {
                tally(shortTallies, name, held);
            }
            return;
        }
        // Counted before this thread leaves: two holds returning at once, each removing itself
        // first, could each miss the other and report no exhaustion at all. This way the one that
        // counts last still finds the other inside.
        raisePeak(now, longHold, name);
        inside.remove(Thread.currentThread());
        tally(tallies, name, held);
    }

    /** Adds one hold of {@code held} nanoseconds to the tally of {@code name} in {@code into}. */
    private void tally(Map<String, Tally> into, String name, long held) {
        Tally t = into.get(name);
        if (t == null) {
            t = into.computeIfAbsent(name, Tally::new);
        }
        int r = round.get();
        synchronized (t) {
            t.count++;
            t.longestNanos = Math.max(t.longestNanos, held);
            if (t.lastRound != r) {
                t.lastRound = r;
                t.rounds++;
            }
        }
    }

    /**
     * Counts this long hold and every other virtual thread that has been inside a native call for
     * at least {@code longHold}, and raises the peak to that count. Sampled only when a long hold
     * returns, so a burst of fast calls that fills every carrier for an instant never counts.
     */
    private void raisePeak(long now, long longHold, String call) {
        int held = 1;
        Thread self = Thread.currentThread();
        for (Map.Entry<Thread, long[]> other : inside.entrySet()) {
            if (other.getKey() != self && now - other.getValue()[0] >= longHold) { // NOPMD CompareObjectsWithEquals - the calling thread, by identity
                held++;
            }
        }
        int seen;
        while (held > (seen = peak.get())) {
            if (peak.compareAndSet(seen, held)) {
                peakCall.set(call);
                break;
            }
        }
    }

    /**
     * Analyses what has been recorded and builds the report.
     *
     * @return the findings this detector collected during the run
     */
    public Report analyze() {
        Report r = new Report();
        int top = peak.get();
        String topCall = peakCall.get();
        if (top >= carriers) {
            String msg = String.format("Native carrier exhaustion: %d virtual threads were held inside "
                    + "native calls for %d ms or more at once (e.g. %s), as many as the %d carrier thread(s), "
                    + "so every other virtual thread waited for one of those calls to return.", top,
                    LONG_HOLD_MILLIS, topCall, carriers);
            Map<String, Object> attributes = new LinkedHashMap<>();
            attributes.put("issue", "nativeCarrierExhaustion");
            attributes.put("peak", top);
            attributes.put("carriers", carriers);
            attributes.put("call", topCall == null ? "native call" : topCall);
            ReportSections.addFinding(r.violations, r.structuredViolations, "VirtualThreadNativeCarrierHold",
                    IssueSeverity.HIGH, msg, attributes);
            r.grade(IssueSeverity.HIGH, TrustTier.FACT, "native carrier exhaustion");
        }
        boolean multiRound = roundsSeen.get() > 1;
        for (Tally t : tallies.values()) {
            int count;
            int rounds;
            long longest;
            synchronized (t) {
                count = t.count;
                rounds = t.rounds;
                longest = t.longestNanos;
            }
            if (count == 0 || (multiRound && rounds < 2)) {
                continue;
            }
            long longestMillis = TimeUnit.NANOSECONDS.toMillis(longest);
            String msg = String.format("Long native hold in %s: %d call(s) on virtual threads took %d ms or "
                    + "more, the longest %d ms, in %d round(s), holding the carrier the whole time because "
                    + "a virtual thread blocked in native code does not park.", t.call, count,
                    LONG_HOLD_MILLIS, longestMillis, Math.max(1, rounds));
            Map<String, Object> attributes = new LinkedHashMap<>();
            attributes.put("issue", "longNativeHold");
            attributes.put("call", t.call);
            attributes.put("count", count);
            attributes.put("longestMillis", longestMillis);
            attributes.put("rounds", rounds);
            ReportSections.addFinding(r.violations, r.structuredViolations, "VirtualThreadNativeCarrierHold",
                    IssueSeverity.MEDIUM, msg, attributes);
            r.grade(IssueSeverity.MEDIUM, TrustTier.FACT, "long native hold in " + t.call);
        }
        for (Tally t : shortTallies.values()) {
            int count;
            int rounds;
            long longest;
            synchronized (t) {
                count = t.count;
                rounds = t.rounds;
                longest = t.longestNanos;
            }
            if (count < ADVISORY_MIN_CALLS || (multiRound && rounds < 2)) {
                continue;
            }
            String msg = String.format("Repeated native holds in %s: %d call(s) on virtual threads took %d to %d "
                    + "ms, the longest %d ms, in %d round(s). None is long, but each holds its carrier for "
                    + "milliseconds, and together they take carrier time from every other virtual thread.",
                    t.call, count, ADVISORY_HOLD_MILLIS, LONG_HOLD_MILLIS,
                    TimeUnit.NANOSECONDS.toMillis(longest), Math.max(1, rounds));
            Map<String, Object> attributes = new LinkedHashMap<>();
            attributes.put("issue", "repeatedNativeHolds");
            attributes.put("call", t.call);
            attributes.put("count", count);
            attributes.put("longestMillis", TimeUnit.NANOSECONDS.toMillis(longest));
            attributes.put("rounds", rounds);
            ReportSections.addFinding(r.violations, r.structuredViolations, "VirtualThreadNativeCarrierHold",
                    IssueSeverity.LOW, msg, attributes);
            r.grade(IssueSeverity.LOW, TrustTier.ADVISORY, "repeated native holds in " + t.call);
        }
        return DetectorFailurePolicy.checkedReport(this, r);
    }

    /** Forgets every hold, the peak and the rounds. */
    public void reset() {
        tallies.clear();
        shortTallies.clear();
        peak.set(0);
        peakCall.set(null);
        roundsSeen.set(0);
    }

    /**
     * What {@link #analyze()} found, each finding graded: the exhaustion and the long holds are
     * {@link TrustTier#FACT}, the repeated short holds {@link TrustTier#ADVISORY}.
     */
    public static final class Report implements GradedFindings {
        /** Findings as human-readable lines, for the text report. */
        public final List<String> violations = new ArrayList<>();
        /** The same findings as {@link Violation} objects, for machine-readable reports. */
        public final List<Violation> structuredViolations = new ArrayList<>();
        private final List<GradedFindings.Grade> grades = new ArrayList<>();

        /**
         * Grades the finding just added. Every grade names {@code OBSERVED}: with the agent the native
         * calls are woven, and a recorded call is held to no lower cap than the grade's tier.
         */
        void grade(IssueSeverity severity, TrustTier tier, String summary) {
            grades.add(new GradedFindings.Grade(severity, tier, summary, DetectorTrust.Evidence.OBSERVED));
        }

        @Override
        public List<GradedFindings.Grade> grades() {
            return List.copyOf(grades);
        }

        /**
         * {@return whether there are issues}
         */
        public boolean hasIssues() {
            return !violations.isEmpty();
        }

        @Override
        public String toString() {
            return ReportSections.findingsText("VIRTUAL THREAD NATIVE CARRIER HOLD", violations, REMEDY);
        }
    }
}
