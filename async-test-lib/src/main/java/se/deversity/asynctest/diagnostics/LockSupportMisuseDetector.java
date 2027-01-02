package se.deversity.asynctest.diagnostics;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import se.deversity.vibetags.annotations.AITestDriven;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAccumulator;
import java.util.concurrent.atomic.LongAdder;

/**
 * Reports the two ways {@link java.util.concurrent.locks.LockSupport#park()} differs from the waits it is mistaken
 * for (#2331).
 *
 * <p>{@code Object.wait} and {@code Condition.await} release the lock they wait with. {@code park} releases nothing. A
 * thread that parks with a lock held keeps everybody else out of it, and if the thread that is to unpark it needs that
 * lock first, both wait for good.
 *
 * <p>{@code Thread.sleep} and {@code Object.wait} answer an interrupt with an exception and clear it. {@code park}
 * returns at once and leaves the interrupt set, so the next one returns at once as well. The loop around it, which has
 * to be there since {@code park} may return for no reason, spins until something else ends it.
 *
 * <p>Findings:
 * <ul>
 *   <li>MEDIUM: parked with a lock held. A lock written by hand that is taken inside another one does this too, so it
 *       says what happened and not that it is wrong;</li>
 *   <li>HIGH: the same, with no time limit, and the thread was still there when the run was analyzed;</li>
 *   <li>HIGH: three calls in a row at one place returned at once because of an interrupt nobody cleared.</li>
 * </ul>
 *
 * <p>With the agent every woven {@code park}, {@code parkNanos} and {@code parkUntil} is watched, under each lock it saw
 * taken. Without it, in an
 * {@code @AsyncTest(includes = DetectorType.LOCK_SUPPORT_MISUSE)}:
 * <pre>{@code
 * var detector = AsyncTestContext.lockSupportMisuseDetector();
 * detector.recordPark(lock);
 * LockSupport.park();
 * detector.recordParkReturned();
 * }</pre>
 *
 * @since 1.17.0
 */
@AIThreadSafe(strategy = AIThreadSafe.Strategy.OTHER, note = "What a thread is doing is kept in a ThreadLocal; the threads parked with a lock held, and the findings, are concurrent maps. Nothing on the way into a park may itself park: it would use up the permit an unpark has just given the thread, and the program's own park would then wait for good. So a park is only noted before the call, without a java.util.concurrent lock, and everything else is done after it.")
@AITestDriven(testLocation = "src/test/java/se/deversity/asynctest/diagnostics/LockSupportMisuseDetectorTest.java", framework = {AITestDriven.Framework.JUNIT_5}, coverageGoal = 80)
public final class LockSupportMisuseDetector {

    private static final String REMEDY = "release the lock before parking, or wait with Condition.await() or "
            + "Object.wait(), which release it; and in the loop around park, call Thread.interrupted(), which clears "
            + "the interrupt, and either stop or remember it and set it again after the loop.";

    /** How many calls in a row have to return at once before the loop around them is called a spin. */
    static final int SPIN = 3;

    /** At most this many distinct findings are kept. */
    private static final int MAX_KEPT = 256;

    /** The ways to get it wrong. */
    private enum Issue {
        PARK_UNDER_LOCK("parkUnderLock", IssueSeverity.MEDIUM),
        STILL_PARKED_UNDER_LOCK("stillParkedUnderLock", IssueSeverity.HIGH),
        INTERRUPTED_SPIN("interruptedSpin", IssueSeverity.HIGH);

        final String id;
        final IssueSeverity severity;

        Issue(String id, IssueSeverity severity) {
            this.id = id;
            this.severity = severity;
        }
    }

    /** One finding: what, by which call, with which lock, and where. */
    private record Found(Issue issue, String operation, String lock, String place) {
    }

    /** How often one was seen, and where last. */
    private static final class Seen {
        final LongAdder times = new LongAdder();
        final LongAccumulator longestMillis = new LongAccumulator(Math::max, 0);
        volatile SiteCapture.@Nullable Site site;
    }

    /** A thread inside a call without a time limit, with a lock held. */
    private record Parked(String operation, Object lock) {
    }

    /** What the calling thread is doing, and did last. */
    private static final class OfThread {
        String operation = "";
        @Nullable Object lock;
        long since;
        boolean interrupted;
        String spinsAt = "";
        int inARow;
    }

    private final ThreadLocal<OfThread> mine = ThreadLocal.withInitial(OfThread::new);
    private final Map<Thread, Parked> parked = new IdentityMap<>();
    private final Map<Found, Seen> found = new ConcurrentHashMap<>();

    /**
     * Records that the calling thread is about to park without a time limit. Pair it with {@link #recordParkReturned}.
     *
     * @param lock the monitor, {@code ReentrantLock} or {@code ReentrantReadWriteLock} it may hold, which is asked
     *             whether it does; {@code null} for none
     */
    public void recordPark(@Nullable Object lock) {
        parks("LockSupport.park", false, lock != null && AlienCallUnderLockDetector.heldByCurrentThread(lock) ? lock : null);
    }

    /** Records that the call {@link #recordPark} announced returned. */
    public void recordParkReturned() {
        returned();
    }

    /**
     * Takes a woven call that is about to be made.
     *
     * @param operation the call, for the report
     * @param timed     whether it has a time limit
     */
    @API(status = Status.INTERNAL)
    public void parks(String operation, boolean timed) {
        parks(operation, timed, innermostHeld());
    }

