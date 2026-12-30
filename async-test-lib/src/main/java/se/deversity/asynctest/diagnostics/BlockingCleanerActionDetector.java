package se.deversity.asynctest.diagnostics;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import se.deversity.vibetags.annotations.AITestDriven;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.lang.management.LockInfo;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * Reports a {@link java.lang.ref.Cleaner} action that blocks on the Cleaner's own thread (#2233).
 *
 * <p>A {@code Cleaner} runs the actions registered with it one after another on one thread. An
 * action that sleeps, waits for another thread, calls a database or a remote host, or asks for a
 * lock someone else holds keeps every later action waiting: the memory, files and handles they were
 * to release stay taken, and if what the action waits for needs one of them, for good.
 *
 * <p>Only the Cleaner's thread counts. {@code Cleanable.clean()} runs the action on its caller, which
 * may block as it likes; the two are told apart by the Cleaner's own frame on the calling thread's
 * stack. A lock or monitor that was free, and reading or writing a file, draw nothing.
 *
 * <p>Usage, from inside the action:
 * <pre>{@code
 * @AsyncTest(includes = DetectorType.BLOCKING_CLEANER_ACTION)
 * void connectionsAreReleased() {
 *     var detector = AsyncTestContext.blockingCleanerActionDetector();
 *     CLEANER.register(connection, () -> {
 *         detector.recordBlockingCall("CountDownLatch.await");
 *         flushed.await();
 *     });
 * }
 * }</pre>
 *
 * @since 1.17.0
 */
@AIThreadSafe(strategy = AIThreadSafe.Strategy.OTHER, note = "Findings are a ConcurrentHashMap from call and place to a LongAdder, bounded by MAX_FINDINGS. The watched action a thread is running lives in a ThreadLocal, touched only by that thread, behind an AtomicInteger that lets every other woven call return after one read. The synchronized blocks being entered are a ConcurrentHashMap by thread; analyze() asks the JVM what each thread waits for.")
@AITestDriven(testLocation = "src/test/java/se/deversity/asynctest/diagnostics/BlockingCleanerActionDetectorTest.java", framework = {AITestDriven.Framework.JUNIT_5}, coverageGoal = 80)
public final class BlockingCleanerActionDetector {

    private static final String REMEDY = "let the action only free the resource, without waiting for anyone, and do "
            + "what may block in close(), which the owner calls on its own thread; or hand it to an executor.";

    /** The class whose {@code run} is the body of every Cleaner's thread, whatever factory made it. */
    private static final String CLEANER_LOOP = "jdk.internal.ref.CleanerImpl";

    /** At most this many distinct findings are kept. */
    private static final int MAX_FINDINGS = 256;

    /** How many watched actions run now, in the whole JVM: the one read a woven call pays otherwise. */
    private static final AtomicInteger RUNNING = new AtomicInteger();

    /** The detector of the watched action the calling thread is running. */
    private static final ThreadLocal<BlockingCleanerActionDetector> WATCHING = new ThreadLocal<>();

    /**
     * The threads running a watched action now, with its detector, so a thread releasing a monitor
     * can ask whether one of them waits for it (#2243). Each entry lives as long as its action.
     */
    private static final Map<Thread, BlockingCleanerActionDetector> ACTING = new IdentityMap<>();

    private final Map<Finding, LongAdder> findings = new ConcurrentHashMap<>();

    /** The {@code synchronized} block each Cleaner's thread is entering now; a thread enters one at a time. */
    private final Map<Thread, Entering> entering = new IdentityMap<>();

    /**
     * For each Cleaner's thread, the JVM's count of its blocks when a wait of it was last counted
     * through {@link #wovenMonitorReleasing}: a wait two holders release in turn is one wait. An entry
     * lasts as long as the thread's action.
     */
    private final Map<Thread, Long> countedWaits = new IdentityMap<>();

    /**
     * For each Cleaner's thread, the identity hash of the monitor a woven {@code synchronized} block
     * last probed in {@link #enter}, until the thread releases it or probes another: the block's real
     * entry comes after the probe, and a wait there is the block's, which the probe judged.
     */
    private final Map<Thread, Integer> probed = new IdentityMap<>();

