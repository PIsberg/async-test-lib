package se.deversity.asynctest.diagnostics;

import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import java.time.Instant;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.ToLongFunction;

import org.jspecify.annotations.Nullable;

/**
 * Says what a worker was doing when its round timed out, and reads snapshots a body takes itself.
 *
 * <p><strong>The runner's feed: a round that timed out.</strong> A livelock is a body that does not
 * finish, so the one observation that can show it is that the body did not finish. The runner marks
 * each worker in and out of its body ({@link #workerEnteredBody}, {@link #workerLeftBody}) and calls
 * {@link #roundTimedOut()} before it interrupts anyone. A worker still in its body then is sampled
 * {@value #TIMEOUT_SAMPLES} times, {@value #TIMEOUT_SAMPLE_GAP_MS} ms apart, through
 * {@link Thread#getState()}, which unlike a thread dump answers for a virtual thread too: RUNNABLE in
 * any sample is a livelock candidate (a spin, a retry that never succeeds, a long computation) unless
 * its CPU time stood still over the window and is still unmoved when it is looked at again
 * {@value #STILL_RECHECK_MS} ms later: a thread waiting in the kernel, such as a
 * {@code Selector.select()} (#1960), or for another thread's class initialisation, which is no
 * progress. The second look is there because a coarse clock reads a spinner that got less than a
 * tick as still (#2145). A virtual worker's CPU time cannot be read, so it is never excused. Every
 * sample BLOCKED or WAITING is starvation, and anything else, such as a
 * retry loop asleep in TIMED_WAITING, is no progress. A round that finishes is never reported, and the
 * only threshold is the {@code timeoutMs} the test chose.
 *
 * <p>The runner used to sample from each worker's own {@code finally} instead. A worker saw itself
 * RUNNABLE there and its finished peers WAITING in the pool's queue, so a healthy platform-thread run
 * alternated between the two and read as rapid state cycling at CRITICAL, on a body that only
 * increments a counter.
 *
 * <p><strong>A body's own snapshots.</strong> {@link #captureSnapshot()} is still public for a body
 * that samples its peers. Its rules are thresholds: starvation is every recent snapshot BLOCKED or
 * WAITING with flat CPU time, and no progress is flat CPU time with the same state first and last.
 * There is no state-cycling rule any more (#1180): a correct {@code SynchronousQueue} hand-off
 * sampled by a watcher swings each worker between RUNNABLE and WAITING exactly as a livelock does,
 * and read as one at CRITICAL in 12 of 50 runs ({@code LivelockDetectorTest}). Nothing in a snapshot
 * tells the two apart, and a livelock that matters does not finish, which the timed-out round above
 * reports without a threshold. It takes
 * {@code ThreadMXBean.dumpAllThreads} and keeps only the threads that have called it, and a virtual
 * thread is not in that dump. A worker the runner has marked in a body is sampled only while it is in
 * one: between bodies it idles in its pool, which reads as starvation (#1414). {@code madeProgress} returns true for any RUNNABLE thread, deliberately,
 * because a busy worker's measured CPU time can look flat when several snapshots land inside one clock
 * tick, so a snapshot cannot report a spin; {@code LivelockDetectorTest} pins that.
 */
public class LivelockDetector {

    /**
     * The latest body snapshots that must all be BLOCKED or WAITING, with flat CPU time, for a thread
     * to read as starved. The finding turns on this number; it is the one snapshot rule left (#1180).
     */
    private static final int STARVATION_SNAPSHOT_THRESHOLD = 5;

    /** How many times a worker still in its body is sampled when its round times out. */
    private static final int TIMEOUT_SAMPLES = 5;

    /**
     * CPU time below this over the 50 ms sampling window reads as still: 2 ms, 4% of it. A coarse
     * clock (Windows' 15.6 ms scheduler tick) can read a busy thread as still over the window, so a
     * still thread is excused only after the second look (#2145).
     */
    private static final long IDLE_CPU_NANOS = 2_000_000L;

    /**
     * The same 4% over the 250 ms from the window's start to the second look: 10 ms, under one tick
     * of the coarsest common clock, so a spinner that got even one tick by then reads as moved, and
     * a mostly waiting thread charged a few milliseconds does not (#2145 review).
     */
    private static final long IDLE_CPU_NANOS_BY_THE_SECOND_LOOK = 10_000_000L;

    /** The gap between those samples, in milliseconds. */
    private static final long TIMEOUT_SAMPLE_GAP_MS = 10;

