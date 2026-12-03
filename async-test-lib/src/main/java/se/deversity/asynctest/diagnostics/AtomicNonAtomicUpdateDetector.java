package se.deversity.asynctest.diagnostics;

import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;

/**
 * Detects non-atomic compound updates on {@link AtomicInteger}, {@link AtomicLong},
 * {@link AtomicReference}, and similar: using {@code get()} then {@code set()} instead of
 * {@code compareAndSet()}, silently losing concurrent updates.
 *
 * <p>The Atomic* classes guarantee per-operation atomicity, but a {@code get}/{@code compute}/
 * {@code set} sequence is still a non-atomic read-modify-write that races with other threads.
 * The correct pattern is a CAS loop, or the built-in {@code updateAndGet}/{@code getAndUpdate}.
 *
 * <p>With the agent attached, a {@code get} followed by the same thread's {@code incrementAndGet},
 * {@code addAndGet} or another arithmetic update is a check-then-act too, {@code if (n.get() < LIMIT)
 * n.incrementAndGet()}, and is reported when another thread's update landed between the two
 * (#1249); see {@link #agentIncrement}.
 *
 * <p>Usage inside {@code @AsyncTest(includes = DetectorType.ATOMIC_NON_ATOMIC_UPDATE)}:
 * <pre>{@code
 * var mon = AsyncTestContext.atomicNonAtomicUpdateDetector();
 * int v = counter.get();
 * mon.recordGet(counter, "counter", Thread.currentThread());
 * counter.set(v + 1);   // BUG: concurrent updates from other threads are silently lost
 * mon.recordSet(counter, "counter", Thread.currentThread());
 * }</pre>
 */
public class AtomicNonAtomicUpdateDetector extends AbstractInstanceDetector<AtomicNonAtomicUpdateDetector.AtomicState> implements RoundScoped {

    /** How many per-thread lines one atomic's woven findings keep; the count stays exact. */
    private static final int MAX_WOVEN_DETAILS = 8;

    static final class AtomicState extends SelfGuard.TrackedInstance {
        final String name;
        final Map<Long, Integer> pendingGetByThread = new ConcurrentHashMap<>();
        final AtomicInteger      nonAtomicUpdates   = new AtomicInteger();
        /** Read-then-store pairs the agent saw two threads of a round make (#1157). */
        final AtomicInteger      wovenUpdates       = new AtomicInteger();
        final List<String>       details            = new CopyOnWriteArrayList<>();
        /** Threads that read then stored through woven calls in the round in progress (#1157). */
        final Set<Long>          roundUpdaters      = ConcurrentHashMap.newKeySet();
        /** Per thread, its last woven read that no store or update has spent yet. */
        final Map<Long, WovenRead> wovenReads       = new ConcurrentHashMap<>();
        /** Woven stores and updates of this atomic, so a read can tell one landed after it (#1249). */
        final AtomicInteger      writes             = new AtomicInteger();
        /** Reads another thread's update overtook before this thread's own update (#1249). */
        final AtomicInteger      checkThenUpdates   = new AtomicInteger();
        /** Where the stores behind {@link #wovenUpdates} were made (#1727). */
        final AccessSites        storeSites         = new AccessSites();
        /** Where the updates behind {@link #checkThenUpdates} were made (#1727). */
        final AccessSites        updateSites        = new AccessSites();
        /** The locks every read-then-store pair of this round held throughout; null before one. */
        final AtomicReference<int @Nullable []> roundPairLocks = new AtomicReference<>();

        AtomicState(String name) { this.name = name; }
    }

    /** A woven read: the locks held at it, and how many woven writes the atomic had seen. */
    record WovenRead(int[] locks, int writesSeen) { }

    @Override
    AtomicState newState(Object instance, String label) {
        return new AtomicState(label);
    }

    /**
     * Call after {@code atomic.get()}.
     *
     * @param atomic the atomic being recorded, tracked by identity
     * @param name a label identifying the atomic in the report
     * @param thread the thread performing the operation
     */
    public void recordGet(Object atomic, String name, Thread thread) {
        if (atomic == null || thread == null) return;
        AtomicState s = stateFor(atomic, name, "Atomic");
        s.noteAccess(atomic, false);
        s.pendingGetByThread.put(thread.threadId(), 1);
    }

