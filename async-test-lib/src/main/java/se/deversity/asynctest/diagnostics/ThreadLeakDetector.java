package se.deversity.asynctest.diagnostics;

import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;

/**
 * Detects thread leaks in concurrent code.
 *
 * Thread leaks occur when threads are created but never terminated, leading to
 * resource exhaustion and memory leaks. This is common with:
 * - {@code new Thread().start()} without corresponding join()
 * - Executor services not properly shut down
 * - Background threads that outlive their intended lifecycle
 *
 * <p>The detector tracks thread creation and termination events, then reports
 * threads that were started but never joined or terminated at test completion.
 *
 * <p>With the agent attached no recording call is needed: every woven {@code Thread.start} is
 * recorded through {@code AgentThreadHooks}, and analysis asks each started thread whether it is
 * still alive, so the start is the only event the agent has to supply (#1056).
 *
 * <p>Usage:
 * <pre>{@code
 * @AsyncTest(threads = 4, includes = DetectorType.THREAD_LEAKS)
 * void testThreadLeak() {
 *     Thread backgroundThread = new Thread(() -> {
 *         while (!Thread.interrupted()) {
 *             // work
 *         }
 *     });
 *     AsyncTestContext.threadLeakDetector()
 *         .recordThreadStart(backgroundThread, "background-worker");
 *     backgroundThread.start();
 *
 *     // ... test logic ...
 *
 *     backgroundThread.interrupt();
 *     AsyncTestContext.threadLeakDetector()
 *         .recordThreadEnd(backgroundThread);
 * }
 * }</pre>
 *
 * <p>Automatic detection mode also monitors {@code Thread.activeCount()}
 * growth across invocations to detect leaked threads.
 *
 * <p>Analysis runs before the test's {@code @AfterEach} methods, so in a class that declares one the
 * runner holds the "still alive" verdict ({@link #holdAliveUntilTeardown()}) and asks again once
 * they have run ({@link #analyzeAfterTeardown()}): a thread the test's own teardown stops, such as a
 * worker of a fixture-owned pool, is not reported (#1576), as an executor closed there is not
 * (#996).
 */
public class ThreadLeakDetector implements RoundScoped {

    private static final class ThreadState {
        final String name;
        final long startTime;
        final StackTraceElement[] creationStack;
        // Descriptive name (above) is captured at registration and is all the report
        // needs once terminated, so the Thread itself can be dropped below without
        // losing any information reports rely on.
        volatile @Nullable Thread thread;
        volatile boolean terminated = false;

        /** The round the thread was started in, {@code 0} before the first round began. */
        final int round;

        ThreadState(Thread thread, String name, int round) {
            this.thread = thread;
            this.name = name;
            this.startTime = System.currentTimeMillis();
            this.creationStack = Thread.currentThread().getStackTrace();
            this.round = round;
        }
    }

    /**
     * Allowed slack between the initial and current active thread count before
     * auto mode reports a leak. JVM housekeeping threads (GC, JIT compiler, etc.)
     * can transiently come and go, so a small variance is tolerated to avoid
     * false positives.
     */
    private static final int THREAD_COUNT_VARIANCE_ALLOWANCE = 2;

    /**
     * Keyed by thread id, not by identity hash (#564). An identity hash is not unique, so a
     * colliding thread overwrote another thread's state and hid its leak. The id is unique for
     * the thread's lifetime, and unlike an identity key it holds no reference, which this map must
     * not do: {@link #recordThreadEnd} drops the Thread so a finished one can be collected.
     */
    private final Map<Long, ThreadState> trackedThreads = new ConcurrentHashMap<>();
    private final AtomicInteger initialThreadCount = new AtomicInteger(0);

    /** How many rounds have begun: none when the detector is used outside a run. */
    private final AtomicInteger rounds = new AtomicInteger();
    private volatile int maxThreadCount = 0;
    private volatile boolean enabled = true;
    private volatile boolean autoMode = false;

    /** Whether {@link #analyzeLeaks()} holds "still alive" verdicts until teardown has run. */
    private volatile boolean holdUntilTeardown;

    /** The tracked threads {@link #analyzeLeaks()} found alive while holding. */
    private final List<ThreadState> heldUntilTeardown = new CopyOnWriteArrayList<>();

