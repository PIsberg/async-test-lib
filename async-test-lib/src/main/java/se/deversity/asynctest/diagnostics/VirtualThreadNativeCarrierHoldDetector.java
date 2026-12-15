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
 * The hold is wall time: the CPU time of a virtual thread is not available, so a long CPU-bound
 * native computation is reported the same way, and it holds the carrier just as long.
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

    /** Judges against the virtual-thread scheduler's carrier count. */
    public VirtualThreadNativeCarrierHoldDetector() {
        this(Integer.getInteger("jdk.virtualThreadScheduler.parallelism",
                Runtime.getRuntime().availableProcessors()));
    }

    /** @param carriers the carrier count to judge against */
    VirtualThreadNativeCarrierHoldDetector(int carriers) {
        this.carriers = Math.max(1, carriers);
    }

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
        e[0] = System.nanoTime();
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
        long now = System.nanoTime();
        long held = now - e[0];
        long longHold = TimeUnit.MILLISECONDS.toNanos(LONG_HOLD_MILLIS);
        if (held < longHold) {
            inside.remove(Thread.currentThread());
            return;
        }
        String name = call == null ? "native call" : call;
        // Counted before this thread leaves: two holds returning at once, each removing itself
        // first, could each miss the other and report no exhaustion at all. This way the one that
        // counts last still finds the other inside.
        raisePeak(now, longHold, name);
        inside.remove(Thread.currentThread());
        Tally t = tallies.computeIfAbsent(name, Tally::new);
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
        }
        return DetectorFailurePolicy.checkedReport(this, r);
    }

    /** Forgets every hold, the peak and the rounds. */
    public void reset() {
        tallies.clear();
        peak.set(0);
        peakCall.set(null);
        roundsSeen.set(0);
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
            return ReportSections.findingsText("VIRTUAL THREAD NATIVE CARRIER HOLD", violations, REMEDY);
        }
    }
}