    /**
     * How long, in milliseconds, after the sampling window a RUNNABLE worker whose CPU time stood
     * still is looked at again: with the window, 250 ms, sixteen ticks of the coarsest common CPU
     * clock (#2145).
     */
    private static final long STILL_RECHECK_MS = 200;

    private static final Set<Thread.State> BLOCKED_OR_WAITING =
            EnumSet.of(Thread.State.BLOCKED, Thread.State.WAITING);
    
    private static final class ThreadSnapshot {
        final String threadName;
        final Thread.State state;
        final long cpuTime;

        ThreadSnapshot(String threadName, Thread.State state, long cpuTime) {
            this.threadName = threadName;
            this.state = state;
            this.cpuTime = cpuTime;
        }
    }
    
    private final Map<Long, List<ThreadSnapshot>> threadHistory = new ConcurrentHashMap<>();
    /**
     * Ids of the threads that have called {@link #captureSnapshot()}. Snapshots are kept only for
     * these: a JVM daemon parked in WAITING is not a starved test worker.
     */
    private final Set<Long> observedThreads = ConcurrentHashMap.newKeySet();
    private final ThreadMXBean threadMXBean = ManagementFactory.getThreadMXBean();

    /** Reads a thread's CPU time; {@code null} reads it from {@link #threadMXBean}. */
    private final @Nullable ToLongFunction<Thread> cpuClock;

    private volatile boolean enabled = true;

    /** The run's deadlock detector, whose cycles' threads are its finding, not starvation (#1387). */
    private volatile @Nullable DeadlockDetector deadlocks;

    /** The workers inside a test body right now, as the runner marks them. */
    private final Set<Thread> workersInBody = ConcurrentHashMap.newKeySet();

    /**
     * Ids of every worker the runner has marked inside a body during the run. One of these that is
     * not in a body now is idle in its pool between bodies, and is not sampled (#1414).
     */
    private final Set<Long> workersEverInBody = ConcurrentHashMap.newKeySet();

    /** Workers found running when a round timed out, by name. */
    private final Set<String> timedOutRunning = ConcurrentHashMap.newKeySet();

    /** Workers found BLOCKED or WAITING in every sample when a round timed out, by name. */
    private final Set<String> timedOutBlocked = ConcurrentHashMap.newKeySet();

    /** Workers found in any other state when a round timed out, by name. */
    private final Set<String> timedOutElsewhere = ConcurrentHashMap.newKeySet();

    /** A detector reading CPU time from the JVM. */
    public LivelockDetector() {
        this.cpuClock = null;
    }

    /**
     * A detector reading CPU time through {@code cpuClock}; for tests that need a clock which stands
     * still, as a coarse one does on a loaded machine (#2145).
     */
    LivelockDetector(ToLongFunction<Thread> cpuClock) {
        this.cpuClock = cpuClock;
    }


    /**
     * Marks a worker as inside the test body. The runner calls this after the round's barrier.
     *
     * @param worker the calling worker
     * @since 1.14.1
     */
    public void workerEnteredBody(Thread worker) {
        if (enabled) {
            workersEverInBody.add(worker.threadId());
            workersInBody.add(worker);
        }
    }

    /**
     * Marks a worker as out of the test body, however the body ended.
     *
     * @param worker the calling worker
     * @since 1.14.1
     */
    public void workerLeftBody(Thread worker) {
        workersInBody.remove(worker);
    }

    /**
     * Leaves the workers in a deadlock cycle {@code peer} reports to {@code peer} (#1387).
     *
     * <p>A deadlocked worker is BLOCKED or WAITING in every sample, which is what this detector
     * calls starvation, so one lock-order deadlock was reported twice, the second time with advice
     * (a fair lock, a randomised back-off) that does not fix it. The registry calls this when both
     * detectors are enabled; with deadlock detection off the starvation entry stays, because it is
     * then the only signal.
     *
     * @param peer the run's deadlock detector, or {@code null} for none
     * @since 1.14.4
     */
    public void deferDeadlockedThreadsTo(@Nullable DeadlockDetector peer) {
        deadlocks = peer;
    }

    /** {@return the threads in a cycle the run's deadlock detector reports, or none without one} */
    private Set<Long> threadsInReportedDeadlocks() {
        DeadlockDetector peer = deadlocks;
        return peer == null ? Set.of() : peer.threadsInReportedCycles();
    }

