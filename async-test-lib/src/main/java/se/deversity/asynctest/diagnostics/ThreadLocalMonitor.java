package se.deversity.asynctest.diagnostics;

import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jspecify.annotations.Nullable;

/**
 * Monitors ThreadLocal lifecycle usage to detect leaks and poor cleanup.
 */
public class ThreadLocalMonitor implements RoundScoped {

    /** Labels for objects the test gave no name, numbered per kind within this detector (#860). */
    private final UnnamedLabels unnamedLabels = new UnnamedLabels();

    /** Distinct ThreadLocal values one thread may retain before it is reported accumulating (#756). */
    private static final int RETAINED_VALUES_THRESHOLD = 5;

    private static class ThreadLocalState {
        final String threadLocalName;
        /** Threads that touched this thread-local in the round in progress; folded at each round start. */
        final Set<Long> threadsThatUsed = ConcurrentHashMap.newKeySet();
        /**
         * Threads that set or read this thread-local in the round in progress and have not
         * removed it since. A value lives in one thread's map, so only that thread's
         * {@code remove()} clears it: one flag for the whole run let a remove on one thread, or
         * in one round, stand in for every other (#565).
         */
        final Set<Long> holding = ConcurrentHashMap.newKeySet();
        /** The widest single round seen so far, which is what a finding reports. */
        volatile int maxRoundThreads;
        volatile boolean initialized;
        /** Whether any round ended with a thread still holding a value. */
        volatile boolean leftHeld;

        ThreadLocalState(String threadLocalName) {
            this.threadLocalName = threadLocalName;
        }

        /**
         * Folds the round in progress into the per-round maximum and starts the next one.
         *
         * <p>Without this the set accumulated thread ids across the whole run, and
         * {@code useVirtualThreads = true} - the default - gives every body execution a fresh
         * virtual thread with a fresh id. A {@code threads = 8, invocations = 20} run therefore
         * reported 160 threads, which is the number of body executions, not the number of
         * threads the reader configured. Called on the runner thread between rounds, when no
         * worker is running, and once more at analysis for the final round.
         */
        void foldRound() {
            int seen = threadsThatUsed.size();
            if (seen > maxRoundThreads) {
                maxRoundThreads = seen;
            }
            threadsThatUsed.clear();
            if (!holding.isEmpty()) {
                leftHeld = true;
            }
            holding.clear();
        }
    }

    /**
     * Keyed by identity. A bare {@code System.identityHashCode} key merged two thread-locals whose
     * hashes collided into one entry, so one's cleanup covered the other's leak (#564).
     */
    private final Map<ThreadLocal<?>, ThreadLocalState> threadLocals =
            Collections.synchronizedMap(new IdentityHashMap<>());
    /** Per thread, the thread-locals it holds a value for right now: a removed one is not retained. */
    private final Map<Long, Set<ThreadLocalState>> threadLocalsByThread = new ConcurrentHashMap<>();
    private volatile boolean enabled = true;
    /**
     * Records thread local init so it can be analysed at the end of the run.
     *
     * @param threadLocal the thread-local being recorded, tracked by identity
     * @param name a label identifying the thread local in the report
     */
    public void recordThreadLocalInit(ThreadLocal<?> threadLocal, String name) {
        if (!enabled || threadLocal == null) {
            return;
        }

        ThreadLocalState state = threadLocals.computeIfAbsent(threadLocal, ignored -> new ThreadLocalState(
                name == null || name.isBlank() ? unnamedLabels.next("ThreadLocal") : name));
        state.initialized = true;
        recordThreadUsage(state, Thread.currentThread().threadId());
    }
    /**
     * Records thread local access so it can be analysed at the end of the run.
     *
     * @param threadLocal the thread-local being recorded, tracked by identity
     */
    public void recordThreadLocalAccess(ThreadLocal<?> threadLocal) {
        if (!enabled || threadLocal == null) {
            return;
        }

        ThreadLocalState state = threadLocals.computeIfAbsent(threadLocal,
                ignored -> new ThreadLocalState(unnamedLabels.next("ThreadLocal")));
        recordThreadUsage(state, Thread.currentThread().threadId());
    }
    /**
     * Records thread local cleanup so it can be analysed at the end of the run.
     *
     * @param threadLocal the thread-local being recorded, tracked by identity
     */
    public void recordThreadLocalCleanup(ThreadLocal<?> threadLocal) {
        if (!enabled || threadLocal == null) {
            return;
        }

        ThreadLocalState state = threadLocals.get(threadLocal);
        if (state != null) {
            long threadId = Thread.currentThread().threadId();
            state.threadsThatUsed.add(threadId);
            state.holding.remove(threadId);
            Set<ThreadLocalState> held = threadLocalsByThread.get(threadId);
            if (held != null) {
                held.remove(state);
            }
        }
    }

