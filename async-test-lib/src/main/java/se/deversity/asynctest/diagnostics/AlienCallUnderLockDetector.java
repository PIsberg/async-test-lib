package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import se.deversity.vibetags.annotations.AITestDriven;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Detects an alien callback invoked while the caller holds its own lock, where the callback takes
 * another lock, blocks, or calls back into the lock's owner (#2165).
 *
 * <p>Calling code you do not control while holding a lock is the "open call" rule of
 * <i>Java Concurrency in Practice</i> 10.1.4 and Item 79 of <i>Effective Java</i>. A component that
 * notifies a listener, or runs a {@code Supplier} or {@code Function}, under its private lock hands
 * that lock to code that may take a lock of its own: one incoming call in the other direction and
 * the two deadlock, though {@code LOCK_ORDER} sees nothing until both orders run in one test. A
 * callback that blocks holds every peer of the component for as long as it waits, and one that
 * calls back in finds the component's invariants half-updated or, on a non-reentrant lock, hangs.
 * Helidon's context {@code Supplier}, run under an internal lock and registering back into the same
 * context, did both (async-findings #2003).
 *
 * <p>The component brackets the callback: {@link #enterCallback} just before it invokes the alien
 * code, naming the lock that guards the component, and {@link #exitCallback} just after. Inside, a
 * lock taken is recorded with {@link #recordLockAcquired}, a blocking wait with
 * {@link #recordBlocking}, and a call back into the component with {@link #recordReentry}. The
 * detector does not take the bracket's word that the lock is held: it asks the lock, with
 * {@code Thread.holdsLock} for a monitor, {@code isHeldByCurrentThread} for a {@code ReentrantLock}
 * and the write and read hold counts for a {@code ReentrantReadWriteLock}. So the open-call fix,
 * which copies the listeners under the lock and calls them after releasing it, keeps every probe
 * where it was and stays silent. An event inside a bracket is judged against the innermost
 * enclosing bracket whose lock is held, so a callback that itself makes an open call is still
 * charged to the lock it runs under. All three findings are {@code HIGH}:
 * <ul>
 *   <li>{@code externalLock}: the callback took a lock other than the held one;</li>
 *   <li>{@code blockingCall}: the callback blocked;</li>
 *   <li>{@code reentry}: the callback called back into the held lock's owner, or took that lock
 *       again.</li>
 * </ul>
 *
 * <p>It errs toward silence. A callback that runs pure code under the lock (a {@code removeIf}
 * predicate, a value update) records nothing and is not reported. Other {@code Lock}
 * implementations, a {@code StampedLock} or a read-write lock's {@code ReadLock} view, cannot be
 * asked whether this thread holds them, so a bracket naming one is treated as not held. Brackets
 * are per thread, and a bracket a body left open when it threw is dropped at the next round start.
 *
 * <p>With the agent attached ({@code collections=true}) the common shape needs no bracket (#2184):
 * a woven {@code Runnable}, {@code Callable}, {@code Supplier}, {@code Consumer}, {@code Function}
 * or {@code Predicate} call made under a lock opens a frame through {@link #enterWovenCallback}
 * when its target's class lies in another package than the dispatching class, and the woven lock acquisitions and
 * blocking waits inside reach {@link #wovenLockAcquired} and {@link #wovenBlocking}. Those are
 * charged only to frames the agent opened, so a bracket placed by hand is not counted twice.
 *
 * <p>Usage inside {@code @AsyncTest(includes = DetectorType.ALIEN_CALL_UNDER_LOCK)}:
 * <pre>{@code
 * var d = AsyncTestContext.alienCallUnderLockDetector();
 * synchronized (this) {
 *     for (Listener l : listeners) {
 *         d.enterCallback(this, "listener");
 *         l.onEvent(event);                 // inside: d.recordLockAcquired(auditLock) ...
 *         d.exitCallback();
 *     }
 * }
 * }</pre>
 *
 * @since 1.16.0
 */
@AIThreadSafe(strategy = AIThreadSafe.Strategy.OTHER,
    note = "Open brackets live in a ThreadLocal stack, so each is touched only by its own thread; a "
        + "round epoch in an AtomicInteger, bumped in markInvocationStart, makes every older stack "
        + "stale without touching another thread's. Findings are tallies per lock in the weakly "
        + "keyed ConcurrentHashMap of AbstractInstanceDetector, each updated under its own monitor.")
@AITestDriven(
    framework = {AITestDriven.Framework.JUNIT_5},
    coverageGoal = 80,
    testLocation = "src/test/java/se/deversity/asynctest/diagnostics/AlienCallUnderLockDetectorTest.java"
)
public final class AlienCallUnderLockDetector
        extends AbstractInstanceDetector<AlienCallUnderLockDetector.LockState> implements RoundScoped {

    private static final String REMEDY = "Make the call open: copy what the callback needs (the "
            + "listener list, the value) under the lock, release it, then invoke the callback. If the "
            + "callback must see a consistent state, hand it an immutable snapshot rather than the "
            + "lock.";

    private static final String EXTERNAL_LOCK = "externalLock";
    private static final String BLOCKING_CALL = "blockingCall";
    private static final String REENTRY = "reentry";

    /**
     * One open bracket: the lock named, whether it was held at entry, the callback's name, and
     * whether the agent opened it, which is the only kind the woven events are charged to.
     */
    record Frame(@Nullable Object lock, boolean held, String callback, boolean woven) { }

    /** The detector a thread's open woven frames belong to, and how many it has open. */
    static final class WovenFrames {
        @Nullable AlienCallUnderLockDetector detector;
        int depth;
    }

    /** Woven frames open on any thread: while zero, a woven event costs this one read. */
    private static final AtomicInteger WOVEN_OPEN = new AtomicInteger();

    /** Per thread, set while the agent has a frame open there; no initial value, so a miss allocates nothing. */
    private static final ThreadLocal<WovenFrames> WOVEN = new ThreadLocal<>();

    /** A thread's open brackets, valid for one round epoch. */
    static final class Frames {
        int epoch;
        final Deque<Frame> stack = new ArrayDeque<>();
    }

    /** What callbacks did under one lock, keyed by issue and callback name. */
    static final class LockState {
        final String label;
        final Map<String, Tally> tallies = new ConcurrentHashMap<>();

        LockState(String label) {
            this.label = label;
        }
    }

    /** One kind of finding for one lock and callback; guarded by its own monitor. */
    static final class Tally {
        final String issue;
        final String lock;
        final String callback;
        int count;
        @Nullable String last;
        @Nullable String operation;

        Tally(String issue, String lock, String callback) {
            this.issue = issue;
            this.lock = lock;
            this.callback = callback;
        }
    }

    private final AtomicInteger epoch = new AtomicInteger();
    private final ThreadLocal<Frames> frames = ThreadLocal.withInitial(Frames::new);

    /** The calling thread's stack for the current round, emptied if it belongs to an older one. */
    private Deque<Frame> stack() {
        Frames f = frames.get();
        int now = epoch.get();
        if (f.epoch != now) {
            f.stack.clear();
            f.epoch = now;
        }
        return f.stack;
    }

    /**
     * Records that the calling thread is about to invoke alien code, while the component's
     * {@code lock} may be held. Every call needs a matching {@link #exitCallback()}.
     *
     * @param lock     the monitor or {@code ReentrantLock} / {@code ReentrantReadWriteLock} that
     *                 guards the component; {@code null} opens a bracket that is never held
     * @param callback a name for the callback, for the report; {@code null} reads as "callback"
     */
    public void enterCallback(@Nullable Object lock, @Nullable String callback) {
        stack().push(new Frame(lock, lock != null && heldByCurrentThread(lock),
                callback == null ? "callback" : callback, false));
    }

    /** Records that the callback the innermost open bracket was opened for has returned. */
    public void exitCallback() {
        stack().poll();
    }

    /**
     * Opens a frame for a callback the agent saw dispatched under {@code lock} (#2184): the woven
     * lock acquisitions and blocking calls the thread makes until {@link #exitWovenCallback()} are
     * charged to it, and to no frame the code opened by hand, whose events it records itself.
     *
     * @param lock     the innermost lock the dispatching thread held
     * @param callback the interface method dispatched, for the report
     */
    @API(status = Status.INTERNAL)
    public void enterWovenCallback(Object lock, String callback) {
        stack().push(new Frame(lock, heldByCurrentThread(lock), callback, true));
        WovenFrames w = WOVEN.get();
        if (w == null) {
            w = new WovenFrames();
            WOVEN.set(w);
        }
        w.detector = this;
        w.depth++;
        WOVEN_OPEN.incrementAndGet();
    }

    /** Closes the frame {@link #enterWovenCallback} opened, once the callback returned or threw. */
    @API(status = Status.INTERNAL)
    public void exitWovenCallback() {
        stack().poll();
        WovenFrames w = WOVEN.get();
        if (w != null && w.depth > 0) {
            w.depth--;
            if (w.depth == 0) {
                w.detector = null;
            }
            WOVEN_OPEN.decrementAndGet();
        }
    }

    /**
     * A woven lock acquisition, charged to the calling thread's open woven frame if it has one. The stand-in for the lock
     * of a map's bin is none: a listener that counts in a {@code ConcurrentHashMap} can wait for nobody there.
     *
     * @param lock the monitor or lock just taken; {@code null} records nothing
     */
    @API(status = Status.INTERNAL)
    public static void wovenLockAcquired(@Nullable Object lock) {
        AlienCallUnderLockDetector d = wovenDetector();
        if (d != null && lock != null && !AtomicMapUpdateTokens.isToken(lock)) {
            d.lockAcquired(lock, true);
        }
    }

    /**
     * A woven blocking call, charged to the calling thread's open woven frame if it has one.
     *
     * @param operation the blocking call, for the report
     */
    @API(status = Status.INTERNAL)
    public static void wovenBlocking(String operation) {
        AlienCallUnderLockDetector d = wovenDetector();
        if (d != null) {
            Frame f = d.heldFrame();
            if (f != null && f.woven()) {
                d.add(BLOCKING_CALL, f, "it ran " + operation, operation);
            }
        }
    }

    private static @Nullable AlienCallUnderLockDetector wovenDetector() {
        if (WOVEN_OPEN.get() == 0) {
            return null;
        }
        WovenFrames w = WOVEN.get();
        return w == null ? null : w.detector;
    }

    /**
     * Records that the calling thread took {@code lock}.
     *
     * @param lock the monitor or lock taken; {@code null} records nothing
     */
    public void recordLockAcquired(@Nullable Object lock) {
        if (lock != null) {
            lockAcquired(lock, false);
        }
    }

    @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"}) // a lock is itself by identity
    private void lockAcquired(Object lock, boolean woven) {
        Frame f = heldFrame();
        if (f != null && f.woven() == woven) {
            boolean own = f.lock() == lock;
            add(own ? REENTRY : EXTERNAL_LOCK, f, own ? "it took the held lock again"
                    : "it took " + stateFor(lock, null).label, null);
        }
    }

    /**
     * Records that the calling thread blocked, or is about to.
     *
     * @param operation the blocking operation, for the report; {@code null} reads as "a blocking call"
     */
    public void recordBlocking(@Nullable String operation) {
        Frame f = heldFrame();
        if (f != null && !f.woven()) {
            String op = operation == null ? "a blocking call" : operation;
            add(BLOCKING_CALL, f, "it ran " + op, op);
        }
    }

    /**
     * Records that the calling thread called into the component {@code lock} guards.
     *
     * @param lock the lock that guards the component called; {@code null} records nothing
     */
    @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"}) // a lock is itself by identity
    public void recordReentry(@Nullable Object lock) {
        if (lock == null) {
            return;
        }
        Frame f = heldFrame();
        if (f != null && f.lock() == lock) {
            add(REENTRY, f, "it called back into the component the held lock guards", null);
        }
    }

    /** The innermost open bracket whose lock was held at entry, or null. */
    private @Nullable Frame heldFrame() {
        for (Frame f : stack()) {
            if (f.held()) {
                return f;
            }
        }
        return null;
    }

    @Override
    LockState newState(Object instance, String label) {
        return new LockState(label);
    }

    @Override
    boolean keepsAfterCollection(LockState state) {
        return !state.tallies.isEmpty();
    }

    private void add(String issue, Frame f, String what, @Nullable String operation) {
        Object lock = f.lock();
        if (lock == null) {
            return;   // a held frame always names its lock
        }
        LockState s = stateFor(lock, null);
        String lockLabel = s.label;
        Tally t = s.tallies.computeIfAbsent(issue + '|' + f.callback(),
                k -> new Tally(issue, lockLabel, f.callback()));
        String last = String.format("callback '%s' on thread '%s', under %s: %s",
                f.callback(), Thread.currentThread().getName(), lockLabel, what);
        synchronized (t) {
            t.count++;
            t.last = last;
            if (operation != null) {
                t.operation = operation;
            }
        }
    }

    static boolean heldByCurrentThread(Object lock) {
        if (lock instanceof ReentrantLock rl) {
            return rl.isHeldByCurrentThread();
        }
        if (lock instanceof ReentrantReadWriteLock rw) {
            return rw.isWriteLockedByCurrentThread() || rw.getReadHoldCount() > 0;
        }
        if (lock instanceof ReentrantReadWriteLock.WriteLock w) {
            return w.isHeldByCurrentThread();
        }
        if (lock instanceof java.util.concurrent.locks.Lock) {
            return false;
        }
        return Thread.holdsLock(lock);
    }

    /** Drops every bracket a body left open: each thread's stack is stale from here on. */
    @Override
    public void markInvocationStart() {
        epoch.incrementAndGet();
    }

    /**
     * Analyses what has been recorded and builds the report.
     *
     * @return the findings this detector collected during the run
     */
    public Report analyze() {
        Report r = new Report();
        for (LockState s : states()) {
            for (Tally t : s.tallies.values()) {
                addTo(r, t);
            }
        }
        return DetectorFailurePolicy.checkedReport(this, r);
    }

    private static void addTo(Report r, Tally t) {
        int count;
        String last;
        String operation;
        synchronized (t) {
            count = t.count;
            last = t.last;
            operation = t.operation;
        }
        if (count == 0 || last == null) {
            return;
        }
        String msg = String.format("%s: alien callback '%s' ran under %s and %s (%d time(s), last: %s).",
                headline(t.issue), t.callback, t.lock, consequence(t.issue), count, last);
        Map<String, Object> attributes = new LinkedHashMap<>();
        attributes.put("issue", t.issue);
        attributes.put("lock", t.lock);
        attributes.put("callback", t.callback);
        attributes.put("count", count);
        attributes.put("last", last);
        if (operation != null) {
            attributes.put("operation", operation);
        }
        ReportSections.addFinding(r.violations, r.structuredViolations, "AlienCallUnderLock",
                    IssueSeverity.HIGH, msg, attributes);
    }

    private static String headline(String issue) {
        return switch (issue) {
            case EXTERNAL_LOCK -> "External lock under a held lock";
            case BLOCKING_CALL -> "Blocking call under a held lock";
            default -> "Re-entry under a held lock";
        };
    }

    private static String consequence(String issue) {
        return switch (issue) {
            case EXTERNAL_LOCK -> "took another lock, so one call in the other order deadlocks the two";
            case BLOCKING_CALL -> "blocked, so every peer of the component waits as long as it does";
            default -> "called back into the component, which finds its invariants half-updated "
                    + "or, on a non-reentrant lock, hangs";
        };
    }

    /** Clears every finding and drops every open bracket. */
    public void reset() {
        clearStates();
        epoch.incrementAndGet();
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
            return ReportSections.findingsText("ALIEN CALL UNDER LOCK", violations, REMEDY);
        }
    }
}