    /**
     * Classifies every worker still in its body. The runner calls this when a round has timed out,
     * before it interrupts them, so that what is sampled is what the body was doing.
     *
     * @since 1.14.1
     */
    public void roundTimedOut() {
        Map<Thread, Set<Thread.State>> seen = new HashMap<>();
        // Asked once, and only when a worker looks starved: it costs a thread dump on virtual workers.
        Set<Long> inReportedDeadlock = null;
        Map<Thread, Long> cpuAtStart = new HashMap<>();
        for (Thread worker : workersInBody) {
            cpuAtStart.put(worker, cpuTimeOf(worker));
        }
        for (int sample = 0; sample < TIMEOUT_SAMPLES; sample++) {
            for (Thread worker : workersInBody) {
                seen.computeIfAbsent(worker, k -> EnumSet.noneOf(Thread.State.class)).add(worker.getState());
            }
            try {
                Thread.sleep(TIMEOUT_SAMPLE_GAP_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        List<Thread> still = new ArrayList<>();
        for (Map.Entry<Thread, Set<Thread.State>> entry : seen.entrySet()) {
            // Finished while it was being sampled: the deadline was close, and it was not stuck.
            if (!workersInBody.contains(entry.getKey())) {
                continue;
            }
            Set<Thread.State> states = entry.getValue();
            String name = entry.getKey().getName();
            if (states.contains(Thread.State.RUNNABLE) && !usedCpuSince(entry.getKey(), cpuAtStart, IDLE_CPU_NANOS)) {
                // RUNNABLE to Java but no CPU time over the window: a wait in the kernel (a
                // Selector.select, a socket read, #1960), a wait for another thread's class
                // initialisation, or a spinner a coarse clock read as still because it got less than a
                // tick on a loaded machine (#2145). The second look tells them apart.
                still.add(entry.getKey());
            } else if (states.contains(Thread.State.RUNNABLE)) {
                timedOutRunning.add(name);
            } else if (BLOCKED_OR_WAITING.containsAll(states)) {
                if (inReportedDeadlock == null) {
                    inReportedDeadlock = threadsInReportedDeadlocks();
                }
                if (!inReportedDeadlock.contains(entry.getKey().threadId())) {
                    timedOutBlocked.add(name);
                }
            } else {
                timedOutElsewhere.add(name);
            }
        }
        judgeOverALongerWindow(still, cpuAtStart);
    }

    /**
     * Looks again, {@value #STILL_RECHECK_MS} ms later, at RUNNABLE workers whose CPU time stood still
     * over the sampling window (#2145): one whose time has moved since the window began was spinning
     * on a coarse clock and is a livelock candidate; one still unmoved makes no progress. The wait is
     * paid only when such a worker exists. Cut short by an interrupt, it cannot tell, and a worker it
     * cannot judge stays a candidate, as one whose CPU time cannot be read does.
     */
    private void judgeOverALongerWindow(List<Thread> still, Map<Thread, Long> cpuAtStart) {
        if (still.isEmpty()) {
            return;
        }
        boolean lookedAgain = true;
        try {
            Thread.sleep(STILL_RECHECK_MS); // throws at once when the flag is already set
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            lookedAgain = false;
        }
        for (Thread worker : still) {
            if (!workersInBody.contains(worker)) {
                continue;
            }
            boolean moved = !lookedAgain || usedCpuSince(worker, cpuAtStart, IDLE_CPU_NANOS_BY_THE_SECOND_LOOK);
            (moved ? timedOutRunning : timedOutElsewhere).add(worker.getName());
        }
    }

    /** {@return the thread's CPU time in nanoseconds, or -1 when it cannot be read (a virtual thread, or no support)} */
    private long cpuTimeOf(Thread thread) {
        if (cpuClock != null) {
            return cpuClock.applyAsLong(thread);
        }
        if (thread.isVirtual() || !threadMXBean.isThreadCpuTimeSupported()) {
            return -1L;
        }
        return threadMXBean.getThreadCpuTime(thread.threadId());
    }

    /**
     * {@return whether the thread may have used the processor since the sampling window began}:
     * true whenever that cannot be told (a virtual thread, no CPU-time support), so only a thread
     * whose CPU time provably stood still can be excused.
     */
    private boolean usedCpuSince(Thread thread, Map<Thread, Long> before, long idleNanos) {
        long start = before.getOrDefault(thread, -1L);
        long now = cpuTimeOf(thread);
        return start < 0 || now < 0 || now - start >= idleNanos;
    }

    /**
     * Capture current thread state. Call periodically during test execution.
     */
    public void captureSnapshot() {
        if (!enabled) return;

        // Whoever is calling is a thread running the test. That is how we learn which threads are
        // ours.
        observedThreads.add(Thread.currentThread().threadId());

        ThreadInfo[] allThreads = threadMXBean.dumpAllThreads(false, false);
        Set<Long> inBodyNow = new HashSet<>();
        for (Thread worker : workersInBody) {
            inBodyNow.add(worker.threadId());
        }
        long caller = Thread.currentThread().threadId();

        for (ThreadInfo ti : allThreads) {
            long threadId = ti.getThreadId();

            // Only the threads running the test can be starved by the code under test. The JVM's
            // own daemons (Finalizer, Reference Handler, Common-Cleaner, JUnit infrastructure)
            // are parked in WAITING with flat CPU time forever — exactly the signature isStarved()
            // looks for — so recording them reported starvation against a perfectly healthy JVM
            // on essentially every run.
            if (!observedThreads.contains(threadId)) continue;
            // A worker that finished its body parks in its pool, WAITING with flat CPU time, until
            // the next round: idle, not starved by the code under test (#1414).
            if (threadId != caller && workersEverInBody.contains(threadId)
                    && !inBodyNow.contains(threadId)) {
                continue;
            }

            long cpuTime = threadMXBean.getThreadCpuTime(threadId);

            ThreadSnapshot snapshot = new ThreadSnapshot(
                ti.getThreadName(),
                ti.getThreadState(),
                cpuTime
            );
            
            threadHistory.computeIfAbsent(threadId, k -> 
                Collections.synchronizedList(new ArrayList<>())
            ).add(snapshot);
        }
    }
    
    /**
     * Analyze captured snapshots for livelock and starvation patterns.
     *
     * @return the findings this detector collected during the run
     */
    public LivelockReport analyzeLivelocks() {
        LivelockReport report = new LivelockReport();
        
        for (Map.Entry<Long, List<ThreadSnapshot>> entry : threadHistory.entrySet()) {
            List<ThreadSnapshot> recorded = entry.getValue();
            List<ThreadSnapshot> snapshots;
            // A body-started thread may still be sampling: read a copy taken under the list's lock.
            synchronized (recorded) {
                snapshots = new ArrayList<>(recorded);
            }
            if (snapshots.size() < 2) continue;
            
            String threadName = snapshots.get(0).threadName;
            
            // Check for starvation: thread is always BLOCKED/WAITING, never gets CPU
            if (isStarved(snapshots)) {
                report.starvedThreads.add(threadName);
            }
            
            // Check if thread made no progress (CPU time didn't increase)
            if (!madeProgress(snapshots)) {
                report.noProgressThreads.add(threadName);
            }
        }
        
        report.livelockCandidates.addAll(timedOutRunning);
        report.starvedThreads.addAll(timedOutBlocked);
        report.noProgressThreads.addAll(timedOutElsewhere);

        report.fillStructuredViolations();
        return DetectorFailurePolicy.checkedReport(this, report);
    }

    /**
     * Standardized alias for {@link #analyzeLivelocks()}.
     *
     * @return the findings this detector collected during the run
     */
    public LivelockReport analyze() {
        return analyzeLivelocks();
    }

    private boolean isStarved(List<ThreadSnapshot> snapshots) {
        if (snapshots.size() < STARVATION_SNAPSHOT_THRESHOLD) return false;

        // All of the latest snapshots show BLOCKED or WAITING
        int from = snapshots.size() - STARVATION_SNAPSHOT_THRESHOLD;
        for (int i = from; i < snapshots.size(); i++) {
            Thread.State state = snapshots.get(i).state;
            if (state != Thread.State.BLOCKED && state != Thread.State.WAITING) {
                return false;
            }
        }
        
        // And CPU time did not increase across them: work done before the window is not the wait
        ThreadSnapshot first = snapshots.get(from);
        ThreadSnapshot last = snapshots.get(snapshots.size() - 1);
        return last.cpuTime == first.cpuTime;
    }
    
    private boolean madeProgress(List<ThreadSnapshot> snapshots) {
        if (snapshots.size() < 2) return true;
        
        ThreadSnapshot first = snapshots.get(0);
        ThreadSnapshot last = snapshots.get(snapshots.size() - 1);

        // A RUNNABLE thread is on the CPU: it is making progress by definition, and cannot be
        // starved or livelocked. Its measured CPU time can still look flat, because
        // getThreadCpuTime has a coarse tick and several snapshots can land inside one — which
        // is exactly how a busy worker was being reported as making no progress.
        if (last.state == Thread.State.RUNNABLE) return true;

        // Otherwise: progress means CPU time advanced, or the thread moved between states.
        return last.cpuTime > first.cpuTime || first.state != last.state;
    }
    /**
     * Clears recorded the observation so this instance can be reused for the next run.
     */
    public void reset() {
        threadHistory.clear();
        observedThreads.clear();
        workersInBody.clear();
        workersEverInBody.clear();
        timedOutRunning.clear();
        timedOutBlocked.clear();
        timedOutElsewhere.clear();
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
    
    public static class LivelockReport {
        /** Threads that never got to run during the observation window. */
        public final Set<String> starvedThreads = new HashSet<>();
        /** Threads that kept running while making no progress. */
        public final Set<String> livelockCandidates = new HashSet<>();
        /** Threads that reported no progress for the whole observation window. */
        public final Set<String> noProgressThreads = new HashSet<>();
        
        /**
         * {@return whether there are issues}
         */
        public boolean hasIssues() {
            return !starvedThreads.isEmpty() || !livelockCandidates.isEmpty() || !noProgressThreads.isEmpty();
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
            IssueSeverity severity = IssueSeverity.markedIn(toString()).orElse(IssueSeverity.CRITICAL);
            for (String thread : starvedThreads) {
                structuredViolations.add(new Violation("Livelocks", severity,
                        thread + ": starved, never got CPU time", List.of(), Map.of(), Instant.now()));
            }
            for (String thread : livelockCandidates) {
                structuredViolations.add(new Violation("Livelocks", severity,
                        thread + ": livelock candidate, active without finishing",
                        List.of(), Map.of(), Instant.now()));
            }
            for (String thread : noProgressThreads) {
                structuredViolations.add(new Violation("Livelocks", severity,
                        thread + ": no progress", List.of(), Map.of(), Instant.now()));
            }
        }

        @Override
        public String toString() {
            if (!hasIssues()) {
                return "No livelock or starvation issues detected.";
            }
            
            StringBuilder sb = new StringBuilder();
            sb.append("LIVELOCK / STARVATION ISSUES DETECTED:\n");
            
            if (!starvedThreads.isEmpty()) {
                sb.append("\nStarved Threads (never get CPU time):\n");
                for (String thread : starvedThreads) {
                    sb.append("  - ").append(thread).append("\n");
                }
            }
            
            if (!livelockCandidates.isEmpty()) {
                sb.append("\nLivelock Candidates (still running when the round timed out):\n");
                for (String thread : livelockCandidates) {
                    sb.append("  - ").append(thread).append("\n");
                }
                sb.append("  → Threads keep changing state without making progress\n");
            }
            
            if (!noProgressThreads.isEmpty()) {
                sb.append("\nThreads with No Progress:\n");
                for (String thread : noProgressThreads) {
                    sb.append("  - ").append(thread).append("\n");
                }
            }

            sb.append("\nWhy: ");
            if (!livelockCandidates.isEmpty()) {
                sb.append("Livelock threads appear active (CPU time accumulates) but make no real progress — they keep reacting to each other's state changes in a tight cycle, burning CPU indefinitely without completing any work. ");
            }
            if (!starvedThreads.isEmpty()) {
                sb.append("Starved threads are permanently blocked or never scheduled because other threads monopolize CPU or locks, causing tasks to silently stall or never execute. ");
            }
            if (!noProgressThreads.isEmpty()) {
                sb.append("Threads with no progress are neither completing work nor making forward state changes — a sign of an unnoticed block or incorrect loop condition. ");
            }
            sb.append("\nFix:\n");
            sb.append("  - Livelock: introduce randomised back-off between retries — e.g. Thread.sleep(ThreadLocalRandom.current().nextInt(10, 50)) — so threads yield to each other rather than thrashing in lock-step\n");
            sb.append("  - Starvation: use a fair lock (new ReentrantLock(true)) so threads acquire in arrival order; reduce lock hold time; avoid priority inversion\n");
            sb.append("  - No-progress threads: check for missed notify() calls, broken loop exit conditions, or tasks submitted to a saturated executor");

            return sb.toString();
        }
    }
}