    /**
     * Per thread-local, what pooled tasks did with it (#995): the task that last set it on each
     * thread, which threads two tasks both set it on, and the reads of another task's value.
     */
    private static final class TaskUse {
        final String label;
        /** Thread id to the id of the task that last set the thread-local there. */
        final Map<Long, Long> lastSetter = new ConcurrentHashMap<>();
        /** Whether two tasks on one thread both set it: per-task state, not a per-thread cache. */
        volatile boolean perTask;
        /** Reads in one task of a value another task on that thread set, as report lines. */
        final Set<String> staleReads = ConcurrentHashMap.newKeySet();
        /** Thread id to where the thread-local was last set there, when the agent said (#1828). */
        final Map<Long, String> setAt = new ConcurrentHashMap<>();
        /** Where the values the stale reads saw were set. */
        final Set<String> staleSetAt = ConcurrentHashMap.newKeySet();

        TaskUse(String label) {
            this.label = label;
        }
    }

    private final Map<ThreadLocal<?>, TaskUse> taskUses = Collections.synchronizedMap(new IdentityHashMap<>());

    private TaskUse taskUseOf(ThreadLocal<?> threadLocal) {
        synchronized (taskUses) {
            return taskUses.computeIfAbsent(threadLocal, ignored -> new TaskUse(unnamedLabels.next("ThreadLocal")));
        }
    }

    /**
     * Records a set the agent saw inside a pooled task the run handed over (#995). A thread-local
     * two tasks on one thread both set is per-task state, a request context; one set once per
     * thread and reused is a per-thread cache, which is why a set alone reports nothing.
     *
     * @param threadLocal the thread-local set
     * @param task        the id of the task running on the calling thread
     * @since 1.13.2
     */
    public void agentTaskSet(ThreadLocal<?> threadLocal, long task) {
        agentTaskSet(threadLocal, task, null);
    }

    /**
     * Internal: {@link #agentTaskSet(ThreadLocal, long)} with the place of the woven call, which a
     * stale read of the value then names (#1828).
     *
     * @param threadLocal the thread-local set
     * @param task        the id of the task running on the calling thread
     * @param callSite    where the call is, as the agent wove it, or {@code null}
     * @since 1.17.0
     */
    public void agentTaskSet(ThreadLocal<?> threadLocal, long task, @Nullable String callSite) {
        if (!enabled || threadLocal == null) return;
        TaskUse use = taskUseOf(threadLocal);
        long thread = Thread.currentThread().threadId();
        if (callSite == null) {
            use.setAt.remove(thread);
        } else {
            use.setAt.put(thread, callSite);
        }
        Long previous = use.lastSetter.put(thread, task);
        if (previous != null && previous != task) {
            use.perTask = true;
        }
    }

    /**
     * Records a get the agent saw inside a pooled task (#995): a value an earlier task on this
     * thread set and never removed is a stale read, reported at analysis if the thread-local turns
     * out to be per-task state.
     *
     * @param threadLocal the thread-local read
     * @param task        the id of the task running on the calling thread
     * @since 1.13.2
     */
    public void agentTaskRead(ThreadLocal<?> threadLocal, long task) {
        if (!enabled || threadLocal == null) return;
        TaskUse use;
        synchronized (taskUses) {
            use = taskUses.get(threadLocal);
        }
        if (use == null) return;
        Thread thread = Thread.currentThread();
        Long setter = use.lastSetter.get(thread.threadId());
        if (setter != null && setter != task) {
            use.staleReads.add(thread.getName().isEmpty() ? "#" + thread.threadId() : thread.getName());
            String setAt = use.setAt.get(thread.threadId());
            if (setAt != null) {
                use.staleSetAt.add(setAt);
            }
        }
    }

