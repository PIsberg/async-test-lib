package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import se.deversity.vibetags.annotations.AITestDriven;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.time.Instant;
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
 * use is not tracked. The one false positive left by design: a holder that hands the object to the
 * very thread that returned the previous lease draws {@code useAfterReturn} for that thread's use.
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
        Thread self = Thread.currentThread();
        LeaseState s = stateFor(pooled, null);
        synchronized (s) {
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
            if (s.lease == Lease.IDLE && s.returnedAfterLease) {
                s.add(USE_AFTER_RETURN, String.format(
                        "thread '%s' ran %s on it while it was back in the pool, returned by thread '%s'",
                        self.getName(), op, s.lastReturnerName), op);
            } else if (s.lease == Lease.LENT && s.holder != self.threadId()
                    && s.returnedAfterLease && s.lastReturner == self.threadId()) {
                s.add(USE_AFTER_RETURN, String.format(
                        "thread '%s' ran %s on it after returning it, while thread '%s' held the next lease",
                        self.getName(), op, s.holderName), op);
            }
        }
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
            synchronized (s) {
                counts = s.counts.clone();
                last = s.last.clone();
                operation = s.operation.clone();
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
                r.violations.add(msg);
                r.structuredViolations.add(new Violation("PooledObjectUseAfterReturn",
                        i == USE_AFTER_RETURN ? IssueSeverity.HIGH : IssueSeverity.CRITICAL,
                        msg, List.of(), Map.copyOf(attributes), Instant.now()));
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
            if (violations.isEmpty()) {
                return "POOLED OBJECT USE AFTER RETURN - clean";
            }
            StringBuilder sb = new StringBuilder("POOLED OBJECT USE AFTER RETURN DETECTED:\n");
            for (String v : violations) {
                sb.append("  - ").append(v).append('\n');
            }
            sb.append("  Fix: ").append(REMEDY).append('\n');
            return sb.toString();
        }
    }
}