    /**
     * How long {@link #analyzeAfterTeardown()} waits, in all, for the held threads to finish: a
     * teardown that signals its workers to stop without joining them leaves each a moment to exit.
     */
    private static final long TEARDOWN_GRACE_MILLIS = 200;

    /**
     * Enable automatic thread counting mode.
     * Monitors Thread.activeCount() growth across invocations.
     */
    public void enableAutoMode() {
        this.autoMode = true;
        initialThreadCount.set(Thread.activeCount());
        maxThreadCount = Thread.activeCount();
    }

    /**
     * Record a thread start for tracking.
     *
     * @param thread the thread that was started
     * @param name a descriptive name for reporting
     */
    public void recordThreadStart(Thread thread, String name) {
        if (!enabled || thread == null) {
            return;
        }
        trackedThreads.put(thread.threadId(), new ThreadState(thread, name, rounds.get()));
        int currentCount = Thread.activeCount();
        if (currentCount > maxThreadCount) {
            maxThreadCount = currentCount;
        }
    }

    /**
     * Counts the round beginning, so that a creation site that started threads in one round of
     * several can be told from one that starts them on every call (#1963).
     */
    @Override
    public void markInvocationStart() {
        rounds.incrementAndGet();
    }

    /**
     * Record a thread ending normally.
     *
     * @param thread the thread that is ending
     */
    public void recordThreadEnd(Thread thread) {
        if (!enabled || thread == null) {
            return;
        }
        ThreadState state = trackedThreads.get(thread.threadId());
        if (state != null) {
            state.terminated = true;
            // Drop the strong Thread reference now that it's accounted for; the
            // descriptive name was captured at registration time so reports remain accurate.
            state.thread = null;
        }
    }

    /**
     * Internal: makes {@link #analyzeLeaks()} hold back the "still alive" verdict for
     * {@link #analyzeAfterTeardown()}, because a test class may stop the thread in
     * {@code @AfterEach}, which JUnit runs after the test method and so after analysis (#1576). The
     * runner calls it only where something will call {@link #analyzeAfterTeardown()}.
     *
     * @since 1.15.0
     */
    public void holdAliveUntilTeardown() {
        holdUntilTeardown = true;
    }