    /**
     * A {@code synchronized} block a Cleaner's thread is entering: a finding if it has to wait.
     *
     * @param monitor the identity hash of the monitor, which is how the JVM names the one a thread waits for
     */
    private record Entering(int monitor, Finding finding) {

        /** {@return whether {@code thread} waits for this very monitor}, and not for one a class load takes */
        boolean keepsWaiting(Thread thread) {
            ThreadInfo info = Threads.BEAN.getThreadInfo(thread.threadId());
            LockInfo wanted = info == null || info.getThreadState() != Thread.State.BLOCKED ? null : info.getLockInfo();
            return wanted != null && wanted.getIdentityHashCode() == monitor;
        }
    }

    /** Asked only inside a watched action, so a run without one never loads the management classes. */
    private static final class Threads {
        static final ThreadMXBean BEAN = ManagementFactory.getThreadMXBean();
    }

    /** One blocking call, at one place in the code, on one Cleaner's thread. */
    private record Finding(String operation, String place, String thread) {
    }

    /**
     * A registered action. It holds the detector weakly: an action stays registered for as long as
     * its object lives, which may be the life of the JVM.
     */
    private record WatchedAction(Runnable action, WeakReference<BlockingCleanerActionDetector> detectorRef)
            implements Runnable {

        @Override
        public void run() {
            BlockingCleanerActionDetector detector = detectorRef.get();
            if (detector == null) {
                action.run();
                return;
            }
            BlockingCleanerActionDetector before = WATCHING.get(); // an action may clean another object
            Thread self = Thread.currentThread();
            WATCHING.set(detector);
            ACTING.put(self, detector); // the inner action's, as WATCHING is
            RUNNING.incrementAndGet();
            try {
                action.run();
            } finally {
                RUNNING.decrementAndGet();
                detector.countedWaits.remove(self);
                detector.probed.remove(self);
                if (before == null) {
                    ACTING.remove(self);
                    WATCHING.remove();
                } else {
                    ACTING.put(self, before);
                    WATCHING.set(before);
                }
            }
        }
    }

    /**
     * Wraps an action a woven {@code Cleaner.register} is about to register, so the woven calls it
     * makes reach this detector.
     *
     * @param action the action the code under test registers
     * @return an action that runs it
     */
    @API(status = Status.INTERNAL)
    public Runnable watch(Runnable action) {
        return new WatchedAction(action, new WeakReference<>(this));
    }

    /** {@return whether any watched action is running, so a caller can skip finding out more} */
    @API(status = Status.INTERNAL)
    public static boolean anyActionRuns() {
        return RUNNING.get() > 0;
    }

    /**
     * Takes a blocking call the agent saw on the calling thread, about to be made. Outside a watched
     * action it returns at once.
     *
     * @param operation the call, for the report
     */
    @API(status = Status.INTERNAL)
    public static void wovenBlocking(String operation) {
        if (anyActionRuns()) {
            BlockingCleanerActionDetector detector = WATCHING.get();
            if (detector != null) {
                detector.recordBlockingCall(operation);
            }
        }
    }

    /**
     * Takes a {@code synchronized} block the calling thread is about to enter (#2237). Outside a
     * watched action it returns at once.
     *
     * @param monitor the object whose monitor it enters
     */
    @API(status = Status.INTERNAL)
    public static void wovenMonitorEnter(@Nullable Object monitor) {
        if (anyActionRuns() && monitor != null) {
            BlockingCleanerActionDetector detector = WATCHING.get();
            if (detector != null && !Thread.holdsLock(monitor)) {
                detector.enter(monitor);
            }
        }
    }

    /**
     * Takes a monitor the calling thread is about to release, from the end of a woven
     * {@code synchronized} method or block, while it still holds it (#2243). A Cleaner's thread that
     * waits to enter a {@code synchronized} method is past every woven instruction before the wait
     * ends, since the method takes its monitor from a flag, so the wait is found from the holder's
     * side: a thread running a watched action that the JVM reports blocked on this very monitor.
     * Outside a watched action it returns after one read.
     *
     * @param monitor the monitor about to be released
     */
    @API(status = Status.INTERNAL)
    public static void wovenMonitorReleasing(@Nullable Object monitor) {
        if (anyActionRuns() && monitor != null) {
            Thread releasing = Thread.currentThread();
            BlockingCleanerActionDetector own = ACTING.get(releasing);
            if (own != null) {
                own.released(releasing, monitor);
            }
            ACTING.forEach((thread, detector) -> {
                if (thread != releasing // NOPMD CompareObjectsWithEquals - the same thread, by identity
                        && thread.getState() == Thread.State.BLOCKED) {
                    detector.blockedBehind(thread, monitor);
                }
            });
        }
    }