    /**
     * Records a remove the agent saw (#995): the next task on this thread starts clean.
     *
     * @param threadLocal the thread-local removed
     * @since 1.13.2
     */
    public void agentRemove(ThreadLocal<?> threadLocal) {
        if (!enabled || threadLocal == null) return;
        TaskUse use;
        synchronized (taskUses) {
            use = taskUses.get(threadLocal);
        }
        if (use != null) {
            use.lastSetter.remove(Thread.currentThread().threadId());
        }
    }

    private void recordThreadUsage(ThreadLocalState state, long threadId) {
        state.threadsThatUsed.add(threadId);
        state.holding.add(threadId);
        threadLocalsByThread.computeIfAbsent(threadId, ignored -> ConcurrentHashMap.newKeySet()).add(state);
    }

    private List<ThreadLocalState> states() {
        synchronized (threadLocals) {
            return new ArrayList<>(threadLocals.values());
        }
    }

    /**
     * Marks the start of a new invocation round.
     *
     * <p>Threads are counted per round from here on: a thread that touched the thread-local in
     * an earlier round is not counted together with one from this round, because the harness
     * orders rounds and the two never coexisted. Called by {@code ConcurrencyRunner} before
     * every round; a caller that never calls it measures one round, which is what the manual
     * API did before.
     *
     * @since 1.10.0
     */
    @Override
    public void markInvocationStart() {
        for (ThreadLocalState state : states()) {
            state.foldRound();
        }
    }
    /**
     * Analyses what has been recorded about thread local leaks and builds the report for it.
     *
     * @return the findings this detector collected during the run
     */
    public ThreadLocalReport analyzeThreadLocalLeaks() {
        ThreadLocalReport report = new ThreadLocalReport();

        for (ThreadLocalState state : states()) {
            // The final round has not been folded by a round start.
            state.foldRound();
            int threads = state.maxRoundThreads;

            if (state.initialized && state.leftHeld) {
                report.uncleanedThreadLocals.add(String.format(
                    "%s: accessed by %d thread(s) without remove()",
                    state.threadLocalName,
                    threads
                ));
                if (threads > 1) {
                    // Deliberately not "crossed N reused threads". Under the default
                    // useVirtualThreads = true runner nothing is reused: each body execution
                    // gets its own virtual thread, whose ThreadLocal map dies with it. The
                    // finding is still right - a set with no remove leaks the moment the code
                    // runs on a pooled platform thread - but arguing for it with reuse that did
                    // not happen made the evidence line false. See issue #349.
                    report.likelyLeaks.add(String.format(
                        "%s: set on %d thread(s) with no matching remove(); on a pooled thread "
                        + "the value outlives the task and the next task sees it",
                        state.threadLocalName,
                        threads
                    ));
                }
            }
        }

        List<TaskUse> uses;
        synchronized (taskUses) {
            uses = new ArrayList<>(taskUses.values());
        }
        for (TaskUse use : uses) {
            if (use.perTask && !use.staleReads.isEmpty()) {
                String stale = String.format(
                    "%s: read in a pooled task on %s holding the value an earlier task on that "
                    + "thread set and never removed; tasks set it per request, so the reader "
                    + "acted on another request's state",
                    use.label, String.join(", ", new java.util.TreeSet<>(use.staleReads)));
                report.staleReads.add(stale);
                report.setAt.put(stale, CallSites.of(use.staleSetAt));
            }
        }

        for (Map.Entry<Long, Set<ThreadLocalState>> entry : threadLocalsByThread.entrySet()) {
            if (entry.getValue().size() > RETAINED_VALUES_THRESHOLD) {
                report.threadLocalAccumulation.add(String.format(
                    "Thread %d retained %d distinct ThreadLocal values",
                    entry.getKey(),
                    entry.getValue().size()
                ));
            }
        }

        if (report.hasIssues()) {
            // The severity the failOn gate read from this text before #801: a marker in it,
            // else the value DetectorDefaultSeverity declared for the detector.
            IssueSeverity severity = IssueSeverity.markedIn(report.toString())
                    .orElse(IssueSeverity.MEDIUM);
            for (String finding : report.uncleanedThreadLocals) {
                report.structuredViolations.add(new Violation("ThreadLocalMonitor", severity,
                        finding, List.of(), Map.of(), Instant.now()));
            }
            for (String finding : report.likelyLeaks) {
                report.structuredViolations.add(new Violation("ThreadLocalMonitor", severity,
                        finding, List.of(), Map.of(), Instant.now()));
            }
            for (String finding : report.threadLocalAccumulation) {
                report.structuredViolations.add(new Violation("ThreadLocalMonitor", severity,
                        finding, List.of(), Map.of(), Instant.now()));
            }
            for (String finding : report.staleReads) {
                report.structuredViolations.add(new Violation("ThreadLocalMonitor", severity, finding,
                        report.setAt.getOrDefault(finding, List.of()), Map.of(), Instant.now()));
            }
        }
        return DetectorFailurePolicy.checkedReport(this, report);
    }

