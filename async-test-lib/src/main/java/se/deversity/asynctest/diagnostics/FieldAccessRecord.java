package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;

/** One recorded access to a field, with what {@link AtomicityValidator} judges it by. */
final class FieldAccessRecord implements HappensBefore.Access {

    /** Sentinel for "this caller carried no lock information at all". */
    static final long UNMODELLED = Long.MIN_VALUE;

    final long threadId;
    final boolean write;
    /** Invocation round this access belongs to — see {@link AtomicityValidator#markInvocationStart()}. */
    final long epoch;
    /** Whether an owner was supplied at all, which decides what the report may claim. */
    final boolean ownerKnown;

    /**
     * {@code System.identityHashCode} of the instance the field belongs to, 0 when unknown or
     * static. Accesses to different instances of the same field are different state and are
     * analysed apart: six threads each touching their own hasher is not six threads sharing
     * one.
     */
    final int identity;

    /**
     * The locks the accessing thread held, as its fingerprint; {@link #UNMODELLED} when the
     * caller carried no lock information. Kept per access so the analysis can ask, once the
     * write lockset is known, which reads it covered and in what order.
     */
    final long fingerprint;

    /** Identity hash of the receiver's monitor when held at the access, else 0. */
    final int ownMonitor;

    /** Identity hash of the enclosing synchronized method's monitor when held, else 0. */
    final int methodMonitor;

    /** Whether the access happened while the receiver was still exclusive to its builder. */
    final boolean exclusivePhase;

    /**
     * {@code System.identityHashCode} of the reference this write stored, 0 when it stored no
     * reference or the weaver could not reach it.
     *
     * <p>The only value evidence in an otherwise value-free stream, and it exists for one
     * question: did the thing that was published then go quiet. A 0 means "not known", never
     * "not immutable" - see {@code AtomicityValidator.settledSingleCheckCache}.
     *
     * <p>On a read, the thread it asks for when it only asks whether the field names the current one (#2292), else 0.
     */
    final int storedIdentity;

    /**
     * Which ownership generation of the receiver this access belongs to (#555): 0 from
     * construction until the first observed take, then one more for every take. Locks are
     * only required to agree within a generation.
     */
    final int generation;

    /**
     * The receiver's instance number from {@code AtomicityValidator.instanceOf}, unique per object for the run,
     * or 0 when the access came without a receiver.
     */
    final int instance;

    /**
     * What the per-instance analysis groups by: the instance when it is known, else the
     * identity hash. The two live in different halves of the long so an instance number can
     * never equal a hash.
     */
    final long instanceKey;

    /** The accessing thread's ordering clock at the access, {@code null} when none was taken. */
    final HappensBefore.@Nullable Stamp stamp;

    /**
     * The locks an owner-aware access held, the owner's own monitor included, {@code null}
     * for an access that named no owner. What lets the analysis intersect one round's
     * owner-aware accesses on their own, as {@link #fingerprint} does for the agent's.
     */
    final int @Nullable [] ownerLocks;

    /** Whether this is a read whose answer only decides whether to look again (#2292). */
    final boolean waiting;

    FieldAccessRecord(long threadId, boolean write, long epoch, boolean ownerKnown,
                      int identity, long fingerprint, int ownMonitor, int methodMonitor,
                      boolean exclusivePhase, int storedIdentity, int generation,
                      int instance, HappensBefore.@Nullable Stamp stamp,
                      int @Nullable [] ownerLocks, boolean waiting) {
        this.waiting = waiting;
        this.threadId = threadId;
        this.write = write;
        this.epoch = epoch;
        this.ownerKnown = ownerKnown;
        this.identity = identity;
        this.fingerprint = fingerprint;
        this.ownMonitor = ownMonitor;
        this.methodMonitor = methodMonitor;
        this.exclusivePhase = exclusivePhase;
        this.storedIdentity = storedIdentity;
        this.generation = generation;
        this.instance = instance;
        this.instanceKey = instance != 0
                ? (1L << 32) | (instance & 0xFFFF_FFFFL)
                : identity & 0xFFFF_FFFFL;
        this.stamp = stamp;
        this.ownerLocks = ownerLocks;
    }

    /** {@return whether this is a read that only asks whether the field names the reading thread (#2292)} */
    boolean asksForItself() {
        return !write && storedIdentity != 0;
    }

    @Override
    public long orderThread() {
        return threadId;
    }

    @Override
    public boolean orderWrite() {
        return write;
    }

    @Override
    public HappensBefore.@Nullable Stamp orderStamp() {
        return stamp;
    }
}