    /**
     * Call after {@code atomic.set()} (a non-CAS write).
     * If the same thread previously called {@link #recordGet} without an intervening CAS,
     * the sequence is flagged as a lost-update race.
     *
     * @param atomic the atomic being recorded, tracked by identity
     * @param name a label identifying the atomic in the report
     * @param thread the thread performing the operation
     */
    public void recordSet(Object atomic, String name, Thread thread) {
        if (atomic == null || thread == null) return;
        AtomicState s = stateFor(atomic, name, "Atomic");
        s.noteAccess(atomic, true);
        Integer pending = s.pendingGetByThread.remove(thread.threadId());
        if (pending != null) {
            s.nonAtomicUpdates.incrementAndGet();
            s.details.add(String.format(
                "Thread '%s' read %s then set it without compareAndSet — update is lost under concurrency",
                thread.getName(), s.name));
        }
    }

    /**
     * Call after a successful {@code atomic.compareAndSet()} — clears the pending-get flag.
     *
     * @param atomic the atomic being recorded, tracked by identity
     * @param name a label identifying the atomic in the report
     * @param thread the thread performing the operation
     */
    public void recordCas(Object atomic, String name, Thread thread) {
        if (atomic == null || thread == null) return;
        stateFor(atomic, name, "Atomic").pendingGetByThread.remove(thread.threadId());
    }

    /**
     * Records a read the agent saw at a call site (#1157).
     *
     * @param atomic the atomic the call site read, tracked by identity
     * @since 1.14.1
     */
    public void agentRead(Object atomic) {
        agentRead(atomic, null, atomic);
    }

    /**
     * {@link #agentRead(Object)} for a slot that is not an object of its own: a field reached
     * through an updater, tracked by {@code key} and named {@code name}, whose receiver's monitor
     * is the one that can guard it (#1275).
     *
     * @param key      the object the slot is tracked by
     * @param name     the slot's name in a finding; {@code null} names it after {@code key}
     * @param receiver the object whose field the slot is
     * @since 1.14.4
     */
    public void agentRead(Object key, @Nullable String name, Object receiver) {
        if (key == null) return;
        AtomicState s = stateFor(key, name, "Atomic");
        s.noteAccess(receiver, false);
        s.wovenReads.put(Thread.currentThread().threadId(),
                new WovenRead(HeldLocks.intersect(null, receiver, true), s.writes.get()));
    }

    /**
     * Records a plain store the agent saw at a call site (#1157). Unlike {@link #recordSet}, where
     * the test says it wrote a compound update, this sees every store in the code under test, so
     * two things that are correct must stay silent. A single writer doing {@code set(get() + 1)}
     * while others read loses nothing, so a read then store counts only once a second thread of the
     * round has done the same. And a lock-free read elsewhere says nothing about an update made
     * under a lock, which is how Spring's {@code ConcurrentReferenceHashMap} and Jackson's
     * {@code PrivateMaxEntriesMap} keep their counts: so each pair is judged by the locks it held
     * from its read to its store, not by every access the atomic ever saw.
     *
     * @param atomic the atomic the call site wrote, tracked by identity
     * @since 1.14.1
     */
    public void agentStore(Object atomic) {
        agentStore(atomic, null, atomic);
    }

    /**
     * {@link #agentStore(Object)} for a slot tracked by {@code key}, as
     * {@link #agentRead(Object, String, Object)} describes (#1275).
     *
     * @param key      the object the slot is tracked by
     * @param name     the slot's name in a finding; {@code null} names it after {@code key}
     * @param receiver the object whose field the slot is
     * @since 1.14.4
     */
    public void agentStore(Object key, @Nullable String name, Object receiver) {
        if (key == null) return;
        AtomicState s = stateFor(key, name, "Atomic");
        s.noteAccess(receiver, true);
        s.writes.incrementAndGet();
        Thread thread = Thread.currentThread();
        WovenRead atRead = s.wovenReads.remove(thread.threadId());
        if (atRead == null) {
            return;
        }
        int[] heldThroughout = HeldLocks.intersect(atRead.locks(), receiver, true);
        int[] commonToPairs = s.roundPairLocks.updateAndGet(common -> common == null
                ? heldThroughout : Lockset.intersect(common, heldThroughout));
        boolean firstThisRound = s.roundUpdaters.add(thread.threadId());
        if (s.roundUpdaters.size() < 2 || commonToPairs.length > 0) {
            return;
        }
        s.wovenUpdates.incrementAndGet();
        s.storeSites.note(true, "set");
        if (firstThisRound && s.details.size() < MAX_WOVEN_DETAILS) {
            s.details.add(String.format(
                "Thread '%s' read %s then set it, as another thread did in the same round, "
                    + "without compareAndSet", thread.getName(), s.name));
        }
    }

