package se.deversity.asynctest.diagnostics;

import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import java.time.Instant;
import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicStampedReference;
import java.util.function.LongSupplier;

/**
 * Detects the ABA Problem in atomic operations.
 * 
 * ABA Problem: 
 * 1. Thread A reads value X as A
 * 2. Thread B changes A -> B -> A (value is back to A)
 * 3. Thread A's CAS(X, A, C) succeeds, but X was modified!
 * 
 * This is a subtle bug in lock-free code that can cause:
 * - Data structure corruption
 * - Lost updates
 * - Incorrect synchronization
 *
 * <p><strong>What is a finding.</strong> Only that interleaving: a thread records the read its
 * compare-and-set expects ({@link #recordRead(String, Object)}), <em>other</em> threads record a
 * change away from that value and a change back to it, and the first thread records a
 * successful compare-and-set expecting the value it read. Record each event where it happens, on
 * the thread doing it, and record every change: the detector sees records, not operations.
 *
 * <p><strong>How the change back is placed before the compare-and-set.</strong> A change recorded
 * before the compare-and-set's record is taken as before it, and one recorded before the read as
 * seen by it. A change recorded after the compare-and-set is not thereby after it: recording is
 * not atomic with the operation, and another thread can swing A to B to A inside the window and
 * record it late (#779). A timestamp does not settle that. A {@code nanoTime} taken in the record
 * call orders the records, which the record sequence already does, and says nothing about when
 * the operation ran. A {@link HappensBefore} stamp orders two events only where the program
 * published an edge between them, which recording-fed code mostly has not, and in that model an
 * edge only ever removes a finding. The values settle it. A successful compare-and-set leaves the
 * variable at the value it wrote, so a change away from A that came after it needs the variable to
 * leave that value first. When nothing recorded after the read, neither a change nor a successful
 * compare-and-set, takes the variable off the value the compare-and-set wrote, the late A-B-A came
 * before the compare-and-set and it is reported. When something does, the toggle may have followed
 * it, and it is not. The window ends at the next round start ({@link #markInvocationStart()}),
 * because the harness orders its rounds.
 *
 * <p><strong>A store of the thread's own.</strong> A thread that put A there itself after its read,
 * and then compares against A, relies on that store: what others did before it is no ABA, and what they
 * did after it is (#1622). The store's recorded old value places it: a store that followed the change
 * recorded before it found that change's value there, so one that found another was recorded late and
 * counts for nothing, as does a store of A over A, which could have run on either side of a toggle.
 *
 * <p><strong>Limits.</strong> The verdict assumes every change to the variable is recorded. An
 * unrecorded write that takes the variable off the value a compare-and-set wrote hides the one
 * witness that a toggle recorded after it really followed it, so that toggle is reported. The
 * read side has no such witness: a read changes nothing, and it sees A whether an A-B-A ran just
 * before it or just after it. A change recorded after the read is therefore taken as after it
 * (#810). That is wrong only when the toggle ran wholly before the read and both of its records
 * landed after the read's, which needs two threads, one moving the value away and another moving
 * it back, or one thread that makes both changes before recording the first: a thread that
 * records each change right after making it cannot. Those records are the records of a real ABA,
 * so it is reported as one.
 *
 * <p><strong>With the agent.</strong> Attached with {@code fields=true}, the agent substitutes
 * every {@code AtomicReference} {@code get}, {@code getAcquire}, {@code set}, {@code lazySet},
 * {@code setRelease}, {@code compareAndSet} and {@code getAndSet} in woven code, and on a thread
 * whose test has this detector each runs through an {@link AgentSlot}, which takes its record
 * inside the same lock as the operation (#817). So do the reference slots that are not an
 * {@code AtomicReference}: a field reached through an {@code AtomicReferenceFieldUpdater} or a
 * {@code VarHandle}, and an {@code AtomicReferenceArray} element or array element a handle reaches,
 * each a slot of its own, and an {@code AtomicStampedReference}, judged on its (reference, stamp)
 * pair: a compare-and-set that succeeds after the pair left and came back reused a stamp. The
 * records of one atomic are then in the order
 * its woven operations ran, so neither limit above applies there: a toggle that ran before a read
 * is recorded before it, and one recorded after a compare-and-set ran after it. The finding is
 * also narrowed to the case an A-B-A can hurt. A compare-and-set whose expected value can carry
 * no state is judged harmless: {@code null}, an enum constant, a boxed number, a {@code String},
 * or a value whose instance fields are all final and reach no such state, followed three fields
 * deep, so a record of numbers is harmless and a record holding a {@code List} is not (#817).
 * Nothing behind a harmless value can have changed while it was away, so a state machine's A-B-A is silent.
 * A value that can carry state is then asked whether it did (#1325): the mutable fields of its own
 * are read when a thread reads the value and again when that thread's compare-and-set finds it
 * back, and a value that came back holding what it held is silent. So a stack that allocates a node
 * per push is silent when a push and a pop above the head bring the head back, since the node's
 * {@code next} is what the popping thread read, while a stack that pushes a popped node back over a
 * different {@code next} is reported. Its own fields are compared by identity for a reference. A
 * new value the read found one link further, over two fields of the node's own type, is asked for
 * too (#1326): a pop of two nodes that installs {@code head.next.next} is reported when the value
 * came back holding what it held but that path no longer leads to the new value. A swap to
 * something found through a holder object or computed from deeper state (a new node, a sum,
 * {@code null}) leaves no such path and is not seen to be stale, and a node that came back exactly
 * as it was is silent, also for a caller to whom its having left matters. A push, whose new value
 * leads to the expected one along one link within eight nodes, does not depend on where the
 * expected node's links lead, so those are not compared, except one whose old target the pushed
 * node took over. An array, a value whose fields cannot be opened (a JDK collection) and a value
 * whose fields are all final but reach mutable state cannot be compared, and are reported as
 * before. An {@code AtomicStampedReference} is not asked: a pair that came back reused a stamp,
 * which is the defect whatever the value holds. A read counts for the piece of work that made it: on a
 * pool thread a later task or stage function is not judged by what an earlier one read, since the
 * value it expects was handed to it and may have been read later elsewhere (#2280). A value one stage
 * reads and the next swaps is therefore not judged. The agent's records keep no history, only each
 * thread's last read, what the value held then, and whether the value left it and came back since,
 * so a hot atomic costs one entry per thread. They are reported under the atomic's class and
 * identity, apart from the named variables above.
 *
 * <p>A value going A to B and back to A is not a finding on its own. One thread pushing and
 * then popping, a flag set and cleared, a counter incremented and decremented: each is an
 * A-B-A history, and none of them hurts a compare-and-set whose premise was read after the
 * toggle, or one taken by the thread that did the toggling. Such cycles are still counted in
 * {@link ABAReport#variablesWithCycles} and shown as context beside a finding.
 */
public class ABAProblemDetector implements RoundScoped {

    /** Labels for objects the test gave no name, numbered per kind within this detector (#860). */
    private final UnnamedLabels unnamedLabels = new UnnamedLabels();

    /**
     * Record order across all variables. It orders records, not the operations they describe;
     * see the class documentation for how a change recorded after a compare-and-set is judged.
     */
    private final AtomicLong sequence = new AtomicLong();

    /**
     * The {@link #sequence} value at each round start, ascending. A change recorded after a round
     * start happened after every compare-and-set recorded before it: the harness orders rounds.
     */
    @edu.umd.cs.findbugs.annotations.SuppressFBWarnings(value = "VO_VOLATILE_REFERENCE_TO_ARRAY",
            justification = "copy-on-write: a published array is never written again, so the "
                    + "volatile reference is the only publication its elements need")
    private volatile long[] roundStarts = new long[0];

    private static class AtomicValueHistory {
        final String varName;
        /**
         * The latest recorded read per thread. A compare-and-set takes its premise from the read
         * just before it, so a later read replaces an earlier one, a compare-and-set consumes
         * the read it was checked against, and a round start drops the rest.
         */
        final Map<Long, ValueRead> reads = new ConcurrentHashMap<>();
        /**
         * Guards {@link #changes}. A dedicated private lock rather than the list itself: this
         * class is extensible, so its fields are reachable by subclasses, and a lock a subclass
         * can also acquire is not a lock.
         */
        private final Object changesLock = new Object();
        /** Guarded by {@link #changesLock} — never touch it outside that monitor. */
        final List<ValueChange> changes = new ArrayList<>();
        final Map<IdentityKey, CASAttempt> casAttempts = new ConcurrentHashMap<>();
        final AtomicLong cycleCount = new AtomicLong(0);
        