    /**
     * Internal: the "still alive" findings {@link #analyzeLeaks()} held back, for the threads still
     * alive now that the test's {@code @AfterEach} methods have run (#1576). Waits up to
     * {@value #TEARDOWN_GRACE_MILLIS} ms in all for them to finish first. It keeps holding the threads
     * it reports, so a later call, once the class's {@code @AfterAll} methods have run, asks about
     * those again (#2080).
     *
     * @return report of the threads that teardown did not stop either
     * @since 1.15.0
     */
    public ThreadLeakReport analyzeAfterTeardown() {
        List<ThreadLeakEvent> leaks = new ArrayList<>();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TEARDOWN_GRACE_MILLIS);
        Set<StackTraceElement> oneRound = sitesOfOneRound();
        List<ThreadState> stillAlive = new ArrayList<>();
        for (ThreadState state : heldUntilTeardown) {
            Thread trackedThread = state.thread;
            if (state.terminated || trackedThread == null || !awaitEnd(trackedThread, deadline)) {
                continue;
            }
            stillAlive.add(state);
            leaks.add(new ThreadLeakEvent(state.name, trackedThread, state.startTime, state.creationStack,
                    "Thread started but never terminated (still alive after the test's @AfterEach)",
                    startedInOneRound(state, oneRound)));
        }
        heldUntilTeardown.retainAll(stillAlive);
        holdUntilTeardown = false;
        ThreadLeakReport report = new ThreadLeakReport(leaks, trackedThreads.size(),
                (int) trackedThreads.values().stream().filter(s -> s.terminated).count(), maxThreadCount, autoMode);
        report.fillStructuredViolations();
        return DetectorFailurePolicy.checkedReport(this, report);
    }

    /** {@return whether {@code thread} is still alive once the shared grace up to {@code deadline} is spent} */
    private static boolean awaitEnd(Thread thread, long deadline) {
        long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
        if (remaining > 0 && thread.isAlive()) {
            try {
                thread.join(remaining);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        return thread.isAlive();
    }

    /**
     * Analyze thread usage and detect leaks.
     *
     * @return a report of thread leaks detected
     */
    public ThreadLeakReport analyzeLeaks() {
        if (!enabled) {
            ThreadLeakReport report801 = new ThreadLeakReport(List.of(), 0, 0, 0, false);
            report801.fillStructuredViolations();
            return DetectorFailurePolicy.checkedReport(this, report801);
        }

        List<ThreadLeakEvent> leaks = new ArrayList<>();
        // What this call holds replaces what an earlier one held, so analyzeLeaks() stays
        // idempotent while holding (#1601).
        heldUntilTeardown.clear();

        // Check tracked threads
        Set<StackTraceElement> oneRound = sitesOfOneRound();
        for (ThreadState state : trackedThreads.values()) {
            if (!state.terminated) {
                // Snapshot the volatile reference once: a concurrent recordThreadEnd()
                // could otherwise null it out between the terminated check and this read.
                Thread trackedThread = state.thread;
                if (trackedThread != null && trackedThread.isAlive() && holdUntilTeardown) {
                    // Teardown may still stop it; analyzeAfterTeardown() asks again (#1576).
                    heldUntilTeardown.add(state);
                } else if (trackedThread != null && trackedThread.isAlive()) {
                    leaks.add(new ThreadLeakEvent(
                        state.name,
                        trackedThread,
                        state.startTime,
                        state.creationStack,
                        "Thread started but never terminated (still alive)",
                        startedInOneRound(state, oneRound)
                    ));
                }
            }
        }

        // Auto mode: check thread count growth
        if (autoMode) {
            int currentCount = Thread.activeCount();
            if (currentCount > initialThreadCount.get() + THREAD_COUNT_VARIANCE_ALLOWANCE) {
                leaks.add(new ThreadLeakEvent(
                    "global-thread-count",
                    null,
                    System.currentTimeMillis(),
                    null,
                    String.format("Active thread count grew from %d to %d (possible thread leak)",
                        initialThreadCount.get(), currentCount)
                ));
            }
        }

        ThreadLeakReport report801 = new ThreadLeakReport(
            leaks,
            trackedThreads.size(),
            (int) trackedThreads.values().stream().filter(s -> s.terminated).count(),
            maxThreadCount,
            autoMode
        );
        report801.fillStructuredViolations();
        return DetectorFailurePolicy.checkedReport(this, report801);
    }

    /**
     * {@return the creation sites whose every thread was started in one round of a run of two or
     * more, or none outside a run}
     *
     * <p>A lazily built process-wide thread, a watchdog, a selector or a timer, is started by the
     * first use of its owner and reused by every later one, so its site starts threads in one round
     * and never again; a body that leaks a thread per call starts one at the same site in every
     * round (#1963). With one round the two look the same, so nothing is returned.
     */
    private Set<StackTraceElement> sitesOfOneRound() {
        if (rounds.get() < 2) {
            return Set.of();
        }
        Map<StackTraceElement, Integer> roundOf = new HashMap<>();
        Set<StackTraceElement> several = new HashSet<>();
        for (ThreadState state : trackedThreads.values()) {
            StackTraceElement site = SiteCapture.firstUserFrame(state.creationStack);
            if (site == null) {
                continue;
            }
            Integer seen = roundOf.putIfAbsent(site, state.round);
            if (seen != null && seen != state.round) {
                several.add(site);
            }
        }
        Set<StackTraceElement> once = new HashSet<>(roundOf.keySet());
        once.removeAll(several);
        return once;
    }

    /** {@return whether {@code state}'s creation site is one of {@code oneRound}} */
    private static boolean startedInOneRound(ThreadState state, Set<StackTraceElement> oneRound) {
        if (oneRound.isEmpty()) {
            return false;
        }
        StackTraceElement site = SiteCapture.firstUserFrame(state.creationStack);
        return site != null && oneRound.contains(site);
    }

    /**
     * Analyze thread usage and detect leaks.
     *
     * @return a report of thread leaks detected
     */
    public ThreadLeakReport analyze() {
        return analyzeLeaks();
    }

    /**
     * Clear all tracked thread data.
     */
    public void clear() {
        trackedThreads.clear();
        maxThreadCount = 0;
    }
    /**
     * Disable.
     */
    public void disable() {
        this.enabled = false;
    }

    /**
     * A thread leak event.
     */
    public static class ThreadLeakEvent {
        /** Label identifying the sleeping thread in the report. */
        public final String threadName;
        /** The thread being tracked; cleared once it terminates. */
        public final @Nullable Thread thread;
        /** When the thread was started, in nanoseconds. */
        public final long startTime;
        public final StackTraceElement @Nullable [] creationStack;
        /** Why the thread was flagged, shown in the report. */
        public final String reason;

        /**
         * Whether a daemon thread was started while a class was being initialized: a clock, a
         * flusher or an I/O thread that belongs to the class and lives for the JVM by design, not to
         * the test that happened to load the class first (#1963).
         */
        final boolean processWide;

        /**
         * Whether that daemon was instead started by a first use only: its creation site started
         * threads in one round of several and none after, as a lazily built watchdog, selector or
         * timer does (#1963).
         */
        final boolean firstUseOnly;

        ThreadLeakEvent(String threadName, @Nullable Thread thread, long startTime,
                       StackTraceElement @Nullable [] creationStack, String reason) {
            this(threadName, thread, startTime, creationStack, reason, false);
        }

        ThreadLeakEvent(String threadName, @Nullable Thread thread, long startTime,
                       StackTraceElement @Nullable [] creationStack, String reason,
                       boolean startedInOneRound) {
            this.threadName = threadName;
            this.thread = thread;
            this.startTime = startTime;
            this.creationStack = creationStack;
            this.reason = reason;
            boolean daemon = thread != null && thread.isDaemon();
            boolean inInitializer = daemon && startedInStaticInitializer(creationStack);
            this.firstUseOnly = daemon && !inInitializer && startedInOneRound;
            this.processWide = inInitializer || firstUseOnly;
        }

        private static boolean startedInStaticInitializer(StackTraceElement @Nullable [] stack) {
            if (stack == null) {
                return false;
            }
            for (StackTraceElement frame : stack) {
                if ("<clinit>".equals(frame.getMethodName())) {
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * Report of thread leak analysis.
     */
    public static class ThreadLeakReport implements GradedFindings {
        private final List<ThreadLeakEvent> leaks;
        private final int totalTracked;
        private final int terminated;
        private final int maxThreadCount;
        private final boolean autoMode;

        ThreadLeakReport(List<ThreadLeakEvent> leaks, int totalTracked, int terminated,
                        int maxThreadCount, boolean autoMode) {
            this.leaks = leaks;
            this.totalTracked = totalTracked;
            this.terminated = terminated;
            this.maxThreadCount = maxThreadCount;
            this.autoMode = autoMode;
        }

        /**
         * {@return whether there are issues}
         */
        public boolean hasIssues() {
            return !leaks.isEmpty();
        }

        /**
         * {@return the leaks}
         */
        public List<ThreadLeakEvent> getLeaks() {
            return List.copyOf(leaks);
        }

        /**
         * One grade per finding, set by the path that produced it (#754).
         *
         * <p>A tracked thread the test started, never recorded as ended, and that
         * {@link Thread#isAlive()} still answers for is a {@link TrustTier#VERDICT} on
         * {@link DetectorTrust.Evidence#OBSERVED} evidence; it is the only path that carries its
         * {@link Thread}, except a daemon a static initializer started, or one whose creation site
         * started threads in only one round of several, the first use of a lazily built thread,
         * which is a {@link TrustTier#PROMPT} (#1963). Growth of {@link Thread#activeCount()} in the opt-in auto mode counts every
         * thread in the group, the test's or not, so it stays a {@link TrustTier#PROMPT}; before
         * this the whole detector was rated by it. Every grade keeps the severity the gate has
         * always read for this report.
         */
        @Override
        public List<GradedFindings.Grade> grades() {
            if (leaks.isEmpty()) {
                return List.of();
            }
            IssueSeverity severity = DetectorDefaultSeverity.of(ThreadLeakDetector.class.getSimpleName(), toString());
            List<GradedFindings.Grade> out = new ArrayList<>(leaks.size());
            for (ThreadLeakEvent leak : leaks) {
                // A daemon a static initializer started is the class's own, not the test's: a prompt (#1963).
                boolean tracked = leak.thread != null && !leak.processWide;
                out.add(new GradedFindings.Grade(severity,
                        tracked ? TrustTier.VERDICT : TrustTier.PROMPT,
                        leak.threadName + ": " + leak.reason + processWideNote(leak),
                        tracked ? DetectorTrust.Evidence.OBSERVED : DetectorTrust.Evidence.HEURISTIC));
            }
            return List.copyOf(out);
        }

        /** {@return why {@code leak} is graded a prompt, or nothing when it is not} */
        private static String processWideNote(ThreadLeakEvent leak) {
            if (leak.firstUseOnly) {
                return " (a daemon its site started in one round only, on first use, as a lazily built"
                        + " process-wide thread is, so it lives for the JVM; check that it is meant to)";
            }
            return leak.processWide
                    ? " (a daemon started by a static initializer, so it belongs to the class and lives for the JVM; check that it is meant to)"
                    : "";
        }

        /** The findings as Violations, at the severity the text resolved to (#801). */
        public final List<Violation> structuredViolations = new ArrayList<>();

        /** Adds a Violation per finding, worded as its text line (#801); called once before the report is returned. */
        void fillStructuredViolations() {
            if (!hasIssues()) {
                return;
            }
            // The severity the failOn gate read from this text before #801: a marker in it,
            // else the value DetectorDefaultSeverity declared for the detector.
            IssueSeverity severity = IssueSeverity.markedIn(toString()).orElse(IssueSeverity.MEDIUM);
            for (ThreadLeakEvent leak : leaks) {
                structuredViolations.add(new Violation("ThreadLeaks", severity,
                        leak.threadName + ": " + leak.reason, List.of(), Map.of(), Instant.now()));
            }
        }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder();
            sb.append("ThreadLeakReport:\n");
            sb.append("  Mode: ").append(autoMode ? "Automatic" : "Manual").append("\n");
            sb.append("  Total tracked: ").append(totalTracked).append("\n");
            sb.append("  Terminated: ").append(terminated).append("\n");
            sb.append("  Max thread count: ").append(maxThreadCount).append("\n");

            if (leaks.isEmpty()) {
                sb.append("  Status: No thread leaks detected ✓\n");
            } else {
                sb.append("  THREAD LEAKS DETECTED:\n");
                for (int i = 0; i < leaks.size(); i++) {
                    ThreadLeakEvent leak = leaks.get(i);
                    sb.append("  [").append(i + 1).append("] ").append(leak.threadName).append("\n");
                    sb.append("      Reason: ").append(leak.reason).append("\n");
                    if (leak.thread != null) {
                        sb.append("      State: ").append(leak.thread.getState()).append("\n");
                        sb.append("      ID: ").append(leak.thread.threadId()).append("\n");
                    }
                    List<StackTraceElement> frames = SiteCapture.userFrames(leak.creationStack, 3);
                    if (!frames.isEmpty()) {
                        sb.append("      Created at:\n");
                        for (StackTraceElement frame : frames) {
                            sb.append("        at ").append(frame).append("\n");
                        }
                    }
                    sb.append("      Why: Threads that outlive the test consume OS resources (stack memory, file descriptors) and may\n");
                    sb.append("           interfere with subsequent tests by writing to shared state, holding locks, or preventing JVM exit.\n");
                    sb.append("      Fix:\n");
                    sb.append("        - Daemon threads: set thread.setDaemon(true) so the JVM terminates them automatically on exit\n");
                    sb.append("        - Managed threads: call thread.join() or executor.shutdown() + awaitTermination() in a finally block\n");
                    sb.append("        - Use try-with-resources if the executor implements AutoCloseable (Java 19+ ExecutorService)\n");
                    sb.append("        - Pass a stop signal via a volatile boolean or interrupt: thread.interrupt() + check Thread.interrupted()\n");
                }
            }
            return sb.toString();
        }
    }
}