    /**
     * Records a store to an {@code AtomicReference} the agent saw (#1174). An enum, a
     * {@code Boolean} or {@code null} is a status rather than something built from the read, which is
     * what Jackson's {@code drainStatus} is, so it ends the read as a swap does. Anything else is
     * judged as {@link #agentStore} judges a number.
     *
     * @param reference the reference the call site wrote, tracked by identity
     * @param stored    what it stored
     * @since 1.14.1
     */
    public void agentReferenceStore(Object reference, @Nullable Object stored) {
        if (stored == null || stored instanceof Enum<?> || stored instanceof Boolean) {
            agentSwap(reference);
        } else {
            agentStore(reference);
        }
    }

    /**
     * Records an atomic update the agent saw at a call site, which ends a pending read (#1157).
     *
     * @param atomic the atomic the call site updated, tracked by identity
     * @since 1.14.1
     */
    public void agentSwap(Object atomic) {
        agentSwap(atomic, null);
    }

    /**
     * {@link #agentSwap(Object)} for a slot tracked by {@code key} (#1275).
     *
     * @param key  the object the slot is tracked by
     * @param name the slot's name in a finding; {@code null} names it after {@code key}
     * @since 1.14.4
     */
    public void agentSwap(Object key, @Nullable String name) {
        if (key == null) return;
        AtomicState s = stateFor(key, name, "Atomic");
        s.writes.incrementAndGet();
        s.wovenReads.remove(Thread.currentThread().threadId());
    }

    /**
     * Records an atomic arithmetic update the agent saw at a call site ({@code incrementAndGet},
     * {@code getAndIncrement}, the decrements, {@code addAndGet}, {@code getAndAdd}), and reports a
     * check-then-act (#1249). Alone it is one atomic update. After this thread's own read with no
     * update of its own between, it is the act half of {@code if (n.get() < LIMIT)
     * n.incrementAndGet()}, which the update cannot make atomic: so it is reported when another
     * thread's update of the atomic landed between the read and this one, which is the interleaving
     * that over-admits, and when no lock was held from the read through this update. The agent
     * cannot see values, so it judges the update's method instead: an update in a method where no
     * branch tests an atomic read is woven as a swap and never reaches here (#1611), and any other
     * update matches the read even when the code ignored it.
     *
     * @param atomic the atomic the call site updated, tracked by identity
     * @since 1.14.3
     */
    public void agentIncrement(Object atomic) {
        agentIncrement(atomic, null, atomic);
    }

    /**
     * {@link #agentIncrement(Object)} for a slot tracked by {@code key}, as
     * {@link #agentRead(Object, String, Object)} describes (#1275).
     *
     * @param key      the object the slot is tracked by
     * @param name     the slot's name in a finding; {@code null} names it after {@code key}
     * @param receiver the object whose field the slot is
     * @since 1.14.4
     */
    public void agentIncrement(Object key, @Nullable String name, Object receiver) {
        if (key == null) return;
        AtomicState s = stateFor(key, name, "Atomic");
        s.noteAccess(receiver, true);
        Thread thread = Thread.currentThread();
        WovenRead read = s.wovenReads.remove(thread.threadId());
        int writesBefore = s.writes.getAndIncrement();
        if (read == null || writesBefore == read.writesSeen()
                || HeldLocks.intersect(read.locks(), receiver, true).length > 0) {
            return;
        }
        s.checkThenUpdates.incrementAndGet();
        s.updateSites.note(true, "update");
        if (s.details.size() < MAX_WOVEN_DETAILS) {
            s.details.add(String.format(
                "Thread '%s' read %s, another thread updated it, then the first updated it as if "
                    + "its read still held", thread.getName(), s.name));
        }
    }

    /**
     * Closes the round in progress: a get left pending on a pool thread must not pair with a
     * set that the same thread makes in the next round, which the runner orders after it.
     *
     * @since 1.11.2
     */
    @Override
    public void markInvocationStart() {
        for (AtomicState s : states()) {
            s.pendingGetByThread.clear();
            s.wovenReads.clear();
            s.roundUpdaters.clear();
            s.roundPairLocks.set(null);
        }
    }

