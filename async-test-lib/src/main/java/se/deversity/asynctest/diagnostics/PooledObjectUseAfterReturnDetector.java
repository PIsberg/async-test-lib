package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import se.deversity.vibetags.annotations.AITestDriven;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.lang.constant.MethodTypeDesc;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Detects a pooled object used after it went back to its pool, returned twice, or lent to two
 * borrowers at once (#2163).
 *
 * <p>A pool lends each object to one borrower at a time, and that is the only thing that makes the
 * object safe to use without a lock. Three mistakes break it, and none fails where it happens: a
 * caller keeps using a connection or buffer after returning it, so its reads interleave with the
 * next borrower's; a caller returns one object twice, typically once in a {@code finally} and once
 * on an error path, so a queue-backed pool now holds it twice; and a pool hands an object it already
 * lent to a second borrower, which a double return makes certain. commons-pool2's
 * {@code GenericObjectPool} refuses the second return itself; hand-rolled pools and the callers of
 * any pool do not. Agroal's session borrowing across rounds (async-findings #1896) was caught only
 * by a hand-written invariant.
 *
 * <p>The test, the pool or its callers record each lease: {@link #recordBorrowed} when a borrower
 * takes the object, {@link #recordReturned} when the pool accepts it back, and {@link #recordUse}
 * where a thread operates on it. Record a return only once the pool has accepted it: a pool that
 * ignores a second return records nothing, which is what keeps it silent. Each object's lease is a
 * small state machine, advanced under the object's own lock as each record arrives, so the order
 * judged is the order the records were made. That makes where the records sit matter: record a
 * return before the object goes back where the next borrower can take it, and a borrow after it
 * was taken, or a correct pool's next borrow can arrive before the return it follows. The lease outlives a round, as the pool does:
 * <ul>
 *   <li>{@code dualActiveLease} ({@code CRITICAL}): a borrow while the object is still lent;</li>
 *   <li>{@code doubleReturn} ({@code CRITICAL}): a return while the object is already back in the
 *       pool after a lease;</li>
 *   <li>{@code useAfterReturn} ({@code HIGH}): a use while the object is back in the pool, or by
 *       the thread that returned it while a later borrower holds it.</li>
 * </ul>
 *
 * <p>It errs toward silence. A holder may hand the object to a helper thread inside its lease, so
 * a use by a thread that is neither the holder nor the last returner is not reported. A first
 * return with no borrow before it is a pool filling itself, and an object whose first record is a
 * use is not tracked. One false positive is left by design for what a test records: a holder that
 * hands the object to the very thread that returned the previous lease draws {@code useAfterReturn}
 * for that thread's use. Of what the agent observes, such a use is left out, stale or not
 * ({@link #recordFieldUse}).
 *
 * <p>With the agent attached and {@code fields=true}, a commons-pool2 {@code GenericObjectPool},
 * {@code GenericKeyedObjectPool} or {@code SoftReferenceObjectPool} needs no recording (#2183): a
 * woven {@code borrowObject} records the borrow, a woven {@code returnObject} the return while the
 * object is lent ({@link #recordPoolReturned}), and every woven access to a field of a lent or
 * returned object is a use ({@link #recordFieldUse}), so a caller reading a connection after
 * returning it is reported. The agent's default mode does the same without {@code fields=true}
 * (#2201): {@code PoolHandOffWeaver} weaves the same borrow and return, and a call of one of the
 * object's methods, when its class is in {@code includes=}, is the use (#2207,
 * {@link #recordMethodUse}). Those pools refuse a second return and never lend one object twice, so through them only
 * {@code useAfterReturn} can occur.
 *
 * <p>Usage inside {@code @AsyncTest(includes = DetectorType.POOLED_OBJECT_USE_AFTER_RETURN)}:
 * <pre>{@code
 * var d = AsyncTestContext.pooledObjectUseAfterReturnDetector();
 * Connection c = pool.borrow();
 * d.recordBorrowed(pool, c);
 * d.recordUse(c, "query");                 // where the caller operates on it
 * pool.release(c);
 * d.recordReturned(pool, c);               // once the pool accepted it
 * }</pre>
 *
 * @since 1.16.0
 */
@AIThreadSafe(strategy = AIThreadSafe.Strategy.SYNCHRONIZED,
    note = "Per-object state in the weakly keyed ConcurrentHashMap of AbstractInstanceDetector; each "
        + "object's lease state and tallies change only under that state's own monitor, so a "
        + "borrow, return or use is judged against the lease exactly as the previous record left it.")
@AITestDriven(
    framework = {AITestDriven.Framework.JUNIT_5},
    coverageGoal = 80,
    testLocation = "src/test/java/se/deversity/asynctest/diagnostics/PooledObjectUseAfterReturnDetectorTest.java"
)
public final class PooledObjectUseAfterReturnDetector
        extends AbstractInstanceDetector<PooledObjectUseAfterReturnDetector.LeaseState> {

    private static final String REMEDY = "Treat a returned object as gone: read what you need from it "
            + "before returning it, return it exactly once (one finally, no second return on an error "
            + "path), and have the pool refuse an object it does not have lent, as commons-pool2 does, "
            + "so a double return cannot put one object in the idle queue twice.";

    private static final String[] ISSUES = {"dualActiveLease", "doubleReturn", "useAfterReturn"};
    private static final int DUAL_ACTIVE_LEASE = 0;
    private static final int DOUBLE_RETURN = 1;
    private static final int USE_AFTER_RETURN = 2;

    /** Where an object's lease stands. */
    enum Lease { NEW, LENT, IDLE }

    /** One object's lease and what it has drawn; every field guarded by the state's monitor. */
    static final class LeaseState {
        final String label;
        Lease lease = Lease.NEW;
        /** Set once the object has been back in the pool after a recorded borrow. */
        boolean returnedAfterLease;
        long holder;
        @Nullable String holderName;
        long lastReturner;
        @Nullable String lastReturnerName;
        final int[] counts = new int[ISSUES.length];
        final String[] last = new String[ISSUES.length];
        final String[] operation = new String[ISSUES.length];
        /** The pool of the last borrow the agent saw, which a use is checked with; held weakly. */
        @Nullable WeakReference<Object> pool;
        /** Per finding kind: whether a woven field access, not a record call, drew it (#2183). */
        final boolean[] observed = new boolean[ISSUES.length];

        LeaseState(String label) {
            this.label = label;
        }

        void add(int issue, String description, @Nullable String op) {
            counts[issue]++;
            last[issue] = description;
            if (op != null) {
                operation[issue] = op;
            }
        }

        boolean hasFindings() {
            for (int c : counts) {
                if (c > 0) {
                    return true;
                }
            }
            return false;
        }
    }

    @Override
    LeaseState newState(Object instance, String label) {
        return new LeaseState(label);
    }

    @Override
    boolean keepsAfterCollection(LeaseState state) {
        synchronized (state) {
            return state.hasFindings();
        }
    }

    /**
     * Records that the calling thread took {@code pooled} from {@code pool}.
     *
     * @param pool   the pool, for the report; may be {@code null}
     * @param pooled the object lent, by identity; {@code null} records nothing
     */
    public void recordBorrowed(@Nullable Object pool, @Nullable Object pooled) {
        if (pooled == null) {
            return;
        }
        Thread self = Thread.currentThread();
        LeaseState s = stateFor(pooled, null);
        synchronized (s) {
            if (s.lease == Lease.LENT) {
                s.add(DUAL_ACTIVE_LEASE, String.format(
                        "%s lent it to thread '%s' while thread '%s' still held it",
                        poolName(pool), self.getName(), s.holderName), null);
            }
            s.lease = Lease.LENT;
            s.holder = self.threadId();
            s.holderName = self.getName();
        }
    }

    /**
     * Records a borrow the agent saw at a woven {@code borrowObject} call of a pool that never lends
     * one object twice, as commons-pool2's do (#2183). A take by the thread that already holds the
     * lease is that same lease seen again: the pool's {@code borrowObject()} delegates to its own
     * {@code borrowObject(Duration)}, and where the pool's classes are woven both calls are takes.
     * A take while another thread holds the lease means the agent missed that lease's return, made on
     * a thread of no run or at a call site it did not weave, so it starts a new lease and is no
     * finding (#2207 review).
     *
     * @param pool   the pool the call was made on
     * @param pooled the object lent, by identity; {@code null} records nothing
     */
    @SuppressWarnings("ReferenceEquality") // the pool, by identity
    public void recordPoolBorrowed(@Nullable Object pool, @Nullable Object pooled) {
        if (pooled == null) {
            return;
        }
        Thread self = Thread.currentThread();
        LeaseState s = stateFor(pooled, null);
        synchronized (s) {
            if (pool != null && (s.pool == null || s.pool.get() != pool)) { // NOPMD CompareObjectsWithEquals - identity
                s.pool = new WeakReference<>(pool);
            }
            s.lease = Lease.LENT;
            s.holder = self.threadId();
            s.holderName = self.getName();
        }
    }

    /**
     * Records that {@code pool} accepted {@code pooled} back from the calling thread. Record only a
     * return the pool accepted; one it refused leaves the lease as it was.
     *
     * @param pool   the pool, for the report; may be {@code null}
     * @param pooled the object returned, by identity; {@code null} records nothing
     */
    public void recordReturned(@Nullable Object pool, @Nullable Object pooled) {
        if (pooled == null) {
            return;
        }
        LeaseState s = stateFor(pooled, null);
        synchronized (s) {
            returned(s, pool, Thread.currentThread());
        }
    }

    /**
     * Records a return the agent saw at a woven {@code returnObject} call of a pool that refuses
     * what it has not lent, as commons-pool2's do (#2183). The call is seen before the pool accepts
     * the object, so the return counts only while the object is lent: a second return, which that
     * pool refuses, changes nothing.
     *
     * @param pool   the pool the call was made on
     * @param pooled the object given back, by identity; {@code null}, or one never lent, records nothing
     */
    public void recordPoolReturned(@Nullable Object pool, @Nullable Object pooled) {
        if (pooled == null) {
            return;
        }
        LeaseState s = trackedState(pooled);
        if (s == null) {
            return;
        }
        synchronized (s) {
            if (s.lease == Lease.LENT) {
                returned(s, pool, Thread.currentThread());
            }
        }
    }

    /** Advances {@code s} past a return by {@code self}; called under {@code s}'s monitor. */
    private static void returned(LeaseState s, @Nullable Object pool, Thread self) {
        if (s.lease == Lease.IDLE && s.returnedAfterLease) {
            s.add(DOUBLE_RETURN, String.format(
                    "thread '%s' returned it to %s while it was already back, returned by thread '%s'",
                    self.getName(), poolName(pool), s.lastReturnerName), null);
        }
        if (s.lease == Lease.LENT) {
            s.returnedAfterLease = true;
        }
        s.lease = Lease.IDLE;
        s.lastReturner = self.threadId();
        s.lastReturnerName = self.getName();
    }

    /**
     * Records a woven access to a field of {@code pooled} by the calling thread (#2183): a use, as
     * {@link #recordUse} judges one, with three differences, each asked only of an access that would
     * otherwise be reported.
     * <ul>
     *   <li>An access made inside the pool's own call, a factory's {@code passivateObject} or
     *       {@code activateObject} that commons-pool2 runs on the returning or borrowing thread
     *       (#2141), is the pool's and not the caller's.</li>
     *   <li>While the object looks idle, the pool is asked ({@link PoolLeases#ask}): a borrow the
     *       agent did not see makes the use its new holder's (#2207 review).</li>
     *   <li>A use by the last returner while another thread holds the lease is never reported: the
     *       holder may have handed the object to that thread, and nothing the agent sees rules it
     *       out (#2207 review).</li>
     * </ul>
     *
     * @param pooled the object whose field was accessed, by identity; one never lent records nothing
     * @param field  the field, {@code declaringClass.name}, for the report
     */
    public void recordFieldUse(@Nullable Object pooled, String field) {
        recordWovenUse(pooled, field, false);
    }

    /**
     * Records a woven call of one of {@code pooled}'s methods, where field accesses are not woven
     * (#2201, #2207): a use, judged as {@link #recordFieldUse} does. A call another method of the
     * same object made is that method's, whose own entry was heard, so it adds nothing: one stale
     * {@code query()} is one use, named after what the caller called, and what {@code close()} or
     * {@code toString()} calls is no use either.
     *
     * @param pooled the object the method runs on, by identity; one never lent records nothing
     * @param method the method, {@code declaringClass.name}, for the report
     */
    public void recordMethodUse(@Nullable Object pooled, String method) {
        recordWovenUse(pooled, method, true);
    }

    private void recordWovenUse(@Nullable Object pooled, String operation, boolean call) {
        if (pooled == null) {
            return;
        }
        LeaseState s = trackedState(pooled);
        if (s == null) {
            return;
        }
        Object pool;
        String returner;
        synchronized (s) {
            if (s.lease != Lease.IDLE || !s.returnedAfterLease) {
                return;
            }
            pool = s.pool == null ? null : s.pool.get();
            returner = s.lastReturnerName;
        }
        // Outside the monitor, and the pool first: under a borrow the agent missed every use gets here.
        PoolLeases.Answer answer = PoolLeases.ask(pool, pooled);
        if (answer == PoolLeases.Answer.NOT_BACK || !madeByTheCaller(pooled, call)) {
            return;
        }
        if (answer == PoolLeases.Answer.UNREADABLE) {
            if (pool != null && unreadablePool == null) {
                unreadablePool = pool.getClass().getName();
            }
            return;
        }
        String description = whileBack(Thread.currentThread(), operation, returner);
        synchronized (s) {
            s.add(USE_AFTER_RETURN, description, operation);
            s.observed[USE_AFTER_RETURN] = true;
        }
    }

    /** The class of a pool that could not be asked about a use that looked late; any one of them will do. */
    private volatile @Nullable String unreadablePool;

    /**
     * {@return the class name of a pool that could not say whether an object was back when a use of it
     * looked late, or {@code null} when every pool asked could} Such a use is not reported (#2211).
     *
     * @since 1.17.0
     */
    public @Nullable String unreadablePool() {
        return unreadablePool;
    }

    private static final StackWalker FRAMES = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);

    /**
     * {@return whether the calling thread's stack shows a use by the object's caller}: no frame of a
     * pool {@link HappensBefore} trusts, and for a {@code call} no other method of the object below
     * the one entered.
     */
    private static boolean madeByTheCaller(Object pooled, boolean call) {
        return FRAMES.walk(frames -> {
            StackWalker.StackFrame entered = null;
            for (StackWalker.StackFrame f : (Iterable<StackWalker.StackFrame>) frames::iterator) {
                if (HappensBefore.isPoolClassName(f.getClassName())) {
                    return false;
                }
                if (call && f.getDeclaringClass().isInstance(pooled)) {
                    if (entered == null) {
                        entered = f;
                    } else if (!isBridgeTo(entered, f)) {
                        return false;
                    }
                }
            }
            return true;
        });
    }

    /** {@return whether {@code f} has the name, class and parameter count of {@code entered} but another type}, as a bridge to it does */
    private static boolean isBridgeTo(StackWalker.StackFrame entered, StackWalker.StackFrame f) {
        return entered.getMethodName().equals(f.getMethodName())
                && entered.getClassName().equals(f.getClassName())
                && parameters(entered) == parameters(f)
                && !entered.getDescriptor().equals(f.getDescriptor());
    }

    /** {@return how many parameters {@code f} takes}, read off its descriptor: resolving the types could load or miss a class */
    private static int parameters(StackWalker.StackFrame f) {
        return MethodTypeDesc.ofDescriptor(f.getDescriptor()).parameterCount();
    }

    /**
     * Records that the calling thread operated on {@code pooled}.
     *
     * @param pooled    the object, by identity; {@code null}, or one never lent, records nothing
     * @param operation a name for the operation, for the report; {@code null} reads as "operation"
     */
    public void recordUse(@Nullable Object pooled, @Nullable String operation) {
        if (pooled == null) {
            return;
        }
        LeaseState s = trackedState(pooled);
        if (s == null) {
            return;
        }
        Thread self = Thread.currentThread();
        String op = operation == null ? "operation" : operation;
        synchronized (s) {
            String description = useAfterReturn(s, self, op);
            if (description != null) {
                s.add(USE_AFTER_RETURN, description, op);
            }
        }
    }

    /** {@return what makes {@code self}'s use of {@code op} a use after return, or null}; under {@code s}'s monitor */
    private static @Nullable String useAfterReturn(LeaseState s, Thread self, String op) {
        if (s.lease == Lease.IDLE && s.returnedAfterLease) {
            return whileBack(self, op, s.lastReturnerName);
        }
        if (s.lease == Lease.LENT && s.holder != self.threadId()
                && s.returnedAfterLease && s.lastReturner == self.threadId()) {
            return String.format(
                    "thread '%s' ran %s on it after returning it, while thread '%s' held the next lease",
                    self.getName(), op, s.holderName);
        }
        return null;
    }

    private static String whileBack(Thread self, String op, @Nullable String returner) {
        return String.format("thread '%s' ran %s on it while it was back in the pool, returned by thread '%s'",
                self.getName(), op, returner);
    }

    private static String poolName(@Nullable Object pool) {
        return pool == null ? "the pool" : "pool " + pool.getClass().getSimpleName();
    }

    /**
     * Analyses what has been recorded and builds the report.
     *
     * @return the findings this detector collected during the run
     */
    public Report analyze() {
        Report r = new Report();
        for (LeaseState s : states()) {
            int[] counts;
            String[] last;
            String[] operation;
            boolean[] observed;
            synchronized (s) {
                counts = s.counts.clone();
                last = s.last.clone();
                operation = s.operation.clone();
                observed = s.observed.clone();
            }
            for (int i = 0; i < counts.length; i++) {
                if (counts[i] == 0 || last[i] == null) {
                    continue;
                }
                String msg = String.format("%s of pooled '%s': %s (%d time(s), last: %s).",
                        headline(i), s.label, consequence(i), counts[i], last[i]);
                Map<String, Object> attributes = new LinkedHashMap<>();
                attributes.put("issue", ISSUES[i]);
                attributes.put("pooled", s.label);
                attributes.put("count", counts[i]);
                attributes.put("last", last[i]);
                if (operation[i] != null) {
                    attributes.put("operation", operation[i]);
                }
                IssueSeverity severity = i == USE_AFTER_RETURN ? IssueSeverity.HIGH : IssueSeverity.CRITICAL;
                ReportSections.addFinding(r.violations, r.structuredViolations, "PooledObjectUseAfterReturn",
                    severity, msg, attributes);
                String summary = headline(i) + " of " + s.label;
                r.grades.add(observed[i]
                        ? new GradedFindings.Grade(severity, TrustTier.FACT, summary,
                                DetectorTrust.Evidence.OBSERVED)
                        : new GradedFindings.Grade(severity, TrustTier.FACT, summary,
                                DetectorTrust.Evidence.ASSERTED));
            }
        }
        return DetectorFailurePolicy.checkedReport(this, r);
    }

    private static String headline(int issue) {
        return switch (issue) {
            case DUAL_ACTIVE_LEASE -> "Dual active lease";
            case DOUBLE_RETURN -> "Double return";
            default -> "Use after return";
        };
    }

    private static String consequence(int issue) {
        return switch (issue) {
            case DUAL_ACTIVE_LEASE -> "two borrowers hold one object at once, so neither has it to itself";
            case DOUBLE_RETURN -> "the object went back to the pool twice, so it can be lent to two borrowers";
            default -> "the object was used after its lease ended, so the use can interleave with the next borrower's";
        };
    }

    /** Clears every recorded object. */
    public void reset() {
        clearStates();
    }

    /** What {@link #analyze()} found. */
    public static final class Report implements GradedFindings {
        /** Findings as human-readable lines, for the text report. */
        public final List<String> violations = new ArrayList<>();
        /** The same findings as {@link Violation} objects, for machine-readable reports. */
        public final List<Violation> structuredViolations = new ArrayList<>();
        private final List<Grade> grades = new ArrayList<>();

        /**
         * {@return whether there are issues}
         */
        public boolean hasIssues() {
            return !violations.isEmpty();
        }

        /**
         * {@return one grade per finding, FACT: on OBSERVED evidence for a use after return a woven
         * field access drew, on ASSERTED evidence for one a record call drew}
         */
        @Override
        public List<Grade> grades() {
            return List.copyOf(grades);
        }

        @Override
        public String toString() {
            return ReportSections.findingsText("POOLED OBJECT USE AFTER RETURN", violations, REMEDY);
        }
    }
}
