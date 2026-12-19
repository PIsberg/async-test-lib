package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import java.time.Instant;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Detects semaphore misuse patterns in concurrent code.
 * 
 * Common semaphore issues detected:
 * - Permit leaks: acquire() without matching release()
 * - Over-release: a thread returning more permits than it acquired (#1292); a release by a
 *   thread that holds none and never acquired one is a signal or a hand-off, not a permit
 *   returned twice, and one call that releases far more than the run ever took opens the semaphore
 *   for good (#1763). A semaphore registered with its permit count is held to that count instead.
 * - Unreleased permits at test completion
 * - Concurrent access patterns that may cause starvation
 * 
 * Usage:
 * <pre>{@code
 * @AsyncTest(threads = 4, includes = DetectorType.SEMAPHORE)
 * void testSemaphore() throws InterruptedException {
 *     semaphore.acquire();
 *     AsyncTestContext.semaphoreMisuseDetector()
 *         .recordAcquire(semaphore, "resource-pool");
 *     try {
 *         // work
 *     } finally {
 *         semaphore.release();
 *         AsyncTestContext.semaphoreMisuseDetector()
 *             .recordRelease(semaphore, "resource-pool");
 *     }
 * }
 * }</pre>
 */
public class SemaphoreMisuseDetector extends AbstractInstanceDetector<SemaphoreMisuseDetector.SemaphoreState> implements RoundScoped {

    static final class SemaphoreState {
        final String name;
        final Semaphore semaphore;
        final AtomicInteger initialPermits;
        final AtomicLong acquireCount = new AtomicLong();
        final AtomicLong releaseCount = new AtomicLong();
        /**
         * Permits taken and returned on threads that work for the run without being its workers:
         * a pool thread running a handed task, a thread the body started. Kept apart because
         * such a thread may outlive the run, so what it does alone is never a finding; it only
         * balances what the run's own threads did (see {@link #recordHelperRelease}).
         */
        final AtomicLong helperAcquireCount = new AtomicLong();
        final AtomicLong helperReleaseCount = new AtomicLong();
        /**
         * Permits a run's thread took with {@code drainPermits} (#1501). They offset the releases
         * that return them, but are not acquisitions: a pool drained to close it is no leak.
         */
        final AtomicLong drainedCount = new AtomicLong();
        final Set<Long> acquiringThreads = ConcurrentHashMap.newKeySet();
        final Set<Long> releasingThreads = ConcurrentHashMap.newKeySet();
        final AtomicLong maxConcurrentAcquires = new AtomicLong();
        final AtomicLong currentAcquires = new AtomicLong();
        /**
         * Whether a release was recorded while no acquisition had been. A holder records its
         * acquisition before its release, so this is a release by a thread that holds nothing: a
         * signal, sent ahead of whoever waits for it.
         */
        volatile boolean releasedBeforeAcquired;

        /** How many releases returned at least {@link #GATE_EXTRA} permits nobody took and were counted (#1776). */
        final AtomicInteger largeReleases = new AtomicInteger();
        /** The latest of them that could open the semaphore for good if it is the last, or {@code null}. */
        volatile @Nullable LargeRelease largeRelease;

        /**
         * Per thread, the permits it acquired and released (#1292). A thread that returns more
         * than it took is the over-release; a thread that releases without ever having acquired
         * is a signal, or a permit handed over to it to return, both of which a semaphore allows.
         */
        final Map<Long, ThreadPermits> byThread = new ConcurrentHashMap<>();

        SemaphoreState(Semaphore semaphore, String name, int permits) {
            this.semaphore = semaphore;
            this.name = name;
            this.initialPermits = new AtomicInteger(permits);
        }
    }

    /**
     * One thread's permits on one semaphore, in its own program order: how many it holds, whether
     * it has ever acquired one, and how many releases it made while holding none after that.
     */
    static final class ThreadPermits {
        /** The thread these permits belong to, so a timed-out round can ask whether it still runs (#1841). */
        final Thread owner;
        final AtomicLong held = new AtomicLong();
        /**
         * The round in which this thread last went from holding none to holding some
         * ({@link #markInvocationStart}). Permits taken on top of ones still held keep the older
         * round, so a timeout excuses them only when all were taken in the round it stopped.
         */
        volatile int round;
        volatile boolean acquiredBefore;
        final AtomicLong returnedTwice = new AtomicLong();

        ThreadPermits(Thread owner) {
            this.owner = owner;
        }
    }

    private static ThreadPermits permitsOf(SemaphoreState state) {
        Long thread = Thread.currentThread().threadId();
        ThreadPermits permits = state.byThread.get(thread);
        return permits != null ? permits : state.byThread.computeIfAbsent(thread, k -> new ThreadPermits(Thread.currentThread()));
    }

    /** {@return the releases threads made with none of their own permits left to return} */
    private static long returnedTwice(SemaphoreState state) {
        long extra = 0;
        for (ThreadPermits permits : state.byThread.values()) {
            extra += permits.returnedTwice.get();
        }
        return extra;
    }

    /** The fewest extra permits in one release that can open a semaphore for good. */
    private static final long GATE_EXTRA = 500;

    /** How many times over those extra permits must outnumber everything taken so far. */
    private static final long GATE_FACTOR = 100;

    /** The same for a release no permit is taken after, which is the other sign of a gate (#1776). */
    private static final long LAST_GATE_FACTOR = 10;

    /** {@return every permit the run and its helper threads took so far} */
    private static long taken(SemaphoreState state) {
        return state.acquireCount.get() + state.drainedCount.get() + state.helperAcquireCount.get();
    }

    /**
     * {@return whether one release of {@code extra} permits nobody took opens the semaphore for good}
     * Code that closes down lets every waiter through by releasing a number no permit count needs
     * (#1763). A mistake returns about as many permits as were taken, so a call has to pass both
     * limits; one that does not is still reported, unless it turns out to be the last
     * ({@link #openedAtTheEnd}).
     */
    private static boolean opensForGood(long taken, long extra) {
        return extra >= Math.max(GATE_EXTRA, GATE_FACTOR * taken);
    }

    /** One release too large for a slip and too small for {@link #opensForGood}, and what was taken before it. */
    private record LargeRelease(long extra, long takenBefore) {
    }

    /**
     * {@return the extra permits of the run's one large release, when nobody took a permit after it, or
     * 0} A run that took many permits before it closed the semaphore down leaves the ratio too small for
     * {@link #opensForGood} (#1776). That nobody takes one afterwards, and that it happened once, stands
     * in for part of it.
     */
    private static long openedAtTheEnd(SemaphoreState state) {
        LargeRelease last = state.largeRelease;
        return last != null && state.largeReleases.get() == 1 && last.takenBefore() == taken(state) ? last.extra() : 0;
    }

    @Override
    SemaphoreState newState(Object instance, String label) {
        return new SemaphoreState((Semaphore) instance, label, -1);
    }

    private volatile boolean enabled = true;

    /**
     * Register a semaphore for monitoring.
     * 
     * @param semaphore the semaphore to monitor
     * @param name a descriptive name for reporting
     * @param initialPermits the initial permit count
     */
    public void registerSemaphore(Semaphore semaphore, String name, int initialPermits) {
        // First registration wins: re-registering a subject must not discard what has
        // been observed about it. An @AsyncTest body runs once per thread, so a consumer
        // registering inside it registers once per worker.
        if (!enabled || semaphore == null) {
            return;
        }
        stateFor(semaphore, name, "semaphore", label -> new SemaphoreState(semaphore, label, initialPermits));
    }

    /**
     * Record a permit acquisition.
     * 
     * @param semaphore the semaphore being recorded, tracked by identity
     * @param name the semaphore name (should match registration)
     */
    public void recordAcquire(Semaphore semaphore, String name) {
        recordAcquire(semaphore, name, 1);
    }

    /**
     * Record that the calling thread acquired {@code permits} permits at once. The count is added,
     * not looped over: a release of {@code Integer.MAX_VALUE / 2} permits, which opens a gate for
     * good, took longer than the test's timeout (#1760).
     *
     * @param semaphore the semaphore being recorded, tracked by identity
     * @param name the semaphore name (should match registration)
     * @param permits how many permits; zero or less records nothing
     * @since 1.15.1
     */
    public void recordAcquire(Semaphore semaphore, String name, int permits) {
        if (!enabled || semaphore == null || permits <= 0) {
            return;
        }
        // Auto-registers with unknown permits, once: get-then-put let two racing threads each
        // keep a private state, so acquiringThreads and currentAcquires undercounted exactly when
        // contention made them matter.
        SemaphoreState state = stateFor(semaphore, name, "semaphore");
        state.acquireCount.addAndGet(permits);
        ThreadPermits mine = permitsOf(state);
        if (mine.held.getAndAdd(permits) <= 0) {
            mine.round = round.get();
        }
        mine.acquiredBefore = true;
        state.acquiringThreads.add(Thread.currentThread().threadId());
        long current = state.currentAcquires.addAndGet(permits);
        state.maxConcurrentAcquires.updateAndGet(max -> Math.max(max, current));
    }

    /**
     * Record a permit release.
     * 
     * @param semaphore the semaphore being recorded, tracked by identity
     * @param name the semaphore name (should match registration)
     */
    public void recordRelease(Semaphore semaphore, String name) {
        recordRelease(semaphore, name, 1);
    }

    /**
     * Record that the calling thread released {@code permits} permits at once; see
     * {@link #recordAcquire(Semaphore, String, int)}.
     *
     * @param semaphore the semaphore being recorded, tracked by identity
     * @param name the semaphore name (should match registration)
     * @param permits how many permits; zero or less records nothing
     * @since 1.15.1
     */
    public void recordRelease(Semaphore semaphore, String name, int permits) {
        if (!enabled || semaphore == null || permits <= 0) {
            return;
        }
        // Registered on first sight, like an acquisition. A release used to count only against a
        // semaphore an acquisition had already registered, so the releases of a signal, which
        // come before the acquisitions they wake, were dropped and balanced use read as a leak.
        SemaphoreState state = stateFor(semaphore, name, "semaphore");
        if (state.acquireCount.get() == 0) {
            state.releasedBeforeAcquired = true;
        }
        state.releaseCount.addAndGet(permits);
        // Recorded by the releasing thread itself, so its counts follow its own program order: a
        // release while it holds a permit returns one, a release before it ever acquired is a
        // signal, and one after it has returned everything it took is the over-release (#1292).
        ThreadPermits mine = permitsOf(state);
        long own = Math.min(permits, mine.held.get());
        mine.held.addAndGet(-own);
        long extra = permits - own;
        long taken = taken(state);
        if (mine.acquiredBefore && !opensForGood(taken, extra)) {
            mine.returnedTwice.addAndGet(extra);
            if (extra >= GATE_EXTRA) {
                state.largeReleases.incrementAndGet();
                if (extra >= LAST_GATE_FACTOR * taken) {
                    state.largeRelease = new LargeRelease(extra, taken);
                }
            }
        }
        state.releasingThreads.add(Thread.currentThread().threadId());
        state.currentAcquires.addAndGet(-permits);
    }

    /**
     * Record permits a run's thread took with {@code Semaphore.drainPermits()} (#1501). The
     * thread holds them, so a release that returns them is no over-release; they are not
     * acquisitions, so draining a pool to close it, and never refilling it, is no leak.
     *
     * @param semaphore the semaphore being recorded, tracked by identity
     * @param name      the semaphore name
     * @param permits   how many permits the drain took
     * @since 1.15.0
     */
    public void recordDrain(Semaphore semaphore, String name, int permits) {
        if (!enabled || semaphore == null || permits <= 0) {
            return;
        }
        SemaphoreState state = stateFor(semaphore, name, "semaphore");
        state.drainedCount.addAndGet(permits);
        ThreadPermits mine = permitsOf(state);
        if (mine.held.getAndAdd(permits) <= 0) {
            mine.round = round.get();
        }
        mine.acquiredBefore = true;
    }

    /**
     * Record a permit acquired on a thread that works for the run without being one of its
     * workers. It is not held against the run, since the thread may still hold it when the run
     * is analysed; it only accounts for a release the run's own thread makes of that permit,
     * which would otherwise read as an over-release.
     *
     * @param semaphore the semaphore being recorded, tracked by identity
     * @param name the semaphore name
     * @since 1.14.3
     */
    public void recordHelperAcquire(Semaphore semaphore, String name) {
        recordHelperAcquire(semaphore, name, 1);
    }

    /**
     * {@link #recordHelperAcquire(Semaphore, String)} for several permits taken at once (#1760).
     *
     * @param semaphore the semaphore being recorded, tracked by identity
     * @param name the semaphore name
     * @param permits how many permits; zero or less records nothing
     * @since 1.15.1
     */
    public void recordHelperAcquire(Semaphore semaphore, String name, int permits) {
        if (!enabled || semaphore == null || permits <= 0) {
            return;
        }
        stateFor(semaphore, name, "semaphore").helperAcquireCount.addAndGet(permits);
    }

    /**
     * Record a permit released on a thread that works for the run without being one of its
     * workers: the signal a pool task, a callback or a started thread sends to the worker that
     * waits for it. Dropping it made every such signal a permit leak. A release beyond what
     * helper threads took themselves balances an acquisition by the run; a surplus is never an
     * over-release.
     *
     * @param semaphore the semaphore being recorded, tracked by identity
     * @param name the semaphore name
     * @since 1.14.3
     */
    public void recordHelperRelease(Semaphore semaphore, String name) {
        recordHelperRelease(semaphore, name, 1);
    }

    /**
     * {@link #recordHelperRelease(Semaphore, String)} for several permits returned at once (#1760).
     *
     * @param semaphore the semaphore being recorded, tracked by identity
     * @param name the semaphore name
     * @param permits how many permits; zero or less records nothing
     * @since 1.15.1
     */
    public void recordHelperRelease(Semaphore semaphore, String name, int permits) {
        if (!enabled || semaphore == null || permits <= 0) {
            return;
        }
        stateFor(semaphore, name, "semaphore").helperReleaseCount.addAndGet(permits);
    }

    /** Set by the runner when a round timed out: permits a still-running thread holds are then not leaks. */
    private volatile boolean roundTimedOut;

    /** The round in progress, counted up at each {@link #markInvocationStart}. */
    private final AtomicInteger round = new AtomicInteger();

    /**
     * Opens the next round, so the permits a thread holds can tell whether it took them in the
     * round a timeout stops. Called by the runner at each round's start.
     *
     * @since 1.15.3
     */
    @Override
    public void markInvocationStart() {
        round.incrementAndGet();
    }

    /**
     * Tells the detector the runner timed the current round out. Called by the runner, not by test
     * bodies.
     *
     * <p>A thread stopped inside {@code try { ... } finally { release(); }} never reached its
     * {@code finally}, so the permit it holds is not a leak: the code was stopped, and nothing says
     * it would not have returned the permit. Until this, such permits were reported as leaked at
     * VERDICT, the highest trust tier (#1841). After a timeout, {@link #analyze()} leaves out the
     * permits that threads still alive took in the round that timed out. A thread that ended holding
     * a permit still leaked it, and so did one still alive that took it in an earlier round, which
     * completed without returning it.
     *
     * @since 1.15.1
     */
    public void markRoundTimedOut() {
        roundTimedOut = true;
    }

    /**
     * {@return the permits held by threads still alive that took them in the round that timed out,
     * or 0 when the round did not time out}
     */
    private long heldByRunningThreads(SemaphoreState state) {
        if (!roundTimedOut) {
            return 0;
        }
        long held = 0;
        int timedOut = round.get();
        for (ThreadPermits permits : state.byThread.values()) {
            if (permits.owner.isAlive() && permits.round == timedOut) {
                held += Math.max(0, permits.held.get());
            }
        }
        return held;
    }

    /**
     * Analyze semaphore usage for issues.
     * 
     * @return a report of detected issues
     */
    public SemaphoreMisuseReport analyze() {
        SemaphoreMisuseReport report = new SemaphoreMisuseReport();
        report.enabled = enabled;

        for (SemaphoreState state : states()) {
            long acquires = state.acquireCount.get();
            long releases = state.releaseCount.get();
            int available = state.semaphore.availablePermits();
            int initialPermits = state.initialPermits.get();

            // What helper threads did beyond their own use: permits they returned for the run,
            // and permits they took that the run returned.
            long helperNet = state.helperReleaseCount.get() - state.helperAcquireCount.get();
            long returnedByHelpers = Math.max(0, helperNet);
            long takenByHelpers = Math.max(0, -helperNet);
            long stillHeld = heldByRunningThreads(state);

            // Check for permit leaks (more acquires than releases). Permits a thread was still
            // holding when the round timed out, and still holds, are not counted (#1841).
            if (acquires > releases + returnedByHelpers + stillHeld) {
                report.permitLeaks.add(String.format(
                    "%s: acquired %d times but released only %d times (%d permits potentially leaked)",
                    state.name, acquires, releases + returnedByHelpers,
                    acquires - releases - returnedByHelpers - stillHeld));
            }
            if (stillHeld > 0) {
                report.threadActivity.add(String.format(
                    "%s: %d permit%s still held by threads that were running when the round timed out, "
                        + "not counted as leaked",
                    state.name, stillHeld, stillHeld == 1 ? "" : "s"));
            }

            // Check for over-release. A registered capacity is the caller's own statement, so the
            // run's releases are held to its acquisitions. Without one, only a thread that returned
            // more permits than it took has over-released (#1292): a thread that releases without
            // having acquired is a signal, sent ahead of or beside its waiters, or returns a permit
            // another thread took. Permits helper threads took and never returned cover as many.
            long drained = state.drainedCount.get();
            if (initialPermits >= 0) {
                if (releases > acquires + drained + takenByHelpers) {
                    report.overReleases.add(String.format(
                        "%s: released %d times but acquired only %d times (%d extra releases)",
                        state.name, releases, acquires + drained + takenByHelpers,
                        releases - acquires - drained - takenByHelpers));
                }
            } else {
                // And only beyond what the run acquired in all: a thread that returns a permit
                // another thread took held none itself, which counted as returning twice, though
                // the run's acquisitions and releases balance (#1501).
                long opened = openedAtTheEnd(state);
                long extra = Math.min(returnedTwice(state) - opened - takenByHelpers,
                        releases - opened - acquires - drained - takenByHelpers);
                if (extra > 0) {
                    report.overReleases.add(String.format(
                        "%s: a thread released more permits than it acquired (%d extra release%s)",
                        state.name, extra, extra == 1 ? "" : "s"));
                }
            }

            // Check for unreleased permits at completion
            if (initialPermits >= 0 && available + stillHeld != initialPermits) {
                report.unreleasedPermits.add(String.format(
                    "%s: expected %d available permits but found %d",
                    state.name, initialPermits, available));
            }

            // Track thread participation
            if (!state.acquiringThreads.isEmpty()) {
                report.threadActivity.add(String.format(
                    "%s: %d threads acquired, %d threads released, max concurrent: %d",
                    state.name,
                    state.acquiringThreads.size(),
                    state.releasingThreads.size(),
                    state.maxConcurrentAcquires.get()));
            }
        }

        if (report.hasIssues()) {
            // The severity the failOn gate read from this text before #801: a marker in it,
            // else the value DetectorDefaultSeverity declared for the detector.
            IssueSeverity severity = IssueSeverity.markedIn(report.toString())
                    .orElse(IssueSeverity.HIGH);
            for (String finding : report.permitLeaks) {
                report.structuredViolations.add(new Violation("Semaphore", severity,
                        finding, List.of(), Map.of(), Instant.now()));
            }
            for (String finding : report.overReleases) {
                report.structuredViolations.add(new Violation("Semaphore", severity,
                        finding, List.of(), Map.of(), Instant.now()));
            }
            for (String finding : report.unreleasedPermits) {
                report.structuredViolations.add(new Violation("Semaphore", severity,
                        finding, List.of(), Map.of(), Instant.now()));
            }
        }
        return DetectorFailurePolicy.checkedReport(this, report);
    }

    /**
     * Report class for semaphore misuse analysis.
     */
    public static class SemaphoreMisuseReport {
        private boolean enabled = true;
        final List<String> permitLeaks = new ArrayList<>();
        /** The findings as Violations, at the severity the text resolved to (#801). */
        public final List<Violation> structuredViolations = new ArrayList<>();
        final List<String> overReleases = new ArrayList<>();
        final List<String> unreleasedPermits = new ArrayList<>();
        /**
         * One line per semaphore object, named but not keyed by the name: two semaphores may
         * share a name, and filed under it the second one's line overwrote the first's (#789).
         */
        final List<String> threadActivity = new ArrayList<>();

        /**
         * Check if any issues were detected.
         *
         * @return {@code true} when this detector recorded something worth reporting
         */
        public boolean hasIssues() {
            return !permitLeaks.isEmpty() || !overReleases.isEmpty() || !unreleasedPermits.isEmpty();
        }

        @Override
        public String toString() {
            if (!enabled) {
                return "SemaphoreMisuseReport: disabled";
            }

            StringBuilder sb = new StringBuilder();
            sb.append("SEMAPHORE MISUSE DETECTED:\n");

            if (!permitLeaks.isEmpty()) {
                sb.append("  Permit Leaks:\n");
                for (String leak : permitLeaks) {
                    sb.append("    - ").append(leak).append("\n");
                }
            }

            if (!overReleases.isEmpty()) {
                sb.append("  Over-Release:\n");
                for (String over : overReleases) {
                    sb.append("    - ").append(over).append("\n");
                }
            }

            if (!unreleasedPermits.isEmpty()) {
                sb.append("  Unreleased Permits:\n");
                for (String unreleased : unreleasedPermits) {
                    sb.append("    - ").append(unreleased).append("\n");
                }
            }

            if (!threadActivity.isEmpty()) {
                sb.append("  Thread Activity:\n");
                for (String activity : threadActivity) {
                    sb.append("    - ").append(activity).append("\n");
                }
            }

            if (!hasIssues()) {
                sb.append("  No issues detected.\n");
            }

            sb.append("""
                          Why: A permit that is acquired but never released is permanently consumed — the semaphore's available
                               count drops by one for every leak. Under sustained leaking, all permits are exhausted and every
                               subsequent acquire() blocks forever, halting all threads that depend on the semaphore.
                               Over-releasing is equally wrong: it inflates the permit count beyond the intended limit, allowing
                               more concurrent access than the resource can safely handle.
                          Fix:
                            - Always pair acquire() with release() in a finally block: sem.acquire(); try { ... } finally { sem.release(); }
                            - Verify the initial permit count matches the actual resource capacity\
                        """);
            return sb.toString();
        }
    }
}
