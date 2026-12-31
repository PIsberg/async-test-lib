package se.deversity.asynctest.telemetry;

import org.jspecify.annotations.Nullable;

import se.deversity.asynctest.AgentCoroutineHooks;
import se.deversity.asynctest.AgentDeadlineHooks;
import se.deversity.asynctest.AgentPoolHooks;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.diagnostics.AtomicNonAtomicUpdateDetector;
import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.HeldLocks;

/**
 * A woven field or array access on its way to the ring: the scheduling point it is, who owns the field, the locks and the
 * clock of the accessing thread, and the models that are told on that thread. {@link TelemetryRegistry} has the hooks
 * woven code calls.
 */
final class FieldEvents {

    private FieldEvents() { }

    /** Behind the {@code recordAccess} an agent from before the receiver travelled calls. */
    static void recordAccess(int identity, long threadId, String qualifiedName,
                             boolean isWrite, boolean volatileField, int constantTag,
                             boolean afterVolatileRead) {
        // Before the access is recorded, and before the stop check: a woven access is a point
        // of the controlled schedule whether or not anything is draining the ring.
        Perturbation.field(identity, qualifiedName, isWrite);
        ControlledSchedule.point();
        if (TelemetryDrain.STOPPED.get()) {
            return;
        }
        // The lockset lives on this thread and this thread only, so the question has to be asked
        // here: by the time the drain thread replays the event it holds nothing the producer held.
        // Reading it is a walk over a small per-thread array, allocation-free and lock-free, which
        // is what the producer path requires - a heavier capture here would change the scheduling
        // this whole buffer exists to leave alone.
        // The ordering clock is read here for the same reason: only the accessing thread's
        // clock says what this access is ordered after. A thread-local read; no allocation.
        // As for a write on the woven field path: a read lock guards no write (#1498).
        TelemetryDrain.BUFFER.publish(threadId, qualifiedName, isWrite, HeldLocks.lockFingerprint(isWrite),
                volatileField, constantTag, identity, afterVolatileRead, 0, 0, 0, null,
                HappensBefore.current(), HappensBefore.round());
        if (identity != 0) {
            // An agent from before the receiver travelled: what others know of the object ends too.
            RepeatedReads.forgetAll();
        }
    }

    /** Behind the {@code recordAccess} that names no stored reference. */
    static void recordAccess(@Nullable Object owner, @Nullable Object methodMonitor,
                             long threadId, String qualifiedName, boolean isWrite,
                             boolean volatileField, int constantTag,
                             boolean afterVolatileRead, boolean staticField) {
        // Before the scheduling point: a perturbed round may pause here, inside a read-then-write.
        Perturbation.field(owner, qualifiedName, isWrite);
        ControlledSchedule.point();
        AtomicNonAtomicUpdateDetector.fieldsWoven(); // field weaving is on: swaps may open windows (#1961)
        Object receiver = staticField ? staticOwner(owner, qualifiedName) : owner;
        if (TelemetryDrain.STOPPED.get()) {
            return;
        }
        // A static field is one per class, so its declaring class keys it as a receiver keys an
        // instance field, and keeps it out of the identity-0 bucket that pools accesses recorded
        // without a receiver, where no per-object rule judges anything (#1053).
        int identity = receiver == null ? 0 : System.identityHashCode(receiver);
        int ownMonitor = receiver != null && Thread.holdsLock(receiver)
                ? System.identityHashCode(receiver) : 0;
        int method = methodMonitor == null ? 0 : System.identityHashCode(methodMonitor);
        publishField(receiver, identity, threadId, qualifiedName, isWrite, volatileField, constantTag,
                afterVolatileRead, ownMonitor, method, 0);
        AgentPoolHooks.accessStamped(); // inside a pool's returnObject, still before the next borrow (#2141)
        AgentCoroutineHooks.fieldAccessed(receiver, qualifiedName, isWrite);
        AgentPoolHooks.accessed(receiver, staticField, qualifiedName); // a pooled object used after return (#2183)
        if (isWrite) {
            // A handed task writing state it was handed after its deadline (#2186): one read until a deadline was set.
            AgentDeadlineHooks.written(receiver, staticField, qualifiedName);
        }
    }