        AtomicValueHistory(String name) {
            this.varName = name;
        }
    }
    
    private record ValueRead(long seq, Object value) { }

    private static class ValueChange {
        final Object oldValue;
        final Object newValue;
        final long seq;
        final long threadId;

        ValueChange(Object old, Object neu, long seq, long threadId) {
            this.oldValue = old;
            this.newValue = neu;
            this.seq = seq;
            this.threadId = threadId;
        }
        
        @SuppressWarnings({"PMD.CompareObjectsWithEquals", "ReferenceEquality"}) // identity equality intentional for atomic value tracking
        boolean isSameValue(Object v1, Object v2) {
            if (v1 == null && v2 == null) return true;
            if (v1 == null || v2 == null) return false;
            return v1.equals(v2) || v1 == v2;
        }
    }
    
    private static class CASAttempt {
        final Object expectedValue;
        final Object newValue;
        final long threadId;
        /** When a successful attempt was recorded; 0 for a failed one, which moved nothing. */
        final long seq;
        /** The recorded read this attempt was judged against; 0 when it is not judged. */
        final long premiseSeq;
        /** An A-B-A recorded before this attempt; one recorded after it is judged at analysis. */
        final boolean wasABA;

        CASAttempt(Object expected, Object neu, long threadId, long seq, long premiseSeq, boolean wasABA) {
            this.expectedValue = expected;
            this.newValue = neu;
            this.threadId = threadId;
            this.seq = seq;
            this.premiseSeq = premiseSeq;
            this.wasABA = wasABA;
        }
    }
    
    private final Map<String, AtomicValueHistory> trackedVariables = new ConcurrentHashMap<>();

    /**
     * The slots the agent feeds (#817): an {@code AtomicReference} by its identity, and a slot inside
     * a holder (a field reached through an updater or a {@code VarHandle}, or an array element) by
     * a {@link SlotKey}.
     */
    private final Map<Object, AgentSlot> agentSlots = new ConcurrentHashMap<>();

    /**
     * A slot inside {@code holder}: the field {@code selector} (an updater or a handle) reaches, or
     * the element at {@code index} when {@code selector} is {@code null}.
     */
    private record SlotKey(IdentityKey holder, @Nullable IdentityKey selector, int index) { }

    private volatile boolean enabled = true;

    /** Tells what the calling thread works on now, so that a read is not carried into other work (#2280). */
    private volatile LongSupplier workAtHand = () -> 0L;

    /**
     * Sets how a thread's pieces of work are told apart: a pool thread runs one task after another, and
     * what an earlier one read is not what a later one's compare-and-set expects (#2280).
     *
     * @param work answers, on the thread asking, with a number of the work it does now
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL)
    public void tellWorkBy(LongSupplier work) {
        workAtHand = work;
    }
    
    /**
     * Record a value change in an atomic variable.
     *
     * @param variableName a label identifying the variable in the report
     * @param oldValue the value present before the write
     * @param newValue the value being written
     */
    public void recordValueChange(String variableName, Object oldValue, Object newValue) {
        if (!enabled) return;
        
        AtomicValueHistory history = trackedVariables.computeIfAbsent(variableName,
            AtomicValueHistory::new
        );
        
        long tid = Thread.currentThread().threadId();
        synchronized (history.changesLock) {
            // Sequence taken under the lock, so the list stays in record order.
            history.changes.add(new ValueChange(oldValue, newValue, sequence.incrementAndGet(), tid));
        }
        
        // Detect cycles (A -> B -> A pattern)
        detectCycles(history);
    }
    
    /**
     * Record the read a compare-and-set will take as its expected value, on the thread that
     * reads it: the {@code observed = ref.get()} at the top of a lock-free retry loop.
     *
     * <p>This is what places the premise in time. Without it the detector cannot tell a
     * compare-and-set whose expected value was read before another thread's A-B-A from one read
     * after it, and it draws no ABA verdict.
     *
     * @param variableName a label identifying the variable in the report
     * @param observedValue the value read
     * @since 1.12.3
     */
    @API(status = Status.EXPERIMENTAL)
    public void recordRead(String variableName, Object observedValue) {
        if (!enabled) return;

        AtomicValueHistory history = trackedVariables.computeIfAbsent(variableName,
            AtomicValueHistory::new
        );
        long seq;
        synchronized (history.changesLock) {
            // Under the changes lock so the read is ordered against changes on this variable.
            seq = sequence.incrementAndGet();
        }
        history.reads.put(Thread.currentThread().threadId(), new ValueRead(seq, observedValue));
    }

    /**
     * Record a CAS (Compare-And-Swap) attempt, on the thread that made it.
     *
     * <p>A successful attempt is an ABA finding when this thread's last recorded read of the
     * variable in this round saw {@code expectedValue}, and after that read other threads recorded
     * a change away from it and a change back to it (see the class documentation). When this
     * thread recorded a store of {@code expectedValue} after the read, only what others did after
     * that store counts.
     *
     * @param variableName a label identifying the variable in the report
     * @param expectedValue the value the compare-and-set expected to find
     * @param newValue the value being written
     * @param succeeded the {@code succeeded} flag
     * @param actualCurrentValue the value actually found, when it differed from the expected one
     */
    public void recordCASAttempt(String variableName, Object expectedValue, Object newValue, 
                                 boolean succeeded, Object actualCurrentValue) {
        if (!enabled) return;
        
        AtomicValueHistory history = trackedVariables.computeIfAbsent(variableName,
            AtomicValueHistory::new
        );
        
        long tid = Thread.currentThread().threadId();
        // The attempt consumes its premise: a retry reads again before it tries again.
        ValueRead premise = history.reads.remove(tid);

        CASAttempt attempt;
        if (succeeded && premise != null && sameValue(premise.value(), expectedValue)) {
            long seq;
            boolean aba;
            synchronized (history.changesLock) {
                // Sequence taken under the lock, so every change already recorded precedes it.
                seq = sequence.incrementAndGet();
                // Detect ABA: the value moved away and came back while this thread held a stale read
                aba = abaReturn(history, history.changes, expectedValue, newValue, premise.seq(), tid, seq) != 0;
            }
            attempt = new CASAttempt(expectedValue, newValue, tid, seq, premise.seq(), aba);
        } else {
            attempt = new CASAttempt(expectedValue, newValue, tid,
                    succeeded ? sequence.incrementAndGet() : 0, 0, false);
        }

        history.casAttempts.put(new IdentityKey(attempt), attempt);
    }
    
    /**
     * An ABA is a value coming back to what it just was: a change {@code A -> B} immediately
     * followed by {@code B -> A}.
     *
     * <p>Two changes are all it takes to see that, and two is all the canonical case produces —
     * a lock-free stack head sitting at A, swung to B, swung back to A. There is no {@code ? -> A}
     * change, because A is the value the variable <em>started</em> with, never one it was written
     * to. The previous implementation required three changes and matched a {@code ? -> A},
     * {@code A -> B}, {@code B -> A} window, so the minimal cycle fell straight through its
     * {@code size() < 3} guard and was never counted.
     *
     * <p>Only the newest pair is examined: each pair is therefore checked
     * exactly once, as it is formed, instead of the whole history being rescanned on every
     * change (which inflated the cycle count quadratically).
     */
    private void detectCycles(AtomicValueHistory history) {
        List<ValueChange> changes = history.changes;

        // Reading two elements consistently, while other threads append, needs the lock held
        // across both reads.
        synchronized (history.changesLock) {
            int size = changes.size();
            if (size < 2) return;

            ValueChange previous = changes.get(size - 2);   // A -> B
            ValueChange latest = changes.get(size - 1);     // B -> A ?

            boolean contiguous = latest.isSameValue(previous.newValue, latest.oldValue);
            boolean returnedToStart = latest.isSameValue(previous.oldValue, latest.newValue);
            boolean actuallyMoved = !latest.isSameValue(previous.oldValue, previous.newValue);

            if (contiguous && returnedToStart && actuallyMoved) {
                history.cycleCount.incrementAndGet();
            }
        }
    }
    