    /**
     * Standardized alias for {@link #analyzeThreadLocalLeaks()}.
     *
     * @return the findings this detector collected during the run
     */
    public ThreadLocalReport analyze() {
        return analyzeThreadLocalLeaks();
    }
    /**
     * Clears recorded the observation so this instance can be reused for the next run.
     */
    public void reset() {
        threadLocals.clear();
        threadLocalsByThread.clear();
        taskUses.clear();
    }
    /**
     * Disable.
     */
    public void disable() {
        enabled = false;
    }
    /**
     * Enable.
     */
    public void enable() {
        enabled = true;
    }

    public static class ThreadLocalReport {
        /** Thread-locals never removed before the thread was returned to its pool. */
        public final Set<String> uncleanedThreadLocals = new HashSet<>();
        /** The findings as Violations, at the severity the text resolved to (#801). */
        public final List<Violation> structuredViolations = new ArrayList<>();
        /** Thread-locals set by more than one thread in a round and never removed. */
        public final Set<String> likelyLeaks = new HashSet<>();
        /** Thread-locals whose stored value grew across reused threads. */
        public final Set<String> threadLocalAccumulation = new HashSet<>();
        /** Per-task thread-locals a pooled task read while they held another task's value (#995). */
        public final Set<String> staleReads = new HashSet<>();
        /** Where the value a stale read saw was set, when the agent said (#1828). */
        final Map<String, List<SiteCapture.Site>> setAt = new java.util.HashMap<>();

        /**
         * {@return whether there are issues}
         */
        public boolean hasIssues() {
            return !uncleanedThreadLocals.isEmpty()
                || !likelyLeaks.isEmpty()
                || !threadLocalAccumulation.isEmpty()
                || !staleReads.isEmpty();
        }

        @Override
        public String toString() {
            if (!hasIssues()) {
                return "No ThreadLocal leaks detected.";
            }

            StringBuilder sb = new StringBuilder("THREADLOCAL LEAK RISKS DETECTED:\n");
            if (!staleReads.isEmpty()) {
                sb.append("\nRead by the next task on a pooled thread:\n");
                for (String read : staleReads) {
                    CallSites.print(sb, "  ", read, "set", setAt.get(read));
                }
            }
            if (!likelyLeaks.isEmpty()) {
                sb.append("\nSet without remove(), on more than one thread:\n");
                for (String leak : likelyLeaks) {
                    sb.append("  - ").append(leak).append('\n');
                }
            }
            if (!uncleanedThreadLocals.isEmpty()) {
                sb.append("\nMissing cleanup:\n");
                for (String issue : uncleanedThreadLocals) {
                    sb.append("  - ").append(issue).append('\n');
                }
            }
            if (!threadLocalAccumulation.isEmpty()) {
                sb.append("\nAccumulation hotspots:\n");
                for (String accumulation : threadLocalAccumulation) {
                    sb.append("  - ").append(accumulation).append('\n');
                }
            }
            sb.append("\nFix: pair ThreadLocal.set/get with remove() in finally blocks");
            return sb.toString();
        }
    }
}
