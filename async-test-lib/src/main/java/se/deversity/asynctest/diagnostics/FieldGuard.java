package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * What is known about the locks covering one field.
 *
 * <p>Two models, because the two recording paths can answer different questions. A
 * cooperative caller names the owning object, so the full Eraser intersection is available.
 * The agent-fed path cannot: its producer runs on the worker thread and its analysis on a
 * drain thread, with an allocation-free ring buffer in between, so all that fits through is a
 * fingerprint of the locks held, which {@link HeldLocks#members(long)} resolves back into a
 * set on the drain side, plus the monitors the event carries alongside it. A field is reported
 * unless every model that saw it says it was consistently covered.
 */
final class FieldGuard {

    /** Tag meaning the weaver could not read the written value as a constant. */
    static final int NOT_A_CONSTANT = Integer.MIN_VALUE;

    /** Tag meaning no write has been recorded yet. Distinct from a real constant. */
    private static final int NO_CONSTANT_YET = Integer.MAX_VALUE;

    /** No store has cached a value yet. Outside the range of an {@code int}, like {@link #NOT_A_CACHE}. */
    private static final long NO_CACHED_VALUE_YET = Long.MIN_VALUE;

    /** The field is no single-check cache of one value. */
    private static final long NOT_A_CACHE = Long.MIN_VALUE + 1;


    /** Eraser intersection, for accesses that named their owner. */
    private final Locks objectLocks = new Locks();

    /** The locks every agent-fed access held, as an intersection. */
    private final Lockset allAccesses = new Lockset();

    /** Set by a recording path that carries no lock information at all. */
    private volatile boolean sawUnmodelledAccess;

    /**
     * The locks every <em>write</em> held.
     *
     * <p>Tracked apart from {@link #allAccesses} because safe publication is asymmetric: what
     * makes double-checked locking correct is that the writes agreed on a lock, while the
     * reads deliberately took none. Intersecting reads and writes together collapses exactly
     * the case worth recognising.
     */
    private final Lockset writes = new Lockset();

    /** Whether the field is declared {@code volatile}, as resolved at weave time. */
    private volatile boolean volatileField;

    /** Whether a write carried the volatile bit; see {@link #hasVolatileWrites()}. */
    private volatile boolean volatileWrite;

    /**
     * The one constant every write stored, {@link #NO_CONSTANT_YET} before the first write, and
     * {@code Integer.MIN_VALUE} once a write stored something else.
     */
    private final java.util.concurrent.atomic.AtomicInteger writeConstant =
            new java.util.concurrent.atomic.AtomicInteger(NO_CONSTANT_YET);

    private static final java.util.concurrent.atomic.AtomicLongFieldUpdater<FieldGuard> CACHED_VALUE =
            java.util.concurrent.atomic.AtomicLongFieldUpdater.newUpdater(FieldGuard.class, "cachedValue");

    /**
     * The one value every store cached, {@link #NO_CACHED_VALUE_YET} before the first, and
     * {@link #NOT_A_CACHE} once an access was no part of a single-check cache or a store cached
     * another value. A plain {@code long} per object and field, not an atomic of its own.
     */
    private volatile long cachedValue = NO_CACHED_VALUE_YET;

    /** Concrete only so it can carry the shared lockset implementation. */
    private static final class Locks extends SelfGuard.TrackedInstance {
    }

    /**
     * Notes an access to {@code owner}'s field with the locks held now. A read keeps a lock
     * held in shared mode, which keeps writers out; a write drops it (#500, #1358).
     */
    void noteOwner(@Nullable Object owner, boolean isWrite) {
        objectLocks.noteAccess(owner, isWrite);
        cachedValue = NOT_A_CACHE;
    }

    /**
     * Notes whether an agent-fed access is part of a racy single-check cache, and what a store
     * cached (#1252).
     *
     * @param singleCheck whether the weaver marked the access as one
     * @param isWrite     whether it is the store
     * @param stored      the value it stores; read only for a marked store
     */
    void noteSingleCheck(boolean singleCheck, boolean isWrite, int stored) {
        if (cachedValue == NOT_A_CACHE) {
            return;
        }
        if (!singleCheck) {
            cachedValue = NOT_A_CACHE;
        } else if (isWrite && !CACHED_VALUE.compareAndSet(this, NO_CACHED_VALUE_YET, stored)
                && cachedValue != stored) {
            cachedValue = NOT_A_CACHE;
        }
    }

    /**
     * {@return whether every access checks this field in a method that caches a computed value in
     * it, and every store cached the same one}
     *
     * <p>{@code String.hashCode()}'s shape. Each thread returns the value it read or the one it
     * computed, all computed the same, and an {@code int} cannot tear, so a lost store loses
     * nothing. The weaver rules out a value built from the field, where racing threads that all
     * store 1 are the lost update itself. One access outside such a method, a getter that
     * returns 0 before it sees the store, ends the excuse.
     */
    boolean cachesOneValue() {
        long value = cachedValue;
        return value != NO_CACHED_VALUE_YET && value != NOT_A_CACHE;
    }

    void noteWriteConstant(int tag) {
        if (tag == NOT_A_CONSTANT) {
            writeConstant.set(NOT_A_CONSTANT);
            return;
        }
        int current = writeConstant.get();
        while (current != NOT_A_CONSTANT && current != tag) {
            int next = current == NO_CONSTANT_YET ? tag : NOT_A_CONSTANT;
            if (writeConstant.compareAndSet(current, next)) {
                return;
            }
            current = writeConstant.get();
        }
    }

    /**
     * {@return whether every write to this field stored the same constant}
     *
     * <p>The weaver only tags a write when the value came from a constant instruction and the
     * writing method had not read the field, so this cannot be the "act" half of a
     * check-then-act. A field all of whose writes store the same value settles at that value
     * however the threads interleave, which is what {@code isLocked = true} on every call to
     * {@code FixedOrderComparator.compare} does.
     */
    boolean writesOnlyOneConstant() {
        int constant = writeConstant.get();
        return constant != NO_CONSTANT_YET && constant != NOT_A_CONSTANT;
    }

    void noteVolatile() {
        volatileField = true;
    }

    void noteVolatileWrite() {
        volatileWrite = true;
    }

    /**
     * {@return whether a write to this field carried the volatile bit}
     *
     * <p>The one reading of the bit that means "declared {@code volatile}". The bridge also
     * sets it on a read of a plain field that follows a volatile read of the same object, its
     * safely-published mark, which {@link #isVolatileField()} cannot tell apart; that mark only
     * ever rides on a read.
     */
    boolean hasVolatileWrites() {
        return volatileWrite;
    }

    /**
     * Records what one agent-fed access held: the fingerprinted set plus the monitors that
     * travel outside it. A write also narrows the write-only intersection.
     */
    void noteAccess(long fingerprint, int ownMonitor, int methodMonitor, boolean isWrite) {
        allAccesses.note(fingerprint, ownMonitor, methodMonitor);
        if (isWrite) {
            writes.note(fingerprint, ownMonitor, methodMonitor);
        }
    }

    /**
     * {@return whether this field's accesses are safe publication rather than a race}
     *
     * <p>True when the field is {@code volatile} and some lock was held at every write to it.
     * That is the double-checked-locking shape: the reads are deliberately unguarded, and the
     * JMM makes them safe because the field is volatile and the mutation is serialised by a
     * lock. A volatile field written with no lock held stays reportable, which is what keeps
     * {@code volatile count++} a finding. Guava's cache writes an entry under its segment
     * lock and, on the load path, under the entry's monitor as well: the intersection is the
     * segment lock, and that is enough.
     *
     * <p>The streamed write lockset spans the whole run, so a different lock in each round
     * empties it although the harness orders the rounds; once it has, {@code round}'s own
     * writes decide, as {@link RoundRules#noLockCoveredTheRound} does for the reporting lockset (#749).
     *
     * @param round the accesses of the one round group being judged
     */
    boolean isSafePublication(List<FieldAccessRecord> round) {
        return volatileField && (writes.guarded() || RoundRules.everyWriteOfTheRoundSharedALock(round));
    }

    /** {@return the locks held at every recorded write; empty when none survived or none seen} */
    int[] writeLockSurvivors() {
        return writes.survivors();
    }

    /** {@return whether the field is declared {@code volatile}} */
    boolean isVolatileField() {
        return volatileField;
    }

    void noteUnmodelled() {
        sawUnmodelledAccess = true;
        cachedValue = NOT_A_CACHE;
    }

    boolean sawUnguardedAccess() {
        if (sawUnmodelledAccess
                || objectLocks.sawUnguardedAccess()
                || allAccesses.collapsed()) {
            return true;
        }
        int[] ownerSurvivors = objectLocks.lockSurvivors();
        return ownerSurvivors != null
                && allAccesses.guarded()
                && Lockset.intersect(ownerSurvivors, allAccesses.survivors()).length == 0;
    }
}