    /**
     * {@return report of non-atomic compound updates}
     */
    public AtomicNonAtomicUpdateReport analyze() {
        AtomicNonAtomicUpdateReport r = new AtomicNonAtomicUpdateReport();
        for (AtomicState s : states()) {
            // A get+set pair inside a critical section every access of its round shares is
            // excluded from the interleaving this detector names, so the lockset decides, as for
            // the Shared* family. Judged per round: the runner orders rounds, so a different lock
            // in each round loses no update. A single thread's get+set still counts, as it always
            // has: the pattern is the finding, and the next thread only has to arrive.
            if (s.nonAtomicUpdates.get() > 0 && s.sawUnguardedRound()) {
                String finding = String.format("%s: %d non-atomic get+set sequence(s) detected" + SelfGuard.REPORT_NOTE,
                    s.name, s.nonAtomicUpdates.get());
                r.add(finding, new AccessSites()); // the test's own record call is the place
                r.grades.add(new GradedFindings.Grade(IssueSeverity.HIGH, TrustTier.VERDICT, finding,
                        DetectorTrust.Evidence.CONTEXTUAL));
                r.details.addAll(s.details);
            }
            // The agent sees calls and not values, so it cannot tell set(get() + 1) from a thread
            // that reads and then stores something unrelated. That is a prompt to look, not a
            // verdict: the test's own record call is what says an update was compound.
            if (s.wovenUpdates.get() > 0 && s.sawUnguardedRound()) {
                String finding = String.format("%s: %d get+set sequence(s) from two threads of a round, "
                    + "with no lock held across both" + SelfGuard.REPORT_NOTE,
                    s.name, s.wovenUpdates.get());
                r.add(finding, s.storeSites);
                r.grades.add(new GradedFindings.Grade(IssueSeverity.HIGH, TrustTier.PROMPT, finding,
                        DetectorTrust.Evidence.HEURISTIC));
                r.details.addAll(s.details);
            }
            // A check, another thread's update, then this thread's update (#1249): seen, not
            // inferred, but whether the update depended on the check is not, so a prompt.
            if (s.checkThenUpdates.get() > 0 && s.sawUnguardedRound()) {
                String finding = String.format("%s: %d check-then-update sequence(s): a thread read it, "
                    + "another thread updated it, then the first updated it with no lock held across "
                    + "its read and update" + SelfGuard.REPORT_NOTE, s.name, s.checkThenUpdates.get());
                r.add(finding, s.updateSites);
                r.grades.add(new GradedFindings.Grade(IssueSeverity.HIGH, TrustTier.PROMPT, finding,
                        DetectorTrust.Evidence.HEURISTIC));
                if (s.wovenUpdates.get() == 0) {
                    r.details.addAll(s.details);
                }
            }
        }
        return DetectorFailurePolicy.checkedReport(this, r);
    }

    /** Report produced by {@link #analyze()}. */
    public static class AtomicNonAtomicUpdateReport implements GradedFindings {
        final List<String> violations = new ArrayList<>();
        /** Where each finding's atomic was updated, by its index in {@link #violations}. */
        private final List<AccessSites> sites = new ArrayList<>();
        final List<GradedFindings.Grade> grades = new ArrayList<>();
        /** The findings as Violations, at the severity the text resolved to (#801). */
        public final List<Violation> structuredViolations = new ArrayList<>();
        final List<String> details    = new ArrayList<>();

        private void add(String finding, AccessSites where) {
            violations.add(finding);
            sites.add(where);
            structuredViolations.add(new Violation("AtomicNonAtomicUpdate", IssueSeverity.HIGH,
                    finding, where.sites(), Map.of(), Instant.now()));
        }

        /**
         * {@return whether there are issues}
         */
        public boolean hasIssues() { return !violations.isEmpty(); }

        /**
         * A recorded get and set is the test saying an update was compound, so it stays a verdict.
         * A woven pair is a call shape, so it is a prompt, on {@code HEURISTIC} evidence (#1157).
         */
        @Override
        public List<GradedFindings.Grade> grades() { return List.copyOf(grades); }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder("ATOMIC NON-ATOMIC UPDATE DETECTED:\n");
            for (int i = 0; i < violations.size(); i++) {
                sites.get(i).print(sb, "  ", violations.get(i));
            }
            for (String d : details)    sb.append("    * ").append(d).append("\n");
            sb.append("  Why: A get() followed by set() on an AtomicXxx is not atomic as a compound operation — another thread\n")
              .append("       can write a new value between the get() and the set(), and that write is silently overwritten by\n")
              .append("       the set(). The result appears correct per-thread but loses the other thread's update entirely.\n")
              .append("  Fix:\n")
              .append("    - Use ref.updateAndGet(v -> v + delta) for read-modify-write on a single field\n")
              .append("    - Use compareAndSet() in a retry loop when multiple fields must change together atomically:\n")
              .append("        do { old = ref.get(); newVal = compute(old); } while (!ref.compareAndSet(old, newVal));\n")
              .append("    - For pure counters, LongAdder gives better throughput under high contention");
            return sb.toString();
        }
    }
}