    /**
     * The record position of the change back to {@code expected}, when after the attempting
     * thread's read at {@code readSeq} another thread recorded a change away from it and a thread
     * other than the attempting one then recorded a change back; 0 when none did.
     *
     * <p>The attempting thread's own changes are no part of the toggle: a thread cannot be surprised
     * by a toggle it made itself, and its own compare-and-set is recorded as a change too. A store
     * that put {@code expected} there replaces the read ({@link #ownStoreReplacingTheRead}).
     *
     * <p>Call it holding the history's changes lock: the list is appended to concurrently.
     *
     * @param written the value the compare-and-set wrote
     * @param casSeq  the attempt's record position
     */
    private static long abaReturn(AtomicValueHistory history, List<ValueChange> changes, Object expected,
                                  Object written, long readSeq, long casThread, long casSeq) {
        boolean movedAway = false;
        int first = firstAfter(changes, readSeq);
        for (int i = ownStoreReplacingTheRead(history, changes, first, expected, written, casThread, casSeq);
                i < changes.size(); i++) {
            ValueChange change = changes.get(i);
            if (change.threadId == casThread) {
                continue;
            }
            if (!movedAway) {
                movedAway = sameValue(change.oldValue, expected) && !sameValue(change.newValue, expected);
            } else if (sameValue(change.newValue, expected)) {
                return change.seq; // A -> B -> A behind this thread's back
            }
        }
        return 0;
    }

    /**
     * {@return where to start looking for a toggle: after the last store of the attempting thread's
     * own, when that store put {@code expected} there, else at {@code first}} A thread that stored
     * the value it then compares against relies on its store and not on its older read, so a toggle
     * before the store cannot have hurt it (#1622).
     *
     * <p>The compare-and-set's own change, {@code expected} to {@code written}, is not such a store,
     * on whichever side of the attempt it was recorded, and neither is one recorded after it. A store
     * whose old value is not what was there by the records before it was recorded late: it may have run
     * before the toggle, so it replaces nothing. Nor does a store of {@code expected} over itself,
     * which says the same on either side of a toggle.
     */
    private static int ownStoreReplacingTheRead(AtomicValueHistory history, List<ValueChange> changes, int first,
                                                Object expected, Object written, long casThread, long casSeq) {
        for (int i = changes.size() - 1; i >= first; i--) {
            ValueChange change = changes.get(i);
            if (change.threadId != casThread || change.seq > casSeq
                    || (sameValue(change.oldValue, expected)
                            && (sameValue(change.newValue, written) || sameValue(change.newValue, expected)))) {
                continue;
            }
            boolean replaces = sameValue(change.newValue, expected)
                    && (i == first || leftBehind(history, changes.get(i - 1), change));
            return replaces ? i + 1 : first;
        }
        return first;
    }

    /**
     * {@return whether the value {@code store} found is the one {@code before} left there, or one a
     * compare-and-set recorded between the two wrote} A test may record a compare-and-set as an
     * attempt only, with no change beside it.
     */
    private static boolean leftBehind(AtomicValueHistory history, ValueChange before, ValueChange store) {
        if (sameValue(before.newValue, store.oldValue)) {
            return true;
        }
        for (CASAttempt attempt : history.casAttempts.values()) {
            if (attempt.seq > before.seq && attempt.seq < store.seq && sameValue(attempt.newValue, store.oldValue)) {
                return true;
            }
        }
        return false;
    }

    /** {@return the index of the first change recorded after {@code seq}; the list is in record order} */
    private static int firstAfter(List<ValueChange> changes, long seq) {
        int low = 0;
        int high = changes.size();
        while (low < high) {
            int mid = (low + high) >>> 1;
            if (changes.get(mid).seq <= seq) {
                low = mid + 1;
            } else {
                high = mid;
            }
        }
        return low;
    }

    /**
     * Whether a judged attempt that saw no A-B-A when it was recorded had one after all, recorded
     * late: a change back to its expected value recorded after the attempt, before the next round
     * start, with nothing recorded after its read taking the variable off the value the attempt
     * wrote. The class documentation gives the reasoning.
     *
     * @param successfulBySeq every successful attempt on the variable, by record position
     */
    private boolean abaRecordedLate(AtomicValueHistory history, CASAttempt attempt,
                                    NavigableMap<Long, CASAttempt> successfulBySeq) {
        long windowEnd = windowEnd(attempt.seq);
        // A compare-and-set that expected the value this one wrote took the variable off it.
        for (CASAttempt other : successfulBySeq.subMap(attempt.premiseSeq, false, windowEnd, false).values()) {
            if (sameValue(other.expectedValue, attempt.newValue)) {
                return false;
            }
        }
        synchronized (history.changesLock) {
            List<ValueChange> changes = history.changes;
            int end = firstAfter(changes, windowEnd - 1);
            for (int i = firstAfter(changes, attempt.premiseSeq); i < end; i++) {
                if (sameValue(changes.get(i).oldValue, attempt.newValue)) {
                    return false; // so did this change, whoever made it
                }
            }
            long back = abaReturn(history, changes.subList(0, end), attempt.expectedValue,
                    attempt.newValue, attempt.premiseSeq, attempt.threadId, attempt.seq);
            return back > attempt.seq;
        }
    }

    /** {@return the record position of the first round start after {@code seq}, or no bound} */
    private long windowEnd(long seq) {
        long[] starts = roundStarts;
        // Positions are unique, so the search never finds seq itself and returns where it would go.
        int insertion = -(Arrays.binarySearch(starts, seq) + 1);
        return insertion < starts.length ? starts[insertion] : Long.MAX_VALUE;
    }

    @SuppressWarnings({"PMD.CompareObjectsWithEquals", "ReferenceEquality"}) // identity equality intentional for atomic value tracking
    private static boolean sameValue(Object v1, Object v2) {
        if (v1 == null && v2 == null) return true;
        if (v1 == null || v2 == null) return false;
        return v1.equals(v2) || v1 == v2;
    }
    
    /**
     * Analyze for ABA problems.
     *
     * @return the findings this detector collected during the run
     */
    public ABAReport analyzeABA() {
        ABAReport report = new ABAReport();
        
        for (AtomicValueHistory history : trackedVariables.values()) {
            long cycles = history.cycleCount.get();
            if (cycles > 0) {
                report.variablesWithCycles.put(history.varName, (int) cycles);
            }
            
            // Check for CAS attempts that succeeded despite ABA
            NavigableMap<Long, CASAttempt> successfulBySeq = null;
            for (CASAttempt attempt : history.casAttempts.values()) {
                boolean aba = attempt.wasABA;
                if (!aba && attempt.premiseSeq != 0) {
                    if (successfulBySeq == null) {
                        successfulBySeq = successfulBySeq(history);
                    }
                    aba = abaRecordedLate(history, attempt, successfulBySeq);
                }
                if (aba) {
                    report.successfulABACases.add(String.format(
                        "%s: CAS succeeded despite ABA (expected %s, set to %s)",
                        history.varName, attempt.expectedValue, attempt.newValue
                    ));
                }
            }
        }
        for (AgentSlot slot : agentSlots.values()) {
            slot.reportInto(report);
        }
        
        report.fillStructuredViolations();
        return DetectorFailurePolicy.checkedReport(this, report);
    }

    private static NavigableMap<Long, CASAttempt> successfulBySeq(AtomicValueHistory history) {
        NavigableMap<Long, CASAttempt> bySeq = new TreeMap<>();
        for (CASAttempt attempt : history.casAttempts.values()) {
            if (attempt.seq != 0) {
                bySeq.put(attempt.seq, attempt);
            }
        }
        return bySeq;
    }

    /**
     * Standardized alias for {@link #analyzeABA()}.
     *
     * @return the findings this detector collected during the run
     */
    public ABAReport analyze() {
        return analyzeABA();
    }
    /**
     * Clears recorded the observation so this instance can be reused for the next run.
     */
    public void reset() {
        trackedVariables.clear();
        agentSlots.clear();
        roundStarts = new long[0];
    }