    /** A Cleaner's thread leaving the monitor its last probe named: a later wait for it is no block's. */
    private void released(Thread thread, Object monitor) {
        probed.remove(thread, System.identityHashCode(monitor));
    }

    /**
     * Counts {@code thread}'s wait for {@code monitor}, if the JVM names that monitor, the thread is a
     * Cleaner's, the wait is to enter a {@code synchronized} method, and it is not one counted
     * already. The cheap looks come first: the stack is read only for a new wait on this monitor.
     */
    private void blockedBehind(Thread thread, Object monitor) {
        int hash = System.identityHashCode(monitor);
        if (entering.containsKey(thread) || Integer.valueOf(hash).equals(probed.get(thread))) {
            return; // a woven block's entry, which enter() judges
        }
        ThreadInfo info = Threads.BEAN.getThreadInfo(thread.threadId());
        LockInfo wanted = info == null || info.getThreadState() != Thread.State.BLOCKED ? null : info.getLockInfo();
        if (wanted == null || wanted.getIdentityHashCode() != hash) {
            return; // not this monitor: a class load's, or one an unwoven holder has
        }
        Long counted = countedWaits.get(thread);
        if (counted != null && counted == info.getBlockedCount()) {
            return; // this wait, already counted when another holder let go
        }
        ThreadInfo deep = Threads.BEAN.getThreadInfo(thread.threadId(), Integer.MAX_VALUE);
        StackTraceElement[] trace = deep == null ? new StackTraceElement[0] : deep.getStackTrace();
        if (trace.length == 0 || "java.lang.Object".equals(trace[0].getClassName())
                || !onACleanersLoop(trace)) {
            return; // a wait() taking its monitor back, which the woven wait already reported
        }
        countedWaits.put(thread, info.getBlockedCount());
        MethodWait wait = MethodWait.of(trace);
        count(new Finding(wait.operation(), wait.place(), thread.getName()));
    }

    /**
     * A wait to enter a {@code synchronized} method, for a report.
     *
     * @param operation names the method
     * @param place     where it was called
     */
    record MethodWait(String operation, String place) {

        /**
         * {@return the wait of the thread with that stack} The blocked frame is the method's own, at no line yet: it names the
         * method, and the place is the first frame of the user's after it, never in this library or the JDK.
         */
        static MethodWait of(StackTraceElement[] trace) {
            StackTraceElement callee = trace[0];
            StackTraceElement at = callee;
            for (int i = 1; i < trace.length; i++) {
                if (isUsers(trace[i].getClassName())) {
                    at = trace[i];
                    break;
                }
            }
            String name = callee.getClassName().substring(callee.getClassName().lastIndexOf('.') + 1)
                    + "." + callee.getMethodName();
            return new MethodWait("synchronized method " + name + " (held by another thread)",
                    SiteCapture.Site.of(at).render());
        }
    }

    /** {@return whether a frame of {@code cls} is the user's: not the JDK's, nor this library's} */
    static boolean isUsers(String cls) {
        return !cls.startsWith("java.") && !cls.startsWith("javax.") && !cls.startsWith("jdk.")
                && !cls.startsWith("sun.") && !cls.startsWith("com.sun.") && !SiteCapture.isFrameworkClass(cls);
    }