    /**
     * Tag of a read that only asks whether a {@code Thread} field names the current thread (#2292). The agent's
     * {@code FieldAccessWeaver.ASKS_FOR_ITSELF}.
     */
    private static final int ASKS_FOR_ITSELF = Integer.MIN_VALUE + 3;

    /** Publishes a field access, unless it is a read that says nothing new ({@link RepeatedReads}). */
    private static void publishField(@Nullable Object receiver, int identity, long threadId,
                                     String qualifiedName, boolean isWrite, boolean volatileField,
                                     int constantTag, boolean afterVolatileRead, int ownMonitor,
                                     int methodMonitor, int storedIdentity) {
        // What a static initializer writes, it publishes through the class's own initialization
        // lock, which the library cannot see; recorded, it read as a race (#1616).
        if (ClassInitHooks.inside()) {
            return;
        }
        int carried = storedIdentity;
        if (constantTag == ASKS_FOR_ITSELF && !isWrite) {
            // Whom it asks for: only a store of this thread by another one could spoil the answer (#2292).
            carried = System.identityHashCode(Thread.currentThread());
        }
        RepeatedReads reads = RepeatedReads.mine(); // one lookup of the thread for all three (#1798)
        long locks = reads.held().lockFingerprint(isWrite);
        HappensBefore.Stamp stamp = reads.stamp();
        long round = HappensBefore.round();
        if (identity == 0) {
            TelemetryDrain.BUFFER.publish(threadId, qualifiedName, isWrite, locks, volatileField, constantTag, 0,
                    afterVolatileRead, ownMonitor, methodMonitor, carried, null, stamp, round);
            return;
        }
        if (reads.starts(identity, qualifiedName, isWrite, volatileField, constantTag, afterVolatileRead,
                locks, ownMonitor, methodMonitor, stamp, round)) {
            TelemetryDrain.BUFFER.publish(threadId, qualifiedName, isWrite, locks, volatileField, constantTag, identity,
                    afterVolatileRead, ownMonitor, methodMonitor, carried, receiver, stamp, round);
            reads.published();
        }
    }

    static void recordAccess(@Nullable Object owner, @Nullable Object stored, int storedIdentity,
                                     @Nullable Object methodMonitor,
                                     long threadId, String qualifiedName, boolean isWrite,
                                     boolean volatileField, int constantTag,
                                     boolean afterVolatileRead, boolean staticField) {
        // Before the scheduling point: a perturbed round may pause here, inside a read-then-write.
        Perturbation.field(owner, qualifiedName, isWrite);
        ControlledSchedule.point();
        AtomicNonAtomicUpdateDetector.fieldsWoven(); // field weaving is on: swaps may open windows (#1961)
        Object receiver = staticField ? staticOwner(owner, qualifiedName) : owner;
        if (TelemetryDrain.STOPPED.get()) {
            return;
        }
        // A static field is one per class, so its declaring class keys it as a receiver keys an
        // instance field, and keeps it out of the identity-0 bucket that pools accesses recorded
        // without a receiver, where no per-object rule judges anything (#1053).
        int identity = receiver == null ? 0 : System.identityHashCode(receiver);
        if (isWrite && !staticField && identity != 0 && SpinLocks.isSpinField(qualifiedName)) {
            // The holder writing its spinlock flag is the release (#554). Declared before the write
            // lands, so the lock never reads as held after it truly is not.
            SpinLocks.release(receiver, qualifiedName);
        }
        // A volatile flag this receiver has really been locked through: its checks and its release
        // are the lock's own protocol, not data it guards (#1171). They could not be excused as a
        // constant, because the weaver leaves untagged a write whose method read the field, and a
        // contended check does read it. A flag never won by a swap has no lock and stays judged.
        if (volatileField && !staticField && receiver != null && SpinLocks.isSpinField(qualifiedName)
                && SpinLocks.lockFor(receiver, qualifiedName) != null) {
            return;
        }
        int ownMonitor = receiver != null && Thread.holdsLock(receiver)
                ? System.identityHashCode(receiver) : 0;
        int method = methodMonitor == null ? 0 : System.identityHashCode(methodMonitor);
        // The receiver rides along so the drain side can tell apart two objects whose identity
        // hashes collide; the ring lends it for one callback and then clears the slot.
        publishField(receiver, identity, threadId, qualifiedName, isWrite, volatileField, constantTag,
                afterVolatileRead, ownMonitor, method, storedIdentity);
        AgentPoolHooks.accessStamped(); // inside a pool's returnObject, still before the next borrow (#2141)
        AgentCoroutineHooks.fieldAccessed(receiver, qualifiedName, isWrite);
        AgentPoolHooks.accessed(receiver, staticField, qualifiedName); // a pooled object used after return (#2183)
        if (isWrite) {
            // A handed task writing state it was handed after its deadline (#2186): one read until a deadline was set.
            AgentDeadlineHooks.written(receiver, staticField, qualifiedName);
        }
        if (isWrite && !volatileField) {
            // A store over an object this thread loaded from the field under a lock it still
            // holds takes that object: every use of it under the lock came first (#1814).
            HappensBefore.takeGuarded(receiver, qualifiedName, stored);
        }
        if (isWrite && !volatileField && stored != null) {
            // A reference stored under a lock is released to a load of it under the same lock
            // (#1247); after the access is published, so the store itself is part of what the
            // release hands over, and before the store instruction, which follows this call.
            HappensBefore.releaseGuarded(receiver, qualifiedName, stored);
        }
    }