    private void parks(String operation, boolean timed, @Nullable Object lock) {
        Thread me = Thread.currentThread();
        OfThread now = mine.get();
        now.operation = operation;
        now.interrupted = me.isInterrupted();
        now.lock = now.interrupted ? null : lock; // it will not wait, so it keeps nobody waiting
        if (now.lock != null) {
            now.since = System.nanoTime();
            if (!timed) {
                parked.put(me, new Parked(operation, now.lock));
            }
        }
    }

    /** The call {@link #parks} announced returned. */
    @API(status = Status.INTERNAL)
    public void returned() {
        OfThread now = mine.get();
        if (now.interrupted) {
            returnedAtOnce(now);
            return;
        }
        now.inARow = 0;
        Object lock = now.lock;
        if (lock == null) {
            return;
        }
        now.lock = null;
        parked.remove(Thread.currentThread());
        long millis = (System.nanoTime() - now.since) / 1_000_000;
        Seen seen = at(Issue.PARK_UNDER_LOCK, now.operation, CompletableFutureCompleteUnderLockDetector.nameOf(lock),
                SiteCapture.capture().orElse(null));
        if (seen != null) {
            seen.times.increment();
            seen.longestMillis.accumulate(millis);
        }
    }

    private void returnedAtOnce(OfThread now) {
        SiteCapture.Site site = SiteCapture.capture().orElse(null);
        String place = textOf(site);
        now.inARow = place.equals(now.spinsAt) ? now.inARow + 1 : 1;
        now.spinsAt = place;
        if (now.inARow >= SPIN) {
            Seen seen = at(Issue.INTERRUPTED_SPIN, now.operation, "", site);
            if (seen != null) {
                seen.times.add(now.inARow == SPIN ? SPIN : 1);
            }
        }
    }

    /** {@return the innermost lock the calling thread is known to hold, as the lock itself says} */
    private static @Nullable Object innermostHeld() {
        for (int i = 0, depth = HeldLocks.depth(); i < depth; i++) {
            Object lock = HeldLocks.heldFromTop(i);
            if (lock != null && AlienCallUnderLockDetector.heldByCurrentThread(lock)) {
                return lock;
            }
        }
        return null;
    }

    private @Nullable Seen at(Issue issue, String operation, String lock, SiteCapture.@Nullable Site site) {
        Found one = new Found(issue, operation, lock, textOf(site));
        Seen seen = found.get(one);
        if (seen == null) {
            if (found.size() >= MAX_KEPT) {
                return null;
            }
            seen = found.computeIfAbsent(one, first -> new Seen());
        }
        seen.site = site;
        return seen;
    }

    private static String textOf(SiteCapture.@Nullable Site site) {
        return site == null ? "an unknown place" : site.render();
    }

    /**
     * Judges the calls recorded during the run, and the threads that have not come back from one.
     *
     * @return the parks with a lock held, and the loops that spin on an interrupt
     */
    public Report analyze() {
        Map<Found, Seen> all = new HashMap<>(found);
        parked.forEach((thread, call) -> {
            StackTraceElement[] trace = SiteCapture.stackOf(thread); // empty once it ended
            for (StackTraceElement frame : trace) {
                if (BlockingCleanerActionDetector.isUsers(frame.getClassName())) {
                    SiteCapture.Site site = SiteCapture.Site.of(frame);
                    Seen seen = all.computeIfAbsent(new Found(Issue.STILL_PARKED_UNDER_LOCK, call.operation,
                            CompletableFutureCompleteUnderLockDetector.nameOf(call.lock), site.render()), first -> new Seen());
                    seen.times.increment();
                    seen.site = site;
                    break;
                }
            }
        });
        Report r = new Report();
        all.entrySet().stream()
                .sorted(Map.Entry.comparingByKey(Comparator.comparing(Found::issue).thenComparing(Found::toString)))
                .forEach(entry -> add(r, entry.getKey(), entry.getValue()));
        return DetectorFailurePolicy.checkedReport(this, r);
    }

    private static void add(Report r, Found one, Seen seen) {
        long times = seen.times.sum();
        String message = switch (one.issue) {
            case PARK_UNDER_LOCK -> String.format("%s at %s was called with %s held (%d time%s, the longest %d ms). It releases "
                            + "no lock, so whoever is to unpark this thread cannot take that one first.",
                    one.operation, one.place, one.lock, times, times == 1 ? "" : "s", seen.longestMillis.get());
            case STILL_PARKED_UNDER_LOCK -> String.format("%s at %s has not returned, with %s held (%d thread%s). It releases "
                            + "no lock: if the thread that is to unpark this one needs it, neither goes on.",
                    one.operation, one.place, one.lock, times, times == 1 ? "" : "s");
            case INTERRUPTED_SPIN -> String.format("%s at %s returned at once %d times in a row: the thread is interrupted and "
                            + "nothing clears it. The call neither throws nor clears the interrupt, so the loop around it "
                            + "spins.",
                    one.operation, one.place, times);
        };
        r.violations.add(message);
        SiteCapture.Site site = seen.site;
        r.structuredViolations.add(new Violation("LockSupportMisuse", one.issue.severity, message,
                site == null ? List.of() : List.of(site),
                Map.of("issue", one.issue.id, "operation", one.operation, "lock", one.lock, "location", one.place,
                        "times", times),
                Instant.now()));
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
            return ReportSections.findingsText("LOCKSUPPORT PARK MISUSE", violations, REMEDY);
        }
    }
}
