package se.deversity.asynctest.diagnostics;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import se.deversity.vibetags.annotations.AITestDriven;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Reports a blocking call made inside the function of {@link ConcurrentHashMap#computeIfAbsent},
 * {@code compute}, {@code computeIfPresent} or {@code merge} (#2325).
 *
 * <p>The map keeps the bin of the key locked until the function returns, and a bin holds other keys
 * too. While the function calls a service, sleeps, or waits for a future or a lock, every write to a
 * key of that bin waits with it, and if what the function waits for needs one of those keys, for good.
 *
 * <p>It errs toward silence:
 * <ul>
 *   <li>the call must run inside the map's own method, which is read off the calling thread's stack:
 *       a {@code ConcurrentSkipListMap}, or a subclass that loads before it stores, locks nothing;</li>
 *   <li>a map only one thread computes on keeps nobody waiting;</li>
 *   <li>a future already complete and a lock or monitor nobody holds do not block, and record nothing.</li>
 * </ul>
 *
 * <p>Usage, without the agent:
 * <pre>{@code
 * @AsyncTest(includes = DetectorType.CONCURRENT_MAP_BLOCKING_COMPUTE)
 * void ratesAreCached() {
 *     var detector = AsyncTestContext.concurrentMapBlockingComputeDetector();
 *     detector.recordCompute(rates);
 *     rates.computeIfAbsent("EUR", currency -> {
 *         detector.recordBlockingCall(rates, "HttpClient.send");
 *         return fetch(currency);
 *     });
 * }
 * }</pre>
 *
 * @since 1.17.0
 */
@AIThreadSafe(strategy = AIThreadSafe.Strategy.OTHER, note = "Per-map state in the weakly keyed ConcurrentHashMap of AbstractInstanceDetector: threads a concurrent set filled through SelfGuard.addThreadId, findings a ConcurrentHashMap from call and place to a LongAdder, bounded by MAX_FINDINGS. The function a thread is running lives in a ThreadLocal, and in an identity map a thread that lets go of a monitor reads: it reads the volatile monitor the function announced and adds to a concurrent set, nothing else. Both entries end with the function. A volatile flag that never goes back stands before all of it, so a woven call in a JVM that watched no map returns after one read.")
@AITestDriven(testLocation = "src/test/java/se/deversity/asynctest/diagnostics/ConcurrentMapBlockingComputeDetectorTest.java", framework = {AITestDriven.Framework.JUNIT_5}, coverageGoal = 80)
public final class ConcurrentMapBlockingComputeDetector
        extends AbstractInstanceDetector<ConcurrentMapBlockingComputeDetector.MapState> {

    private static final String REMEDY = "keep the function short and in memory. Do the slow work before the call and "
            + "store it with putIfAbsent, or store a CompletableFuture and wait for it outside the map: "
            + "map.computeIfAbsent(key, k -> CompletableFuture.supplyAsync(() -> load(k), executor)).join().";

    private static final String MAP = "java.util.concurrent.ConcurrentHashMap";

    /** The methods that run their function with the bin locked. */
    private static final Set<String> LOCKING = Set.of("computeIfAbsent", "compute", "computeIfPresent", "merge");

    /** At most this many distinct findings are kept per map. */
    private static final int MAX_FINDINGS = 64;

    /** Whether any function was ever watched in this JVM: the one read a woven call pays otherwise. */
    private static volatile boolean everWatched;

    /** The function of a watched map the calling thread is running, the innermost one. */
    private static final ThreadLocal<Computation> RUNNING = new ThreadLocal<>();

    /** The same for every thread, so one that lets go of a monitor can ask whether a function waits for it (#2353). */
    private static final Map<Thread, Computation> COMPUTING = new IdentityMap<>();

    private static final String BLOCK = "synchronized (held by another thread)";

    /** One blocking call, at one place in the code, inside one method of the map. */
    record Finding(String operation, String place, String method, boolean fileIo) {
    }

    /** What is known of one map. */
    static final class MapState {
        final String label;
        final Set<Long> threads = ConcurrentHashMap.newKeySet();
        final Map<Finding, LongAdder> findings = new ConcurrentHashMap<>();

        MapState(String label) {
            this.label = label;
        }

        boolean keptSomeoneWaiting() {
            return threads.size() > 1 && !findings.isEmpty();
        }
    }

    /** One finding over every map it was seen on. */
    private static final class Tally {
        long calls;
        int maps;
        int threads;
        String label = "";
    }

    /** One call of a watched map's method on the calling thread, which ends it in a {@code finally}. */
    @API(status = Status.INTERNAL)
    public static final class Computation {
        private final ConcurrentMapBlockingComputeDetector detector;
        private final MapState map;
        private final @Nullable Computation outer;

        /** The monitor of the {@code synchronized} block a virtual thread is entering or in, for whoever holds it. */
        private volatile @Nullable Object entering;

        /** The waits that holders of a monitor found. One lasts until the last of them is gone, and counts once. */
        private final Set<Finding> found = ConcurrentHashMap.newKeySet();

        private Computation(ConcurrentMapBlockingComputeDetector detector, MapState map, @Nullable Computation outer) {
            this.detector = detector;
            this.map = map;
            this.outer = outer;
        }

        /** The method returned: what blocks from here on is the outer function's, if there is one. */
        public void end() {
            if (outer == null) {
                RUNNING.remove();
                COMPUTING.remove(Thread.currentThread());
            } else {
                RUNNING.set(outer);
                COMPUTING.put(Thread.currentThread(), outer);
            }
        }
    }

    @Override
    MapState newState(Object instance, String label) {
        return new MapState(label);
    }

    @Override
    boolean keepsAfterCollection(MapState state) {
        return state.keptSomeoneWaiting();
    }

    /**
     * Starts watching the function of a woven call on {@code map}, so the woven calls it makes reach
     * this detector.
     *
     * @param map the map whose method the calling thread is about to call
     * @return the computation, which the caller ends when the method returned or threw
     */
    @API(status = Status.INTERNAL)
    public Computation computing(Object map) {
        Computation now = new Computation(this, usedByThisThread(map), RUNNING.get());
        watch(now);
        return now;
    }

    private static void watch(Computation now) {
        RUNNING.set(now);
        COMPUTING.put(Thread.currentThread(), now);
        if (!everWatched) {
            everWatched = true;
        }
    }

    /** {@return whether the calling thread runs a watched function, so a caller can skip finding out more} */
    @API(status = Status.INTERNAL)
    public static boolean anyFunctionRuns() {
        return everWatched && RUNNING.get() != null;
    }

    /**
     * Takes a call the agent saw that is about to wait for another thread, a remote host or a
     * database. Outside a watched function it returns at once.
     *
     * @param operation the call, for the report
     */
    @API(status = Status.INTERNAL)
    public static void wovenBlocking(String operation) {
        woven(operation, false);
    }

    /**
     * Takes a read or a write of a local file the agent saw. Outside a watched function it returns at
     * once.
     *
     * @param operation the call, for the report
     */
    @API(status = Status.INTERNAL)
    public static void wovenFileIo(String operation) {
        woven(operation, true);
    }

    /**
     * Takes a {@code synchronized} block the calling thread is about to enter (#2345). Outside a watched function it returns at
     * once. Inside one it enters and leaves the monitor to learn whether that waits, so a caller does whatever must not be lost
     * in a deadlock first. The JVM counts no waits of a virtual thread, so that one only says what it enters, and
     * {@link #wovenMonitorReleasing} finds the wait.
     *
     * @param monitor the object whose monitor it enters
     */
    @API(status = Status.INTERNAL)
    public static void wovenMonitorEnter(Object monitor) {
        Computation now = everWatched ? RUNNING.get() : null;
        if (now == null || Thread.holdsLock(monitor)) {
            return;
        }
        if (Thread.currentThread().isVirtual()) {
            now.entering = monitor;
        } else if (BlockingCleanerActionDetector.hasToWaitFor(monitor)) {
            wovenBlocking(BLOCK);
        }
    }

    /**
     * Takes a monitor the calling thread is about to let go of, from the end of a woven {@code synchronized} block or method,
     * while it still holds it (#2353). A function that waits to enter a {@code synchronized} method cannot say so, since the
     * method takes its monitor before any woven instruction, and a virtual thread cannot tell that it waited. The holder can:
     * whoever is blocked on what it holds waits. In a JVM that never watched a map it returns after one read.
     *
     * @param monitor the monitor about to be let go of
     */
    @API(status = Status.INTERNAL)
    @SuppressWarnings("ReferenceEquality") // this very monitor
    public static void wovenMonitorReleasing(Object monitor) {
        if (!everWatched) {
            return;
        }
        Thread releasing = Thread.currentThread();
        COMPUTING.forEach((thread, now) -> {
            if (thread == releasing) { // NOPMD CompareObjectsWithEquals - the same thread, by identity
                if (now.entering == monitor) { // NOPMD CompareObjectsWithEquals - the same monitor, by identity
                    now.entering = null;
                }
            } else if (thread.getState() == Thread.State.BLOCKED) {
                now.detector.blockedBehind(thread, now, monitor);
            }
        });
    }

    /** Counts the wait of {@code thread} in its function, if it is one to enter what the calling thread holds. */
    @SuppressWarnings("ReferenceEquality") // this very monitor
    private void blockedBehind(Thread thread, Computation now, Object monitor) {
        StackTraceElement[] trace = SiteCapture.stackOf(thread);
        String method = lockingMethodIn(trace);
        if (method == null) {
            return;
        }
        BlockingCleanerActionDetector.MethodWait wait;
        if (now.entering == monitor && BlockingCleanerActionDetector.isUsers(trace[0].getClassName())) { // NOPMD CompareObjectsWithEquals - identity
            wait = new BlockingCleanerActionDetector.MethodWait(BLOCK, SiteCapture.Site.of(trace[0]).render());
        } else if (isSynchronizedMethodOf(monitor, trace[0]) && thread.getState() == Thread.State.BLOCKED) { // still, at that frame
            wait = BlockingCleanerActionDetector.MethodWait.of(trace);
        } else {
            return; // a wait() that takes its monitor back, a class being loaded, or a monitor nobody announced
        }
        Finding finding = new Finding(wait.operation(), wait.place(), method, false);
        if (now.found.add(finding)) {
            count(now.map, finding);
        }
    }

    /** {@return whether {@code frame} may be in a {@code synchronized} method that takes {@code monitor}} */
    private static boolean isSynchronizedMethodOf(Object monitor, StackTraceElement frame) {
        boolean ofTheClass = monitor instanceof Class<?>;
        Class<?> type = ofTheClass ? (Class<?>) monitor : monitor.getClass();
        while (type != null && !type.getName().equals(frame.getClassName())) {
            type = ofTheClass ? null : type.getSuperclass();
        }
        if (type == null) {
            return false;
        }
        try {
            for (Method declared : type.getDeclaredMethods()) {
                if (declared.getName().equals(frame.getMethodName()) && Modifier.isSynchronized(declared.getModifiers())
                        && Modifier.isStatic(declared.getModifiers()) == ofTheClass) {
                    return true;
                }
            }
        } catch (LinkageError unresolvable) { // a type in some signature is missing: nothing can be told
            return false;
        }
        return false;
    }

    private static void woven(String operation, boolean fileIo) {
        Computation now = everWatched ? RUNNING.get() : null;
        if (now != null) {
            now.detector.blocked(now.map, operation, fileIo);
        }
    }

    /**
     * Records that the calling thread is about to call {@code compute}, {@code computeIfAbsent},
     * {@code computeIfPresent} or {@code merge} on {@code map}. A map only one thread computes on is
     * never reported.
     *
     * @param map the map; {@code null} is ignored
     */
    public void recordCompute(@Nullable Object map) {
        if (map != null) {
            usedByThisThread(map);
        }
    }

    /**
     * Records that the calling thread is about to block; ignored unless it is inside a function a
     * {@link ConcurrentHashMap} runs.
     *
     * @param map       the map whose function it is; {@code null} is ignored
     * @param operation the call, for the report, such as {@code "HttpClient.send"}; {@code null} is
     *                  ignored
     */
    public void recordBlockingCall(@Nullable Object map, @Nullable String operation) {
        if (map != null && operation != null) {
            blocked(usedByThisThread(map), operation, false);
        }
    }

    private MapState usedByThisThread(Object map) {
        MapState state = stateFor(map, null);
        SelfGuard.addThreadId(state.threads, Thread.currentThread().threadId());
        return state;
    }

    private void blocked(MapState map, String operation, boolean fileIo) {
        String method = lockingMethodOnStack();
        if (method == null) {
            return;
        }
        String place = SiteCapture.capture().map(SiteCapture.Site::render).orElse("an unknown place");
        count(map, new Finding(operation, place, method, fileIo));
    }

    private static void count(MapState map, Finding finding) {
        LongAdder calls = map.findings.get(finding);
        if (calls == null) {
            if (map.findings.size() >= MAX_FINDINGS) {
                return;
            }
            calls = map.findings.computeIfAbsent(finding, f -> new LongAdder());
        }
        calls.increment();
    }

    /** {@return the method of the map whose function the calling thread is in, or {@code null} for none} */
    private static @Nullable String lockingMethodOnStack() {
        return StackWalker.getInstance().walk(frames -> frames
                .filter(f -> MAP.equals(f.getClassName()) && LOCKING.contains(f.getMethodName()))
                .map(StackWalker.StackFrame::getMethodName).findFirst().orElse(null));
    }

    private static @Nullable String lockingMethodIn(StackTraceElement[] trace) {
        for (StackTraceElement frame : trace) {
            if (MAP.equals(frame.getClassName()) && LOCKING.contains(frame.getMethodName())) {
                return frame.getMethodName();
            }
        }
        return null;
    }

    /**
     * Judges the calls recorded during the run. A cache made anew for each round is one finding.
     *
     * @return the functions that blocked while their map held a bin locked
     */
    public Report analyze() {
        Report r = new Report();
        Map<Finding, Tally> found = new HashMap<>();
        for (MapState map : states()) {
            if (map.keptSomeoneWaiting()) {
                map.findings.forEach((finding, calls) -> {
                    Tally tally = found.computeIfAbsent(finding, f -> new Tally());
                    tally.calls += calls.sum();
                    tally.maps++;
                    tally.threads = Math.max(tally.threads, map.threads.size());
                    tally.label = map.label;
                });
            }
        }
        found.entrySet().stream()
                .sorted(Map.Entry.comparingByKey(Comparator.comparing(Finding::toString)))
                .forEach(entry -> add(r, entry.getKey(), entry.getValue()));
        return DetectorFailurePolicy.checkedReport(this, r);
    }

    private static void add(Report r, Finding f, Tally t) {
        String on = t.maps == 1 ? t.label : t.maps + " maps";
        ReportSections.addFinding(r.violations, r.structuredViolations, "ConcurrentMapBlockingCompute",
                f.fileIo() ? IssueSeverity.MEDIUM : IssueSeverity.HIGH,
                String.format("%s at %s ran inside the function of ConcurrentHashMap.%s on %s (%d time%s). Until the "
                                + "function returns the map keeps the key's bin locked, so a write to any other key "
                                + "in that bin waits as well; %d threads compute on it.",
                        f.operation(), f.place(), f.method(), on, t.calls, t.calls == 1 ? "" : "s", t.threads),
                Map.of("operation", f.operation(), "location", f.place(), "method", f.method(),
                        "map", on, "maps", t.maps, "calls", t.calls, "threads", t.threads));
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
            return ReportSections.findingsText("BLOCKING CALL IN A MAP'S COMPUTE FUNCTION", violations, REMEDY);
        }
    }
}