    /**
     * {@return the class that declares the static field {@code field}, when {@code owner} is a
     * subclass the weaver had to name it through; {@code owner} itself otherwise} (#1396)
     *
     * <p>The weaver names a static field's owner by its declaring class, except where the woven
     * class cannot load that class as a constant: a package-private base in another package, reached
     * through a public subclass. Two call sites naming one field through two subclasses then handed
     * two owners, so a volatile read through one acquired nothing a write through the other
     * released. The field identifier always names the declaring class, so the owner is matched to
     * it here: a name comparison when they agree, a walk up the superclasses when they do not.
     *
     * @param owner the owner the hook was handed; anything but a {@code Class} is returned as is
     * @param field combined {@code declaringClass.field} identifier
     */
    static @Nullable Object staticOwner(@Nullable Object owner, String field) {
        if (!(owner instanceof Class<?> type) || declares(type, field)) {
            return owner;
        }
        for (Class<?> base = type.getSuperclass(); base != null; base = base.getSuperclass()) {
            if (declares(base, field)) {
                return base;
            }
        }
        return owner;
    }

    /** {@return whether {@code field} is qualified by {@code type}'s name, allocation-free} */
    private static boolean declares(Class<?> type, String field) {
        String name = type.getName();
        int length = name.length();
        return field.length() > length && field.charAt(length) == '.' && field.startsWith(name);
    }

    /** Element kind names, in the order of the array opcodes, then {@code boolean}. */
    private static final String[] ARRAY_KINDS =
            {"int", "long", "float", "double", "Object", "byte", "char", "short", "boolean"};

    /** The access name of each element, {@code int[3]}, made once and reused. */
    private static final String[][] ARRAY_ELEMENT_NAMES =
            new String[ARRAY_KINDS.length][TelemetryRegistry.MAX_TRACKED_ARRAY_INDEX];

    static void arrayAccess(@Nullable Object array, int index, int kind, boolean write) {
        if (array == null || index < 0 || kind < 0 || kind >= ARRAY_KINDS.length - 1
                || index >= java.lang.reflect.Array.getLength(array)) {
            return;                             // the instruction throws, or it is not an element
        }
        if (index >= TelemetryRegistry.MAX_TRACKED_ARRAY_INDEX) {
            // A real element, past the bound: not recorded, but counted, so the run's report can
            // say it did not look (#1262).
            AsyncTestContext.arrayAccessUntracked();
            return;
        }
        // BALOAD and BASTORE serve both byte[] and boolean[].
        int named = kind == 5 && array instanceof boolean[] ? ARRAY_KINDS.length - 1 : kind;
        String[] names = ARRAY_ELEMENT_NAMES[named];
        String name = names[index];
        if (name == null) {
            // A racing first access makes an equal string; either one is fine to keep.
            name = ARRAY_KINDS[named] + '[' + index + ']';
            names[index] = name;
        }
        recordAccess(array, null, Thread.currentThread().threadId(), name, write, false,
                Integer.MIN_VALUE, false, false);
    }
}