    /**
     * Marks the start of a new invocation round. Called by {@code ConcurrencyRunner}, through
     * {@code AsyncTestContext}, after the previous round's workers have all finished, so every
     * change recorded from here on happened after every compare-and-set recorded before it and
     * cannot be the late record of an A-B-A one of them missed.
     *
     * <p>It also drops every read no compare-and-set consumed. A pooled worker runs the body again
     * on the same thread, and its compare-and-set in this round, with no read recorded in it, would
     * otherwise be judged against last round's read and last round's changes, all of which ended
     * before this round began (#810). No worker is running when the runner calls this; a read that
     * a thread the test left running records meanwhile is either kept or dropped, and dropping it
     * only withholds a verdict.
     *
     * @since 1.12.3
     */
    @Override
    public void markInvocationStart() {
        for (AtomicValueHistory history : trackedVariables.values()) {
            history.reads.clear();
        }
        for (AgentSlot slot : agentSlots.values()) {
            slot.forgetReads();
        }
        long[] started = roundStarts;
        long[] next = Arrays.copyOf(started, started.length + 1);
        next[started.length] = sequence.incrementAndGet();
        roundStarts = next;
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
    
    /**
     * {@return this detector's view of {@code atomic}, through which the agent performs each woven
     * operation on it (#817), or {@code null} while the detector is disabled}
     *
     * <p>Called by the agent's hooks on the thread making the call; test code records by name
     * instead.
     *
     * @param atomic the atomic a woven call site invoked
     * @since 1.12.3
     */
    @API(status = Status.INTERNAL)
    public @Nullable AgentSlot agentSlot(Object atomic) {
        if (!enabled) {
            return null;
        }
        IdentityKey key = new IdentityKey(atomic);
        AgentSlot slot = agentSlots.get(key);
        return slot != null ? slot
                : agentSlots.computeIfAbsent(key, k -> new AgentSlot(atomic.getClass().getSimpleName(), unnamedLabels, workAtHand));
    }

    /**
     * {@return this detector's view of the field {@code selector} reaches inside {@code holder}, or
     * {@code null} while the detector is disabled} (#817)
     *
     * <p>For a reference field reached through an {@code AtomicReferenceFieldUpdater} or a
     * {@code VarHandle}; the agent's hook hands each operation to the view, which performs it
     * under its own lock and records it there.
     *
     * @param holder   the object whose field is the slot
     * @param selector the updater or handle that reaches the field
     * @since 1.12.4
     */
    @API(status = Status.INTERNAL)
    public @Nullable AgentSlot agentSlot(Object holder, Object selector) {
        return enabled ? slotFor(new SlotKey(new IdentityKey(holder), new IdentityKey(selector), 0), holder) : null;
    }

    /**
     * {@return this detector's view of element {@code index} of {@code array}, an
     * {@code AtomicReferenceArray} or an array a {@code VarHandle} reaches, or {@code null} while
     * the detector is disabled} (#817)
     *
     * @param array the {@code AtomicReferenceArray} or Java array holding the element, compared by
     *              identity, so two arrays with equal contents are two slots
     * @param index the element's index
     * @since 1.12.4
     */
    @API(status = Status.INTERNAL)
    public @Nullable AgentSlot agentSlot(Object array, int index) {
        return enabled ? slotFor(new SlotKey(new IdentityKey(array), null, index), array) : null;
    }

    private AgentSlot slotFor(SlotKey key, Object holder) {
        AgentSlot slot = agentSlots.get(key);
        return slot != null ? slot
                : agentSlots.computeIfAbsent(key, k -> new AgentSlot(holder.getClass().getSimpleName(), unnamedLabels, workAtHand));
    }

    /**
     * One {@code AtomicReference} the agent feeds (#817): each woven operation on it runs here, with
     * its record taken inside the same lock, so the records of one atomic are in the order its
     * operations ran.
     *
     * <p>Only woven operations of threads whose test has this detector take the lock; any other
     * code touches the atomic as before. A change that bypasses the lock can hide an A-B-A, never
     * make one: every read and change judged here ran in the order it was recorded, so a reported
     * one really went from the value a thread read, away and back, before that thread's
     * compare-and-set expecting it succeeded.
     *
     * <p>No history is kept. Each thread's last read is the premise its next compare-and-set is
     * judged against, as on the recording path, and each change updates the other threads'
     * premises as it happens: away from the value they read, then back to it.
     *
     * @since 1.12.3
     */
    @API(status = Status.INTERNAL)
    public static final class AgentSlot {

        /** How many distinct findings one atomic keeps; each is one line of the report. */
        private static final int MAX_FINDINGS = 16;

        private final String label;
        private final Object lock = new Object();

        /** Guarded by {@link #lock}: one premise per thread that read this atomic. */
        private Premise[] premises = new Premise[2];
        /** Guarded by {@link #lock}. */
        private int premiseCount;
        /** Guarded by {@link #lock}: the last change, for the cycle count shown as context. */
        private @Nullable Object lastOld;
        /** Guarded by {@link #lock}. */
        private @Nullable Object lastNew;
        /** Guarded by {@link #lock}: the stamps of {@link #lastOld} and {@link #lastNew}. */
        private int lastOldStamp;
        /** Guarded by {@link #lock}. */
        private int lastNewStamp;
        /** Guarded by {@link #lock}: whether {@link #lastOld} and {@link #lastNew} hold a change. */
        private boolean anyChange;
        /** Guarded by {@link #lock}. */
        private int cycles;
        /** Guarded by {@link #lock}: expected and new value of each A-B-A compare-and-set. */
        private final List<Object[]> findings = new ArrayList<>();

        /** Tells one piece of the calling thread's work from another (#2280). */
        private final LongSupplier workAtHand;

        private AgentSlot(String kind, UnnamedLabels labels, LongSupplier workAtHand) {
            this.label = labels.next(kind);
            this.workAtHand = workAtHand;
        }

        /** Reads a reference slot: {@code holder} and {@code selector} or {@code index} name it. */
        @FunctionalInterface
        public interface SlotRead {
            /**
             * {@return what the slot holds}
             *
             * @param holder   the object or array holding the slot
             * @param selector the updater or handle that reaches it, or {@code null} for an element
             * @param index    the element's index, or 0
             */
            @Nullable Object read(Object holder, @Nullable Object selector, int index);
        }

        /** Stores into a reference slot named as {@link SlotRead} names it. */
        @FunctionalInterface
        public interface SlotStore {
            /**
             * Stores {@code value} into the slot.
             *
             * @param holder   the object or array holding the slot
             * @param selector the updater or handle that reaches it, or {@code null} for an element
             * @param index    the element's index, or 0
             * @param value    the reference to store
             */
            void store(Object holder, @Nullable Object selector, int index, @Nullable Object value);
        }

        /** Compares and swaps a reference slot named as {@link SlotRead} names it. */
        @FunctionalInterface
        public interface SlotSwap {
            /**
             * {@return whether the slot held {@code expected} and now holds {@code update}}
             *
             * @param holder   the object or array holding the slot
             * @param selector the updater or handle that reaches it, or {@code null} for an element
             * @param index    the element's index, or 0
             * @param expected the reference the slot must hold
             * @param update   the reference to store
             */
            boolean swap(Object holder, @Nullable Object selector, int index,
                         @Nullable Object expected, @Nullable Object update);
        }

        /** Stores into a reference slot and returns what it held, named as {@link SlotRead} names it. */
        @FunctionalInterface
        public interface SlotExchange {
            /**
             * {@return what the slot held before {@code value} was stored}
             *
             * @param holder   the object or array holding the slot
             * @param selector the updater or handle that reaches it, or {@code null} for an element
             * @param index    the element's index, or 0
             * @param value    the reference to store
             */
            @Nullable Object exchange(Object holder, @Nullable Object selector, int index,
                                      @Nullable Object value);
        }

        /**
         * Performs {@code read} on a slot other than an {@code AtomicReference} (#817), recorded as
         * the calling thread's premise, as {@link #get} records.
         *
         * @param holder   the object or array holding the slot
         * @param selector the updater or handle that reaches it, or {@code null} for an element
         * @param index    the element's index, or 0
         * @param read     the read, a non-capturing lambda
         * @return what the read returned
         */
        public @Nullable Object read(Object holder, @Nullable Object selector, int index, SlotRead read) {
            Object value;
            Premise mine;
            synchronized (lock) {
                value = read.read(holder, selector, index);
                mine = read(value);
            }
            mine.rememberStateOf(value);
            return value;
        }

        /**
         * Performs {@code store}, recorded as a change from what {@code current} read before it.
         *
         * @param holder   the object or array holding the slot
         * @param selector the updater or handle that reaches it, or {@code null} for an element
         * @param index    the element's index, or 0
         * @param value    the reference to store
         * @param current  reads what the slot holds now, a non-capturing lambda
         * @param store    the store, a non-capturing lambda
         */
        public void store(Object holder, @Nullable Object selector, int index, @Nullable Object value,
                          SlotRead current, SlotStore store) {
            synchronized (lock) {
                Object old = current.read(holder, selector, index);
                store.store(holder, selector, index, value);
                changed(old, value);
            }
        }

        /**
         * Performs {@code swap}, judged against the calling thread's premise as
         * {@link #compareAndSet} judges it.
         *
         * @param holder   the object or array holding the slot
         * @param selector the updater or handle that reaches it, or {@code null} for an element
         * @param index    the element's index, or 0
         * @param expected the reference the slot must hold
         * @param update   the reference to store
         * @param swap     the compare-and-set, a non-capturing lambda
         * @return whether it swapped
         */
        public boolean compareAndSet(Object holder, @Nullable Object selector, int index,
                                     @Nullable Object expected, @Nullable Object update, SlotSwap swap) {
            // Outside the lock, as in compareAndSet(AtomicReference, ...): it may load classes.
            boolean stateful = canCarryState(expected);
            boolean push = stateful && leadsTo(update, expected);
            synchronized (lock) {
                boolean swapped = swap.swap(holder, selector, index, expected, update);
                judgeCompareAndSet(expected, update, swapped, stateful, push);
                return swapped;
            }
        }

        /**
         * Performs {@code exchange}, recorded as a change from the value it returns.
         *
         * @param holder   the object or array holding the slot
         * @param selector the updater or handle that reaches it, or {@code null} for an element
         * @param index    the element's index, or 0
         * @param value    the reference to store
         * @param exchange the get-and-set, a non-capturing lambda
         * @return what the slot held
         */
        public @Nullable Object getAndSet(Object holder, @Nullable Object selector, int index,
                                          @Nullable Object value, SlotExchange exchange) {
            synchronized (lock) {
                Object old = exchange.exchange(holder, selector, index, value);
                changed(old, value);
                return old;
            }
        }

        /**
         * Performs {@code AtomicStampedReference.get(int[])}, recorded as the calling thread's
         * premise: the reference and the stamp read together (#817).
         *
         * @param atomic      the atomic this slot describes
         * @param stampHolder receives the stamp
         * @return the reference
         */
        public @Nullable Object getStamped(AtomicStampedReference<Object> atomic, int[] stampHolder) {
            synchronized (lock) {
                Object value = atomic.get(stampHolder);
                read(value, stampHolder[0]);
                return value;
            }
        }

        /**
         * Performs {@code AtomicStampedReference.getReference()}, recorded as {@link #getStamped}
         * records: the reference with the stamp it held at that moment.
         *
         * @param atomic the atomic this slot describes
         * @return the reference
         */
        public @Nullable Object getStampedReference(AtomicStampedReference<Object> atomic) {
            int[] stamp = new int[1];
            synchronized (lock) {
                Object value = atomic.get(stamp);
                read(value, stamp[0]);
                return value;
            }
        }

        /**
         * Performs {@code AtomicStampedReference.set}, recorded as a change of the pair.
         *
         * @param atomic the atomic this slot describes
         * @param value  the reference to store
         * @param stamp  the stamp to store
         */
        public void setStamped(AtomicStampedReference<Object> atomic, @Nullable Object value, int stamp) {
            int[] oldStamp = new int[1];
            synchronized (lock) {
                Object old = atomic.get(oldStamp);
                atomic.set(value, stamp);
                changed(old, oldStamp[0], value, stamp);
            }
        }

        /**
         * Performs {@code AtomicStampedReference.compareAndSet} or {@code weakCompareAndSet},
         * judged against the calling thread's premise of the pair. With a stamp that only grows, a
         * pair that left never comes back, so a reported one reused a stamp.
         *
         * @param atomic        the atomic this slot describes
         * @param expected      the reference the atomic must hold
         * @param update        the reference to store
         * @param expectedStamp the stamp it must hold
         * @param newStamp      the stamp to store
         * @param weak          whether the call was {@code weakCompareAndSet}
         * @return whether it swapped
         */
        public boolean compareAndSetStamped(AtomicStampedReference<Object> atomic, @Nullable Object expected,
                                            @Nullable Object update, int expectedStamp, int newStamp,
                                            boolean weak) {
            boolean stateful = canCarryState(expected);
            synchronized (lock) {
                boolean swapped = weak
                        ? atomic.weakCompareAndSet(expected, update, expectedStamp, newStamp)
                        : atomic.compareAndSet(expected, update, expectedStamp, newStamp);
                judgeCompareAndSet(expected, expectedStamp, update, newStamp, swapped, stateful, true, false);
                return swapped;
            }
        }

        /**
         * Performs {@code AtomicStampedReference.attemptStamp}, recorded, when it took, as a change
         * of the stamp alone.
         *
         * @param atomic   the atomic this slot describes
         * @param expected the reference the atomic must hold
         * @param newStamp the stamp to store
         * @return whether the stamp was set
         */
        public boolean attemptStamp(AtomicStampedReference<Object> atomic, @Nullable Object expected, int newStamp) {
            int[] oldStamp = new int[1];
            synchronized (lock) {
                Object current = atomic.get(oldStamp);
                boolean set = atomic.attemptStamp(expected, newStamp);
                if (set) {
                    changed(current, oldStamp[0], current, newStamp);
                }
                return set;
            }
        }

        /** Judges a compare-and-set against the caller's premise and records it. Call holding {@link #lock}. */
        @SuppressWarnings("ReferenceEquality") // the slot compares identity, so this does too
        private void judgeCompareAndSet(@Nullable Object expected, @Nullable Object update,
                                        boolean swapped, boolean stateful, boolean push) {
            judgeCompareAndSet(expected, 0, update, 0, swapped, stateful, false, push);
        }

        /**
         * Judges a compare-and-set of a (reference, stamp) pair, or of a reference alone when
         * {@code stamped} is false and both stamps are 0. Call holding {@link #lock}.
         */
        @SuppressWarnings("ReferenceEquality") // the slot compares identity, so this does too
        private void judgeCompareAndSet(@Nullable Object expected, int expectedStamp,
                                        @Nullable Object update, int newStamp,
                                        boolean swapped, boolean stateful, boolean stamped,
                                        boolean push) {
            Premise mine = premiseOf(Thread.currentThread().threadId());
            if (mine != null && mine.live) {
                if (swapped && mine.cameBack && mine.value == expected // NOPMD CompareObjectsWithEquals - identity, as the slot compares
                        && mine.stamp == expectedStamp
                        && mine.work == workAtHand.getAsLong()
                        && stateful && (stamped || !mine.stillSupports(expected, update, push))
                        && findings.size() < MAX_FINDINGS) {
                    findings.add(stamped
                            ? new Object[] {expected, update, expectedStamp, newStamp}
                            : new Object[] {expected, update});
                }
                mine.live = false;
            }
            if (swapped) {
                changed(expected, expectedStamp, update, newStamp);
            }
        }

        /** A thread's last read of the atomic and what happened to that value since. */
        private static final class Premise {
            final long thread;
            @Nullable Object value;
            /** The stamp read with {@link #value}; 0 for a slot without stamps. */
            int stamp;
            /** The work that made the read; a compare-and-set in other work is not judged by it (#2280). */
            long work;
            boolean live;
            boolean movedAway;
            boolean cameBack;
            /**
             * The mutable fields of {@link #value} whose values {@link #state} holds, or
             * {@code null} when its state was not read. Touched only by this premise's thread.
             */
            Field @Nullable [] stateFields;
            /** What {@link #stateFields} held just after the read. Touched only by this premise's thread. */
            @Nullable Object @Nullable [] state;
            /**
             * The objects {@link #value} led to two references deep just after the read (#1326), the
             * first {@link #farCount} entries: {@code far[i]} was {@code value.farVia[i].farField[i]}.
             * Touched only by this premise's thread.
             */
            @Nullable Object @Nullable [] far;
            Field @Nullable [] farVia;
            Field @Nullable [] farField;
            int farCount;
            /** Whether one of {@link #far} led back to {@link #value} at the read, as in a ring or by a {@code prev}. */
            boolean farLedBack;

            Premise(long thread) {
                this.thread = thread;
            }

            /**
             * Reads the mutable fields of the value this thread just read (#1325), so that a
             * compare-and-set that finds the value back can tell whether it came back as it was.
             * Called by the premise's thread after the slot's lock is released: the first answer
             * for a class opens its fields, and nothing that can load a class runs under that lock.
             * A value whose fields cannot all be opened, an array, and a value with no mutable
             * field of its own are left unread, and are judged as having changed.
             */
            void rememberStateOf(@Nullable Object read) {
                if (read == null) {
                    return;
                }
                References own = MUTABLE_FIELDS.get(read.getClass());
                Field[] fields = own.fields();
                if (!own.readable() || fields.length == 0) {
                    return;
                }
                @Nullable Object[] values = state != null && state.length == fields.length
                        ? state : new Object[fields.length];
                try {
                    for (int i = 0; i < fields.length; i++) {
                        values[i] = fields[i].get(read);
                    }
                } catch (IllegalAccessException | RuntimeException unreadable) {
                    return;
                }
                state = values;
                stateFields = fields;
                rememberFarOf(read);
            }

            /**
             * Reads what {@code read} leads to over two links between nodes of its kind, the first
             * {@value #FAR} found. Other fields are left out: an object they reach is not a place
             * a swap takes its new value from, and it may be one the swapping thread owns.
             */
            private void rememberFarOf(Object read) {
                try {
                    for (Field via : REFERENCE_FIELDS.get(read.getClass()).fields()) {
                        Object near = linksKind(via, read) ? via.get(read) : null;
                        if (near == null) {
                            continue;
                        }
                        for (Field field : REFERENCE_FIELDS.get(near.getClass()).fields()) {
                            Object found = linksKind(field, near) ? field.get(near) : null;
                            if (found == null) {
                                continue;
                            }
                            if (farCount == FAR) {
                                return;
                            }
                            rememberFar(via, field, found, leadsTo(found, read));
                        }
                    }
                } catch (IllegalAccessException | RuntimeException unreadable) {
                    forgetFar();
                }
            }

            /** Drops what an earlier read found, so the slot does not keep it reachable. */
            void forgetFar() {
                if (far != null) {
                    Arrays.fill(far, 0, farCount, null);
                }
                farCount = 0;
            }

            private void rememberFar(Field via, Field field, Object found, boolean ledBack) {
                @Nullable Object[] values = far;
                Field[] first = farVia;
                Field[] second = farField;
                if (values == null || first == null || second == null) {
                    values = new Object[FAR];
                    first = new Field[FAR];
                    second = new Field[FAR];
                    far = values;
                    farVia = first;
                    farField = second;
                }
                values[farCount] = found;
                first[farCount] = via;
                second[farCount] = field;
                farLedBack = farCount == 0 ? ledBack : farLedBack || ledBack;
                farCount++;
            }

            /**
             * {@return whether what this thread read behind {@code expected} still supports swapping
             * it for {@code update}}
             *
             * @param push whether {@code update} refers to {@code expected}, as a pushed node does
             */
            boolean stillSupports(@Nullable Object expected, @Nullable Object update, boolean push) {
                boolean pushed = push && !readBehind(update);
                return stateIsAsRead(expected, pushed ? update : null)
                        && (pushed || !movedFrom(expected, update));
            }

            /**
             * {@return whether the read found {@code update} behind the value and leading back to it}
             * The next nodes of a doubly linked list or a ring do, and installing one is a pop.
             */
            @SuppressWarnings("ReferenceEquality") // a field that names another object names it by identity
            private boolean readBehind(@Nullable Object update) {
                @Nullable Object[] values = state;
                if (stateFields == null || values == null) {
                    return false;
                }
                for (Object then : values) {
                    if (then == update) { // NOPMD CompareObjectsWithEquals - identity
                        return true;
                    }
                }
                for (int i = 0; farLedBack && far != null && i < farCount; i++) {
                    if (far[i] == update) { // NOPMD CompareObjectsWithEquals - identity
                        return true;
                    }
                }
                return false;
            }

            /**
             * {@return whether {@code update} is what the read found two references behind
             * {@code expected}, and no longer is} (#1326). False when a field of {@code expected}
             * holds it, since that is where the swap may have taken it from. Call when the fields of
             * {@code expected} are as read, so its first references lead where they led.
             */
            @SuppressWarnings("ReferenceEquality") // a field that names another object names it by identity
            private boolean movedFrom(@Nullable Object expected, @Nullable Object update) {
                @Nullable Object[] values = far;
                Field[] first = farVia;
                Field[] second = farField;
                if (values == null || first == null || second == null || expected == null || update == null) {
                    return false;
                }
                boolean moved = false;
                try {
                    if (holds(expected, update)) {
                        return false;
                    }
                    for (int i = 0; i < farCount; i++) {
                        Object near = first[i].get(expected);
                        if (values[i] == update && near != null) { // NOPMD CompareObjectsWithEquals - identity
                            if (second[i].get(near) == update) { // NOPMD CompareObjectsWithEquals - identity
                                return false;
                            }
                            moved = true;
                        }
                    }
                } catch (IllegalAccessException | RuntimeException unreadable) {
                    return false;
                }
                return moved;
            }

            /**
             * {@return whether every mutable field of {@code expected} holds what it held when this
             * thread read it} A reference field is compared by identity and a primitive by value.
             * False when the state was not read.
             *
             * @param pushed the node pushed over {@code expected}, or {@code null}: a push does not
             *               depend on where the links of {@code expected} lead, except on one whose
             *               old target the new node took over (#1326)
             */
            @SuppressWarnings("ReferenceEquality") // a field that names another object names it by identity
            private boolean stateIsAsRead(@Nullable Object expected, @Nullable Object pushed) {
                Field[] fields = stateFields;
                @Nullable Object[] values = state;
                if (fields == null || values == null || expected == null) {
                    return false;
                }
                try {
                    for (int i = 0; i < fields.length; i++) {
                        Object now = fields[i].get(expected);
                        Object then = values[i];
                        if (pushed != null && linksKind(fields[i], expected) && !holds(pushed, then)) {
                            continue;
                        }
                        boolean same = fields[i].getType().isPrimitive()
                                ? now.equals(then)
                                : now == then; // NOPMD CompareObjectsWithEquals - identity
                        if (!same) {
                            return false;
                        }
                    }
                } catch (IllegalAccessException | RuntimeException unreadable) {
                    return false;
                }
                return true;
            }
        }

        /**
         * Performs {@code AtomicReference.get}, recorded as the calling thread's premise.
         *
         * @param atomic the atomic this slot describes
         * @return what {@code get} returned
         */
        public @Nullable Object get(AtomicReference<Object> atomic) {
            Object value;
            Premise mine;
            synchronized (lock) {
                value = atomic.get();
                mine = read(value);
            }
            mine.rememberStateOf(value);
            return value;
        }

        /**
         * Performs {@code AtomicReference.getAcquire}, recorded as {@link #get} records.
         *
         * @param atomic the atomic this slot describes
         * @return what {@code getAcquire} returned
         */
        public @Nullable Object getAcquire(AtomicReference<Object> atomic) {
            Object value;
            Premise mine;
            synchronized (lock) {
                value = atomic.getAcquire();
                mine = read(value);
            }
            mine.rememberStateOf(value);
            return value;
        }

        /**
         * Performs {@code AtomicReference.set}, recorded as a change from what the atomic held.
         *
         * @param atomic the atomic this slot describes
         * @param value  the reference to store
         */
        public void set(AtomicReference<Object> atomic, @Nullable Object value) {
            synchronized (lock) {
                Object old = atomic.get();
                atomic.set(value);
                changed(old, value);
            }
        }

        /**
         * Performs {@code AtomicReference.lazySet}, recorded as {@link #set} records.
         *
         * @param atomic the atomic this slot describes
         * @param value  the reference to store
         */
        public void lazySet(AtomicReference<Object> atomic, @Nullable Object value) {
            synchronized (lock) {
                Object old = atomic.get();
                atomic.lazySet(value);
                changed(old, value);
            }
        }

        /**
         * Performs {@code AtomicReference.setRelease}, recorded as {@link #set} records.
         *
         * @param atomic the atomic this slot describes
         * @param value  the reference to store
         */
        public void setRelease(AtomicReference<Object> atomic, @Nullable Object value) {
            synchronized (lock) {
                Object old = atomic.get();
                atomic.setRelease(value);
                changed(old, value);
            }
        }

        /**
         * Performs {@code AtomicReference.getAndSet}, recorded as a change from the value it
         * returns.
         *
         * @param atomic the atomic this slot describes
         * @param value  the reference to store
         * @return the reference the atomic held
         */
        public @Nullable Object getAndSet(AtomicReference<Object> atomic, @Nullable Object value) {
            synchronized (lock) {
                Object old = atomic.getAndSet(value);
                changed(old, value);
                return old;
            }
        }

        /**
         * Performs {@code AtomicReference.compareAndSet}, judged against the calling thread's
         * premise and recorded, when it swapped, as a change from {@code expected}. Either way the
         * premise is used up: a retry reads again.
         *
         * @param atomic   the atomic this slot describes
         * @param expected the reference the atomic must hold
         * @param update   the reference to store
         * @return whether it swapped
         */
        @SuppressWarnings("ReferenceEquality") // the atomic compares identity, so this does too
        public boolean compareAndSet(AtomicReference<Object> atomic, @Nullable Object expected,
                                     @Nullable Object update) {
            // Outside the lock: the first answer for a class reads its fields, which may load
            // classes, and nothing that can load a class runs under this lock.
            boolean stateful = canCarryState(expected);
            boolean push = stateful && leadsTo(update, expected);
            synchronized (lock) {
                boolean swapped = atomic.compareAndSet(expected, update);
                judgeCompareAndSet(expected, update, swapped, stateful, push);
                return swapped;
            }
        }

        /** Records the calling thread's read and returns its premise. Call holding {@link #lock}. */
        private Premise read(@Nullable Object value) {
            return read(value, 0);
        }

        /**
         * Records the calling thread's read of a value and its stamp, and returns its premise.
         * Call holding {@link #lock}.
         */
        private Premise read(@Nullable Object value, int stamp) {
            long me = Thread.currentThread().threadId();
            Premise mine = premiseOf(me);
            if (mine == null) {
                if (premiseCount == premises.length) {
                    premises = Arrays.copyOf(premises, premiseCount * 2);
                }
                mine = new Premise(me);
                premises[premiseCount] = mine;
                premiseCount++;
            }
            mine.value = value;
            mine.stamp = stamp;
            mine.work = workAtHand.getAsLong();
            mine.live = true;
            mine.movedAway = false;
            mine.cameBack = false;
            mine.stateFields = null;
            mine.forgetFar();
            return mine;
        }

        /**
         * Applies a change the calling thread made to every other thread's premise, retires the
         * calling thread's own premise, and counts a change that undoes the one before it. Call
         * holding {@link #lock}.
         */
        private void changed(@Nullable Object old, @Nullable Object neu) {
            changed(old, 0, neu, 0);
        }

        /**
         * As {@link #changed(Object, Object)}, for a (reference, stamp) pair: a value is the same
         * only when both the reference and the stamp are. Call holding {@link #lock}.
         */
        @SuppressWarnings("ReferenceEquality") // the atomic compares identity, so this does too
        private void changed(@Nullable Object old, int oldStamp, @Nullable Object neu, int newStamp) {
            long me = Thread.currentThread().threadId();
            for (int i = 0; i < premiseCount; i++) {
                Premise other = premises[i];
                if (other.thread == me) {
                    // A thread's own store supersedes what it read: a compare-and-set it makes
                    // next follows that store, not the read (#1600).
                    other.live = false;
                    continue;
                }
                if (!other.live || other.cameBack) {
                    continue;
                }
                boolean wasTheirs = old == other.value && oldStamp == other.stamp; // NOPMD CompareObjectsWithEquals - identity
                boolean isTheirs = neu == other.value && newStamp == other.stamp; // NOPMD CompareObjectsWithEquals - identity
                if (!other.movedAway) {
                    other.movedAway = wasTheirs && !isTheirs;
                } else if (isTheirs) {
                    other.cameBack = true;
                }
            }
            boolean undoes = old == lastNew && oldStamp == lastNewStamp // NOPMD CompareObjectsWithEquals - identity
                    && neu == lastOld && newStamp == lastOldStamp; // NOPMD CompareObjectsWithEquals - identity
            boolean lastWasAChange = lastOld != lastNew || lastOldStamp != lastNewStamp; // NOPMD CompareObjectsWithEquals - identity
            if (anyChange && undoes && lastWasAChange) {
                cycles++;
            }
            lastOld = old;
            lastNew = neu;
            lastOldStamp = oldStamp;
            lastNewStamp = newStamp;
            anyChange = true;
        }

        /** {@return the premise of {@code thread}, or {@code null}}. Call holding {@link #lock}. */
        private @Nullable Premise premiseOf(long thread) {
            for (int i = 0; i < premiseCount; i++) {
                if (premises[i].thread == thread) {
                    return premises[i];
                }
            }
            return null;
        }

        /** Drops every premise: the harness orders every read before a round start (#810). */
        private void forgetReads() {
            synchronized (lock) {
                for (int i = 0; i < premiseCount; i++) {
                    premises[i].live = false;
                }
            }
        }

        /** Adds this atomic's findings and cycle count to {@code report}. */
        private void reportInto(ABAReport report) {
            List<Object[]> found;
            int cycleCount;
            synchronized (lock) {
                found = new ArrayList<>(findings);
                cycleCount = cycles;
            }
            // Formatted outside the lock: toString is the program's code.
            if (cycleCount > 0) {
                report.variablesWithCycles.put(label, cycleCount);
            }
            for (Object[] finding : found) {
                String line = finding.length == 4
                        ? String.format("%s: CAS succeeded despite ABA (expected %s with stamp %s, set to %s "
                                + "with stamp %s; the stamp the value came back with was reused)",
                                label, finding[0], finding[2], finding[1], finding[3])
                        : String.format("%s: CAS succeeded despite ABA (expected %s, set to %s)",
                                label, finding[0], finding[1]);
                report.successfulABACases.add(line);
                report.observedCases.add(line);
            }
        }
    }

    /** What a class's instances are, for {@link #canCarryState}. */
    private enum Shape {
        /** A JDK value or an enum constant: an A-B-A of it leaves nothing stale. */
        VALUE,
        /** It has a mutable field of its own, or is an array, or its fields cannot be read. */
        MUTABLE,
        /** Every instance field is final; whether it carries state is a question for its values. */
        FINAL
    }

    /**
     * Each class's {@link Shape} (#817). The JDK's value classes are listed rather than read: a
     * {@code String} or a {@code BigInteger} caches a hash or a magnitude in a non-final field
     * without being any less a value.
     */
    private static final ClassValue<Shape> SHAPE = new ClassValue<>() {
        @Override
        protected Shape computeValue(Class<?> type) {
            if (type.isArray()) {
                return Shape.MUTABLE;
            }
            // An enum constant with a body is an instance of an anonymous subclass, for which
            // isEnum() is false (#1600); it is still one object for the life of its class.
            if (Enum.class.isAssignableFrom(type) || type == String.class || type == Boolean.class || type == Character.class
                    || (Number.class.isAssignableFrom(type) && type.getName().startsWith("java."))) {
                return Shape.VALUE;
            }
            try {
                for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
                    for (Field field : c.getDeclaredFields()) {
                        int modifiers = field.getModifiers();
                        if (!Modifier.isStatic(modifiers) && !Modifier.isFinal(modifiers)) {
                            return Shape.MUTABLE;
                        }
                    }
                }
            } catch (LinkageError | SecurityException unreadable) {
                return Shape.MUTABLE; // its fields cannot be read, so it may have such a field
            }
            return Shape.FINAL;
        }
    };