    /** {@return whether {@code trace} runs inside a Cleaner's loop} */
    private static boolean onACleanersLoop(StackTraceElement[] trace) {
        for (StackTraceElement frame : trace) {
            if (CLEANER_LOOP.equals(frame.getClassName()) && "run".equals(frame.getMethodName())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Enters and leaves {@code monitor}, which the calling thread is about to enter anyway, and
     * {@return whether it had to wait}. No call names a monitor's owner, but the JVM counts how often a thread
     * blocked on entering one, and between the two looks this is the only one it enters. A look before
     * them loads the classes a look needs: two threads loading them at once block each other, and that
     * wait was counted for a monitor that was free.
     *
     * @param monitor a monitor the calling thread, which is no virtual one, does not hold: the JVM counts no virtual thread's blocks
     */
    static boolean hasToWaitFor(Object monitor) {
        Thread thread = Thread.currentThread();
        timesBlocked(thread);
        long before = timesBlocked(thread);
        synchronized (monitor) {
            return timesBlocked(thread) > before;
        }
    }

    /** Asks whether the Cleaner's thread has to wait for {@code monitor}, and is known to be entering it meanwhile. */
    private void enter(Object monitor) {
        Thread thread = Thread.currentThread();
        if (thread.isVirtual() || !onACleanersThread()) { // the JVM counts no virtual thread's blocks
            return;
        }
        Entering now = new Entering(System.identityHashCode(monitor),
                finding("synchronized (held by another thread)"));
        boolean waited;
        probed.put(thread, now.monitor());
        entering.put(thread, now);
        try {
            waited = hasToWaitFor(monitor);
        } finally {
            entering.remove(thread);
        }
        if (waited) {
            count(now.finding());
        }
    }

    private static long timesBlocked(Thread thread) {
        ThreadInfo info = Threads.BEAN.getThreadInfo(thread.threadId());
        return info == null ? 0 : info.getBlockedCount();
    }

    /**
     * Records that the calling thread is about to block; ignored unless it is a Cleaner's thread.
     *
     * @param operation the call, for the report, such as {@code "CountDownLatch.await"};
     *                  {@code null} is ignored
     */
    public void recordBlockingCall(@Nullable String operation) {
        if (operation == null || !onACleanersThread()) {
            return;
        }
        count(finding(operation));
    }

    /** {@return {@code operation} at the place the calling thread is, on that thread} */
    private static Finding finding(String operation) {
        String place = SiteCapture.capture().map(SiteCapture.Site::render).orElse("an unknown place");
        return new Finding(operation, place, Thread.currentThread().getName());
    }

    private void count(Finding finding) {
        LongAdder calls = findings.get(finding);
        if (calls == null) {
            if (findings.size() >= MAX_FINDINGS) {
                return;
            }
            calls = findings.computeIfAbsent(finding, f -> new LongAdder());
        }
        calls.increment();
    }

    /** {@return whether the calling thread is inside a Cleaner's loop}, as opposed to a {@code clean()} call */
    private static boolean onACleanersThread() {
        return StackWalker.getInstance().walk(frames -> frames.anyMatch(
                f -> CLEANER_LOOP.equals(f.getClassName()) && "run".equals(f.getMethodName())));
    }

    /**
     * Judges the calls recorded during the run.
     *
     * @return the Cleaner actions that blocked the Cleaner's thread
     */
    public Report analyze() {
        Report r = new Report();
        Map<Finding, Long> counted = new HashMap<>();
        findings.forEach((finding, calls) -> counted.put(finding, calls.sum()));
        entering.forEach((thread, now) -> { // one that never gets in is never counted above
            if (now.keepsWaiting(thread)) {
                counted.merge(now.finding(), 1L, Long::sum);
            }
        });
        counted.entrySet().stream()
                .sorted(Map.Entry.comparingByKey(java.util.Comparator.comparing(Finding::toString)))
                .forEach(entry -> {
                    Finding f = entry.getKey();
                    long calls = entry.getValue();
                    ReportSections.addFinding(r.violations, r.structuredViolations, "BlockingCleanerAction",
                            IssueSeverity.MEDIUM,
                            String.format("%s at %s blocked '%s', the one thread its Cleaner runs every action on "
                                            + "(%d time%s). Until it returns, no other object registered with that "
                                            + "Cleaner is cleaned.",
                                    f.operation(), f.place(), f.thread(), calls, calls == 1 ? "" : "s"),
                            Map.of("operation", f.operation(), "location", f.place(), "thread", f.thread(),
                                    "calls", calls));
                });
        return DetectorFailurePolicy.checkedReport(this, r);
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
            return ReportSections.findingsText("BLOCKING CLEANER ACTION", violations, REMEDY);
        }
    }
}