    /** A class's reference fields opened for reading; {@code readable} is false when one could not be. */
    // A cache value, never compared or hashed.
    @SuppressWarnings("ArrayRecordComponent")
    private record References(Field[] fields, boolean readable) {
        static final References UNREADABLE = new References(new Field[0], false);
    }

    /**
     * The reference fields of each class, final or not, opened for reading. A {@link Shape#FINAL}
     * class with one that cannot be opened counts as carrying state.
     */
    private static final ClassValue<References> REFERENCE_FIELDS = new ClassValue<>() {
        @Override
        protected References computeValue(Class<?> type) {
            List<Field> references = new ArrayList<>();
            try {
                for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
                    for (Field field : c.getDeclaredFields()) {
                        if (Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) {
                            continue;
                        }
                        if (!field.trySetAccessible()) {
                            return References.UNREADABLE;
                        }
                        references.add(field);
                    }
                }
            } catch (LinkageError | RuntimeException unreadable) {
                return References.UNREADABLE;
            }
            return new References(references.toArray(new Field[0]), true);
        }
    };

    /**
     * The non-final instance fields of each class, opened for reading (#1325): the state of its
     * own an instance can have changed while it was away. Unreadable for an array, whose elements
     * are not fields, and for a class with a field that cannot be opened.
     */
    private static final ClassValue<References> MUTABLE_FIELDS = new ClassValue<>() {
        @Override
        protected References computeValue(Class<?> type) {
            if (type.isArray()) {
                return References.UNREADABLE;
            }
            List<Field> mutable = new ArrayList<>();
            try {
                for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
                    for (Field field : c.getDeclaredFields()) {
                        int modifiers = field.getModifiers();
                        if (Modifier.isStatic(modifiers) || Modifier.isFinal(modifiers)) {
                            continue;
                        }
                        if (!field.trySetAccessible()) {
                            return References.UNREADABLE;
                        }
                        mutable.add(field);
                    }
                }
            } catch (LinkageError | RuntimeException unreadable) {
                return References.UNREADABLE;
            }
            return new References(mutable.toArray(new Field[0]), true);
        }
    };

    /** How many final fields deep {@link #canCarryState} follows a value; past it, a value is harmless. */
    private static final int REACH = 3;

    /**
     * {@return whether an A-B-A of {@code value} can leave state behind it stale}
     *
     * <p>A value whose instance fields are all final carries state when one of them reaches an
     * object that does, a record holding a {@code List} for one, followed {@value #REACH} fields
     * deep (#817). Reading those fields may load classes the first time a class is met, so this is
     * decided before a slot's lock is taken.
     *
     * @param value the expected value of a compare-and-set
     * @since 1.12.4
     */
    @API(status = Status.INTERNAL)
    public static boolean canCarryState(@Nullable Object value) {
        return carriesState(value, 0);
    }

    /** How many objects two references behind a read value {@link AgentSlot} remembers (#1326). */
    private static final int FAR = 12;

    /** {@return whether {@code field} can link {@code node} to another of its kind, as {@code next} does} */
    private static boolean linksKind(Field field, Object node) {
        return field.getType() != Object.class && field.getType().isInstance(node);
    }

    /** How many nodes {@link #leadsTo} follows. */
    private static final int BATCH = 8;

    /**
     * {@return whether following one linking field from {@code update} reaches {@code expected}
     * within {@value #BATCH} nodes} The {@code next} of a pushed node holds the head it was pushed
     * over, and the last of several nodes pushed at once does. Called before a slot's lock is
     * taken, for the reason {@link #canCarryState} is.
     */
    @SuppressWarnings("ReferenceEquality") // a field that names another object names it by identity
    private static boolean leadsTo(@Nullable Object update, @Nullable Object expected) {
        if (update == null || expected == null || update == expected) { // NOPMD CompareObjectsWithEquals - identity
            return false;
        }
        try {
            for (Field field : REFERENCE_FIELDS.get(update.getClass()).fields()) {
                if (!linksKind(field, expected)) {
                    continue;
                }
                Object node = update;
                for (int i = 0; i < BATCH && field.getDeclaringClass().isInstance(node); i++) {
                    node = field.get(node);
                    if (node == expected) { // NOPMD CompareObjectsWithEquals - identity
                        return true;
                    }
                }
            }
        } catch (IllegalAccessException | RuntimeException unreadable) {
            return false;
        }
        return false;
    }

    /** {@return whether a field of {@code node} holds {@code target}, which is not {@code null}} */
    @SuppressWarnings("ReferenceEquality") // a field that names another object names it by identity
    private static boolean holds(Object node, @Nullable Object target) throws IllegalAccessException {
        if (target == null) {
            return false;
        }
        for (Field field : REFERENCE_FIELDS.get(node.getClass()).fields()) {
            if (field.get(node) == target) { // NOPMD CompareObjectsWithEquals - identity
                return true;
            }
        }
        return false;
    }

    private static boolean carriesState(@Nullable Object value, int depth) {
        if (value == null) {
            return false;
        }
        Shape shape = SHAPE.get(value.getClass());
        if (shape != Shape.FINAL) {
            return shape == Shape.MUTABLE;
        }
        if (depth >= REACH) {
            return false;
        }
        References references = REFERENCE_FIELDS.get(value.getClass());
        if (!references.readable()) {
            return true; // a field that cannot be read may reach anything
        }
        for (Field field : references.fields()) {
            try {
                if (carriesState(field.get(value), depth + 1)) {
                    return true;
                }
            } catch (IllegalAccessException | RuntimeException unreadable) {
                return true;
            }
        }
        return false;
    }

    public static class ABAReport implements GradedFindings {
        /** How many A-B-A cycles were observed per variable. */
        public final Map<String, Integer> variablesWithCycles = new HashMap<>();
        /** Compare-and-set calls that succeeded even though the value had changed and changed back. */
        public final Set<String> successfulABACases = new java.util.LinkedHashSet<>();

        /**
         * The cases in {@link #successfulABACases} the agent took inside each operation (#817); the
         * rest were recorded by hand, in the caller's order.
         */
        final Set<String> observedCases = new HashSet<>();

        /**
         * {@inheritDoc}
         *
         * <p>A case the agent took inside each operation is what ran, so it is graded
         * {@link TrustTier#VERDICT} on {@link DetectorTrust.Evidence#OBSERVED} evidence. A recorded
         * case is in the caller's record order, which a toggle that ran before the read also produces
         * (#810), so it is graded {@link TrustTier#FACT} on {@link DetectorTrust.Evidence#ASSERTED}
         * evidence.
         */
        @Override
        public List<Grade> grades() {
            List<Grade> grades = new ArrayList<>(successfulABACases.size());
            for (String found : successfulABACases) {
                grades.add(observedCases.contains(found)
                        ? new Grade(IssueSeverity.HIGH, TrustTier.VERDICT, found, DetectorTrust.Evidence.OBSERVED)
                        : new Grade(IssueSeverity.HIGH, TrustTier.FACT, found, DetectorTrust.Evidence.ASSERTED));
            }
            return grades;
        }
        
        /**
         * {@return whether there are issues}
         */
        public boolean hasIssues() {
            // A cycle alone is context, not a finding: see the class documentation.
            return !successfulABACases.isEmpty();
        }
        
        /** The findings as Violations, at the severity this detector states. */
        public final List<Violation> structuredViolations = new ArrayList<>();

        /** Adds a Violation per finding, worded as its text line (#801); called once before the report is returned. */
        void fillStructuredViolations() {
            if (!hasIssues()) {
                return;
            }
            // HIGH, as grades() states it for the failOn gate, whatever a name in the text spells (#1583).
            IssueSeverity severity = IssueSeverity.HIGH;
            for (String cas : successfulABACases) {
                structuredViolations.add(new Violation("ABAProblem", severity,
                        cas, List.of(), Map.of(), Instant.now()));
            }
        }

        @Override
        public String toString() {
            if (!hasIssues()) {
                return "No ABA problems detected.";
            }
            
            StringBuilder sb = new StringBuilder();
            sb.append(IssueSeverity.HIGH.format()).append(": ABA PROBLEM DETECTED:\n");
            
            if (!variablesWithCycles.isEmpty()) {
                sb.append("\nVariables with A->B->A cycles (context; a cycle alone is not a finding):\n");
                for (Map.Entry<String, Integer> entry : variablesWithCycles.entrySet()) {
                    sb.append(String.format("  - %s: %d cycles detected%n",
                        entry.getKey(), entry.getValue()));
                }
            }
            
            if (!successfulABACases.isEmpty()) {
                sb.append("\nCAS operations that succeeded despite ABA:\n");
                for (String cas : successfulABACases) {
                    sb.append("  - ").append(cas).append("\n");
                }
                sb.append("""

                          Why: An ABA race occurs when a location holds value A, is changed to B, then changed back to A
                               before a competing CAS reads it. The CAS sees A (as expected) and succeeds — but the underlying
                               object may have been destroyed and recreated, or a linked list node may have been freed and
                               reallocated, leaving the data structure in a corrupt state that the CAS cannot detect.
                          """);
                sb.append("""

                          Fix: Use AtomicStampedReference<V> (pairs value with an integer version stamp) or
                               AtomicMarkableReference<V> (pairs value with a boolean mark) so the CAS compares both
                               the value and the stamp/mark — an A→B→A cycle changes the stamp and the CAS correctly fails
                          """);
            }
            
            sb.append("\nWarning: ABA problems are subtle and can cause:\n");
            sb.append("  - Data structure corruption\n");
            sb.append("  - Lost updates in lock-free structures\n");
            sb.append("  - Incorrect synchronization guarantees\n");
            
            return sb.toString();
        }
    }
}
