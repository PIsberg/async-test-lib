package se.deversity.asynctest.telemetry;

import se.deversity.asynctest.AgentConcurrencyUtilHooks;
import se.deversity.asynctest.AgentCoroutineHooks;
import se.deversity.asynctest.AgentDeadlineHooks;
import se.deversity.asynctest.AgentPoolHooks;
import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import se.deversity.asynctest.AgentMonitorHooks;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.diagnostics.ABAProblemDetector;
import se.deversity.asynctest.diagnostics.AtomicNonAtomicUpdateDetector;
import se.deversity.asynctest.diagnostics.BlockingCleanerActionDetector;
import se.deversity.asynctest.diagnostics.FlagLocks;
import se.deversity.asynctest.diagnostics.SynchronizerLocks;
import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.HeldLocks;
import se.deversity.asynctest.diagnostics.MissedSignalDetector;
import se.deversity.asynctest.diagnostics.SelfGuard;
import org.jspecify.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.lang.reflect.UndeclaredThrowableException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;
import java.util.concurrent.atomic.AtomicMarkableReference;
import java.util.concurrent.atomic.AtomicStampedReference;
import java.util.function.BooleanSupplier;
import java.util.function.BinaryOperator;
import java.util.function.IntBinaryOperator;
import java.util.function.IntUnaryOperator;
import java.util.function.ToIntFunction;
import java.util.function.LongBinaryOperator;
import java.util.function.LongSupplier;
import java.util.function.LongUnaryOperator;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * Global registry that routes field-access events from producer threads into a shared
 * {@link TelemetryEventBuffer} and drains them asynchronously via a background thread.
 *
 * <p>Called from the {@code AsyncTestAgent} advice on every intercepted field access.
 * The advice hot path uses {@link #recordAccess(long, String, boolean)}, which must
 * remain allocation-free and lock-free: it receives an already-combined identifier
 * (a constant-pool string produced by {@code @Advice.Origin}) and a pre-decided
 * {@code isWrite} flag, so it performs no string work.
 *
 * <p>Lifecycle:
 * <ol>
 *   <li>The agent calls {@link #start()} once at JVM startup (from {@code premain}).</li>
 *   <li>Every intercepted field access calls {@link #recordAccess}.</li>
 *   <li>A background drain thread flushes the ring buffer every millisecond and
 *       forwards events to registered {@link TelemetryEventBuffer.DrainCallback}s.</li>
 *   <li>{@link #stop()} is called on JVM shutdown to flush and terminate the drain thread.</li>
 * </ol>
 *
 * @since 1.6.0
 */
public final class TelemetryRegistry {

    private static final int BUFFER_CAPACITY = 1 << 14; // 16 384 slots

    /** How long {@link #flush()} waits for the drain thread before giving up on it. */
    private static final long FLUSH_TIMEOUT_SECONDS = 1L;
    private static final TelemetryEventBuffer BUFFER = new TelemetryEventBuffer(BUFFER_CAPACITY);
    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);

    /**
     * True from {@link #stop()} until the next {@link #start}. Distinct from
     * {@code !RUNNING.get()}: before the first start the registry buffers events for the
     * drain thread that {@code premain} is about to create, but after stop() no drain
     * thread will ever exist again, so {@link #recordAccess(long, String, boolean)}
     * discards instead of filling a ring nobody empties (see its Javadoc for why that
     * distinction is load-bearing during JVM shutdown).
     *
     * <p>It guards the ring and nothing else. The happens-before model is in memory and needs no
     * drain, so the hooks update it whatever this says: when it also gated their releases and
     * acquires, one stop() in a JVM, from a test standing in for the agent, left every later woven
     * hand-off unrecorded, and kept the weekly mutation gate red, since pitest runs every test
     * class in one JVM (#891).
     */
    private static final AtomicBoolean STOPPED = new AtomicBoolean(false);

    private static volatile TelemetryEventBuffer.@Nullable DrainCallback drainCallback = null;

    /**
     * Guards the compare-and-clear in {@link #clearCallbackIf}. Private so no other code can hold
     * it — a {@code static synchronized} method would lock the class object instead, which any
     * caller can also lock.
     */
    private static final Object CALLBACK_LOCK = new Object();
    private static @Nullable ScheduledExecutorService drainExecutor = null;
    private static @Nullable Thread shutdownHook = null;

    /** Fields bound to a VarHandle or an atomic updater. Static facts; grows only. */
    private static final Set<String> ATOMICALLY_MANAGED =
            ConcurrentHashMap.newKeySet();

    /** Fields a volatile write publishes, as the weaver found them. Static facts; grows only. */
    private static final Set<String> PUBLISHED_BY_VOLATILE =
            ConcurrentHashMap.newKeySet();

    private TelemetryRegistry() {}

    /**
     * Records a field access from the instrumented thread — the agent advice hot path.
     *
     * <p>Allocation-free and lock-free: it forwards the already-combined identifier and
     * the pre-decided {@code isWrite} flag straight to the ring buffer with no string
     * concatenation or prefix inspection. The read/write decision is bound at
     * instrumentation time by {@code AsyncTestAgent}'s split getter/setter advice.
     *
     * <p>After {@link #stop()} the event is discarded instead of buffered: no drain thread
     * will ever exist again, so buffering would only fill the ring until every publishing
     * (woven) thread in the JVM stalled against it — which is exactly what happened during
     * JVM shutdown, where application threads still run woven accessors after the shutdown
     * hook has stopped the registry. Events published <em>before</em> {@link #start()} are
     * still buffered, preserving the pre-start capture window.
     *
     * @param threadId       {@code Thread.currentThread().threadId()}
     * @param qualifiedName  combined {@code declaringClass.methodName} identifier
     *                       (a constant-pool string produced by {@code @Advice.Origin})
     * @param isWrite        {@code true} for a write access (setter), {@code false} for
     *                       a read access (getter)
     * @since 1.7.0
     */
    public static void recordAccess(long threadId, String qualifiedName, boolean isWrite) {
        recordAccess(threadId, qualifiedName, isWrite, false);
    }

    /**
     * Records a field access, saying whether the field is declared {@code volatile}.
     *
     * <p>Same hot path as the three-argument form; the flag is a constant the weaver resolved and
     * baked in, so this allocates nothing and computes nothing extra. It matters because a volatile
     * field whose writes all happened under one lock is the double-checked-locking idiom, which is
     * correct, and indistinguishable from a check-then-act bug without knowing the field is
     * volatile.
     *
     * @param threadId      {@code Thread.currentThread().threadId()}
     * @param qualifiedName combined {@code declaringClass.field} identifier
     * @param isWrite       {@code true} for a write access
     * @param volatileField whether the field is declared {@code volatile}
     * @since 1.9.8
     */
    public static void recordAccess(long threadId, String qualifiedName, boolean isWrite,
                                    boolean volatileField) {
        recordAccess(threadId, qualifiedName, isWrite, volatileField, Integer.MIN_VALUE);
    }

    /**
     * Records a field access, also saying what a constant write stored.
     *
     * <p>The weaver supplies the tag only for a write whose value came from a constant instruction
     * in a method that had not read the field. Both halves matter: a field written the same
     * constant by every thread cannot change what any of them decides, while a write preceded by a
     * read of the same field might be {@code if (!initialized) initialized = true}, which is a real
     * bug and keeps its finding.
     *
     * @param threadId      {@code Thread.currentThread().threadId()}
     * @param qualifiedName combined {@code declaringClass.field} identifier
     * @param isWrite       {@code true} for a write access
     * @param volatileField whether the field is declared {@code volatile}
     * @param constantTag   the constant stored, or {@code Integer.MIN_VALUE} for "not a constant"
     * @since 1.9.8
     */
    public static void recordAccess(long threadId, String qualifiedName, boolean isWrite,
                                    boolean volatileField, int constantTag) {
        recordAccess(0, threadId, qualifiedName, isWrite, volatileField, constantTag);
    }

    /**
     * Records a field access on a named instance, the agent's widest hot path.
     *
     * <p>{@code identity} is {@code System.identityHashCode} of the object the field belongs to,
     * or 0 for a static field. It is what separates two threads racing on one object from two
     * threads each using their own: without it a per-call object such as a hasher or an iterator
     * aggregates by field name and reads as shared, which reports code that never shared anything.
     *
     * @param identity      {@code System.identityHashCode(receiver)}, or 0 for a static field
     * @param threadId      {@code Thread.currentThread().threadId()}
     * @param qualifiedName combined {@code declaringClass.field} identifier
     * @param isWrite       {@code true} for a write access
     * @param volatileField whether the field is declared {@code volatile}
     * @param constantTag   the constant stored, or {@code Integer.MIN_VALUE} for "not a constant"
     * @since 1.9.8
     */
    public static void recordAccess(int identity, long threadId, String qualifiedName,
                                    boolean isWrite, boolean volatileField, int constantTag) {
        recordAccess(identity, threadId, qualifiedName, isWrite, volatileField, constantTag, false);
    }

    /**
     * Records a field access, saying also whether the method had already read a volatile field of
     * the same object.
     *
     * <p>That bit is one half of the publish-via-volatile idiom; the other arrives through
     * {@link #publishedByVolatile(String)}. Together they describe a plain field written under a
     * lock, published by a volatile write, and read only after the volatile read that orders it.
     *
     * @param identity          {@code System.identityHashCode(receiver)}, 0 for a static field
     * @param threadId          {@code Thread.currentThread().threadId()}
     * @param qualifiedName     combined {@code declaringClass.field} identifier
     * @param isWrite           {@code true} for a write access
     * @param volatileField     whether the field is declared {@code volatile}
     * @param constantTag       the constant stored, {@code Integer.MIN_VALUE} for none
     * @param afterVolatileRead whether a volatile field of the owner was read first
     * @since 1.9.8
     */
    public static void recordAccess(int identity, long threadId, String qualifiedName,
                                    boolean isWrite, boolean volatileField, int constantTag,
                                    boolean afterVolatileRead) {
        // Before the access is recorded, and before the stop check: a woven access is a point
        // of the controlled schedule whether or not anything is draining the ring.
        Perturbation.field(identity, qualifiedName, isWrite);
        ControlledSchedule.point();
        if (STOPPED.get()) {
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
        BUFFER.publish(threadId, qualifiedName, isWrite, HeldLocks.lockFingerprint(isWrite),
                volatileField, constantTag, identity, afterVolatileRead, 0, 0, 0, null,
                HappensBefore.current(), HappensBefore.round());
        if (identity != 0) {
            // An agent from before the receiver travelled: what others know of the object ends too.
            RepeatedReads.forgetAll();
        }
    }

    /**
     * Records a field access with the object it belongs to in hand, the agent's hot path.
     *
     * <p>Given the receiver rather than its identity hash, the hook can ask the one question the
     * woven lockset cannot answer: is that object's monitor held right now. A {@code synchronized}
     * method compiles to {@code ACC_SYNCHRONIZED} and no monitor instruction, so a class that
     * guards its fields the most ordinary way in Java left nothing for the weaver to record and
     * every such field read as unguarded. {@link Thread#holdsLock(Object)} answers for the
     * receiver, and the weaver passes the monitor of an enclosing {@code synchronized} method
     * outright, since holding it is what being inside that method means. Both travel with the
     * event as identity hashes. The receiver travels too, so that two objects sharing an identity
     * hash stay apart, but only as far as the drain: the ring clears the slot once the event has
     * been delivered, and nothing here retains it.
     *
     * <p>For a write the fingerprint leaves out locks held in shared mode, because a read lock
     * guards no write. The question is asked here, on the accessing thread, for the same reason
     * the fingerprint is.
     *
     * @param owner             the object the field belongs to, or the declaring class for a
     *                          static field, or {@code null} when the weaver had neither
     * @param methodMonitor     the monitor of the enclosing {@code synchronized} method, else
     *                          {@code null}
     * @param threadId          {@code Thread.currentThread().threadId()}
     * @param qualifiedName     combined {@code declaringClass.field} identifier
     * @param isWrite           {@code true} for a write access
     * @param volatileField     whether the field is declared {@code volatile}
     * @param constantTag       the constant stored, {@code Integer.MIN_VALUE} for none
     * @param afterVolatileRead whether a volatile field of the owner was read first
     * @param staticField       whether the field is static; its identity is then the declaring
     *                          class's, or 0 when the weaver could not load the class constant
     * @since 1.9.8
     */
    public static void recordAccess(@Nullable Object owner, @Nullable Object methodMonitor,
                                    long threadId, String qualifiedName, boolean isWrite,
                                    boolean volatileField, int constantTag,
                                    boolean afterVolatileRead, boolean staticField) {
        // Before the scheduling point: a perturbed round may pause here, inside a read-then-write.
        Perturbation.field(owner, qualifiedName, isWrite);
        ControlledSchedule.point();
        AtomicNonAtomicUpdateDetector.fieldsWoven(); // field weaving is on: swaps may open windows (#1961)
        Object receiver = staticField ? staticOwner(owner, qualifiedName) : owner;
        if (STOPPED.get()) {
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
        RepeatedReads reads = RepeatedReads.mine(); // one lookup of the thread for all three (#1798)
        long locks = reads.held().lockFingerprint(isWrite);
        HappensBefore.Stamp stamp = reads.stamp();
        long round = HappensBefore.round();
        if (identity == 0) {
            BUFFER.publish(threadId, qualifiedName, isWrite, locks, volatileField, constantTag, 0,
                    afterVolatileRead, ownMonitor, methodMonitor, storedIdentity, null, stamp, round);
            return;
        }
        if (reads.starts(identity, qualifiedName, isWrite, volatileField, constantTag, afterVolatileRead,
                locks, ownMonitor, methodMonitor, stamp, round)) {
            BUFFER.publish(threadId, qualifiedName, isWrite, locks, volatileField, constantTag, identity,
                    afterVolatileRead, ownMonitor, methodMonitor, storedIdentity, receiver, stamp, round);
            reads.published();
        }
    }

    /**
     * The release half of a volatile write, called by woven code with the value about to be
     * stored, after the write's {@code recordAccess} and before the write instruction.
     *
     * <p>Everything the writing thread did so far is published to a read of the same field of the
     * same object that returns this value (#742). Before the store, so the release precedes every
     * read that can return the value; with the value, so a read that returned an earlier one can
     * tell this release apart from the one it saw. One overload per stack shape, so the woven call
     * passes the value as the store's own operand and boxes nothing: {@code int} for every
     * primitive of one slot except {@code float}.
     *
     * <p>On an {@code int} or {@code long} field a field updater moves as a work-in-progress counter,
     * the write is also a store of that counter for the drain gate (#2105).
     *
     * @param owner the object the field belongs to, the declaring class for a static field, or
     *              {@code null} when the weaver had neither; {@code null} records nothing
     * @param value the value the write stores
     * @param field combined {@code declaringClass.field} identifier
     * @since 1.12.3
     */
    public static void volatileStore(@Nullable Object owner, int value, String field) {
        AtomicNonAtomicUpdateDetector.volatileWritten(owner, field);
        if ((value & ~1) == 0) { // a boolean is stored as 0 or 1: perhaps a stop flag (#2046)
            AgentConcurrencyUtilHooks.flagStored(staticOwner(owner, field), value == 1, field);
        }
        HappensBefore.releaseVolatile(staticOwner(owner, field), field, value);
        drainFieldWritten(owner, field, value);
    }

    /**
     * Records that the calling thread is about to store {@code value} in a plain {@code boolean} field,
     * which may be what lends an object to one thread at a time (#2270). Woven after the store's
     * {@code recordAccess}, before the store itself.
     *
     * @param owner   the object the field belongs to
     * @param value   what is stored
     * @param field   combined {@code declaringClass.field} identifier
     * @param takes   whether the store takes the flag, going by what the method found there just before
     * @since 1.17.0
     */
    public static void flagStore(@Nullable Object owner, boolean value, String field, boolean takes) {
        FlagLocks.storing(owner, value, field, takes);
    }

    /**
     * {@link #flagStore} for a plain {@code Thread} field, which lends an object to the thread it names (#2273).
     *
     * @param owner  the object the field belongs to
     * @param holder what is stored
     * @param field  combined {@code declaringClass.field} identifier
     * @param takes  whether the method had just found {@code null} or the current thread there
     * @since 1.17.0
     */
    public static void ownerStore(@Nullable Object owner, @Nullable Thread holder, String field, boolean takes) {
        FlagLocks.owning(owner, holder, field, takes);
    }

    /**
     * {@link #flagStore} where the storing method made {@code owner} itself, as a pool that grows does: the
     * store takes the flag when it changes it (#2270).
     *
     * @param owner the object the field belongs to
     * @param value what is stored
     * @param found what the field holds before the store
     * @param field combined {@code declaringClass.field} identifier
     * @since 1.17.0
     */
    public static void flagStoreToNew(Object owner, boolean value, boolean found, String field) {
        FlagLocks.storing(owner, value, field, value != found);
    }

    /**
     * {@link #volatileStore(Object, int, String)} for a {@code long} field.
     *
     * @param owner the object the field belongs to, the declaring class for a static field
     * @param value the value the write stores
     * @param field combined {@code declaringClass.field} identifier
     * @since 1.12.3
     */
    public static void volatileStore(@Nullable Object owner, long value, String field) {
        AtomicNonAtomicUpdateDetector.volatileWritten(owner, field);
        HappensBefore.releaseVolatile(staticOwner(owner, field), field, value);
        drainFieldWritten(owner, field, value);
    }

    /**
     * A field an updater's add from 0 moved, with that updater and the field's declaring class, so a
     * write on an object of another class (a second copy of the class in another loader) is told
     * apart without asking the updater, which would throw.
     */
    private record CounterField(Object updater, Class<?> declaring) { }

    /**
     * The fields a field updater's add from 0 moved, by {@code declaringClass.field}, each with the
     * updater whose add last found it at 0 (#2105): a direct volatile write to one is a store of that
     * counter. It grows with the counter fields a program has, and holds nothing
     * {@code SpinLocks}' updater names do not already hold.
     */
    private static final Map<String, CounterField> COUNTER_FIELDS = new ConcurrentHashMap<>();

    /**
     * Remembers that {@code updater}'s add from {@code seen} (0 or below, as a gate opens) moved
     * {@code field}, so a direct write to it is a store. A lookup on every such add; the entry is
     * replaced only when another updater moves the field, as a second binding or a second copy of
     * the class in another loader does.
     */
    @SuppressWarnings("ReferenceEquality") // the updater's identity is the key, as the drain gate's
    private static void counterFieldAdded(@Nullable String field, Object receiver, Object updater,
                                          long seen, long delta) {
        if (field == null || seen > 0 || delta <= 0) {
            return;
        }
        CounterField known = COUNTER_FIELDS.get(field);
        if (known != null && known.updater() == updater) { // NOPMD CompareObjectsWithEquals - identity is the key
            return;
        }
        String declaring = field.substring(0, field.lastIndexOf('.'));
        for (Class<?> type = receiver.getClass(); type != null; type = type.getSuperclass()) {
            if (type.getName().equals(declaring)) {
                COUNTER_FIELDS.put(field, new CounterField(updater, type));
                return;
            }
        }
    }

    /**
     * A direct volatile write to a field a field updater moves as a work-in-progress counter
     * (#2105), seen before the write instruction runs: on a field that gates a drain, it counts as
     * a store, from the value the updater reads now to {@code value}, as {@code wip = 0} after a
     * drain emptied its queue takes everything. Any other field is one map lookup, and an owner of
     * another class than the remembered field's is not followed.
     */
    private static void drainFieldWritten(@Nullable Object owner, String field, long value) {
        if (owner == null || COUNTER_FIELDS.isEmpty()) {
            return;
        }
        CounterField known = COUNTER_FIELDS.get(field);
        if (known == null || !known.declaring().isInstance(owner)) {
            return;
        }
        if (known.updater() instanceof AtomicIntegerFieldUpdater<?> ints) {
            int previous;
            try {
                previous = erased(ints).get(owner);
            } catch (RuntimeException e) { // NOPMD - a protected field's updater refuses other subclasses
                return; // and the user's own write, after this hook, must still run
            }
            drainFieldSwapped(owner, ints, previous, (int) value);
        } else if (known.updater() instanceof AtomicLongFieldUpdater<?> longs) {
            long previous;
            try {
                previous = erasedLong(longs).get(owner);
            } catch (RuntimeException e) { // NOPMD - as above
                return;
            }
            drainLongFieldSwapped(owner, longs, previous, value);
        }
    }

    /**
     * {@link #volatileStore(Object, int, String)} for a {@code float} field, compared by its bits.
     *
     * @param owner the object the field belongs to, the declaring class for a static field
     * @param value the value the write stores
     * @param field combined {@code declaringClass.field} identifier
     * @since 1.12.3
     */
    public static void volatileStore(@Nullable Object owner, float value, String field) {
        AtomicNonAtomicUpdateDetector.volatileWritten(owner, field);
        HappensBefore.releaseVolatile(staticOwner(owner, field), field, Float.floatToRawIntBits(value));
    }

    /**
     * {@link #volatileStore(Object, int, String)} for a {@code double} field, compared by its bits.
     *
     * @param owner the object the field belongs to, the declaring class for a static field
     * @param value the value the write stores
     * @param field combined {@code declaringClass.field} identifier
     * @since 1.12.3
     */
    public static void volatileStore(@Nullable Object owner, double value, String field) {
        AtomicNonAtomicUpdateDetector.volatileWritten(owner, field);
        HappensBefore.releaseVolatile(staticOwner(owner, field), field, Double.doubleToRawLongBits(value));
    }

    /**
     * {@link #volatileStore(Object, int, String)} for a reference field, the stored object compared
     * by identity through a weak reference, so the model keeps nothing alive (#813).
     *
     * @param owner the object the field belongs to, the declaring class for a static field
     * @param value the reference the write stores
     * @param field combined {@code declaringClass.field} identifier
     * @since 1.12.3
     */
    public static void volatileStore(@Nullable Object owner, @Nullable Object value, String field) {
        AtomicNonAtomicUpdateDetector.volatileWritten(owner, field);
        HappensBefore.releaseVolatileReference(staticOwner(owner, field), field, value);
    }

    /**
     * The acquire half of a volatile read, called by woven code right after the read instruction
     * with the value it returned.
     *
     * <p>The reading thread receives what the write that stored this value published, and
     * nothing a write it did not see published (#742). Taken here, at the read, into the thread's
     * clock, so every later access of the thread is ordered after that write, including an access
     * to the object the read returned (#804). Overloads as for {@link #volatileStore}.
     *
     * @param owner the object the field belongs to, the declaring class for a static field, or
     *              {@code null} when the weaver had neither; {@code null} records nothing
     * @param value the value the read returned
     * @param field combined {@code declaringClass.field} identifier
     * @since 1.12.3
     */
    public static void volatileLoad(@Nullable Object owner, int value, String field) {
        HappensBefore.acquireVolatile(staticOwner(owner, field), field, value);
        AtomicNonAtomicUpdateDetector.volatileRead(owner, field);
        if ((value & ~1) == 0 && MissedSignalDetector.anyFlagSet()) { // perhaps a stop flag (#2046)
            AgentConcurrencyUtilHooks.flagLoaded(staticOwner(owner, field), value == 1, field);
        }
    }

    /**
     * {@link #volatileLoad(Object, int, String)} for a {@code long} field.
     *
     * @param owner the object the field belongs to, the declaring class for a static field
     * @param value the value the read returned
     * @param field combined {@code declaringClass.field} identifier
     * @since 1.12.3
     */
    public static void volatileLoad(@Nullable Object owner, long value, String field) {
        HappensBefore.acquireVolatile(staticOwner(owner, field), field, value);
        AtomicNonAtomicUpdateDetector.volatileRead(owner, field);
    }

    /**
     * {@link #volatileLoad(Object, int, String)} for a {@code float} field, compared by its bits.
     *
     * @param owner the object the field belongs to, the declaring class for a static field
     * @param value the value the read returned
     * @param field combined {@code declaringClass.field} identifier
     * @since 1.12.3
     */
    public static void volatileLoad(@Nullable Object owner, float value, String field) {
        HappensBefore.acquireVolatile(staticOwner(owner, field), field, Float.floatToRawIntBits(value));
        AtomicNonAtomicUpdateDetector.volatileRead(owner, field);
    }

    /**
     * {@link #volatileLoad(Object, int, String)} for a {@code double} field, compared by its bits.
     *
     * @param owner the object the field belongs to, the declaring class for a static field
     * @param value the value the read returned
     * @param field combined {@code declaringClass.field} identifier
     * @since 1.12.3
     */
    public static void volatileLoad(@Nullable Object owner, double value, String field) {
        HappensBefore.acquireVolatile(staticOwner(owner, field), field, Double.doubleToRawLongBits(value));
        AtomicNonAtomicUpdateDetector.volatileRead(owner, field);
    }

    /**
     * {@link #volatileLoad(Object, int, String)} for a reference field, the returned object
     * compared by identity with the one each release stored (#813).
     *
     * @param owner the object the field belongs to, the declaring class for a static field
     * @param value the reference the read returned
     * @param field combined {@code declaringClass.field} identifier
     * @since 1.12.3
     */
    public static void volatileLoad(@Nullable Object owner, @Nullable Object value, String field) {
        HappensBefore.acquireVolatileReference(staticOwner(owner, field), field, value);
        AtomicNonAtomicUpdateDetector.volatileRead(owner, field);
    }

    /**
     * Records a field access, with the reference the write stored in hand.
     *
     * <p>The one thing an access stream cannot say is <em>what</em> was stored, and that is the
     * whole blind spot in the settled-cache excuse. A double-submit shaped like a view cache -
     * {@code if (job == null) job = submit()} - converges on the field exactly like a cache does,
     * because convergence is a property of the field and the defect is a property of the payload.
     * Given the stored reference's identity, the analysis can ask whether the published object
     * then went quiet, which is what an idempotent value does and a live job does not.
     *
     * <p>Only its identity hash travels; the value itself is never retained.
     * {@code stored} is {@code null} for a read, for a primitive write, and wherever the weaver
     * could not reach the value without disturbing the operand stack, and a 0 identity means "not
     * known" rather than "not immutable" - the analysis keeps its previous answer there, because
     * absence of evidence is not evidence.
     *
     * @param owner             the object the field belongs to, or the declaring class for a
     *                          static field, or {@code null} when the weaver had neither
     * @param stored            the reference this write put in the field, or {@code null}
     * @param methodMonitor     the monitor of the enclosing {@code synchronized} method, else
     *                          {@code null}
     * @param threadId          {@code Thread.currentThread().threadId()}
     * @param qualifiedName     combined {@code declaringClass.field} identifier
     * @param isWrite           {@code true} for a write access
     * @param volatileField     whether the field is declared {@code volatile}
     * @param constantTag       the constant stored, {@code Integer.MIN_VALUE} for none
     * @param afterVolatileRead whether a volatile field of the owner was read first
     * @param staticField       whether the field is static; its identity is then the declaring
     *                          class's, or 0 when the weaver could not load the class constant
     * @since 1.9.8
     */
    public static void recordAccess(@Nullable Object owner, @Nullable Object stored,
                                    @Nullable Object methodMonitor,
                                    long threadId, String qualifiedName, boolean isWrite,
                                    boolean volatileField, int constantTag,
                                    boolean afterVolatileRead, boolean staticField) {
        recordAccess(owner, stored, stored == null ? 0 : System.identityHashCode(stored), methodMonitor,
                threadId, qualifiedName, isWrite, volatileField, constantTag, afterVolatileRead, staticField);
    }

    /**
     * Records the store of a computed {@code int} into a field its method caches it in, with the
     * value in hand (#1252).
     *
     * <p>Woven for the store half of {@code int h = hash; if (h == 0) { h = compute(); hash = h; }
     * return h;} and for nothing else. Racing threads that stored the same value lost nothing, and
     * only the value says whether they did. It travels where a reference's identity hash would, and
     * {@code constantTag} says so.
     *
     * @param owner             the object the field belongs to
     * @param stored            the value about to be stored
     * @param methodMonitor     the monitor of the enclosing {@code synchronized} method, else
     *                          {@code null}
     * @param threadId          {@code Thread.currentThread().threadId()}
     * @param qualifiedName     combined {@code declaringClass.field} identifier
     * @param isWrite           {@code true}: only a store carries a value
     * @param volatileField     whether the field is declared {@code volatile}
     * @param constantTag       {@code Integer.MIN_VALUE + 1}, the single-check cache tag
     * @param afterVolatileRead whether a volatile field of the owner was read first
     * @param staticField       {@code false}: only an instance field is followed
     * @since 1.17.0
     */
    public static void recordAccess(@Nullable Object owner, int stored, @Nullable Object methodMonitor,
                                    long threadId, String qualifiedName, boolean isWrite,
                                    boolean volatileField, int constantTag,
                                    boolean afterVolatileRead, boolean staticField) {
        recordAccess(owner, null, stored, methodMonitor, threadId, qualifiedName, isWrite, volatileField,
                constantTag, afterVolatileRead, staticField);
    }

    private static void recordAccess(@Nullable Object owner, @Nullable Object stored, int storedIdentity,
                                     @Nullable Object methodMonitor,
                                     long threadId, String qualifiedName, boolean isWrite,
                                     boolean volatileField, int constantTag,
                                     boolean afterVolatileRead, boolean staticField) {
        // Before the scheduling point: a perturbed round may pause here, inside a read-then-write.
        Perturbation.field(owner, qualifiedName, isWrite);
        ControlledSchedule.point();
        AtomicNonAtomicUpdateDetector.fieldsWoven(); // field weaving is on: swaps may open windows (#1961)
        Object receiver = staticField ? staticOwner(owner, qualifiedName) : owner;
        if (STOPPED.get()) {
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
     * The acquire half of a guarded hand-off, called by woven code right after every plain
     * reference field load, with the reference it returned (#1247). Every load, not only one where
     * a lock shows, since a helper may run under its caller's monitor (#1754).
     *
     * <p>When the calling thread holds a lock the object was stored into this field under, by a
     * store of the same field of the same object, it receives what that store published: the
     * reader has the object only because the store put it there. A load under no lock returns at
     * once and allocates nothing.
     *
     * @param owner the object the field belongs to, the declaring class for a static field, or
     *              {@code null} when the weaver had neither; {@code null} records nothing
     * @param value the reference the load returned
     * @param field combined {@code declaringClass.field} identifier
     * @since 1.15.0
     */
    public static void guardedLoad(@Nullable Object owner, @Nullable Object value, String field) {
        if (value == null || !HeldLocks.mayHold()) {
            return; // most loads: neither half has a lock to go by, and each would look the thread up (#1798)
        }
        Object fieldOwner = staticOwner(owner, field);
        HappensBefore.acquireGuarded(fieldOwner, field, value);
        // Kept until the lock is let go, for a take of the same object (#1814).
        HappensBefore.noteGuardedUse(fieldOwner, field, value);
    }

    /**
     * The name the array-element hand-off releases and acquires under (#1596): every element of
     * an array is one slot to the guarded hand-off, since a pool puts an object back in whichever
     * slot is free and takes it from whichever holds one.
     */
    private static final String ARRAY_ELEMENT = "[]";

    /**
     * The release half of a guarded hand-off through an array element, called by woven code just
     * before every reference {@code AASTORE} (#1596, #1815): what the calling thread did so
     * far is published to an element load of the same array, under a lock it holds now, that
     * returns this very object. An object pool kept in an array (EventBus's
     * {@code FIND_STATE_POOL}, Velocity's {@code SimplePool}) hands its objects over this way, the
     * array form of #1247's guarded field. A store under no lock publishes nothing.
     *
     * @param array the array stored into; {@code null} records nothing, and the store then throws
     * @param value the reference being stored
     * @return {@code value}, which the store that follows consumes
     * @since 1.15.0
     */
    public static @Nullable Object guardedElementStore(@Nullable Object array, @Nullable Object value) {
        HappensBefore.releaseGuarded(array, ARRAY_ELEMENT, value);
        return value;
    }

    /**
     * The acquire half of {@link #guardedElementStore}, called by woven code right after a
     * reference {@code AALOAD}, with the array and the reference the load returned (#1596). A load under no lock returns at once and allocates nothing.
     *
     * @param array the array loaded from
     * @param value the reference the load returned
     * @since 1.15.0
     */
    public static void guardedElementLoad(@Nullable Object array, @Nullable Object value) {
        HappensBefore.acquireGuarded(array, ARRAY_ELEMENT, value);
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

    /**
     * Records a field access from a class name and method name.
     *
     * <p>Convenience overload for callers that have the declaring class and method name
     * as separate strings (used by tests and documented examples). It composes the
     * {@code className + "#" + methodName} identifier and derives {@code isWrite} from
     * the method-name prefix, then delegates to
     * {@link #recordAccess(long, String, boolean)}. Unlike that overload it is
     * <em>not</em> allocation-free (it builds the identifier), so it must not be used on
     * the agent advice hot path.
     *
     * @param threadId    {@code Thread.currentThread().threadId()}
     * @param className   declaring class of the intercepted getter/setter
     * @param methodName  intercepted method name (e.g. {@code "getCount"}, {@code "setCount"})
     */
    public static void recordAccess(long threadId, String className, String methodName) {
        recordAccess(threadId, className + "#" + methodName,
                methodName.startsWith("set") || methodName.startsWith("put"));
    }

    /**
     * Records that the calling thread is entering a {@code synchronized} block on {@code monitor}.
     *
     * <p>Called from woven bytecode immediately before every {@code MONITORENTER}, which is the
     * only way a plain {@code synchronized} block can become visible to the detectors: the JVM
     * emits no callback for it, and a field guarded by one otherwise records identically to a
     * field being raced. What this feeds is the per-thread lockset the lock-aware detectors
     * intersect, so an access inside the block counts as guarded by this monitor.
     *
     * <p>Deliberately does <em>not</em> check {@link #stop()}: the acquire and release calls have
     * to stay balanced across a stop, or a monitor entered before the stop would never be
     * released and would read as held for the rest of the thread's life. The work is a push onto
     * a small per-thread array, with no allocation in the steady state and no lock, so leaving it
     * running costs less than the bookkeeping needed to make stopping safe.
     *
     * @param monitor the object whose monitor is being entered
     * @since 1.9.6
     */
    public static void monitorEntered(Object monitor) {
        // A point naming the monitor: a controlled schedule hands this worker the round only once
        // no paused peer holds it (#1022). Before the lockset push, so the lockset says held only
        // once the worker is about to enter.
        ControlledSchedule.acquiring(monitor);
        BlockingCleanerActionDetector.wovenMonitorEnter(monitor); // in a Cleaner's action (#2237)
        HeldLocks.acquired(monitor);
        AgentMonitorHooks.lockOrderMonitorEntered(monitor); // a nesting edge, for #1243
        AgentMonitorHooks.synchronizerMonitorEntered(monitor); // a lock used as a monitor, for #2231
    }

    /**
     * Array elements past this index are not recorded (#1250). A dropped access can only miss a
     * race, never invent one, and it keeps the name table and the per-element state bounded.
     */
    @API(status = Status.INTERNAL, since = "1.14.4")
    public static final int MAX_TRACKED_ARRAY_INDEX = 256;

    /** Element kind names, in the order of the array opcodes, then {@code boolean}. */
    private static final String[] ARRAY_KINDS =
            {"int", "long", "float", "double", "Object", "byte", "char", "short", "boolean"};

    /** The access name of each element, {@code int[3]}, made once and reused. */
    private static final String[][] ARRAY_ELEMENT_NAMES =
            new String[ARRAY_KINDS.length][MAX_TRACKED_ARRAY_INDEX];

    /**
     * Records a read of an array element, called by code {@code ArrayAccessWeaver} wove with
     * {@code arrays=true} just before the load instruction (#1250).
     *
     * <p>The element is recorded as an access of the array named for its kind and index,
     * {@code int[3]}, so it is judged per element, by the lockset and happens-before rules a field
     * access is judged by: each thread on its own slot is not a race, one slot bumped by every
     * thread is. Never throws: a {@code null} array or an index out of range records nothing and
     * leaves the instruction to throw.
     *
     * @param array the array, as the load instruction is about to receive it
     * @param index the element read; negative, past the array's end or past
     *              the first 256 elements records nothing
     * @param kind  the element kind, 0 to 7 in the order {@code IALOAD} to {@code SALOAD}
     * @since 1.14.3
     */
    public static void arrayRead(@Nullable Object array, int index, int kind) {
        arrayAccess(array, index, kind, false);
    }

    /**
     * Records a write of an array element, called just before the store instruction (#1250).
     * See {@link #arrayRead(Object, int, int)}.
     *
     * @param array the array, as the store instruction is about to receive it
     * @param index the element written; out of range records nothing, as for a read
     * @param kind  the element kind, 0 to 7 in the order {@code IASTORE} to {@code SASTORE}
     * @since 1.14.3
     */
    public static void arrayWrite(@Nullable Object array, int index, int kind) {
        arrayAccess(array, index, kind, true);
    }

    private static void arrayAccess(@Nullable Object array, int index, int kind, boolean write) {
        if (array == null || index < 0 || kind < 0 || kind >= ARRAY_KINDS.length - 1
                || index >= java.lang.reflect.Array.getLength(array)) {
            return;                             // the instruction throws, or it is not an element
        }
        if (index >= MAX_TRACKED_ARRAY_INDEX) {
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

    /**
     * Records that the calling thread has entered a {@code synchronized} method holding
     * {@code monitor}: {@code this}, or the class for a static method.
     *
     * <p>Woven at the entry of every {@code synchronized} method, which takes its monitor from an
     * access flag and so has no {@code MONITORENTER} for {@link #monitorEntered} to see (#822).
     * With it the monitor counts in whatever the method calls: a helper, another object's method,
     * a static method, a lambda body. Nothing is woven on an exception leaving the method, so
     * {@code HeldLocks} re-confirms the entry with {@link Thread#holdsLock} whenever the set is
     * read. Like {@link #monitorEntered}, deliberately does not check {@link #stop()}.
     *
     * @param monitor the monitor the method holds
     * @since 1.12.3
     */
    public static void methodMonitorEntered(Object monitor) {
        // Already held: the flag took it before this first instruction, so this records the hold
        // for a controlled schedule rather than being a point (#1022).
        ControlledSchedule.acquired(monitor);
        HeldLocks.methodMonitorAcquired(monitor);
        AgentMonitorHooks.lockOrderMethodMonitorEntered(monitor);
    }

    /**
     * Records that the calling thread is returning from the {@code synchronized} method whose
     * entry {@link #methodMonitorEntered} recorded, woven before each of its return instructions.
     *
     * @param monitor the monitor the method holds
     * @since 1.12.3
     */
    public static void methodMonitorExited(Object monitor) {
        BlockingCleanerActionDetector.wovenMonitorReleasing(monitor); // a Cleaner waiting for it (#2243)
        ControlledSchedule.released(monitor);
        HeldLocks.methodMonitorReleased(monitor);
        AgentMonitorHooks.lockOrderMonitorExited(monitor);
    }

    /**
     * Records that the calling thread is at the start of a method of {@code stream}, a
     * stream, a reader or a writer of the woven code's own, that a JDK wrapper may call under its lock
     * (#1982, #2269).
     *
     * @param stream the stream, reader or writer
     * @since 1.17.0
     */
    public static void wrappedStreamEntered(Object stream) {
        WrappedStreams.entered(stream);
    }

    /**
     * Records that the calling thread is about to return from a method {@link #wrappedStreamEntered}
     * was called in. An exception leaving the method calls nothing, as for {@link #methodMonitorExited}.
     *
     * @param stream the stream, reader or writer
     * @since 1.17.0
     */
    public static void wrappedStreamExited(Object stream) {
        WrappedStreams.exited(stream);
    }

    /**
     * Records what {@code tryAcquire} of a synchronizer of the woven code's own is about to return (#2271).
     *
     * @param acquired     whether the calling thread has it now
     * @param synchronizer an {@code AbstractQueuedSynchronizer} or its {@code long} twin
     * @since 1.17.0
     */
    public static void synchronizerTried(boolean acquired, Object synchronizer) {
        SynchronizerLocks.tried(synchronizer, acquired);
    }

    /**
     * Records that the calling thread is at the start of {@code tryRelease}: another may have the synchronizer
     * before that method returns.
     *
     * @param synchronizer an {@code AbstractQueuedSynchronizer} or its {@code long} twin
     * @since 1.17.0
     */
    public static void synchronizerReleasing(Object synchronizer) {
        SynchronizerLocks.releasing(synchronizer);
    }

    /**
     * Records what {@code tryRelease} is about to return.
     *
     * @param free         whether nobody has the synchronizer now, rather than the calling thread still
     * @param synchronizer an {@code AbstractQueuedSynchronizer} or its {@code long} twin
     * @since 1.17.0
     */
    public static void synchronizerReleased(boolean free, Object synchronizer) {
        SynchronizerLocks.released(synchronizer, free);
    }

    /**
     * Records that {@code handle} is a {@code VarHandle} on {@code qualifiedName}.
     *
     * <p>Emitted by the weaver right after a {@code findVarHandle} call in a type initializer,
     * with the handle it returned. A spinlock is acquired through the handle and released by a
     * plain write to the field, and this is the only place the two names meet. A handle bound
     * before the agent attached never makes this call; {@link SpinLocks} resolves it from the
     * handle's own descriptor instead (#558).
     *
     * @param handle        the handle the binding returned
     * @param qualifiedName the field, as {@code declaringClass.field}
     * @since 1.12.1
     */
    public static void varHandleBound(@Nullable Object handle, String qualifiedName) {
        SpinLocks.bound(handle, qualifiedName);
    }

    /**
     * Records that {@code updater} is an {@code AtomicIntegerFieldUpdater} on {@code qualifiedName}.
     *
     * <p>Emitted by the weaver right after a {@code newUpdater} call that returns one, the
     * updater counterpart of {@link #varHandleBound} (#558). An updater exposes no field name; one
     * bound before the agent attached never makes this call and is resolved by reading its target
     * from the JDK's implementation instead, where the agent has opened that to this copy (#659).
     *
     * @param updater       the updater the binding returned
     * @param qualifiedName the field, as {@code declaringClass.field}
     * @since 1.12.1
     */
    public static void atomicUpdaterBound(@Nullable Object updater, String qualifiedName) {
        SpinLocks.bound(updater, qualifiedName);
    }

    /**
     * Weaves {@code VarHandle.compareAndSet(receiver, expected, update)} on an {@code int} field.
     *
     * <p>A compare-and-swap from 0 to 1 on a flag field is a spinlock, and what is written while
     * it is held is as guarded as anything written under a monitor. Caffeine's {@code StripedBuffer}
     * replaces its volatile buffer table that way, and without seeing the lock the table read as
     * a race on a class documented as thread-safe (#554). A won swap from 0 to 1 declares the
     * receiver's spinlock held; a won swap from 1 to 0 releases it. Every other swap only swaps.
     * The hold is re-confirmed against the flag whenever the lockset is read, so a release the
     * weaver does not see cannot leave it declared (#558; see {@link SpinLocks}).
     *
     * <p>Performs the original operation and propagates its exceptions unchanged. The declaration
     * follows a won acquire and precedes nothing it could make look guarded early. The call goes
     * through {@code withInvokeBehavior()} because this hook's erased signature can only match a
     * handle that adapts its argument types, which is what a handle without exact invoke
     * behaviour does at every call site.
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field is swapped
     * @param expected the value the field must hold
     * @param update   the value to store
     * @return whether the swap happened
     * @since 1.12.1
     */
    public static boolean compareAndSetInt(VarHandle handle, Object receiver, int expected,
                                           int update) {
        if (handle.varType() == long.class) {
            return compareAndSetLong(handle, receiver, expected, update);
        }
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.fieldOf(handle));
        ControlledSchedule.point();
        // Asked later whether it is still held, a lock reads its field as an int.
        boolean takesLock = takesSpinLock(expected, update) && handle.varType() == int.class;
        if (takesLock) {
            SpinLocks.aboutToAcquire(receiver, handle);
        }
        boolean won = swapValue(NumberIn.HANDLED_FIELD, receiver, SpinLocks.fieldOf(handle), expected, update,
                !takesLock, intSlot(handle, receiver),
                () -> handle.withInvokeBehavior().compareAndSet(receiver, expected, update));
        if (won && receiver != null && (takesLock || (expected == 1 && update == 0))) {
            String field = SpinLocks.fieldOf(handle);
            if (field == null) {
                // Neither the binding nor the handle names the field, so a plain write releasing
                // it could not be matched. Declaring nothing reports rather than hides.
                return won;
            }
            if (update == 1) {
                SpinLocks.acquire(receiver, field, handle);
            } else {
                SpinLocks.release(receiver, field);
            }
        }
        return won;
    }

    /**
     * Weaves {@code VarHandle.set} on an {@code int} field.
     *
     * @param handle the handle; the field it addresses is the one recorded as written
     * @param receiver the owner
     * @param value the int stored through {@code handle}
     */
    public static void setInt(VarHandle handle, Object receiver, int value) {
        if (handle.varType() == long.class) {
            setLong(handle, receiver, value);
            return;
        }
        AgentConcurrencyUtilHooks.updaterStored(receiver, SpinLocks.fieldOf(handle));
        ControlledSchedule.point();
        releaseIfSpinLockField(handle, receiver);
        handle.withInvokeBehavior().set(receiver, value);
    }

    /**
     * Weaves {@code VarHandle.setVolatile} on an {@code int} field.
     *
     * @param handle the handle; the field it addresses is the one recorded as written
     * @param receiver the owner
     * @param value the int stored through {@code handle}
     */
    public static void setVolatileInt(VarHandle handle, Object receiver, int value) {
        if (handle.varType() == long.class) {
            setVolatileLong(handle, receiver, value);
            return;
        }
        AgentConcurrencyUtilHooks.updaterStored(receiver, SpinLocks.fieldOf(handle));
        ControlledSchedule.point();
        releaseIfSpinLockField(handle, receiver);
        handleStoring(handle, receiver, value);
        handle.withInvokeBehavior().setVolatile(receiver, value);
    }

    /**
     * Weaves {@code VarHandle.setRelease} on an {@code int} field.
     *
     * @param handle the handle; the field it addresses is the one recorded as written
     * @param receiver the owner
     * @param value the int stored through {@code handle}
     */
    public static void setReleaseInt(VarHandle handle, Object receiver, int value) {
        if (handle.varType() == long.class) {
            setReleaseLong(handle, receiver, value);
            return;
        }
        AgentConcurrencyUtilHooks.updaterStored(receiver, SpinLocks.fieldOf(handle));
        ControlledSchedule.point();
        releaseIfSpinLockField(handle, receiver);
        handleStoring(handle, receiver, value);
        handle.withInvokeBehavior().setRelease(receiver, value);
    }

    /**
     * Weaves {@code VarHandle.setOpaque} on an {@code int} field.
     *
     * @param handle the handle; the field it addresses is the one recorded as written
     * @param receiver the owner
     * @param value the int stored through {@code handle}
     */
    public static void setOpaqueInt(VarHandle handle, Object receiver, int value) {
        if (handle.varType() == long.class) {
            setOpaqueLong(handle, receiver, value);
            return;
        }
        AgentConcurrencyUtilHooks.updaterStored(receiver, SpinLocks.fieldOf(handle));
        ControlledSchedule.point();
        releaseIfSpinLockField(handle, receiver);
        handle.withInvokeBehavior().setOpaque(receiver, value);
    }

    /** A holder that stores into its spinlock flag through the handle has released it. */
    private static void releaseIfSpinLockField(VarHandle handle, Object receiver) {
        if (receiver == null || !SpinLocks.anySpinField()) {
            // Checked before the handle is resolved, so an int set through a handle no spinlock
            // uses never pays for describing it.
            return;
        }
        String field = SpinLocks.fieldOf(handle);
        if (field != null && SpinLocks.isSpinField(field)) {
            SpinLocks.release(receiver, field);
        }
    }

    /**
     * Weaves {@code AtomicIntegerFieldUpdater.compareAndSet(receiver, expected, update)}.
     *
     * <p>The updater form of {@link #compareAndSetInt}, the spinlock shape older netty and
     * JDK-style code uses (#558): a won swap from 0 to 1 declares the receiver's flag held, a won
     * swap from 1 to 0 releases it, and the hold is re-confirmed through the updater whenever the
     * lockset is read. Only an updater whose {@code newUpdater} call the weaver saw names a field;
     * a swap through any other updater only swaps.
     *
     * <p>Performs the original operation first, so its exceptions, including the
     * {@code ClassCastException} for a receiver of the wrong type, propagate unchanged.
     *
     * @param updater  the updater the call site invoked
     * @param receiver the object whose field is swapped
     * @param expected the value the field must hold
     * @param update   the value to store
     * @return whether the swap happened
     * @since 1.12.1
     */
    public static boolean compareAndSetIntUpdater(AtomicIntegerFieldUpdater<?> updater,
                                                  Object receiver, int expected, int update) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.fieldOf(updater));
        ControlledSchedule.point();
        if (expected == 0 && update == 1) {
            SpinLocks.aboutToAcquire(receiver, updater);
        }
        AtomicIntegerFieldUpdater<Object> target = erased(updater);
        boolean won = swapValue(NumberIn.UPDATED_FIELD, receiver, SpinLocks.fieldOf(updater), expected, update,
                !takesSpinLock(expected, update), () -> target.get(receiver),
                () -> target.compareAndSet(receiver, expected, update));
        if (won) {
            takeSlotFromZero(receiver, SpinLocks.fieldOf(updater), expected, update);
            slotCounted(receiver, SpinLocks.fieldOf(updater), expected, update);
            drainFieldSwapped(receiver, target, expected, update);
        }
        if (won && receiver != null && ((expected == 0 && update == 1) || (expected == 1 && update == 0))) {
            String field = SpinLocks.fieldOf(updater);
            if (field == null) {
                return won;
            }
            if (update == 1) {
                SpinLocks.acquire(receiver, field, target);
            } else {
                SpinLocks.release(receiver, field);
            }
        }
        return won;
    }

    /**
     * Weaves {@code AtomicIntegerFieldUpdater.set}, a release when the holder stores its flag.
     *
     * @param updater the updater; the field it addresses is the one recorded as written
     * @param receiver the owner
     * @param value the int stored through {@code updater}
     * @since 1.12.1
     */
    public static void setIntUpdater(AtomicIntegerFieldUpdater<?> updater, Object receiver,
                                     int value) {
        AgentConcurrencyUtilHooks.updaterStored(receiver, SpinLocks.fieldOf(updater));
        ControlledSchedule.point();
        releaseIfSpinLockField(updater, receiver);
        updaterStoring(receiver, SpinLocks.fieldOf(updater), value);
        int previous = erased(updater).get(receiver); // for the drain gate
        erased(updater).set(receiver, value);
        drainFieldSwapped(receiver, updater, previous, value);
    }

    /**
     * Weaves {@code AtomicIntegerFieldUpdater.lazySet}, a release when the holder stores its flag.
     *
     * @param updater the updater; the field it addresses is the one recorded as written
     * @param receiver the owner
     * @param value the int stored through {@code updater}
     * @since 1.12.1
     */
    public static void lazySetIntUpdater(AtomicIntegerFieldUpdater<?> updater, Object receiver,
                                         int value) {
        AgentConcurrencyUtilHooks.updaterStored(receiver, SpinLocks.fieldOf(updater));
        ControlledSchedule.point();
        releaseIfSpinLockField(updater, receiver);
        updaterStoring(receiver, SpinLocks.fieldOf(updater), value);
        int previous = erased(updater).get(receiver); // for the drain gate
        erased(updater).lazySet(receiver, value);
        drainFieldSwapped(receiver, updater, previous, value);
    }

    private static void releaseIfSpinLockField(AtomicIntegerFieldUpdater<?> updater,
                                               Object receiver) {
        if (receiver == null || updater == null) {
            return;
        }
        String field = SpinLocks.fieldOf(updater);
        if (field != null && SpinLocks.isSpinField(field)) {
            SpinLocks.release(receiver, field);
        }
    }

    /**
     * Weaves {@code AtomicLongFieldUpdater.get}: the acquire of the store it read, and the check half of a check-then-act (#1275, #1317).
     *
     * @param updater  the updater the call site invoked
     * @param receiver the object whose field the slot is
     * @return the field's value
     * @since 1.14.4
     */
    public static long getLongUpdater(AtomicLongFieldUpdater<?> updater, Object receiver) {
        String field = SpinLocks.longFieldOf(updater);
        AgentConcurrencyUtilHooks.updaterRead(receiver, field);
        ControlledSchedule.point();
        long value = erasedLong(updater).get(receiver);
        longUpdaterLoaded(receiver, field, value);
        return value;
    }

    /**
     * Weaves {@code AtomicLongFieldUpdater.set}: released under the field's own slot before the store (#1275, #1317).
     *
     * @param updater  the updater the call site invoked
     * @param receiver the object whose field the slot is
     * @param value    the value to store
     * @since 1.14.4
     */
    public static void setLongUpdater(AtomicLongFieldUpdater<?> updater, Object receiver, long value) {
        String field = SpinLocks.longFieldOf(updater);
        AgentConcurrencyUtilHooks.updaterStored(receiver, field);
        ControlledSchedule.point();
        longUpdaterStoring(receiver, field, value);
        long previous = erasedLong(updater).get(receiver); // for the drain gate
        erasedLong(updater).set(receiver, value);
        drainLongFieldSwapped(receiver, updater, previous, value);
    }

    /**
     * Weaves {@code AtomicLongFieldUpdater.lazySet}: released under the field's own slot before the store (#1275, #1317).
     *
     * @param updater  the updater the call site invoked
     * @param receiver the object whose field the slot is
     * @param value    the value to store
     * @since 1.14.4
     */
    public static void lazySetLongUpdater(AtomicLongFieldUpdater<?> updater, Object receiver, long value) {
        String field = SpinLocks.longFieldOf(updater);
        AgentConcurrencyUtilHooks.updaterStored(receiver, field);
        ControlledSchedule.point();
        longUpdaterStoring(receiver, field, value);
        long previous = erasedLong(updater).get(receiver); // for the drain gate
        erasedLong(updater).lazySet(receiver, value);
        drainLongFieldSwapped(receiver, updater, previous, value);
    }

    /**
     * Weaves {@code AtomicLongFieldUpdater.compareAndSet}: a won swap releases what it stored (#1275, #1317).
     *
     * @param updater  the updater the call site invoked
     * @param receiver the object whose field the slot is
     * @param expected the value the field must hold
     * @param update   the value to store
     * @return whether the swap happened
     * @since 1.14.4
     */
    public static boolean compareAndSetLongUpdater(AtomicLongFieldUpdater<?> updater, Object receiver,
                                                   long expected, long update) {
        String field = SpinLocks.longFieldOf(updater);
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, field);
        ControlledSchedule.point();
        boolean won = swapValue(NumberIn.UPDATED_FIELD, receiver, field, expected, update, true, () -> erasedLong(updater).get(receiver),
                () -> erasedLong(updater).compareAndSet(receiver, expected, update));
        if (won) {
            takeSlotFromZero(receiver, field, expected, update);
            slotCounted(receiver, field, expected, update);
            drainLongFieldSwapped(receiver, updater, expected, update);
        }
        return won;
    }

    /**
     * Weaves {@code AtomicLongFieldUpdater.weakCompareAndSet}, which has plain semantics: it releases
     * nothing, and is woven so a work-in-progress drain taking through it is seen (#2105).
     *
     * @param updater  the updater the call site invoked
     * @param receiver the object whose field the slot is
     * @param expected the value the field must hold
     * @param update   the value to store
     * @return whether the swap happened
     */
    public static boolean weakCompareAndSetLongUpdater(AtomicLongFieldUpdater<?> updater, Object receiver,
                                                       long expected, long update) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.longFieldOf(updater));
        ControlledSchedule.point();
        if (erasedLong(updater).get(receiver) == expected) {
            HappensBefore.raising(receiver, SpinLocks.longFieldOf(updater), expected, update);
        }
        boolean won = erasedLong(updater).weakCompareAndSet(receiver, expected, update);
        if (won) {
            drainLongFieldSwapped(receiver, updater, expected, update);
        }
        return won;
    }

    /**
     * Weaves {@code AtomicLongFieldUpdater.getAndSet}: the store releases and the previous value acquires (#1275, #1317).
     *
     * @param updater  the updater the call site invoked
     * @param receiver the object whose field the slot is
     * @param value    the value to store
     * @return the previous value
     * @since 1.14.4
     */
    public static long getAndSetLongUpdater(AtomicLongFieldUpdater<?> updater, Object receiver, long value) {
        String field = SpinLocks.longFieldOf(updater);
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, field);
        ControlledSchedule.point();
        longUpdaterStoring(receiver, field, value);
        long previous = erasedLong(updater).getAndSet(receiver, value);
        longUpdaterLoaded(receiver, field, previous);
        drainLongFieldSwapped(receiver, updater, previous, value);
        return previous;
    }

    /**
     * Weaves {@code AtomicLongFieldUpdater.getAndAdd}: the act half of a check-then-act, run as a releasing compare-and-set loop (#1275, #1317).
     *
     * @param updater  the updater the call site invoked
     * @param receiver the object whose field the slot is
     * @param delta    the value to add
     * @return the previous value
     * @since 1.14.4
     */
    public static long getAndAddLongUpdater(AtomicLongFieldUpdater<?> updater, Object receiver, long delta) {
        String field = SpinLocks.longFieldOf(updater);
        AgentConcurrencyUtilHooks.updaterIncremented(receiver, field);
        ControlledSchedule.point();
        return longUpdaterAddPublishing(erasedLong(updater), receiver, field, delta, true);
    }

    /**
     * Weaves {@code AtomicLongFieldUpdater.addAndGet}: the act half of a check-then-act, run as a releasing compare-and-set loop (#1275, #1317).
     *
     * @param updater  the updater the call site invoked
     * @param receiver the object whose field the slot is
     * @param delta    the value to add
     * @return the updated value
     * @since 1.14.4
     */
    public static long addAndGetLongUpdater(AtomicLongFieldUpdater<?> updater, Object receiver, long delta) {
        String field = SpinLocks.longFieldOf(updater);
        AgentConcurrencyUtilHooks.updaterIncremented(receiver, field);
        ControlledSchedule.point();
        return longUpdaterAddPublishing(erasedLong(updater), receiver, field, delta, false);
    }

    /**
     * Weaves {@code AtomicLongFieldUpdater.getAndIncrement}: the act half of a check-then-act, run as a releasing compare-and-set loop (#1275, #1317).
     *
     * @param updater  the updater the call site invoked
     * @param receiver the object whose field the slot is
     * @return the previous value
     * @since 1.14.4
     */
    public static long getAndIncrementLongUpdater(AtomicLongFieldUpdater<?> updater, Object receiver) {
        String field = SpinLocks.longFieldOf(updater);
        AgentConcurrencyUtilHooks.updaterIncremented(receiver, field);
        ControlledSchedule.point();
        return longUpdaterAddPublishing(erasedLong(updater), receiver, field, 1L, true);
    }

    /**
     * Weaves {@code AtomicLongFieldUpdater.incrementAndGet}: the act half of a check-then-act, run as a releasing compare-and-set loop (#1275, #1317).
     *
     * @param updater  the updater the call site invoked
     * @param receiver the object whose field the slot is
     * @return the updated value
     * @since 1.14.4
     */
    public static long incrementAndGetLongUpdater(AtomicLongFieldUpdater<?> updater, Object receiver) {
        String field = SpinLocks.longFieldOf(updater);
        AgentConcurrencyUtilHooks.updaterIncremented(receiver, field);
        ControlledSchedule.point();
        return longUpdaterAddPublishing(erasedLong(updater), receiver, field, 1L, false);
    }

    /**
     * Weaves {@code AtomicLongFieldUpdater.getAndDecrement}: the act half of a check-then-act, run as a releasing compare-and-set loop (#1275, #1317).
     *
     * @param updater  the updater the call site invoked
     * @param receiver the object whose field the slot is
     * @return the previous value
     * @since 1.14.4
     */
    public static long getAndDecrementLongUpdater(AtomicLongFieldUpdater<?> updater, Object receiver) {
        String field = SpinLocks.longFieldOf(updater);
        AgentConcurrencyUtilHooks.updaterIncremented(receiver, field);
        ControlledSchedule.point();
        return longUpdaterAddPublishing(erasedLong(updater), receiver, field, -1L, true);
    }

    /**
     * Weaves {@code AtomicLongFieldUpdater.decrementAndGet}: the act half of a check-then-act, run as a releasing compare-and-set loop (#1275, #1317).
     *
     * @param updater  the updater the call site invoked
     * @param receiver the object whose field the slot is
     * @return the updated value
     * @since 1.14.4
     */
    public static long decrementAndGetLongUpdater(AtomicLongFieldUpdater<?> updater, Object receiver) {
        String field = SpinLocks.longFieldOf(updater);
        AgentConcurrencyUtilHooks.updaterIncremented(receiver, field);
        ControlledSchedule.point();
        return longUpdaterAddPublishing(erasedLong(updater), receiver, field, -1L, false);
    }

    /**
     * Weaves {@code AtomicLongFieldUpdater.getAndUpdate}: run as a releasing compare-and-set loop (#1275, #1317).
     *
     * @param updater  the updater the call site invoked
     * @param receiver the object whose field the slot is
     * @param function the update, applied again after a lost swap as the JDK's own loop does
     * @return the previous value
     * @since 1.14.4
     */
    public static long getAndUpdateLongUpdater(AtomicLongFieldUpdater<?> updater, Object receiver,
                                     LongUnaryOperator function) {
        String field = SpinLocks.longFieldOf(updater);
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, field);
        ControlledSchedule.point();
        return longUpdaterUpdatePublishing(erasedLong(updater), receiver, field, function, true);
    }

    /**
     * Weaves {@code AtomicLongFieldUpdater.updateAndGet}: run as a releasing compare-and-set loop (#1275, #1317).
     *
     * @param updater  the updater the call site invoked
     * @param receiver the object whose field the slot is
     * @param function the update, applied again after a lost swap as the JDK's own loop does
     * @return the updated value
     * @since 1.14.4
     */
    public static long updateAndGetLongUpdater(AtomicLongFieldUpdater<?> updater, Object receiver,
                                     LongUnaryOperator function) {
        String field = SpinLocks.longFieldOf(updater);
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, field);
        ControlledSchedule.point();
        return longUpdaterUpdatePublishing(erasedLong(updater), receiver, field, function, false);
    }

    /**
     * Weaves {@code AtomicLongFieldUpdater.getAndAccumulate}: run as a releasing compare-and-set loop (#1275, #1317).
     *
     * @param updater  the updater the call site invoked
     * @param receiver the object whose field the slot is
     * @param operand  the function's second argument
     * @param function the accumulator, applied to the current value and {@code operand}
     * @return the previous value
     * @since 1.14.4
     */
    public static long getAndAccumulateLongUpdater(AtomicLongFieldUpdater<?> updater, Object receiver,
                                         long operand, LongBinaryOperator function) {
        String field = SpinLocks.longFieldOf(updater);
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, field);
        ControlledSchedule.point();
        return longUpdaterUpdatePublishing(erasedLong(updater), receiver, field,
                c -> function.applyAsLong(c, operand), true);
    }

    /**
     * Weaves {@code AtomicLongFieldUpdater.accumulateAndGet}: run as a releasing compare-and-set loop (#1275, #1317).
     *
     * @param updater  the updater the call site invoked
     * @param receiver the object whose field the slot is
     * @param operand  the function's second argument
     * @param function the accumulator, applied to the current value and {@code operand}
     * @return the updated value
     * @since 1.14.4
     */
    public static long accumulateAndGetLongUpdater(AtomicLongFieldUpdater<?> updater, Object receiver,
                                         long operand, LongBinaryOperator function) {
        String field = SpinLocks.longFieldOf(updater);
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, field);
        ControlledSchedule.point();
        return longUpdaterUpdatePublishing(erasedLong(updater), receiver, field,
                c -> function.applyAsLong(c, operand), false);
    }

    /** {@link #updaterStoring} for a long field (#1317). */
    private static void longUpdaterStoring(@Nullable Object receiver, @Nullable String field, long value) {
        if (receiver != null && field != null) {
            HappensBefore.releaseVolatile(receiver, field, value);
        }
    }

    /** {@link #updaterLoaded} for a long field (#1317). */
    private static void longUpdaterLoaded(@Nullable Object receiver, @Nullable String field, long value) {
        if (receiver != null && field != null) {
            HappensBefore.acquireVolatile(receiver, field, value);
        }
    }

    /**
     * {@link #updaterAddPublishing} for an {@code AtomicLongFieldUpdater} (#1317).
     *
     * @return the previous value when {@code previous}, else the updated one
     */
    private static long longUpdaterAddPublishing(AtomicLongFieldUpdater<Object> target, Object receiver,
                                                 @Nullable String field, long delta, boolean previous) {
        if (receiver == null || field == null) {
            long seen = target.getAndAdd(receiver, delta); // a null receiver throws here, as the JDK call does
            AgentConcurrencyUtilHooks.longFieldCounterAdded(receiver, target, seen, delta);
            return previous ? seen : seen + delta;
        }
        for (;;) {
            long seen = target.get(receiver);
            long next = seen + delta;
            giveUpSlotAtZero(receiver, field, seen, next);
            HappensBefore.releaseVolatile(receiver, field, next);
            HappensBefore.raising(receiver, field, seen, next);
            if (target.compareAndSet(receiver, seen, next)) {
                takeSlotFromZero(receiver, field, seen, next);
                HappensBefore.counted(receiver, field, seen, next);
                counterFieldAdded(field, receiver, target, seen, delta);
                AgentConcurrencyUtilHooks.longFieldCounterAdded(receiver, target, seen, delta);
                return previous ? seen : next;
            }
            HappensBefore.withdrawVolatile(receiver, field);
        }
    }

    /**
     * {@link #updaterUpdatePublishing} for an {@code AtomicLongFieldUpdater} (#1317).
     *
     * @return the previous value when {@code previous}, else the updated one
     */
    private static long longUpdaterUpdatePublishing(AtomicLongFieldUpdater<Object> target, Object receiver,
                                                    @Nullable String field, LongUnaryOperator function,
                                                    boolean previous) {
        if (receiver == null || field == null) {
            // The JDK's own loop, so a work-in-progress drain still sees the update (#2105); a null
            // receiver throws at the first get, as the JDK call does.
            for (;;) {
                long seen = target.get(receiver);
                long next = function.applyAsLong(seen);
                if (target.compareAndSet(receiver, seen, next)) {
                    drainLongFieldSwapped(receiver, target, seen, next);
                    return previous ? seen : next;
                }
            }
        }
        for (;;) {
            long seen = target.get(receiver);
            long next = function.applyAsLong(seen);
            giveUpSlotAtZero(receiver, field, seen, next);
            HappensBefore.releaseVolatile(receiver, field, next);
            HappensBefore.raising(receiver, field, seen, next);
            if (target.compareAndSet(receiver, seen, next)) {
                takeSlotFromZero(receiver, field, seen, next);
                HappensBefore.counted(receiver, field, seen, next);
                drainLongFieldSwapped(receiver, target, seen, next);
                return previous ? seen : next;
            }
            HappensBefore.withdrawVolatile(receiver, field);
        }
    }

    /**
     * {@link #drainFieldSwapped} for a {@code long} field an {@code AtomicLongFieldUpdater} moves
     * (#2105).
     */
    private static void drainLongFieldSwapped(Object receiver, AtomicLongFieldUpdater<?> updater, long previous,
            long next) {
        if (next != previous) {
            AgentConcurrencyUtilHooks.longFieldCounterSwapped(receiver, updater, previous, next);
        }
    }

    @SuppressWarnings("unchecked")
    private static AtomicLongFieldUpdater<Object> erasedLong(AtomicLongFieldUpdater<?> updater) {
        return (AtomicLongFieldUpdater<Object>) updater;
    }

    /** Which update a {@link #handleUpdatePublishing} loop applies. */
    private static final int HANDLE_ADD = 0;
    private static final int HANDLE_OR = 1;
    private static final int HANDLE_AND = 2;
    private static final int HANDLE_XOR = 3;

    /**
     * Weaves an {@code int} {@code VarHandle.getVolatile}: the acquire of the store it read, under
     * the field's own slot, and the check half of a check-then-act (#1275, #1317).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @return the field's value
     * @since 1.14.4
     */
    public static int getVolatileInt(VarHandle handle, Object receiver) {
        AgentConcurrencyUtilHooks.updaterRead(receiver, SpinLocks.fieldOf(handle));
        ControlledSchedule.point();
        int value = (int) handle.withInvokeBehavior().getVolatile(receiver);
        handleLoaded(handle, receiver, value);
        return value;
    }

    /**
     * Weaves an {@code int} {@code VarHandle.getAcquire}, as {@link #getVolatileInt} (#1275, #1317).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @return the field's value
     * @since 1.14.4
     */
    public static int getAcquireInt(VarHandle handle, Object receiver) {
        AgentConcurrencyUtilHooks.updaterRead(receiver, SpinLocks.fieldOf(handle));
        ControlledSchedule.point();
        int value = (int) handle.withInvokeBehavior().getAcquire(receiver);
        handleLoaded(handle, receiver, value);
        return value;
    }

    /**
     * The release half of a store through an {@code int} {@code VarHandle} with volatile or release
     * semantics (#1317): under the field's own name, as a direct volatile write of it, so handle and
     * direct accesses order each other. Nothing when the handle's field cannot be told.
     */
    private static void handleStoring(VarHandle handle, @Nullable Object receiver, int value) {
        String field = receiver == null ? null : SpinLocks.fieldOf(handle);
        if (field != null) {
            HappensBefore.releaseVolatile(receiver, field, value);
        }
    }

    /** The acquire half of an {@code int} {@code VarHandle} read of {@code value}, as {@link #handleStoring}. */
    private static void handleLoaded(VarHandle handle, @Nullable Object receiver, int value) {
        String field = receiver == null ? null : SpinLocks.fieldOf(handle);
        if (field != null) {
            HappensBefore.acquireVolatile(receiver, field, value);
        }
    }

    /**
     * An {@code int} {@code VarHandle} add or bitwise update as a compare-and-set loop that releases
     * the value about to be stored and withdraws a lost attempt, as
     * {@link #addPublishing(AtomicInteger, int)} runs an atomic's (#1317). The value it returns
     * acquires nothing (AtomicCounterClockTest).
     *
     * @return the previous value
     */
    private static int handleUpdatePublishing(VarHandle handle, Object receiver, String field, int op,
                                              int operand) {
        VarHandle exact = handle.withInvokeBehavior();
        for (;;) {
            int seen = (int) exact.getVolatile(receiver);
            int next = switch (op) {
                case HANDLE_OR -> seen | operand;
                case HANDLE_AND -> seen & operand;
                case HANDLE_XOR -> seen ^ operand;
                default -> seen + operand;
            };
            HappensBefore.releaseVolatile(receiver, field, next);
            HappensBefore.raising(receiver, field, seen, next);
            if (exact.compareAndSet(receiver, seen, next)) {
                return seen;
            }
            HappensBefore.withdrawVolatile(receiver, field);
        }
    }

    // ---- AtomicIntegerArray and AtomicLongArray (#1317) ---------------------------------------

    /**
     * Weaves {@code AtomicIntegerArray.get}: the acquire of the store it read (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @return the element's value
     * @since 1.14.4
     */
    public static int getAtomicIntegerArray(AtomicIntegerArray slots, int index) {
        ControlledSchedule.point();
        int value = slots.get(index);
        arrayLoaded(slots, index, value);
        return value;
    }

    /**
     * Weaves {@code AtomicIntegerArray.getAcquire}: the acquire of the store it read (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @return the element's value
     * @since 1.14.4
     */
    public static int getAcquireAtomicIntegerArray(AtomicIntegerArray slots, int index) {
        ControlledSchedule.point();
        int value = slots.getAcquire(index);
        arrayLoaded(slots, index, value);
        return value;
    }

    /**
     * Weaves {@code AtomicIntegerArray.set}: released before the store (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @param value    the value to store
     * @since 1.14.4
     */
    public static void setAtomicIntegerArray(AtomicIntegerArray slots, int index, int value) {
        ControlledSchedule.point();
        arrayStoring(slots, index, value);
        slots.set(index, value);
    }

    /**
     * Weaves {@code AtomicIntegerArray.lazySet}: released before the store (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @param value    the value to store
     * @since 1.14.4
     */
    public static void lazySetAtomicIntegerArray(AtomicIntegerArray slots, int index, int value) {
        ControlledSchedule.point();
        arrayStoring(slots, index, value);
        slots.lazySet(index, value);
    }

    /**
     * Weaves {@code AtomicIntegerArray.setRelease}: released before the store (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @param value    the value to store
     * @since 1.14.4
     */
    public static void setReleaseAtomicIntegerArray(AtomicIntegerArray slots, int index, int value) {
        ControlledSchedule.point();
        arrayStoring(slots, index, value);
        slots.setRelease(index, value);
    }

    /**
     * Weaves {@code AtomicIntegerArray.compareAndSet}: a won swap releases what it stored (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @param expected the value the element must hold
     * @param update   the value to store
     * @return whether the swap happened
     * @since 1.14.4
     */
    public static boolean compareAndSetAtomicIntegerArray(AtomicIntegerArray slots, int index, int expected, int update) {
        ControlledSchedule.point();
        return swapValue(NumberIn.ATOMIC, slots, ReferenceSlots.element(index), expected, update, true, () -> slots.get(index),
                () -> slots.compareAndSet(index, expected, update));
    }

    /**
     * Weaves {@code AtomicIntegerArray.weakCompareAndSetVolatile}: a won swap releases what it stored (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @param expected the value the element must hold
     * @param update   the value to store
     * @return whether the swap happened
     * @since 1.14.4
     */
    public static boolean weakCompareAndSetVolatileAtomicIntegerArray(AtomicIntegerArray slots, int index, int expected, int update) {
        ControlledSchedule.point();
        return swapValue(NumberIn.ATOMIC, slots, ReferenceSlots.element(index), expected, update, true, () -> slots.get(index),
                () -> slots.weakCompareAndSetVolatile(index, expected, update));
    }

    /**
     * Weaves {@code AtomicIntegerArray.weakCompareAndSetRelease}: a won swap releases what it stored (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @param expected the value the element must hold
     * @param update   the value to store
     * @return whether the swap happened
     * @since 1.14.4
     */
    public static boolean weakCompareAndSetReleaseAtomicIntegerArray(AtomicIntegerArray slots, int index, int expected, int update) {
        ControlledSchedule.point();
        return swapValue(NumberIn.ATOMIC, slots, ReferenceSlots.element(index), expected, update, false, () -> slots.get(index),
                () -> slots.weakCompareAndSetRelease(index, expected, update));
    }

    /**
     * Weaves {@code AtomicIntegerArray.compareAndExchange}: the witness acquires, and a won exchange releases what it stored (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @param expected the value the element must hold
     * @param update   the value to store
     * @return the witness value
     * @since 1.14.4
     */
    public static int compareAndExchangeAtomicIntegerArray(AtomicIntegerArray slots, int index, int expected, int update) {
        ControlledSchedule.point();
        return (int) exchangeValue(NumberIn.ATOMIC, slots, ReferenceSlots.element(index), expected, update, true, () -> slots.get(index),
                () -> slots.compareAndExchange(index, expected, update));
    }

    /**
     * Weaves {@code AtomicIntegerArray.compareAndExchangeAcquire}: the witness acquires (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @param expected the value the element must hold
     * @param update   the value to store
     * @return the witness value
     * @since 1.14.4
     */
    public static int compareAndExchangeAcquireAtomicIntegerArray(AtomicIntegerArray slots, int index, int expected, int update) {
        ControlledSchedule.point();
        int witness = slots.compareAndExchangeAcquire(index, expected, update);
        arrayLoaded(slots, index, witness);
        return witness;
    }

    /**
     * Weaves {@code AtomicIntegerArray.compareAndExchangeRelease}: a won exchange releases what it stored (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @param expected the value the element must hold
     * @param update   the value to store
     * @return the witness value
     * @since 1.14.4
     */
    public static int compareAndExchangeReleaseAtomicIntegerArray(AtomicIntegerArray slots, int index, int expected, int update) {
        ControlledSchedule.point();
        return (int) exchangeValue(NumberIn.ATOMIC, slots, ReferenceSlots.element(index), expected, update, false, () -> slots.get(index),
                () -> slots.compareAndExchangeRelease(index, expected, update));
    }

    /**
     * Weaves {@code AtomicIntegerArray.getAndSet}: the store releases and the previous value acquires (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @param value    the value to store
     * @return the previous value
     * @since 1.14.4
     */
    public static int getAndSetAtomicIntegerArray(AtomicIntegerArray slots, int index, int value) {
        ControlledSchedule.point();
        arrayStoring(slots, index, value);
        int previous = slots.getAndSet(index, value);
        arrayLoaded(slots, index, previous);
        return previous;
    }

    /**
     * Weaves {@code AtomicIntegerArray.getAndAdd}: run as a releasing compare-and-set loop (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @param delta    the value to add
     * @return the previous value
     * @since 1.14.4
     */
    public static int getAndAddAtomicIntegerArray(AtomicIntegerArray slots, int index, int delta) {
        ControlledSchedule.point();
        return arrayAddPublishing(slots, index, delta, true);
    }

    /**
     * Weaves {@code AtomicIntegerArray.addAndGet}: run as a releasing compare-and-set loop (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @param delta    the value to add
     * @return the updated value
     * @since 1.14.4
     */
    public static int addAndGetAtomicIntegerArray(AtomicIntegerArray slots, int index, int delta) {
        ControlledSchedule.point();
        return arrayAddPublishing(slots, index, delta, false);
    }

    /**
     * Weaves {@code AtomicIntegerArray.getAndIncrement}: run as a releasing compare-and-set loop (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @return the previous value
     * @since 1.14.4
     */
    public static int getAndIncrementAtomicIntegerArray(AtomicIntegerArray slots, int index) {
        ControlledSchedule.point();
        return arrayAddPublishing(slots, index, 1, true);
    }

    /**
     * Weaves {@code AtomicIntegerArray.incrementAndGet}: run as a releasing compare-and-set loop (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @return the updated value
     * @since 1.14.4
     */
    public static int incrementAndGetAtomicIntegerArray(AtomicIntegerArray slots, int index) {
        ControlledSchedule.point();
        return arrayAddPublishing(slots, index, 1, false);
    }

    /**
     * Weaves {@code AtomicIntegerArray.getAndDecrement}: run as a releasing compare-and-set loop (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @return the previous value
     * @since 1.14.4
     */
    public static int getAndDecrementAtomicIntegerArray(AtomicIntegerArray slots, int index) {
        ControlledSchedule.point();
        return arrayAddPublishing(slots, index, -1, true);
    }

    /**
     * Weaves {@code AtomicIntegerArray.decrementAndGet}: run as a releasing compare-and-set loop (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @return the updated value
     * @since 1.14.4
     */
    public static int decrementAndGetAtomicIntegerArray(AtomicIntegerArray slots, int index) {
        ControlledSchedule.point();
        return arrayAddPublishing(slots, index, -1, false);
    }

    /**
     * Weaves {@code AtomicIntegerArray.getAndUpdate}: run as a releasing compare-and-set loop (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @param function the update, applied again after a lost swap as the JDK's own loop does
     * @return the previous value
     * @since 1.14.4
     */
    public static int getAndUpdateAtomicIntegerArray(AtomicIntegerArray slots, int index, IntUnaryOperator function) {
        ControlledSchedule.point();
        return arrayUpdatePublishing(slots, index, function, true);
    }

    /**
     * Weaves {@code AtomicIntegerArray.updateAndGet}: run as a releasing compare-and-set loop (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @param function the update, applied again after a lost swap as the JDK's own loop does
     * @return the updated value
     * @since 1.14.4
     */
    public static int updateAndGetAtomicIntegerArray(AtomicIntegerArray slots, int index, IntUnaryOperator function) {
        ControlledSchedule.point();
        return arrayUpdatePublishing(slots, index, function, false);
    }

    /**
     * Weaves {@code AtomicIntegerArray.getAndAccumulate}: run as a releasing compare-and-set loop (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @param operand  the function's second argument
     * @param function the accumulator, applied to the current value and {@code operand}
     * @return the previous value
     * @since 1.14.4
     */
    public static int getAndAccumulateAtomicIntegerArray(AtomicIntegerArray slots, int index, int operand, IntBinaryOperator function) {
        ControlledSchedule.point();
        return arrayUpdatePublishing(slots, index, c -> function.applyAsInt(c, operand), true);
    }

    /**
     * Weaves {@code AtomicIntegerArray.accumulateAndGet}: run as a releasing compare-and-set loop (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @param operand  the function's second argument
     * @param function the accumulator, applied to the current value and {@code operand}
     * @return the updated value
     * @since 1.14.4
     */
    public static int accumulateAndGetAtomicIntegerArray(AtomicIntegerArray slots, int index, int operand, IntBinaryOperator function) {
        ControlledSchedule.point();
        return arrayUpdatePublishing(slots, index, c -> function.applyAsInt(c, operand), false);
    }

    /** {@code AtomicIntegerArray}'s arithmetic forms as a releasing compare-and-set loop that withdraws a lost attempt (#1317). */
    private static int arrayAddPublishing(AtomicIntegerArray slots, int index, int delta, boolean previous) {
        for (;;) {
            int seen = slots.get(index);
            int next = seen + delta;
            arrayStoring(slots, index, next);
            if (slots.compareAndSet(index, seen, next)) {
                return previous ? seen : next;
            }
            HappensBefore.withdrawVolatile(slots, ReferenceSlots.element(index));
        }
    }

    /** {@code AtomicIntegerArray}'s update and accumulate forms, as {@link #arrayAddPublishing(AtomicIntegerArray, int, int, boolean)} (#1317). */
    private static int arrayUpdatePublishing(AtomicIntegerArray slots, int index, IntUnaryOperator function, boolean previous) {
        for (;;) {
            int seen = slots.get(index);
            int next = function.applyAsInt(seen);
            arrayStoring(slots, index, next);
            if (slots.compareAndSet(index, seen, next)) {
                return previous ? seen : next;
            }
            HappensBefore.withdrawVolatile(slots, ReferenceSlots.element(index));
        }
    }

    /**
     * Weaves {@code AtomicLongArray.get}: the acquire of the store it read (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @return the element's value
     * @since 1.14.4
     */
    public static long getAtomicLongArray(AtomicLongArray slots, int index) {
        ControlledSchedule.point();
        long value = slots.get(index);
        arrayLoaded(slots, index, value);
        return value;
    }

    /**
     * Weaves {@code AtomicLongArray.getAcquire}: the acquire of the store it read (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @return the element's value
     * @since 1.14.4
     */
    public static long getAcquireAtomicLongArray(AtomicLongArray slots, int index) {
        ControlledSchedule.point();
        long value = slots.getAcquire(index);
        arrayLoaded(slots, index, value);
        return value;
    }

    /**
     * Weaves {@code AtomicLongArray.set}: released before the store (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @param value    the value to store
     * @since 1.14.4
     */
    public static void setAtomicLongArray(AtomicLongArray slots, int index, long value) {
        ControlledSchedule.point();
        arrayStoring(slots, index, value);
        slots.set(index, value);
    }

    /**
     * Weaves {@code AtomicLongArray.lazySet}: released before the store (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @param value    the value to store
     * @since 1.14.4
     */
    public static void lazySetAtomicLongArray(AtomicLongArray slots, int index, long value) {
        ControlledSchedule.point();
        arrayStoring(slots, index, value);
        slots.lazySet(index, value);
    }

    /**
     * Weaves {@code AtomicLongArray.setRelease}: released before the store (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @param value    the value to store
     * @since 1.14.4
     */
    public static void setReleaseAtomicLongArray(AtomicLongArray slots, int index, long value) {
        ControlledSchedule.point();
        arrayStoring(slots, index, value);
        slots.setRelease(index, value);
    }

    /**
     * Weaves {@code AtomicLongArray.compareAndSet}: a won swap releases what it stored (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @param expected the value the element must hold
     * @param update   the value to store
     * @return whether the swap happened
     * @since 1.14.4
     */
    public static boolean compareAndSetAtomicLongArray(AtomicLongArray slots, int index, long expected, long update) {
        ControlledSchedule.point();
        return swapValue(NumberIn.ATOMIC, slots, ReferenceSlots.element(index), expected, update, true, () -> slots.get(index),
                () -> slots.compareAndSet(index, expected, update));
    }

    /**
     * Weaves {@code AtomicLongArray.weakCompareAndSetVolatile}: a won swap releases what it stored (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @param expected the value the element must hold
     * @param update   the value to store
     * @return whether the swap happened
     * @since 1.14.4
     */
    public static boolean weakCompareAndSetVolatileAtomicLongArray(AtomicLongArray slots, int index, long expected, long update) {
        ControlledSchedule.point();
        return swapValue(NumberIn.ATOMIC, slots, ReferenceSlots.element(index), expected, update, true, () -> slots.get(index),
                () -> slots.weakCompareAndSetVolatile(index, expected, update));
    }

    /**
     * Weaves {@code AtomicLongArray.weakCompareAndSetRelease}: a won swap releases what it stored (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @param expected the value the element must hold
     * @param update   the value to store
     * @return whether the swap happened
     * @since 1.14.4
     */
    public static boolean weakCompareAndSetReleaseAtomicLongArray(AtomicLongArray slots, int index, long expected, long update) {
        ControlledSchedule.point();
        return swapValue(NumberIn.ATOMIC, slots, ReferenceSlots.element(index), expected, update, false, () -> slots.get(index),
                () -> slots.weakCompareAndSetRelease(index, expected, update));
    }

    /**
     * Weaves {@code AtomicLongArray.compareAndExchange}: the witness acquires, and a won exchange releases what it stored (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @param expected the value the element must hold
     * @param update   the value to store
     * @return the witness value
     * @since 1.14.4
     */
    public static long compareAndExchangeAtomicLongArray(AtomicLongArray slots, int index, long expected, long update) {
        ControlledSchedule.point();
        return exchangeValue(NumberIn.ATOMIC, slots, ReferenceSlots.element(index), expected, update, true, () -> slots.get(index),
                () -> slots.compareAndExchange(index, expected, update));
    }

    /**
     * Weaves {@code AtomicLongArray.compareAndExchangeAcquire}: the witness acquires (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @param expected the value the element must hold
     * @param update   the value to store
     * @return the witness value
     * @since 1.14.4
     */
    public static long compareAndExchangeAcquireAtomicLongArray(AtomicLongArray slots, int index, long expected, long update) {
        ControlledSchedule.point();
        long witness = slots.compareAndExchangeAcquire(index, expected, update);
        arrayLoaded(slots, index, witness);
        return witness;
    }

    /**
     * Weaves {@code AtomicLongArray.compareAndExchangeRelease}: a won exchange releases what it stored (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @param expected the value the element must hold
     * @param update   the value to store
     * @return the witness value
     * @since 1.14.4
     */
    public static long compareAndExchangeReleaseAtomicLongArray(AtomicLongArray slots, int index, long expected, long update) {
        ControlledSchedule.point();
        return exchangeValue(NumberIn.ATOMIC, slots, ReferenceSlots.element(index), expected, update, false, () -> slots.get(index),
                () -> slots.compareAndExchangeRelease(index, expected, update));
    }

    /**
     * Weaves {@code AtomicLongArray.getAndSet}: the store releases and the previous value acquires (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @param value    the value to store
     * @return the previous value
     * @since 1.14.4
     */
    public static long getAndSetAtomicLongArray(AtomicLongArray slots, int index, long value) {
        ControlledSchedule.point();
        arrayStoring(slots, index, value);
        long previous = slots.getAndSet(index, value);
        arrayLoaded(slots, index, previous);
        return previous;
    }

    /**
     * Weaves {@code AtomicLongArray.getAndAdd}: run as a releasing compare-and-set loop (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @param delta    the value to add
     * @return the previous value
     * @since 1.14.4
     */
    public static long getAndAddAtomicLongArray(AtomicLongArray slots, int index, long delta) {
        ControlledSchedule.point();
        return arrayAddPublishing(slots, index, delta, true);
    }

    /**
     * Weaves {@code AtomicLongArray.addAndGet}: run as a releasing compare-and-set loop (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @param delta    the value to add
     * @return the updated value
     * @since 1.14.4
     */
    public static long addAndGetAtomicLongArray(AtomicLongArray slots, int index, long delta) {
        ControlledSchedule.point();
        return arrayAddPublishing(slots, index, delta, false);
    }

    /**
     * Weaves {@code AtomicLongArray.getAndIncrement}: run as a releasing compare-and-set loop (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @return the previous value
     * @since 1.14.4
     */
    public static long getAndIncrementAtomicLongArray(AtomicLongArray slots, int index) {
        ControlledSchedule.point();
        return arrayAddPublishing(slots, index, 1L, true);
    }

    /**
     * Weaves {@code AtomicLongArray.incrementAndGet}: run as a releasing compare-and-set loop (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @return the updated value
     * @since 1.14.4
     */
    public static long incrementAndGetAtomicLongArray(AtomicLongArray slots, int index) {
        ControlledSchedule.point();
        return arrayAddPublishing(slots, index, 1L, false);
    }

    /**
     * Weaves {@code AtomicLongArray.getAndDecrement}: run as a releasing compare-and-set loop (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @return the previous value
     * @since 1.14.4
     */
    public static long getAndDecrementAtomicLongArray(AtomicLongArray slots, int index) {
        ControlledSchedule.point();
        return arrayAddPublishing(slots, index, -1L, true);
    }

    /**
     * Weaves {@code AtomicLongArray.decrementAndGet}: run as a releasing compare-and-set loop (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @return the updated value
     * @since 1.14.4
     */
    public static long decrementAndGetAtomicLongArray(AtomicLongArray slots, int index) {
        ControlledSchedule.point();
        return arrayAddPublishing(slots, index, -1L, false);
    }

    /**
     * Weaves {@code AtomicLongArray.getAndUpdate}: run as a releasing compare-and-set loop (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @param function the update, applied again after a lost swap as the JDK's own loop does
     * @return the previous value
     * @since 1.14.4
     */
    public static long getAndUpdateAtomicLongArray(AtomicLongArray slots, int index, LongUnaryOperator function) {
        ControlledSchedule.point();
        return arrayUpdatePublishing(slots, index, function, true);
    }

    /**
     * Weaves {@code AtomicLongArray.updateAndGet}: run as a releasing compare-and-set loop (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @param function the update, applied again after a lost swap as the JDK's own loop does
     * @return the updated value
     * @since 1.14.4
     */
    public static long updateAndGetAtomicLongArray(AtomicLongArray slots, int index, LongUnaryOperator function) {
        ControlledSchedule.point();
        return arrayUpdatePublishing(slots, index, function, false);
    }

    /**
     * Weaves {@code AtomicLongArray.getAndAccumulate}: run as a releasing compare-and-set loop (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @param operand  the function's second argument
     * @param function the accumulator, applied to the current value and {@code operand}
     * @return the previous value
     * @since 1.14.4
     */
    public static long getAndAccumulateAtomicLongArray(AtomicLongArray slots, int index, long operand, LongBinaryOperator function) {
        ControlledSchedule.point();
        return arrayUpdatePublishing(slots, index, c -> function.applyAsLong(c, operand), true);
    }

    /**
     * Weaves {@code AtomicLongArray.accumulateAndGet}: run as a releasing compare-and-set loop (#1317).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @param operand  the function's second argument
     * @param function the accumulator, applied to the current value and {@code operand}
     * @return the updated value
     * @since 1.14.4
     */
    public static long accumulateAndGetAtomicLongArray(AtomicLongArray slots, int index, long operand, LongBinaryOperator function) {
        ControlledSchedule.point();
        return arrayUpdatePublishing(slots, index, c -> function.applyAsLong(c, operand), false);
    }

    /** {@code AtomicLongArray}'s arithmetic forms as a releasing compare-and-set loop that withdraws a lost attempt (#1317). */
    private static long arrayAddPublishing(AtomicLongArray slots, int index, long delta, boolean previous) {
        for (;;) {
            long seen = slots.get(index);
            long next = seen + delta;
            arrayStoring(slots, index, next);
            if (slots.compareAndSet(index, seen, next)) {
                return previous ? seen : next;
            }
            HappensBefore.withdrawVolatile(slots, ReferenceSlots.element(index));
        }
    }

    /** {@code AtomicLongArray}'s update and accumulate forms, as {@link #arrayAddPublishing(AtomicLongArray, int, long, boolean)} (#1317). */
    private static long arrayUpdatePublishing(AtomicLongArray slots, int index, LongUnaryOperator function, boolean previous) {
        for (;;) {
            long seen = slots.get(index);
            long next = function.applyAsLong(seen);
            arrayStoring(slots, index, next);
            if (slots.compareAndSet(index, seen, next)) {
                return previous ? seen : next;
            }
            HappensBefore.withdrawVolatile(slots, ReferenceSlots.element(index));
        }
    }

    /**
     * The release half of a store into an atomic array element (#1317): each element is its own
     * slot, named by its index as a reference array's elements are, so a store to one element
     * publishes nothing to a read of another.
     */
    private static void arrayStoring(Object slots, int index, long value) {
        HappensBefore.releaseVolatile(slots, ReferenceSlots.element(index), value);
    }

    /** The acquire half of a read of an atomic array element, as {@link #arrayStoring} (#1317). */
    private static void arrayLoaded(Object slots, int index, long value) {
        HappensBefore.acquireVolatile(slots, ReferenceSlots.element(index), value);
    }

    // ---- long instance-field VarHandles (#1275, #1317) ----------------------------------------

    /**
     * Weaves a {@code long} {@code VarHandle.getVolatile}: the acquire of the store it read, and the check half of a check-then-act (#1275, #1317).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @return the field's value
     * @since 1.14.4
     */
    public static long getVolatileLong(VarHandle handle, Object receiver) {
        AgentConcurrencyUtilHooks.updaterRead(receiver, ReferenceSlots.fieldOf(handle));
        ControlledSchedule.point();
        long value = (long) handle.withInvokeBehavior().getVolatile(receiver);
        longHandleLoaded(handle, receiver, value);
        return value;
    }

    /**
     * Weaves a {@code long} {@code VarHandle.getAcquire}: the acquire of the store it read, and the check half of a check-then-act (#1275, #1317).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @return the field's value
     * @since 1.14.4
     */
    public static long getAcquireLong(VarHandle handle, Object receiver) {
        AgentConcurrencyUtilHooks.updaterRead(receiver, ReferenceSlots.fieldOf(handle));
        ControlledSchedule.point();
        long value = (long) handle.withInvokeBehavior().getAcquire(receiver);
        longHandleLoaded(handle, receiver, value);
        return value;
    }

    /**
     * Weaves a {@code long} {@code VarHandle.set}: a store without release semantics, which publishes nothing (#1275, #1317).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @param value    the value to store
     * @since 1.14.4
     */
    public static void setLong(VarHandle handle, Object receiver, long value) {
        AgentConcurrencyUtilHooks.updaterStored(receiver, ReferenceSlots.fieldOf(handle));
        ControlledSchedule.point();
        handle.withInvokeBehavior().set(receiver, value);
    }

    /**
     * Weaves a {@code long} {@code VarHandle.setVolatile}: released before the store (#1275, #1317).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @param value    the value to store
     * @since 1.14.4
     */
    public static void setVolatileLong(VarHandle handle, Object receiver, long value) {
        AgentConcurrencyUtilHooks.updaterStored(receiver, ReferenceSlots.fieldOf(handle));
        ControlledSchedule.point();
        longHandleStoring(handle, receiver, value);
        handle.withInvokeBehavior().setVolatile(receiver, value);
    }

    /**
     * Weaves a {@code long} {@code VarHandle.setRelease}: released before the store (#1275, #1317).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @param value    the value to store
     * @since 1.14.4
     */
    public static void setReleaseLong(VarHandle handle, Object receiver, long value) {
        AgentConcurrencyUtilHooks.updaterStored(receiver, ReferenceSlots.fieldOf(handle));
        ControlledSchedule.point();
        longHandleStoring(handle, receiver, value);
        handle.withInvokeBehavior().setRelease(receiver, value);
    }

    /**
     * Weaves a {@code long} {@code VarHandle.setOpaque}: a store without release semantics, which publishes nothing (#1275, #1317).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @param value    the value to store
     * @since 1.14.4
     */
    public static void setOpaqueLong(VarHandle handle, Object receiver, long value) {
        AgentConcurrencyUtilHooks.updaterStored(receiver, ReferenceSlots.fieldOf(handle));
        ControlledSchedule.point();
        handle.withInvokeBehavior().setOpaque(receiver, value);
    }

    /**
     * Weaves a {@code long} {@code VarHandle.compareAndSet}: a won swap releases what it stored (#1275, #1317).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @param expected the value the field must hold
     * @param update   the value to store
     * @return whether the swap happened
     * @since 1.14.4
     */
    public static boolean compareAndSetLong(VarHandle handle, Object receiver, long expected, long update) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, ReferenceSlots.fieldOf(handle));
        ControlledSchedule.point();
        return swapValue(NumberIn.HANDLED_FIELD, receiver, ReferenceSlots.fieldOf(handle), expected, update, true, longSlot(handle, receiver),
                () -> handle.withInvokeBehavior().compareAndSet(receiver, expected, update));
    }

    /**
     * Weaves a {@code long} {@code VarHandle.weakCompareAndSet}: a won swap releases what it stored (#1275, #1317).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @param expected the value the field must hold
     * @param update   the value to store
     * @return whether the swap happened
     * @since 1.14.4
     */
    public static boolean weakCompareAndSetLong(VarHandle handle, Object receiver, long expected, long update) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, ReferenceSlots.fieldOf(handle));
        ControlledSchedule.point();
        return swapValue(NumberIn.HANDLED_FIELD, receiver, ReferenceSlots.fieldOf(handle), expected, update, true, longSlot(handle, receiver),
                () -> handle.withInvokeBehavior().weakCompareAndSet(receiver, expected, update));
    }

    /**
     * Weaves a {@code long} {@code VarHandle.weakCompareAndSetRelease}: a won swap releases what it stored (#1275, #1317).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @param expected the value the field must hold
     * @param update   the value to store
     * @return whether the swap happened
     * @since 1.14.4
     */
    public static boolean weakCompareAndSetReleaseLong(VarHandle handle, Object receiver, long expected, long update) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, ReferenceSlots.fieldOf(handle));
        ControlledSchedule.point();
        return swapValue(NumberIn.HANDLED_FIELD, receiver, ReferenceSlots.fieldOf(handle), expected, update, false, longSlot(handle, receiver),
                () -> handle.withInvokeBehavior().weakCompareAndSetRelease(receiver, expected, update));
    }

    /**
     * Weaves a {@code long} {@code VarHandle.weakCompareAndSetPlain}: a swap without release semantics, which publishes nothing (#1275, #1317).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @param expected the value the field must hold
     * @param update   the value to store
     * @return whether the swap happened
     * @since 1.14.4
     */
    public static boolean weakCompareAndSetPlainLong(VarHandle handle, Object receiver, long expected, long update) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, ReferenceSlots.fieldOf(handle));
        ControlledSchedule.point();
        return handle.withInvokeBehavior().weakCompareAndSetPlain(receiver, expected, update);
    }

    /**
     * Weaves a {@code long} {@code VarHandle.weakCompareAndSetAcquire}: a swap without release semantics, which publishes nothing (#1275, #1317).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @param expected the value the field must hold
     * @param update   the value to store
     * @return whether the swap happened
     * @since 1.14.4
     */
    public static boolean weakCompareAndSetAcquireLong(VarHandle handle, Object receiver, long expected, long update) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, ReferenceSlots.fieldOf(handle));
        ControlledSchedule.point();
        boolean won = handle.withInvokeBehavior().weakCompareAndSetAcquire(receiver, expected, update);
        if (won) {
            longHandleLoaded(handle, receiver, expected);
        }
        return won;
    }

    /**
     * Weaves a {@code long} {@code VarHandle.compareAndExchange}: the witness acquires, and a won exchange releases what it stored (#1275, #1317).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @param expected the value the field must hold
     * @param update   the value to store
     * @return the witness value
     * @since 1.14.4
     */
    public static long compareAndExchangeLong(VarHandle handle, Object receiver, long expected, long update) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, ReferenceSlots.fieldOf(handle));
        ControlledSchedule.point();
        if (handle.varType().isAssignableFrom(Long.class)) {
            return asLong(exchangeBoxed(handle, receiver, ReferenceSlots.fieldOf(handle), expected, update, "compareAndExchange"));
        }
        return exchangeValue(NumberIn.HANDLED_FIELD, receiver, ReferenceSlots.fieldOf(handle), expected, update, true, longSlot(handle, receiver),
                () -> (long) handle.withInvokeBehavior().compareAndExchange(receiver, expected, update));
    }

    /**
     * Weaves a {@code long} {@code VarHandle.compareAndExchangeAcquire}: the witness acquires (#1275, #1317).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @param expected the value the field must hold
     * @param update   the value to store
     * @return the witness value
     * @since 1.14.4
     */
    public static long compareAndExchangeAcquireLong(VarHandle handle, Object receiver, long expected, long update) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, ReferenceSlots.fieldOf(handle));
        ControlledSchedule.point();
        long witness = (long) handle.withInvokeBehavior().compareAndExchangeAcquire(receiver, expected, update);
        longHandleLoaded(handle, receiver, witness);
        return witness;
    }

    /**
     * Weaves a {@code long} {@code VarHandle.compareAndExchangeRelease}: a won exchange releases what it stored (#1275, #1317).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @param expected the value the field must hold
     * @param update   the value to store
     * @return the witness value
     * @since 1.14.4
     */
    public static long compareAndExchangeReleaseLong(VarHandle handle, Object receiver, long expected, long update) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, ReferenceSlots.fieldOf(handle));
        ControlledSchedule.point();
        if (handle.varType().isAssignableFrom(Long.class)) {
            return asLong(exchangeBoxed(handle, receiver, ReferenceSlots.fieldOf(handle), expected, update, "compareAndExchangeRelease"));
        }
        return exchangeValue(NumberIn.HANDLED_FIELD, receiver, ReferenceSlots.fieldOf(handle), expected, update, false, longSlot(handle, receiver),
                () -> (long) handle.withInvokeBehavior().compareAndExchangeRelease(receiver, expected, update));
    }

    /**
     * Weaves a {@code long} {@code VarHandle.getAndSet}: the store releases and the previous value acquires (#1275, #1317).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @param value    the value to store
     * @return the previous value
     * @since 1.14.4
     */
    public static long getAndSetLong(VarHandle handle, Object receiver, long value) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, ReferenceSlots.fieldOf(handle));
        ControlledSchedule.point();
        longHandleStoring(handle, receiver, value);
        long previous = (long) handle.withInvokeBehavior().getAndSet(receiver, value);
        longHandleLoaded(handle, receiver, previous);
        return previous;
    }

    /**
     * Weaves a {@code long} {@code VarHandle.getAndSetAcquire}: the previous value acquires (#1275, #1317).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @param value    the value to store
     * @return the previous value
     * @since 1.14.4
     */
    public static long getAndSetAcquireLong(VarHandle handle, Object receiver, long value) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, ReferenceSlots.fieldOf(handle));
        ControlledSchedule.point();
        long previous = (long) handle.withInvokeBehavior().getAndSetAcquire(receiver, value);
        longHandleLoaded(handle, receiver, previous);
        return previous;
    }

    /**
     * Weaves a {@code long} {@code VarHandle.getAndSetRelease}: the store releases (#1275, #1317).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @param value    the value to store
     * @return the previous value
     * @since 1.14.4
     */
    public static long getAndSetReleaseLong(VarHandle handle, Object receiver, long value) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, ReferenceSlots.fieldOf(handle));
        ControlledSchedule.point();
        longHandleStoring(handle, receiver, value);
        return (long) handle.withInvokeBehavior().getAndSetRelease(receiver, value);
    }

    /**
     * Weaves a {@code long} {@code VarHandle.getAndAdd}: run as a releasing compare-and-set loop (#1275, #1317).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @param delta    the value to add
     * @return the previous value
     * @since 1.14.4
     */
    public static long getAndAddLong(VarHandle handle, Object receiver, long delta) {
        AgentConcurrencyUtilHooks.updaterIncremented(receiver, ReferenceSlots.fieldOf(handle));
        ControlledSchedule.point();
        String field = handle.varType() == long.class && receiver != null ? ReferenceSlots.fieldOf(handle) : null;
        return field == null
                ? (long) handle.withInvokeBehavior().getAndAdd(receiver, delta)
                : longHandleUpdatePublishing(handle, receiver, field, HANDLE_ADD, delta);
    }

    /**
     * Weaves a {@code long} {@code VarHandle.getAndAddRelease}: run as a releasing compare-and-set loop (#1275, #1317).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @param delta    the value to add
     * @return the previous value
     * @since 1.14.4
     */
    public static long getAndAddReleaseLong(VarHandle handle, Object receiver, long delta) {
        AgentConcurrencyUtilHooks.updaterIncremented(receiver, ReferenceSlots.fieldOf(handle));
        ControlledSchedule.point();
        String field = handle.varType() == long.class && receiver != null ? ReferenceSlots.fieldOf(handle) : null;
        return field == null
                ? (long) handle.withInvokeBehavior().getAndAddRelease(receiver, delta)
                : longHandleUpdatePublishing(handle, receiver, field, HANDLE_ADD, delta);
    }

    /**
     * Weaves a {@code long} {@code VarHandle.getAndAddAcquire}: an update without release semantics, which publishes nothing (#1275, #1317).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @param delta    the value to add
     * @return the previous value
     * @since 1.14.4
     */
    public static long getAndAddAcquireLong(VarHandle handle, Object receiver, long delta) {
        AgentConcurrencyUtilHooks.updaterIncremented(receiver, ReferenceSlots.fieldOf(handle));
        ControlledSchedule.point();
        return (long) handle.withInvokeBehavior().getAndAddAcquire(receiver, delta);
    }

    /**
     * Weaves a {@code long} {@code VarHandle.getAndBitwiseOr}: run as a releasing compare-and-set loop (#1275, #1317).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @param mask     the bits combined with the field's value
     * @return the previous value
     * @since 1.14.4
     */
    public static long getAndBitwiseOrLong(VarHandle handle, Object receiver, long mask) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, ReferenceSlots.fieldOf(handle));
        ControlledSchedule.point();
        String field = handle.varType() == long.class && receiver != null ? ReferenceSlots.fieldOf(handle) : null;
        return field == null
                ? (long) handle.withInvokeBehavior().getAndBitwiseOr(receiver, mask)
                : longHandleUpdatePublishing(handle, receiver, field, HANDLE_OR, mask);
    }

    /**
     * Weaves a {@code long} {@code VarHandle.getAndBitwiseOrRelease}: run as a releasing compare-and-set loop (#1275, #1317).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @param mask     the bits combined with the field's value
     * @return the previous value
     * @since 1.14.4
     */
    public static long getAndBitwiseOrReleaseLong(VarHandle handle, Object receiver, long mask) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, ReferenceSlots.fieldOf(handle));
        ControlledSchedule.point();
        String field = handle.varType() == long.class && receiver != null ? ReferenceSlots.fieldOf(handle) : null;
        return field == null
                ? (long) handle.withInvokeBehavior().getAndBitwiseOrRelease(receiver, mask)
                : longHandleUpdatePublishing(handle, receiver, field, HANDLE_OR, mask);
    }

    /**
     * Weaves a {@code long} {@code VarHandle.getAndBitwiseOrAcquire}: an update without release semantics, which publishes nothing (#1275, #1317).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @param mask     the bits combined with the field's value
     * @return the previous value
     * @since 1.14.4
     */
    public static long getAndBitwiseOrAcquireLong(VarHandle handle, Object receiver, long mask) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, ReferenceSlots.fieldOf(handle));
        ControlledSchedule.point();
        return (long) handle.withInvokeBehavior().getAndBitwiseOrAcquire(receiver, mask);
    }

    /**
     * Weaves a {@code long} {@code VarHandle.getAndBitwiseAnd}: run as a releasing compare-and-set loop (#1275, #1317).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @param mask     the bits combined with the field's value
     * @return the previous value
     * @since 1.14.4
     */
    public static long getAndBitwiseAndLong(VarHandle handle, Object receiver, long mask) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, ReferenceSlots.fieldOf(handle));
        ControlledSchedule.point();
        String field = handle.varType() == long.class && receiver != null ? ReferenceSlots.fieldOf(handle) : null;
        return field == null
                ? (long) handle.withInvokeBehavior().getAndBitwiseAnd(receiver, mask)
                : longHandleUpdatePublishing(handle, receiver, field, HANDLE_AND, mask);
    }

    /**
     * Weaves a {@code long} {@code VarHandle.getAndBitwiseAndRelease}: run as a releasing compare-and-set loop (#1275, #1317).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @param mask     the bits combined with the field's value
     * @return the previous value
     * @since 1.14.4
     */
    public static long getAndBitwiseAndReleaseLong(VarHandle handle, Object receiver, long mask) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, ReferenceSlots.fieldOf(handle));
        ControlledSchedule.point();
        String field = handle.varType() == long.class && receiver != null ? ReferenceSlots.fieldOf(handle) : null;
        return field == null
                ? (long) handle.withInvokeBehavior().getAndBitwiseAndRelease(receiver, mask)
                : longHandleUpdatePublishing(handle, receiver, field, HANDLE_AND, mask);
    }

    /**
     * Weaves a {@code long} {@code VarHandle.getAndBitwiseAndAcquire}: an update without release semantics, which publishes nothing (#1275, #1317).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @param mask     the bits combined with the field's value
     * @return the previous value
     * @since 1.14.4
     */
    public static long getAndBitwiseAndAcquireLong(VarHandle handle, Object receiver, long mask) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, ReferenceSlots.fieldOf(handle));
        ControlledSchedule.point();
        return (long) handle.withInvokeBehavior().getAndBitwiseAndAcquire(receiver, mask);
    }

    /**
     * Weaves a {@code long} {@code VarHandle.getAndBitwiseXor}: run as a releasing compare-and-set loop (#1275, #1317).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @param mask     the bits combined with the field's value
     * @return the previous value
     * @since 1.14.4
     */
    public static long getAndBitwiseXorLong(VarHandle handle, Object receiver, long mask) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, ReferenceSlots.fieldOf(handle));
        ControlledSchedule.point();
        String field = handle.varType() == long.class && receiver != null ? ReferenceSlots.fieldOf(handle) : null;
        return field == null
                ? (long) handle.withInvokeBehavior().getAndBitwiseXor(receiver, mask)
                : longHandleUpdatePublishing(handle, receiver, field, HANDLE_XOR, mask);
    }

    /**
     * Weaves a {@code long} {@code VarHandle.getAndBitwiseXorRelease}: run as a releasing compare-and-set loop (#1275, #1317).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @param mask     the bits combined with the field's value
     * @return the previous value
     * @since 1.14.4
     */
    public static long getAndBitwiseXorReleaseLong(VarHandle handle, Object receiver, long mask) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, ReferenceSlots.fieldOf(handle));
        ControlledSchedule.point();
        String field = handle.varType() == long.class && receiver != null ? ReferenceSlots.fieldOf(handle) : null;
        return field == null
                ? (long) handle.withInvokeBehavior().getAndBitwiseXorRelease(receiver, mask)
                : longHandleUpdatePublishing(handle, receiver, field, HANDLE_XOR, mask);
    }

    /**
     * Weaves a {@code long} {@code VarHandle.getAndBitwiseXorAcquire}: an update without release semantics, which publishes nothing (#1275, #1317).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @param mask     the bits combined with the field's value
     * @return the previous value
     * @since 1.14.4
     */
    public static long getAndBitwiseXorAcquireLong(VarHandle handle, Object receiver, long mask) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, ReferenceSlots.fieldOf(handle));
        ControlledSchedule.point();
        return (long) handle.withInvokeBehavior().getAndBitwiseXorAcquire(receiver, mask);
    }

    /** {@link #handleStoring} for a {@code long} field, resolved by {@code ReferenceSlots} (#1317). */
    private static void longHandleStoring(VarHandle handle, @Nullable Object receiver, long value) {
        String field = receiver == null ? null : ReferenceSlots.fieldOf(handle);
        if (field != null) {
            HappensBefore.releaseVolatile(receiver, field, value);
        }
    }

    /** {@link #handleLoaded} for a {@code long} field (#1317). */
    private static void longHandleLoaded(VarHandle handle, @Nullable Object receiver, long value) {
        String field = receiver == null ? null : ReferenceSlots.fieldOf(handle);
        if (field != null) {
            HappensBefore.acquireVolatile(receiver, field, value);
        }
    }

    /**
     * {@link #handleUpdatePublishing} for a {@code long} field (#1317).
     *
     * @return the previous value
     */
    private static long longHandleUpdatePublishing(VarHandle handle, Object receiver, String field, int op,
                                                   long operand) {
        VarHandle exact = handle.withInvokeBehavior();
        for (;;) {
            long seen = (long) exact.getVolatile(receiver);
            long next = switch (op) {
                case HANDLE_OR -> seen | operand;
                case HANDLE_AND -> seen & operand;
                case HANDLE_XOR -> seen ^ operand;
                default -> seen + operand;
            };
            HappensBefore.releaseVolatile(receiver, field, next);
            HappensBefore.raising(receiver, field, seen, next);
            if (exact.compareAndSet(receiver, seen, next)) {
                return seen;
            }
            HappensBefore.withdrawVolatile(receiver, field);
        }
    }

    /**
     * The release half of a store through an {@code AtomicIntegerFieldUpdater} (#1317): published
     * under the field's own name, as a direct volatile write of it is, so an updater store and a
     * direct read of the field, or the other way round, order each other. Nothing when the updater's
     * field could not be resolved.
     */
    private static void updaterStoring(@Nullable Object receiver, @Nullable String field, int value) {
        if (receiver != null && field != null) {
            HappensBefore.releaseVolatile(receiver, field, value);
        }
    }

    /** The acquire half of an updater read of {@code value}, as {@link #updaterStoring} (#1317). */
    private static void updaterLoaded(@Nullable Object receiver, @Nullable String field, int value) {
        if (receiver != null && field != null) {
            HappensBefore.acquireVolatile(receiver, field, value);
        }
    }

    /**
     * An updater's arithmetic form as {@link #addPublishing(AtomicInteger, int)} runs an atomic's
     * (#1317): the value about to be stored is released before the swap, a lost attempt withdraws
     * its release, and the value read acquires nothing (AtomicCounterClockTest) unless it brings a
     * countdown to zero ({@link HappensBefore#counted}). With the field unresolved it is the JDK's own call.
     *
     * @return the previous value when {@code previous}, else the updated one
     */
    private static int updaterAddPublishing(AtomicIntegerFieldUpdater<Object> target, Object receiver,
                                            @Nullable String field, int delta, boolean previous) {
        if (receiver == null || field == null) {
            int seen = target.getAndAdd(receiver, delta); // a null receiver throws here, as the JDK call does
            HappensBefore.raising(receiver, null, seen, seen + delta); // forgets the thread's last count (#2266)
            AgentConcurrencyUtilHooks.fieldCounterAdded(receiver, target, seen, delta);
            return previous ? seen : seen + delta;
        }
        for (;;) {
            int seen = target.get(receiver);
            int next = seen + delta;
            giveUpSlotAtZero(receiver, field, seen, next);
            HappensBefore.releaseVolatile(receiver, field, next);
            HappensBefore.raising(receiver, field, seen, next);
            if (target.compareAndSet(receiver, seen, next)) {
                takeSlotFromZero(receiver, field, seen, next);
                HappensBefore.counted(receiver, field, seen, next);
                counterFieldAdded(field, receiver, target, seen, delta);
                AgentConcurrencyUtilHooks.fieldCounterAdded(receiver, target, seen, delta);
                return previous ? seen : next;
            }
            HappensBefore.withdrawVolatile(receiver, field);
        }
    }

    /**
     * {@link #updaterAddPublishing} for the update and accumulate forms. The function is applied
     * again after a lost swap, as the JDK's own loop may apply it.
     *
     * @return the previous value when {@code previous}, else the updated one
     */
    private static int updaterUpdatePublishing(AtomicIntegerFieldUpdater<Object> target, Object receiver,
                                               @Nullable String field, IntUnaryOperator function,
                                               boolean previous) {
        if (receiver == null || field == null) {
            // The JDK's own loop, so a work-in-progress drain still sees the update (#2105); a null
            // receiver throws at the first get, as the JDK call does.
            for (;;) {
                int seen = target.get(receiver);
                int next = function.applyAsInt(seen);
                if (target.compareAndSet(receiver, seen, next)) {
                    drainFieldSwapped(receiver, target, seen, next);
                    return previous ? seen : next;
                }
            }
        }
        for (;;) {
            int seen = target.get(receiver);
            int next = function.applyAsInt(seen);
            giveUpSlotAtZero(receiver, field, seen, next);
            HappensBefore.releaseVolatile(receiver, field, next);
            HappensBefore.raising(receiver, field, seen, next);
            if (target.compareAndSet(receiver, seen, next)) {
                takeSlotFromZero(receiver, field, seen, next);
                HappensBefore.counted(receiver, field, seen, next);
                drainFieldSwapped(receiver, target, seen, next);
                return previous ? seen : next;
            }
            HappensBefore.withdrawVolatile(receiver, field);
        }
    }

    @SuppressWarnings("unchecked")
    private static AtomicIntegerFieldUpdater<Object> erased(AtomicIntegerFieldUpdater<?> updater) {
        return (AtomicIntegerFieldUpdater<Object>) updater;
    }

    /**
     * {@link #drainSwapped} for an {@code int} field an {@code AtomicIntegerFieldUpdater} moves
     * (#2105): on a field that already gates a work-in-progress drain, a landed swap or update
     * counts as the add it made.
     */
    private static void drainFieldSwapped(Object receiver, AtomicIntegerFieldUpdater<?> updater, int previous,
            int next) {
        if (next != previous) {
            AgentConcurrencyUtilHooks.fieldCounterSwapped(receiver, updater, previous, next);
        }
    }

    /**
     * Weaves {@code AtomicBoolean.compareAndSet(expected, update)}, where the atomic is the lock.
     *
     * <p>{@code busy.compareAndSet(false, true)} guards what follows exactly as a monitor would, and
     * the lock is the atomic object itself rather than a field of the receiver (#558). A won swap to
     * {@code true} declares it held, a won swap to {@code false} releases it, and the hold is
     * re-confirmed with {@code get()} whenever the lockset is read, so a one-shot
     * {@code started.compareAndSet(false, true)} that is never reset only ever reads as held by the
     * one thread that won it, which cannot make two threads look excluded.
     *
     * @param flag     the atomic the call site invoked
     * @param expected the value it must hold
     * @param update   the value to store
     * @return whether the swap happened
     * @since 1.12.1
     */
    public static boolean compareAndSetAtomicBoolean(AtomicBoolean flag, boolean expected,
                                                     boolean update) {
        ControlledSchedule.point();
        if (!expected && update) {
            SpinLocks.aboutToAcquire(flag);
        }
        boolean won = swapValue(NumberIn.ATOMIC, flag, SLOT_VALUE, expected ? 1 : 0, update ? 1 : 0,
                !takesSpinLock(expected ? 1 : 0, update ? 1 : 0), () -> flag.get() ? 1 : 0,
                () -> flag.compareAndSet(expected, update));
        if (won && expected != update) {
            if (update) {
                SpinLocks.acquire(flag);
            } else {
                SpinLocks.release(flag);
            }
        }
        return won;
    }

    /**
     * Weaves {@code AtomicBoolean.getAndSet(value)}: {@code !busy.getAndSet(true)} is a won
     * acquire, and storing {@code false} is a release.
     *
     * @param flag the atomic
     * @param value the value to store
     * @return the previous value
     * @since 1.12.1
     */
    public static boolean getAndSetAtomicBoolean(AtomicBoolean flag, boolean value) {
        ControlledSchedule.point();
        if (!value) {
            SpinLocks.release(flag);
        } else {
            SpinLocks.aboutToAcquire(flag);
        }
        primitiveSlotStoring(flag, value ? 1 : 0);
        boolean previous = flag.getAndSet(value);
        HappensBefore.acquireVolatile(flag, SLOT_VALUE, previous ? 1 : 0);
        if (value && !previous) {
            SpinLocks.acquire(flag);
        }
        return previous;
    }

    /**
     * Weaves {@code AtomicBoolean.get}, a volatile read: the reading thread receives what the store
     * of the value it returned published (#1315), as {@link #getAtomicReference} does for a
     * reference. The acquire half of {@link #primitiveSlotStoring}.
     *
     * @param flag the atomic the call site invoked
     * @return what the atomic held
     * @since 1.14.3
     */
    public static boolean getAtomicBoolean(AtomicBoolean flag) {
        ControlledSchedule.point();
        boolean value = flag.get();
        HappensBefore.acquireVolatile(flag, SLOT_VALUE, value ? 1 : 0);
        return value;
    }

    /**
     * Weaves {@code AtomicBoolean.getAcquire}, an acquiring read: it takes what the store of the
     * value it returned published, as {@link #getAtomicBoolean} does (#1317).
     *
     * @param flag the flag the call site read
     * @return the flag's value
     * @since 1.14.4
     */
    public static boolean getAcquireAtomicBoolean(AtomicBoolean flag) {
        ControlledSchedule.point();
        boolean value = flag.getAcquire();
        HappensBefore.acquireVolatile(flag, SLOT_VALUE, value ? 1 : 0);
        return value;
    }

    /**
     * The release half of a store into an {@code AtomicBoolean}, {@code AtomicInteger} or
     * {@code AtomicLong}, which has volatile-write semantics: everything this thread did so far is
     * published to a {@code get} of the same atomic that returns {@code value} (#1315), the model
     * {@link #slotStored} gives an {@code AtomicReference}.
     *
     * <p>Called before the store by a {@code set}, a {@code getAndSet} and the arithmetic forms,
     * as a volatile field's release is, so it precedes every read that can return the value. A
     * {@code compareAndSet} calls it only once the swap has won, as {@code AtomicReference}'s
     * does: one that lost stored nothing, and a release for it would order a reader after a
     * thread whose writes nothing published. A read that lands between a won swap and its
     * release finds the swap announced and waits for it ({@link #swapValue}).
     */
    private static void primitiveSlotStoring(Object atomic, long value) {
        HappensBefore.releaseVolatile(atomic, SLOT_VALUE, value);
    }

    /**
     * The acquire half, for a swap: it reads the atomic as a {@code get} does, so what the store of the value it
     * found published comes before what this thread does next, whether the swap wins or not.
     */
    private static void primitiveSlotLoaded(Object atomic, long value) {
        HappensBefore.acquireVolatile(atomic, SLOT_VALUE, value);
    }

    /**
     * {@return whether a won swap from {@code expected} to {@code update} is one {@link SpinLocks} takes for an
     * acquired lock} Such a swap orders its thread after nobody: the lockset judges a lock, and ordering its holders by the one
     * hand-off a run had would hide what another schedule exposes.
     */
    private static boolean takesSpinLock(int expected, int update) {
        return expected == 0 && update == 1;
    }

    /**
     * Performs {@code swap}, a compare-and-set of a number or a flag, as {@link #swapReference} does a reference's.
     *
     * @param kind  what holds the number
     * @param reads whether the swap reads as a {@code get} does: not one that only releases, nor one that takes a lock
     *              ({@link #takesSpinLock}); the read before one of those tells only whether it can win
     * @param slot  reads what the swap will compare, or {@code null} for a handle whose read says something else than
     *              its swap compares
     * @param swap  the compare-and-set the call site named
     * @return whether it won
     */
    private static boolean swapValue(NumberIn kind, @Nullable Object owner, @Nullable String field, long expected,
                                     long update, boolean reads, @Nullable LongSupplier slot, BooleanSupplier swap) {
        if (field == null) {
            kind.moving(owner, null, expected, update);
            return swap.getAsBoolean();
        }
        for (;;) {
            Object released = HappensBefore.releasedSoFar(owner, field);
            boolean held = true;
            if (slot != null) {
                long seen = slot.getAsLong();
                if (reads) {
                    HappensBefore.acquireVolatile(owner, field, seen);
                }
                held = seen == expected;
                if (!held && kind.readDecides) {
                    return false;
                }
            }
            kind.moving(owner, field, expected, update); // of a kind that moves anything, only where the slot held what is expected
            boolean won = swapValueOnce(owner, field, expected, update, reads,
                    held ? released : HappensBefore.DOUBTFUL, swap);
            if (won || !held || slot == null || !reads) {
                return won;
            }
        }
    }

    /** What holds a number a hook swaps. */
    private enum NumberIn {

        /** An {@code AtomicBoolean}, or an element of an {@code AtomicIntegerArray} or {@code AtomicLongArray}. */
        ATOMIC(true),

        /** An {@code AtomicInteger} or {@code AtomicLong}, which may count something. */
        COUNTER(true),

        /** A field an updater reaches, which may count something, or say who runs a drain loop. */
        UPDATED_FIELD(true),

        /** A field a {@code VarHandle} reaches. */
        HANDLED_FIELD(false);

        /**
         * Whether a read that found something else decides the swap: it would lose, and could have thrown only what the
         * read throws. A handle may refuse a swap whatever its field holds, so the program's own call is made then too.
         */
        final boolean readDecides;

        NumberIn(boolean readDecides) {
            this.readDecides = readDecides;
        }

        /** Called before a swap that the slot, as far as is known, lets win. */
        void moving(@Nullable Object owner, @Nullable String field, long expected, long update) {
            if (this == UPDATED_FIELD) {
                giveUpSlotAtZero(owner, field, expected, update);
            }
            if (this == UPDATED_FIELD || this == COUNTER) {
                HappensBefore.raising(owner, field, expected, update);
            }
        }
    }

    /** One attempt of {@link #swapValue}, as {@link #swapOnce} is of a reference's. */
    private static boolean swapValueOnce(@Nullable Object owner, String field, long expected, long update,
                                         boolean reads, @Nullable Object released, BooleanSupplier swap) {
        boolean won;
        boolean late = false;
        HappensBefore.swappingValue(owner, field, update, released);
        try {
            won = swap.getAsBoolean();
            if (won) {
                late = reads && !HappensBefore.acquireVolatileIfReleased(owner, field, expected);
                HappensBefore.releaseVolatile(owner, field, update);
            }
        } finally {
            // A swap that throws stored nothing, and its announcement must not outlive it (#1356).
            HappensBefore.swapEnded();
        }
        if (late) {
            HappensBefore.acquireVolatile(owner, field, expected);
        }
        return won;
    }

    /**
     * {@link #swapValue} for a compare-and-exchange. The witness of one that lost is a read as well, when it
     * {@code reads}.
     *
     * @param exchange the compare-and-exchange the call site named
     * @return its witness
     */
    private static long exchangeValue(NumberIn kind, @Nullable Object owner, @Nullable String field, long expected,
                                      long update, boolean reads, @Nullable LongSupplier slot, LongSupplier exchange) {
        long[] witness = new long[1];
        boolean won = swapValue(kind, owner, field, expected, update, reads,
                slot == null ? null : () -> witness[0] = slot.getAsLong(), () -> {
                    witness[0] = exchange.getAsLong();
                    return witness[0] == expected;
                });
        if (!won && reads && field != null) {
            HappensBefore.acquireVolatile(owner, field, witness[0]);
        }
        return witness[0];
    }

    /**
     * A compare-and-exchange of a field of a boxed type, which the JDK compares by identity: whether it won is told by
     * the very object, not by its number.
     *
     * @param call the form the call site named
     * @return the witness, which may be no number at all: only a program that asks for one minds that
     */
    @SuppressWarnings("ReferenceEquality") // as the field compares
    private static @Nullable Object exchangeBoxed(VarHandle handle, Object receiver, @Nullable String field,
                                                  Number expected, Number update, String call) {
        VarHandle slot = handle.withInvokeBehavior();
        if ("compareAndExchangeAcquire".equals(call)) {
            Object found = slot.compareAndExchangeAcquire(receiver, expected, update);
            boxedFound(receiver, field, found, expected);
            return found;
        }
        boolean reads = "compareAndExchange".equals(call);
        Object[] witness = new Object[1];
        boolean won = swapValue(NumberIn.HANDLED_FIELD, receiver, field, expected.longValue(), update.longValue(), reads, null, () -> {
            witness[0] = reads ? slot.compareAndExchange(receiver, expected, update)
                    : slot.compareAndExchangeRelease(receiver, expected, update);
            return witness[0] == expected; // NOPMD CompareObjectsWithEquals - identity
        });
        if (!won && reads) {
            boxedFound(receiver, field, witness[0], expected);
        }
        return witness[0];
    }

    /** The acquire half of a read that found {@code found} in a field of a boxed type, a number like {@code given}. */
    private static void boxedFound(@Nullable Object receiver, @Nullable String field, @Nullable Object found, Number given) {
        if (receiver != null && field != null && found instanceof Number number && found.getClass() == given.getClass()) {
            HappensBefore.acquireVolatile(receiver, field, number.longValue());
        }
    }

    /** {@return {@code found} as a call site that asks for a {@code long} gets it, which throws as the JDK does} */
    private static long asLong(@Nullable Object found) {
        return switch (found) {
            case Long value -> value;
            case Integer value -> value;
            case Short value -> value;
            case Byte value -> value;
            case Character value -> value;
            case null -> throw new NullPointerException("the field held null");
            default -> throw new ClassCastException("a " + found.getClass().getName() + " is no long");
        };
    }

    /** {@link #asLong} for one that asks for an {@code int}. */
    private static int asInt(@Nullable Object found) {
        if (found instanceof Long) {
            throw new ClassCastException("a java.lang.Long is no int");
        }
        return (int) asLong(found);
    }

    // ---- Updates and exchanges whose answer the program ignores --------------------------------
    //
    // As a statement, a call through a handle says nothing of the field's type: COUNT.getAndAdd(this, 1) reads the same
    // where the field is an int, a long or a float, and BOXED.getAndSet(this, 1) minds no null. A hook that answers a
    // number would throw where the program does not. So these are told which call it was, and answer nothing.

    /**
     * Weaves a {@code VarHandle.getAnd...} form given an {@code int}, whose answer the call site ignores.
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @param operand  the value to store, add or combine
     * @param call     the form's name, with {@code Unrelated} after it where the hook for a used answer has it
     * @since 1.17.0
     */
    public static void intUpdateAsStatement(VarHandle handle, Object receiver, int operand, String call) {
        if (handle.varType() == long.class) {
            longUpdateAsStatement(handle, receiver, operand, call);
        } else if (handle.varType() == int.class) {
            switch (call) {
                case "getAndSet" -> getAndSetInt(handle, receiver, operand);
                case "getAndSetAcquire" -> getAndSetAcquireInt(handle, receiver, operand);
                case "getAndSetRelease" -> getAndSetReleaseInt(handle, receiver, operand);
                case "getAndAdd" -> getAndAddInt(handle, receiver, operand);
                case "getAndAddUnrelated" -> getAndAddIntUnrelated(handle, receiver, operand);
                case "getAndAddAcquire" -> getAndAddAcquireInt(handle, receiver, operand);
                case "getAndAddAcquireUnrelated" -> getAndAddAcquireIntUnrelated(handle, receiver, operand);
                case "getAndAddRelease" -> getAndAddReleaseInt(handle, receiver, operand);
                case "getAndAddReleaseUnrelated" -> getAndAddReleaseIntUnrelated(handle, receiver, operand);
                case "getAndBitwiseOr" -> getAndBitwiseOrInt(handle, receiver, operand);
                case "getAndBitwiseOrAcquire" -> getAndBitwiseOrAcquireInt(handle, receiver, operand);
                case "getAndBitwiseOrRelease" -> getAndBitwiseOrReleaseInt(handle, receiver, operand);
                case "getAndBitwiseAnd" -> getAndBitwiseAndInt(handle, receiver, operand);
                case "getAndBitwiseAndAcquire" -> getAndBitwiseAndAcquireInt(handle, receiver, operand);
                case "getAndBitwiseAndRelease" -> getAndBitwiseAndReleaseInt(handle, receiver, operand);
                case "getAndBitwiseXor" -> getAndBitwiseXorInt(handle, receiver, operand);
                case "getAndBitwiseXorAcquire" -> getAndBitwiseXorAcquireInt(handle, receiver, operand);
                case "getAndBitwiseXorRelease" -> getAndBitwiseXorReleaseInt(handle, receiver, operand);
                default -> throw new IllegalArgumentException(call);
            }
        } else {
            updateAsWritten(handle, receiver, SpinLocks.fieldOf(handle), operand, call,
                    form -> caller(form, int.class, 1).invokeExact(handle.withInvokeBehavior(), receiver, operand));
        }
    }

    /**
     * {@link #intUpdateAsStatement} for a call given a {@code long}.
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @param operand  the value to store, add or combine
     * @param call     the form's name, as {@link #intUpdateAsStatement} takes it
     * @since 1.17.0
     */
    public static void longUpdateAsStatement(VarHandle handle, Object receiver, long operand, String call) {
        if (handle.varType() == long.class) {
            switch (call) {
                case "getAndSet" -> getAndSetLong(handle, receiver, operand);
                case "getAndSetAcquire" -> getAndSetAcquireLong(handle, receiver, operand);
                case "getAndSetRelease" -> getAndSetReleaseLong(handle, receiver, operand);
                case "getAndAdd" -> getAndAddLong(handle, receiver, operand);
                case "getAndAddUnrelated" -> getAndAddLongUnrelated(handle, receiver, operand);
                case "getAndAddAcquire" -> getAndAddAcquireLong(handle, receiver, operand);
                case "getAndAddAcquireUnrelated" -> getAndAddAcquireLongUnrelated(handle, receiver, operand);
                case "getAndAddRelease" -> getAndAddReleaseLong(handle, receiver, operand);
                case "getAndAddReleaseUnrelated" -> getAndAddReleaseLongUnrelated(handle, receiver, operand);
                case "getAndBitwiseOr" -> getAndBitwiseOrLong(handle, receiver, operand);
                case "getAndBitwiseOrAcquire" -> getAndBitwiseOrAcquireLong(handle, receiver, operand);
                case "getAndBitwiseOrRelease" -> getAndBitwiseOrReleaseLong(handle, receiver, operand);
                case "getAndBitwiseAnd" -> getAndBitwiseAndLong(handle, receiver, operand);
                case "getAndBitwiseAndAcquire" -> getAndBitwiseAndAcquireLong(handle, receiver, operand);
                case "getAndBitwiseAndRelease" -> getAndBitwiseAndReleaseLong(handle, receiver, operand);
                case "getAndBitwiseXor" -> getAndBitwiseXorLong(handle, receiver, operand);
                case "getAndBitwiseXorAcquire" -> getAndBitwiseXorAcquireLong(handle, receiver, operand);
                case "getAndBitwiseXorRelease" -> getAndBitwiseXorReleaseLong(handle, receiver, operand);
                default -> throw new IllegalArgumentException(call);
            }
        } else {
            updateAsWritten(handle, receiver, ReferenceSlots.fieldOf(handle), operand, call,
                    form -> caller(form, long.class, 1).invokeExact(handle.withInvokeBehavior(), receiver, operand));
        }
    }

    /**
     * Weaves a {@code VarHandle.compareAndExchange} form given {@code int}s, whose witness the call site ignores.
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @param expected the value the field must hold
     * @param update   the value to store
     * @param call     the form's name
     * @since 1.17.0
     */
    public static void intExchangeAsStatement(VarHandle handle, Object receiver, int expected, int update, String call) {
        if (handle.varType() == long.class) {
            longExchangeAsStatement(handle, receiver, expected, update, call);
        } else if (handle.varType() == int.class) {
            switch (call) {
                case "compareAndExchange" -> compareAndExchangeInt(handle, receiver, expected, update);
                case "compareAndExchangeAcquire" -> compareAndExchangeAcquireInt(handle, receiver, expected, update);
                case "compareAndExchangeRelease" -> compareAndExchangeReleaseInt(handle, receiver, expected, update);
                default -> throw new IllegalArgumentException(call);
            }
        } else if (handle.varType().isAssignableFrom(Integer.class)) {
            AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.fieldOf(handle));
            ControlledSchedule.point();
            exchangeBoxed(handle, receiver, SpinLocks.fieldOf(handle), expected, update, call);
        } else {
            ControlledSchedule.point();
            made(call, form -> caller(form, int.class, 2).invokeExact(handle.withInvokeBehavior(), receiver, expected, update));
        }
    }

    /**
     * {@link #intExchangeAsStatement} for a call given {@code long}s.
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @param expected the value the field must hold
     * @param update   the value to store
     * @param call     the form's name
     * @since 1.17.0
     */
    public static void longExchangeAsStatement(VarHandle handle, Object receiver, long expected, long update, String call) {
        if (handle.varType() == long.class) {
            switch (call) {
                case "compareAndExchange" -> compareAndExchangeLong(handle, receiver, expected, update);
                case "compareAndExchangeAcquire" -> compareAndExchangeAcquireLong(handle, receiver, expected, update);
                case "compareAndExchangeRelease" -> compareAndExchangeReleaseLong(handle, receiver, expected, update);
                default -> throw new IllegalArgumentException(call);
            }
        } else if (handle.varType().isAssignableFrom(Long.class)) {
            AgentConcurrencyUtilHooks.updaterSwapped(receiver, ReferenceSlots.fieldOf(handle));
            ControlledSchedule.point();
            exchangeBoxed(handle, receiver, ReferenceSlots.fieldOf(handle), expected, update, call);
        } else {
            ControlledSchedule.point();
            made(call, form -> caller(form, long.class, 2).invokeExact(handle.withInvokeBehavior(), receiver, expected, update));
        }
    }

    /**
     * An update of a field that is neither an {@code int} nor a {@code long}, as the program wrote it. A
     * {@code getAndSet} of one that holds the boxed number publishes it, and comes after the store of what it found.
     */
    private static void updateAsWritten(VarHandle handle, Object receiver, @Nullable String field, Number operand,
                                        String call, AsWritten update) {
        boolean follows = receiver != null && call.startsWith("getAndSet")
                && handle.varType().isAssignableFrom(operand.getClass());
        if (follows) {
            AgentConcurrencyUtilHooks.updaterSwapped(receiver, field);
        }
        ControlledSchedule.point();
        if (follows && field != null && !call.endsWith("Acquire")) {
            HappensBefore.releaseVolatile(receiver, field, operand.longValue());
        }
        Object found = made(call, update);
        if (follows && !call.endsWith("Release")) {
            boxedFound(receiver, field, found, operand);
        }
    }

    /** A call through a handle, made by its name. */
    @FunctionalInterface
    private interface AsWritten {
        @Nullable Object make(String form) throws Throwable;
    }

    private static @Nullable Object made(String call, AsWritten written) {
        try {
            return written.make(call.endsWith("Unrelated") ? call.substring(0, call.length() - "Unrelated".length()) : call);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable e) { // NOPMD - what a handle does throws nothing checked
            throw new UndeclaredThrowableException(e);
        }
    }

    /** {@return what calls {@code form} as a call site does that passes {@code operands} numbers of {@code type}} */
    private static MethodHandle caller(String form, Class<?> type, int operands) {
        return MethodHandles.varHandleInvoker(VarHandle.AccessMode.valueFromMethodName(form),
                MethodType.methodType(Object.class, Object.class).appendParameterTypes(Collections.nCopies(operands, type)));
    }

    /**
     * {@return a volatile read of the {@code int} field {@code handle} reaches, or {@code null} for one of another
     * type} A swap of an {@code Integer} compares by identity, which its value does not tell.
     */
    private static @Nullable LongSupplier intSlot(VarHandle handle, @Nullable Object receiver) {
        return handle.varType() == int.class ? () -> (int) handle.withInvokeBehavior().getVolatile(receiver) : null;
    }

    /** {@link #intSlot} for a {@code long} field. */
    private static @Nullable LongSupplier longSlot(VarHandle handle, @Nullable Object receiver) {
        return handle.varType() == long.class ? () -> (long) handle.withInvokeBehavior().getVolatile(receiver) : null;
    }

    /**
     * {@code count.addAndGet(delta)} as a compare-and-set loop, so the value about to be stored is
     * known before the store and can be released first (#1315). An arithmetic update's result is
     * not on the stack, and a release made after the store would leave a reader that saw the new
     * value in between nothing to acquire, which a reader spinning on a completion counter does
     * often. An attempt that loses the swap has released a value it did not store, and withdraws
     * that release while it is still the atomic's latest (#1316). When the winner released after
     * it, the winner's release has folded this thread's in, and until the thread stores its own
     * value on the next turn of the loop a reader of the winner's value is ordered after this
     * thread too.
     *
     * @return the updated value
     */
    private static int addPublishing(AtomicInteger count, int delta) {
        for (;;) {
            int seen = count.get();
            int next = seen + delta;
            giveUpOwnershipAtZero(count, next, delta < 0);
            primitiveSlotStoring(count, next);
            HappensBefore.raising(count, SLOT_VALUE, seen, next);
            if (count.compareAndSet(seen, next)) {
                takeOwnershipFromZero(count, seen, delta > 0);
                HappensBefore.counted(count, SLOT_VALUE, seen, next);
                return next;
            }
            HappensBefore.withdrawVolatile(count, SLOT_VALUE);
        }
    }

    /**
     * A raise from zero takes what the thread that brought the counter to zero gave up: the work-in-progress
     * counter of a drain loop (Reactor, RxJava), where the caller that raises it from zero is the only one
     * in the loop until it lowers it to zero again (#1952). Only this one raise acquires, and only when the
     * value it read was zero: an acquire on every bump handed the whole clock of every earlier bumper to each
     * bumping thread (#1317), while a counter is at zero only between two owners. It goes through the atomic's
     * own clock and not the field's releases, which keep only the last few: peers that read the zero too have
     * each released a one by then and pushed the zero's out.
     */
    private static void takeOwnershipFromZero(Object atomic, long seen, boolean raised) {
        if (seen == 0L && raised) {
            HappensBefore.acquire(atomic);
        }
    }

    /**
     * The low half of a slot an updater counts in: all of an {@code int}, and the count rsocket-java
     * keeps under flags in the high half of a {@code long} (#1952).
     */
    private static final long COUNT_BITS = 0xFFFF_FFFFL;

    /**
     * {@link #takeOwnershipFromZero} for a field swapped through an updater (#1952): a won swap that
     * raises the count in the field's low half from zero takes what the swap that cleared it gave up,
     * through the field's own clock. Reactor counts its drain loop's owner on an
     * {@code AtomicIntegerFieldUpdater}, and rsocket-java in the low half of a {@code long} whose
     * high half holds flags, so the count's zero is not the field's. Nothing when the updater's field
     * could not be resolved.
     */
    private static void takeSlotFromZero(@Nullable Object receiver, @Nullable String field, long seen,
                                         long next) {
        if (receiver != null && field != null && (seen & COUNT_BITS) == 0L && (next & COUNT_BITS) != 0L) {
            HappensBefore.acquire(HappensBefore.fieldKey(receiver, field));
        }
    }

    /**
     * Weaves a comparison of the value an {@code AtomicInteger} increment returned with another number,
     * in the forms whoever completes a count writes (#2266): see {@link HappensBefore#countReached}.
     *
     * @param one one side of the comparison
     * @param other the other side
     * @param site the number of the increment, as {@link #countMade} was given it
     * @since 1.17.0
     */
    public static void countCompared(int one, int other, int site) {
        if (one == other) {
            HappensBefore.countReached(one, site);
        }
    }

    /**
     * Weaves the {@code LCMP} of a comparison one side of which is the value an increment returned, a count in
     * an {@code AtomicLong} or one compared with a {@code long} (#2266). Whether an equal answer completes the
     * count depends on the jump that follows, which {@link #countFound} stands before.
     *
     * @param one one side of the comparison
     * @param other the other side
     * @param site the number of the increment, as {@link #countMade} was given it
     * @return what {@code LCMP} leaves: -1, 0 or 1
     * @since 1.17.0
     */
    public static int compareCount(long one, long other, int site) {
        HappensBefore.countMeets(one, other, site);
        return Long.compare(one, other);
    }

    /**
     * Weaves the jump after {@link #compareCount}, in the forms whoever completes a count writes (#2266):
     * see {@link HappensBefore#countFound}.
     *
     * @param site the number of the increment, as {@link #countMade} was given it
     * @since 1.17.0
     */
    public static void countFound(int site) {
        HappensBefore.countFound(site);
    }

    /**
     * Weaves what follows an increment of an atomic counter whose value the method may compare
     * (#2266): see {@link HappensBefore#countMade}.
     *
     * @param site the number of the increment in the woven code, never 0
     * @param before whether it returned what the counter held before it
     * @since 1.17.0
     */
    public static void countMade(int site, boolean before) {
        HappensBefore.countMade(site, before);
    }

    /** {@link HappensBefore#counted} for a field an updater swapped, when its name is known (#1445). */
    private static void slotCounted(@Nullable Object receiver, @Nullable String field, long seen, long next) {
        if (field != null) {
            HappensBefore.counted(receiver, field, seen, next);
        }
    }

    /**
     * The release that pairs with {@link #takeSlotFromZero}, made before the swap that clears the
     * count, as {@link #giveUpOwnershipAtZero} is.
     */
    private static void giveUpSlotAtZero(@Nullable Object receiver, @Nullable String field, long seen,
                                         long next) {
        if (receiver != null && field != null && (seen & COUNT_BITS) != 0L && (next & COUNT_BITS) == 0L) {
            HappensBefore.release(HappensBefore.fieldKey(receiver, field));
        }
    }

    /**
     * The release that pairs with {@link #takeOwnershipFromZero}, made before the swap that reaches zero so
     * the next owner cannot read the zero first. A swap that loses leaves the release behind: it carries only
     * what this thread has already done, which the later zero is ordered after anyway.
     */
    private static void giveUpOwnershipAtZero(Object atomic, long next, boolean lowered) {
        if (next == 0L && lowered) {
            HappensBefore.release(atomic);
        }
    }

    /**
     * {@code getAndUpdate}, {@code updateAndGet} and the accumulate forms as
     * {@link #addPublishing(AtomicInteger, int)} does an add (#1317): the value about to be stored
     * is released before the swap. The function is re-applied after a lost swap, as the JDK's own
     * loop may re-apply it, so it must be free of side effects either way.
     *
     * <p>The value read does not acquire, here or in an add, unless it brings a countdown to zero
     * ({@link HappensBefore#counted}). A counter bumped by every thread, an id source or a statistic,
     * would order every body after the ones that happened to bump it earlier, and hide the races
     * between them; it would also hand each bumper the clock of all the others (AtomicCounterClockTest).
     * A {@code get} of the counter still acquires.
     *
     * @return the previous value when {@code previous}, else the updated one
     */
    private static int updatePublishing(AtomicInteger count, IntUnaryOperator function,
                                        boolean previous) {
        for (;;) {
            int seen = count.get();
            int next = function.applyAsInt(seen);
            primitiveSlotStoring(count, next);
            HappensBefore.raising(count, SLOT_VALUE, seen, next);
            if (count.compareAndSet(seen, next)) {
                HappensBefore.counted(count, SLOT_VALUE, seen, next);
                drainSwapped(count, seen, next);
                return previous ? seen : next;
            }
            HappensBefore.withdrawVolatile(count, SLOT_VALUE);
        }
    }

    /**
     * A swap, update or store of an {@code AtomicInteger} that landed (#2105): on a counter that
     * already gates a work-in-progress drain, it counts as the add it made, from {@code previous} to
     * {@code next}. A store passes the value its hook read just before it, so an add landing in
     * between makes the take look smaller. One that stored the value it found moved nothing.
     */
    private static void drainSwapped(AtomicInteger count, int previous, int next) {
        if (next != previous) {
            AgentConcurrencyUtilHooks.counterSwapped(count, previous, next);
        }
    }

    /** {@link #drainSwapped(AtomicInteger, int, int)} for an {@code AtomicLong} counter (#2105). */
    private static void drainSwapped(AtomicLong count, long previous, long next) {
        if (next != previous) {
            AgentConcurrencyUtilHooks.longCounterSwapped(count, previous, next);
        }
    }

    /** {@link #addPublishing(AtomicInteger, int)} for an {@code AtomicLong}. */
    private static long addPublishing(AtomicLong count, long delta) {
        for (;;) {
            long seen = count.get();
            long next = seen + delta;
            giveUpOwnershipAtZero(count, next, delta < 0L);
            primitiveSlotStoring(count, next);
            HappensBefore.raising(count, SLOT_VALUE, seen, next);
            if (count.compareAndSet(seen, next)) {
                takeOwnershipFromZero(count, seen, delta > 0L);
                HappensBefore.counted(count, SLOT_VALUE, seen, next);
                AgentConcurrencyUtilHooks.longCounterAdded(count, seen, delta);
                return next;
            }
            HappensBefore.withdrawVolatile(count, SLOT_VALUE);
        }
    }

    /**
     * Weaves {@code AtomicBoolean.set}; storing {@code false} releases.
     *
     * @param flag the atomic
     * @param value the value stored; {@code false} releases a spin lock held on {@code flag}
     * @since 1.12.1
     */
    public static void setAtomicBoolean(AtomicBoolean flag, boolean value) {
        ControlledSchedule.point();
        if (!value) {
            SpinLocks.release(flag);
        }
        primitiveSlotStoring(flag, value ? 1 : 0);
        flag.set(value);
    }

    /**
     * Weaves {@code AtomicBoolean.lazySet}; storing {@code false} releases.
     *
     * @param flag the atomic
     * @param value the value stored; {@code false} releases a spin lock held on {@code flag}
     * @since 1.12.1
     */
    public static void lazySetAtomicBoolean(AtomicBoolean flag, boolean value) {
        ControlledSchedule.point();
        if (!value) {
            SpinLocks.release(flag);
        }
        primitiveSlotStoring(flag, value ? 1 : 0);
        flag.lazySet(value);
    }

    /**
     * Weaves {@code AtomicInteger.compareAndSet(expected, update)}: a won swap from 0 to 1 takes
     * the atomic as a lock and one from 1 to 0 releases it (#558). A counter that happens to pass
     * through 0 and 1 reads as held only while it stays at 1 with this thread its last winner,
     * which is mutual exclusion in fact.
     *
     * @param count the atomic
     * @param expected the value it must hold
     * @param update the value to store
     * @return whether the swap happened
     * @since 1.12.1
     */
    public static boolean compareAndSetAtomicInteger(AtomicInteger count, int expected, int update) {
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        ControlledSchedule.point();
        if (expected == 0 && update == 1) {
            SpinLocks.aboutToAcquire(count);
        }
        boolean won = swapValue(NumberIn.COUNTER, count, SLOT_VALUE, expected, update, !takesSpinLock(expected, update), count::get,
                () -> count.compareAndSet(expected, update));
        if (won) {
            HappensBefore.counted(count, SLOT_VALUE, expected, update);
            drainSwapped(count, expected, update);
        }
        if (won && expected == 0 && update == 1) {
            SpinLocks.acquire(count);
        } else if (won && expected == 1 && update == 0) {
            SpinLocks.release(count);
        }
        return won;
    }

    /**
     * Weaves {@code AtomicInteger.get}, which only {@code ATOMIC_NON_ATOMIC_UPDATE} reads (#1157). The
     * point is what lets a seed put another thread between a get and the set after it.
     *
     * @param count the atomic the call site invoked
     * @return what the atomic held
     * @since 1.14.1
     */
    public static int getAtomicInteger(AtomicInteger count) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicRead(count);
        int value = count.get();
        HappensBefore.acquireVolatile(count, SLOT_VALUE, value);
        return value;
    }

    /**
     * Weaves {@code AtomicInteger.getAcquire}, an acquiring read and the check half of a
     * check-then-act like {@link #getAtomicInteger} (#1317).
     *
     * @param count the atomic the call site read
     * @return the atomic's value
     * @since 1.14.4
     */
    public static int getAcquireAtomicInteger(AtomicInteger count) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicRead(count);
        int value = count.getAcquire();
        HappensBefore.acquireVolatile(count, SLOT_VALUE, value);
        return value;
    }

    /**
     * Weaves {@code AtomicInteger.intValue}, which is {@code get} (#1317).
     *
     * @param count the atomic the call site read
     * @return the atomic's value
     * @since 1.14.4
     */
    public static int intValueAtomicInteger(AtomicInteger count) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicRead(count);
        int value = count.intValue();
        primitiveSlotLoaded(count, value);
        return value;
    }

    /**
     * Weaves {@code AtomicInteger.longValue}, which is {@code get} widened (#1317).
     *
     * @param count the atomic the call site read
     * @return the atomic's value as a {@code long}
     * @since 1.14.4
     */
    public static long longValueAtomicInteger(AtomicInteger count) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicRead(count);
        long value = count.longValue();
        primitiveSlotLoaded(count, value);
        return value;
    }

    /**
     * Weaves {@code AtomicInteger.incrementAndGet}, which is never a spinlock release: only
     * the act half of a check-then-act (#1249).
     *
     * @param count the atomic the call site invoked
     * @return the updated value
     * @since 1.14.3
     */
    public static int incrementAndGetAtomicInteger(AtomicInteger count) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicIncremented(count);
        int current = addPublishing(count, 1);
        AgentConcurrencyUtilHooks.counterAdded(count, current - 1, 1);
        return current;
    }

    /**
     * Weaves {@code AtomicInteger.getAndIncrement}, as {@link #incrementAndGetAtomicInteger}.
     *
     * @param count the atomic the call site invoked
     * @return the previous value
     * @since 1.14.3
     */
    public static int getAndIncrementAtomicInteger(AtomicInteger count) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicIncremented(count);
        int previous = addPublishing(count, 1) - 1;
        AgentConcurrencyUtilHooks.counterAdded(count, previous, 1);
        return previous;
    }

    /**
     * Weaves {@code AtomicLong.incrementAndGet}, the act half of a check-then-act (#1249).
     *
     * @param count the atomic the call site invoked
     * @return the updated value
     * @since 1.14.3
     */
    public static long incrementAndGetAtomicLong(AtomicLong count) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicIncremented(count);
        return addPublishing(count, 1L);
    }

    /**
     * Weaves {@code AtomicLong.getAndIncrement}, as {@link #incrementAndGetAtomicLong}.
     *
     * @param count the atomic the call site invoked
     * @return the previous value
     * @since 1.14.3
     */
    public static long getAndIncrementAtomicLong(AtomicLong count) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicIncremented(count);
        return addPublishing(count, 1L) - 1L;
    }

    /**
     * Weaves {@code AtomicLong.decrementAndGet}, as {@link #incrementAndGetAtomicLong}.
     *
     * @param count the atomic the call site invoked
     * @return the updated value
     * @since 1.14.3
     */
    public static long decrementAndGetAtomicLong(AtomicLong count) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicIncremented(count);
        return addPublishing(count, -1L);
    }

    /**
     * Weaves {@code AtomicLong.getAndDecrement}, as {@link #incrementAndGetAtomicLong}.
     *
     * @param count the atomic the call site invoked
     * @return the previous value
     * @since 1.14.3
     */
    public static long getAndDecrementAtomicLong(AtomicLong count) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicIncremented(count);
        return addPublishing(count, -1L) + 1L;
    }

    /**
     * Weaves {@code AtomicLong.addAndGet}, as {@link #incrementAndGetAtomicLong}.
     *
     * @param count the atomic the call site invoked
     * @param delta the value to add
     * @return the updated value
     * @since 1.14.3
     */
    public static long addAndGetAtomicLong(AtomicLong count, long delta) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicIncremented(count);
        return addPublishing(count, delta);
    }

    /**
     * Weaves {@code AtomicLong.getAndAdd}, as {@link #incrementAndGetAtomicLong}.
     *
     * @param count the atomic the call site invoked
     * @param delta the value to add
     * @return the previous value
     * @since 1.14.3
     */
    public static long getAndAddAtomicLong(AtomicLong count, long delta) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicIncremented(count);
        return addPublishing(count, delta) - delta;
    }

    /**
     * Weaves {@code AtomicLong.get}, as {@link #getAtomicInteger}.
     *
     * @param count the atomic
     * @return what the atomic held
     * @since 1.14.1
     */
    public static long getAtomicLong(AtomicLong count) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicRead(count);
        long value = count.get();
        HappensBefore.acquireVolatile(count, SLOT_VALUE, value);
        return value;
    }

    /**
     * Weaves {@code AtomicLong.getAcquire}, an acquiring read and the check half of a
     * check-then-act like {@link #getAtomicLong} (#1317).
     *
     * @param count the atomic the call site read
     * @return the atomic's value
     * @since 1.14.4
     */
    public static long getAcquireAtomicLong(AtomicLong count) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicRead(count);
        long value = count.getAcquire();
        HappensBefore.acquireVolatile(count, SLOT_VALUE, value);
        return value;
    }

    /**
     * Weaves {@code AtomicLong.longValue}, which is {@code get} (#1317).
     *
     * @param count the atomic the call site read
     * @return the atomic's value
     * @since 1.14.4
     */
    public static long longValueAtomicLong(AtomicLong count) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicRead(count);
        long value = count.longValue();
        primitiveSlotLoaded(count, value);
        return value;
    }

    /**
     * Weaves {@code AtomicLong.intValue}, which is {@code get} narrowed (#1317).
     *
     * @param count the atomic the call site read
     * @return the atomic's value narrowed to an {@code int}, as the JDK's own method does
     * @since 1.14.4
     */
    public static int intValueAtomicLong(AtomicLong count) {
        if (count.getClass() == AtomicLong.class) {
            return (int) getAtomicLong(count); // which knows the value stored, not only its low half
        }
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicRead(count);
        int value = count.intValue();
        long held = count.get(); // what the answer is the low half of, unless the subclass made it up
        primitiveSlotLoaded(count, (int) held == value ? held : value);
        return value;
    }

    /**
     * Weaves {@code AtomicLong.set}.
     *
     * @param count the atomic
     * @param value the value stored in {@code count}
     * @since 1.14.1
     */
    public static void setAtomicLong(AtomicLong count, long value) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicStored(count);
        primitiveSlotStoring(count, value);
        long previous = count.getPlain(); // for the drain gate only: orders nothing
        count.set(value);
        drainSwapped(count, previous, value);
    }

    /**
     * Weaves {@code AtomicLong.set} whose value was not built from an atomic read (#1187), as
     * {@link #setAtomicIntegerUnrelated}.
     *
     * @param count the atomic the call site wrote
     * @param value the value it stored
     */
    public static void setAtomicLongUnrelated(AtomicLong count, long value) {
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        ControlledSchedule.point();
        primitiveSlotStoring(count, value);
        long previous = count.getPlain(); // for the drain gate only: orders nothing
        count.set(value);
        drainSwapped(count, previous, value);
    }

    /** Weaves {@code AtomicLong.lazySet} whose value was not built from a read (#1187). */
    public static void lazySetAtomicLongUnrelated(AtomicLong count, long value) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        primitiveSlotStoring(count, value);
        long previous = count.getPlain(); // for the drain gate only: orders nothing
        count.lazySet(value);
        drainSwapped(count, previous, value);
    }

    /** Weaves {@code AtomicLong.setRelease} whose value was not built from a read (#1187). */
    public static void setReleaseAtomicLongUnrelated(AtomicLong count, long value) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        primitiveSlotStoring(count, value);
        long previous = count.getPlain(); // for the drain gate only: orders nothing
        count.setRelease(value);
        drainSwapped(count, previous, value);
    }

    /** Weaves {@code AtomicInteger.lazySet} whose value was not built from a read (#1187); 0 releases. */
    public static void lazySetAtomicIntegerUnrelated(AtomicInteger count, int value) {
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        ControlledSchedule.point();
        if (value == 0) {
            SpinLocks.release(count);
        }
        primitiveSlotStoring(count, value);
        int previous = count.getPlain(); // for the drain gate only: orders nothing
        count.lazySet(value);
        drainSwapped(count, previous, value);
    }

    /** Weaves {@code AtomicInteger.setPlain} whose value was not built from a read (#1187); 0 releases. */
    public static void setPlainAtomicIntegerUnrelated(AtomicInteger count, int value) {
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        ControlledSchedule.point();
        if (value == 0) {
            SpinLocks.release(count);
        }
        int previous = count.getPlain(); // for the drain gate only: orders nothing
        count.setPlain(value);
        drainSwapped(count, previous, value);
    }

    /** Weaves {@code AtomicInteger.setOpaque} whose value was not built from a read (#1187); 0 releases. */
    public static void setOpaqueAtomicIntegerUnrelated(AtomicInteger count, int value) {
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        ControlledSchedule.point();
        if (value == 0) {
            SpinLocks.release(count);
        }
        int previous = count.getPlain(); // for the drain gate only: orders nothing
        count.setOpaque(value);
        drainSwapped(count, previous, value);
    }

    /** Weaves {@code AtomicInteger.setRelease} whose value was not built from a read (#1187); 0 releases. */
    public static void setReleaseAtomicIntegerUnrelated(AtomicInteger count, int value) {
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        ControlledSchedule.point();
        if (value == 0) {
            SpinLocks.release(count);
        }
        primitiveSlotStoring(count, value);
        int previous = count.getPlain(); // for the drain gate only: orders nothing
        count.setRelease(value);
        drainSwapped(count, previous, value);
    }

    /**
     * Weaves {@code AtomicLong.lazySet}.
     *
     * @param count the atomic
     * @param value the value stored in {@code count}
     * @since 1.14.1
     */
    public static void lazySetAtomicLong(AtomicLong count, long value) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicStored(count);
        primitiveSlotStoring(count, value);
        long previous = count.getPlain(); // for the drain gate only: orders nothing
        count.lazySet(value);
        drainSwapped(count, previous, value);
    }

    /**
     * Weaves {@code AtomicLong.setRelease}.
     *
     * @param count the atomic
     * @param value the value stored in {@code count}
     * @since 1.14.1
     */
    public static void setReleaseAtomicLong(AtomicLong count, long value) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicStored(count);
        primitiveSlotStoring(count, value);
        long previous = count.getPlain(); // for the drain gate only: orders nothing
        count.setRelease(value);
        drainSwapped(count, previous, value);
    }

    /**
     * Weaves {@code AtomicLong.setPlain}: a plain store,
     * which orders nothing, woven so a work-in-progress drain that takes through it is seen (#2105).
     *
     * @param count the atomic the call site invoked
     * @param value the value to store
     * @since 1.15.2
     */
    public static void setPlainAtomicLong(AtomicLong count, long value) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicStored(count);
        long previous = count.getPlain(); // for the drain gate only: orders nothing
        count.setPlain(value);
        drainSwapped(count, previous, value);
    }

    /**
     * Weaves {@code AtomicLong.setOpaque}: a opaque store,
     * which orders nothing, woven so a work-in-progress drain that takes through it is seen (#2105).
     *
     * @param count the atomic the call site invoked
     * @param value the value to store
     * @since 1.15.2
     */
    public static void setOpaqueAtomicLong(AtomicLong count, long value) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicStored(count);
        long previous = count.getPlain(); // for the drain gate only: orders nothing
        count.setOpaque(value);
        drainSwapped(count, previous, value);
    }

    /**
     * Weaves {@code AtomicLong.setPlain} whose value was not built from an atomic read (#1187): a plain store,
     * which orders nothing, woven so a work-in-progress drain that takes through it is seen (#2105).
     *
     * @param count the atomic the call site invoked
     * @param value the value to store
     * @since 1.15.2
     */
    public static void setPlainAtomicLongUnrelated(AtomicLong count, long value) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        long previous = count.getPlain(); // for the drain gate only: orders nothing
        count.setPlain(value);
        drainSwapped(count, previous, value);
    }

    /**
     * Weaves {@code AtomicLong.setOpaque} whose value was not built from an atomic read (#1187): a opaque store,
     * which orders nothing, woven so a work-in-progress drain that takes through it is seen (#2105).
     *
     * @param count the atomic the call site invoked
     * @param value the value to store
     * @since 1.15.2
     */
    public static void setOpaqueAtomicLongUnrelated(AtomicLong count, long value) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        long previous = count.getPlain(); // for the drain gate only: orders nothing
        count.setOpaque(value);
        drainSwapped(count, previous, value);
    }

    /**
     * {@link #updatePublishing(AtomicInteger, IntUnaryOperator, boolean)} for an {@code AtomicLong}
     * (#1317): the value about to be stored is released before the swap, and a lost attempt
     * withdraws its release.
     *
     * @return the previous value when {@code previous}, else the updated one
     */
    private static long updatePublishing(AtomicLong count, LongUnaryOperator function, boolean previous) {
        for (;;) {
            long seen = count.get();
            long next = function.applyAsLong(seen);
            primitiveSlotStoring(count, next);
            HappensBefore.raising(count, SLOT_VALUE, seen, next);
            if (count.compareAndSet(seen, next)) {
                HappensBefore.counted(count, SLOT_VALUE, seen, next);
                drainSwapped(count, seen, next);
                return previous ? seen : next;
            }
            HappensBefore.withdrawVolatile(count, SLOT_VALUE);
        }
    }

    /**
     * Weaves {@code AtomicLong.getAndSet}: the store releases and the previous value acquires
     * what the store of it published, as {@link #getAndSetAtomicInteger} does (#1317).
     *
     * @param count the atomic the call site invoked
     * @param value the value to store
     * @return the previous value
     * @since 1.14.4
     */
    public static long getAndSetAtomicLong(AtomicLong count, long value) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        primitiveSlotStoring(count, value);
        long previous = count.getAndSet(value);
        HappensBefore.acquireVolatile(count, SLOT_VALUE, previous);
        drainSwapped(count, previous, value);
        return previous;
    }

    /**
     * Weaves {@code AtomicLong.compareAndExchange}: the witness acquires, and a won exchange
     * releases what it stored (#1317).
     *
     * @param count    the atomic the call site invoked
     * @param expected the value it must hold
     * @param update   the value to store
     * @return the witness value
     * @since 1.14.4
     */
    public static long compareAndExchangeAtomicLong(AtomicLong count, long expected, long update) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        long witness = exchangeValue(NumberIn.COUNTER, count, SLOT_VALUE, expected, update, true, count::get,
                () -> count.compareAndExchange(expected, update));
        if (witness == expected) {
            drainSwapped(count, expected, update);
        }
        return witness;
    }

    /**
     * Weaves {@code AtomicLong.compareAndExchangeAcquire}: the witness acquires; the store has no
     * release semantics and publishes nothing (#1317).
     *
     * @param count    the atomic the call site invoked
     * @param expected the value it must hold
     * @param update   the value to store
     * @return the witness value
     * @since 1.14.4
     */
    public static long compareAndExchangeAcquireAtomicLong(AtomicLong count, long expected, long update) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        if (count.get() == expected) {
            HappensBefore.raising(count, SLOT_VALUE, expected, update);
        }
        long witness = count.compareAndExchangeAcquire(expected, update);
        HappensBefore.acquireVolatile(count, SLOT_VALUE, witness);
        if (witness == expected) {
            drainSwapped(count, expected, update);
        }
        return witness;
    }

    /**
     * Weaves {@code AtomicLong.compareAndExchangeRelease}: a won exchange releases what it
     * stored; the witness has no acquire semantics and receives nothing (#1317).
     *
     * @param count    the atomic the call site invoked
     * @param expected the value it must hold
     * @param update   the value to store
     * @return the witness value
     * @since 1.14.4
     */
    public static long compareAndExchangeReleaseAtomicLong(AtomicLong count, long expected, long update) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        long witness = exchangeValue(NumberIn.COUNTER, count, SLOT_VALUE, expected, update, false, count::get,
                () -> count.compareAndExchangeRelease(expected, update));
        if (witness == expected) {
            drainSwapped(count, expected, update);
        }
        return witness;
    }

    /**
     * Weaves {@code AtomicLong.weakCompareAndSetAcquire}: a swap with acquire semantics only,
     * which publishes nothing; woven so the check-then-act rule sees the swap (#1317).
     *
     * @param count    the atomic the call site invoked
     * @param expected the value it must hold
     * @param update   the value to store
     * @return whether the swap happened
     * @since 1.14.4
     */
    public static boolean weakCompareAndSetAcquireAtomicLong(AtomicLong count, long expected, long update) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        if (count.get() == expected) {
            HappensBefore.raising(count, SLOT_VALUE, expected, update);
        }
        boolean won = count.weakCompareAndSetAcquire(expected, update);
        if (won) {
            primitiveSlotLoaded(count, expected);
            drainSwapped(count, expected, update);
        }
        return won;
    }

    /**
     * Weaves {@code AtomicLong.weakCompareAndSetRelease}: a won swap releases what it stored (#1317).
     *
     * @param count    the atomic the call site invoked
     * @param expected the value it must hold
     * @param update   the value to store
     * @return whether the swap happened
     * @since 1.14.4
     */
    public static boolean weakCompareAndSetReleaseAtomicLong(AtomicLong count, long expected, long update) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        boolean won = swapValue(NumberIn.COUNTER, count, SLOT_VALUE, expected, update, false, count::get,
                () -> count.weakCompareAndSetRelease(expected, update));
        if (won) {
            drainSwapped(count, expected, update);
        }
        return won;
    }

    /**
     * Weaves {@code AtomicLong.getAndUpdate} as a compare-and-set loop that releases each value
     * before it stores it (#1317).
     *
     * @param count    the atomic the call site invoked
     * @param function the update function, applied again after a lost swap as the JDK's own loop does
     * @return the previous value
     * @since 1.14.4
     */
    public static long getAndUpdateAtomicLong(AtomicLong count, LongUnaryOperator function) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        return updatePublishing(count, function, true);
    }

    /**
     * Weaves {@code AtomicLong.updateAndGet}, as {@link #getAndUpdateAtomicLong} (#1317).
     *
     * @param count    the atomic the call site invoked
     * @param function the update function, applied again after a lost swap as the JDK's own loop does
     * @return the updated value
     * @since 1.14.4
     */
    public static long updateAndGetAtomicLong(AtomicLong count, LongUnaryOperator function) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        return updatePublishing(count, function, false);
    }

    /**
     * Weaves {@code AtomicLong.getAndAccumulate}, as {@link #getAndUpdateAtomicLong} (#1317).
     *
     * @param count    the atomic the call site invoked
     * @param operand  the function's second argument
     * @param function the accumulator, applied to the current value and {@code operand}
     * @return the previous value
     * @since 1.14.4
     */
    public static long getAndAccumulateAtomicLong(AtomicLong count, long operand, LongBinaryOperator function) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        return updatePublishing(count, c -> function.applyAsLong(c, operand), true);
    }

    /**
     * Weaves {@code AtomicLong.accumulateAndGet}, as {@link #getAndUpdateAtomicLong} (#1317).
     *
     * @param count    the atomic the call site invoked
     * @param operand  the function's second argument
     * @param function the accumulator, applied to the current value and {@code operand}
     * @return the updated value
     * @since 1.14.4
     */
    public static long accumulateAndGetAtomicLong(AtomicLong count, long operand, LongBinaryOperator function) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        return updatePublishing(count, c -> function.applyAsLong(c, operand), false);
    }

    /**
     * Weaves {@code AtomicLong.compareAndSet}.
     *
     * @param count the atomic
     * @param expected the expected value
     * @param update the new value
     * @return whether it swapped
     * @since 1.14.1
     */
    public static boolean compareAndSetAtomicLong(AtomicLong count, long expected, long update) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        boolean won = swapValue(NumberIn.COUNTER, count, SLOT_VALUE, expected, update, true, count::get,
                () -> count.compareAndSet(expected, update));
        if (won) {
            HappensBefore.counted(count, SLOT_VALUE, expected, update);
            drainSwapped(count, expected, update);
        }
        return won;
    }

    /**
     * Weaves {@code AtomicLong.weakCompareAndSetPlain}.
     *
     * @param count the atomic
     * @param expected the expected value
     * @param update the new value
     * @return whether it swapped
     * @since 1.14.1
     */
    public static boolean weakCompareAndSetPlainAtomicLong(AtomicLong count, long expected, long update) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        if (count.get() == expected) {
            HappensBefore.raising(count, SLOT_VALUE, expected, update);
        }
        boolean won = count.weakCompareAndSetPlain(expected, update);
        if (won) {
            drainSwapped(count, expected, update);
        }
        return won;
    }

    /**
     * Weaves the deprecated {@code AtomicLong.weakCompareAndSet}, which has plain semantics: it
     * orders and publishes nothing, and is woven so a work-in-progress drain taking through it is
     * seen (#2105), as {@link #weakCompareAndSetPlainAtomicLong}.
     *
     * @param count the atomic
     * @param expected the expected value
     * @param update the new value
     * @return whether it swapped
     */
    @SuppressWarnings("deprecation") // the woven call is the deprecated form, made unchanged
    public static boolean weakCompareAndSetAtomicLong(AtomicLong count, long expected, long update) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        if (count.get() == expected) {
            HappensBefore.raising(count, SLOT_VALUE, expected, update);
        }
        boolean won = count.weakCompareAndSet(expected, update);
        if (won) {
            drainSwapped(count, expected, update);
        }
        return won;
    }

    /**
     * Weaves {@code AtomicLong.weakCompareAndSetVolatile}.
     *
     * @param count the atomic
     * @param expected the expected value
     * @param update the new value
     * @return whether it swapped
     * @since 1.14.1
     */
    public static boolean weakCompareAndSetVolatileAtomicLong(AtomicLong count, long expected, long update) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        boolean won = swapValue(NumberIn.COUNTER, count, SLOT_VALUE, expected, update, true, count::get,
                () -> count.weakCompareAndSetVolatile(expected, update));
        if (won) {
            drainSwapped(count, expected, update);
        }
        return won;
    }

    /**
     * Weaves {@code AtomicInteger.set}; storing 0 releases.
     *
     * @param count the atomic
     * @param value the value stored in {@code count}
     * @since 1.12.1
     */
    public static void setAtomicInteger(AtomicInteger count, int value) {
        AgentConcurrencyUtilHooks.atomicStored(count);
        ControlledSchedule.point();
        if (value == 0) {
            SpinLocks.release(count);
        }
        primitiveSlotStoring(count, value);
        int previous = count.getPlain(); // for the drain gate only: orders nothing
        count.set(value);
        drainSwapped(count, previous, value);
    }

    /**
     * Weaves {@code AtomicInteger.set} whose value was not built from an atomic read (#1187): the
     * store cannot lose an update a read guarded, so it is an update with no read before it, which
     * is {@link #compareAndSetAtomicInteger}'s shape, not a plain store. Still a release on 0.
     *
     * @param count the atomic the call site wrote
     * @param value the value it stored
     */
    public static void setAtomicIntegerUnrelated(AtomicInteger count, int value) {
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        ControlledSchedule.point();
        if (value == 0) {
            SpinLocks.release(count);
        }
        primitiveSlotStoring(count, value);
        int previous = count.getPlain(); // for the drain gate only: orders nothing
        count.set(value);
        drainSwapped(count, previous, value);
    }

    /**
     * Weaves {@code AtomicInteger.incrementAndGet} where no read of its method decides whether it
     * runs (#1611), as {@link #incrementAndGetAtomicInteger} but an update with no check before it:
     * a change counter bumped on every path cannot be the act half of a check-then-act.
     *
     * @param count the atomic the call site invoked
     * @return the updated value
     * @since 1.15.0
     */
    public static int incrementAndGetAtomicIntegerUnrelated(AtomicInteger count) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        int current = addPublishing(count, 1);
        AgentConcurrencyUtilHooks.counterAdded(count, current - 1, 1);
        return current;
    }

    /**
     * Weaves {@code AtomicInteger.getAndIncrement} no read decides (#1611).
     *
     * @param count the atomic the call site invoked
     * @return the previous value
     * @since 1.15.0
     */
    public static int getAndIncrementAtomicIntegerUnrelated(AtomicInteger count) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        int previous = addPublishing(count, 1) - 1;
        AgentConcurrencyUtilHooks.counterAdded(count, previous, 1);
        return previous;
    }

    /**
     * Weaves {@code AtomicInteger.decrementAndGet} no read decides (#1611); a result other than 1
     * releases, as {@link #decrementAndGetAtomicInteger}.
     *
     * @param count the atomic the call site invoked
     * @return the updated value
     * @since 1.15.0
     */
    public static int decrementAndGetAtomicIntegerUnrelated(AtomicInteger count) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        int current = addPublishing(count, -1);
        AgentConcurrencyUtilHooks.counterAdded(count, current + 1, -1);
        if (current != 1) {
            SpinLocks.release(count);
        }
        return current;
    }

    /**
     * Weaves {@code AtomicInteger.getAndDecrement} no read decides (#1611); a result other than 1
     * releases, as {@link #getAndDecrementAtomicInteger}.
     *
     * @param count the atomic the call site invoked
     * @return the previous value
     * @since 1.15.0
     */
    public static int getAndDecrementAtomicIntegerUnrelated(AtomicInteger count) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        int previous = addPublishing(count, -1) + 1;
        AgentConcurrencyUtilHooks.counterAdded(count, previous, -1);
        if (previous != 2) {
            SpinLocks.release(count);
        }
        return previous;
    }

    /**
     * Weaves {@code AtomicInteger.addAndGet} no read decides (#1611); a result other than 1
     * releases, as {@link #addAndGetAtomicInteger}.
     *
     * @param count the atomic the call site invoked
     * @param delta the value to add
     * @return the updated value
     * @since 1.15.0
     */
    public static int addAndGetAtomicIntegerUnrelated(AtomicInteger count, int delta) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        int current = addPublishing(count, delta);
        AgentConcurrencyUtilHooks.counterAdded(count, current - delta, delta);
        if (current != 1) {
            SpinLocks.release(count);
        }
        return current;
    }

    /**
     * Weaves {@code AtomicInteger.getAndAdd} no read decides (#1611); a result other than 1
     * releases, as {@link #getAndAddAtomicInteger}.
     *
     * @param count the atomic the call site invoked
     * @param delta the value to add
     * @return the previous value
     * @since 1.15.0
     */
    public static int getAndAddAtomicIntegerUnrelated(AtomicInteger count, int delta) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        int previous = addPublishing(count, delta) - delta;
        AgentConcurrencyUtilHooks.counterAdded(count, previous, delta);
        if (previous + delta != 1) {
            SpinLocks.release(count);
        }
        return previous;
    }

    /**
     * Weaves {@code AtomicLong.incrementAndGet} no read decides (#1611), as
     * {@link #incrementAndGetAtomicIntegerUnrelated}.
     *
     * @param count the atomic the call site invoked
     * @return the updated value
     * @since 1.15.0
     */
    public static long incrementAndGetAtomicLongUnrelated(AtomicLong count) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        return addPublishing(count, 1L);
    }

    /**
     * Weaves {@code AtomicLong.getAndIncrement} no read decides (#1611).
     *
     * @param count the atomic the call site invoked
     * @return the previous value
     * @since 1.15.0
     */
    public static long getAndIncrementAtomicLongUnrelated(AtomicLong count) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        return addPublishing(count, 1L) - 1L;
    }

    /**
     * Weaves {@code AtomicLong.decrementAndGet} no read decides (#1611).
     *
     * @param count the atomic the call site invoked
     * @return the updated value
     * @since 1.15.0
     */
    public static long decrementAndGetAtomicLongUnrelated(AtomicLong count) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        return addPublishing(count, -1L);
    }

    /**
     * Weaves {@code AtomicLong.getAndDecrement} no read decides (#1611).
     *
     * @param count the atomic the call site invoked
     * @return the previous value
     * @since 1.15.0
     */
    public static long getAndDecrementAtomicLongUnrelated(AtomicLong count) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        return addPublishing(count, -1L) + 1L;
    }

    /**
     * Weaves {@code AtomicLong.addAndGet} no read decides (#1611).
     *
     * @param count the atomic the call site invoked
     * @param delta the value to add
     * @return the updated value
     * @since 1.15.0
     */
    public static long addAndGetAtomicLongUnrelated(AtomicLong count, long delta) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        return addPublishing(count, delta);
    }

    /**
     * Weaves {@code AtomicLong.getAndAdd} no read decides (#1611).
     *
     * @param count the atomic the call site invoked
     * @param delta the value to add
     * @return the previous value
     * @since 1.15.0
     */
    public static long getAndAddAtomicLongUnrelated(AtomicLong count, long delta) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        return addPublishing(count, delta) - delta;
    }

    // ---- Updates no read of their method decides, on a field slot (#1654) ---------------------
    //
    // Each twin ends this thread's pending read of the slot as a swap, then runs the hook it
    // twins, whose check-then-act test then finds no read to pair with. The weaver names the twin
    // by appending "Unrelated" to the hook and calls it with the hook's own descriptor.

    /**
     * Weaves {@code AtomicIntegerFieldUpdater.incrementAndGet} no read of its method decides (#1654), as {@link #incrementAndGetIntUpdater} after ending the
     * thread's read of the slot.
     *
     * @param updater the updater the call site invoked
     * @param receiver the object whose field the slot is
     * @return what {@link #incrementAndGetIntUpdater} returns
     * @since 1.15.0
     */
    public static int incrementAndGetIntUpdaterUnrelated(AtomicIntegerFieldUpdater<?> updater, Object receiver) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.fieldOf(updater));
        return incrementAndGetIntUpdater(updater, receiver);
    }

    /**
     * Weaves {@code AtomicIntegerFieldUpdater.getAndIncrement} no read of its method decides (#1654), as {@link #getAndIncrementIntUpdater} after ending the
     * thread's read of the slot.
     *
     * @param updater the updater the call site invoked
     * @param receiver the object whose field the slot is
     * @return what {@link #getAndIncrementIntUpdater} returns
     * @since 1.15.0
     */
    public static int getAndIncrementIntUpdaterUnrelated(AtomicIntegerFieldUpdater<?> updater, Object receiver) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.fieldOf(updater));
        return getAndIncrementIntUpdater(updater, receiver);
    }

    /**
     * Weaves {@code AtomicIntegerFieldUpdater.decrementAndGet} no read of its method decides (#1654), as {@link #decrementAndGetIntUpdater} after ending the
     * thread's read of the slot.
     *
     * @param updater the updater the call site invoked
     * @param receiver the object whose field the slot is
     * @return what {@link #decrementAndGetIntUpdater} returns
     * @since 1.15.0
     */
    public static int decrementAndGetIntUpdaterUnrelated(AtomicIntegerFieldUpdater<?> updater, Object receiver) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.fieldOf(updater));
        return decrementAndGetIntUpdater(updater, receiver);
    }

    /**
     * Weaves {@code AtomicIntegerFieldUpdater.getAndDecrement} no read of its method decides (#1654), as {@link #getAndDecrementIntUpdater} after ending the
     * thread's read of the slot.
     *
     * @param updater the updater the call site invoked
     * @param receiver the object whose field the slot is
     * @return what {@link #getAndDecrementIntUpdater} returns
     * @since 1.15.0
     */
    public static int getAndDecrementIntUpdaterUnrelated(AtomicIntegerFieldUpdater<?> updater, Object receiver) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.fieldOf(updater));
        return getAndDecrementIntUpdater(updater, receiver);
    }

    /**
     * Weaves {@code AtomicIntegerFieldUpdater.addAndGet} no read of its method decides (#1654), as {@link #addAndGetIntUpdater} after ending the
     * thread's read of the slot.
     *
     * @param updater the updater the call site invoked
     * @param receiver the object whose field the slot is
     * @param delta the value to add
     * @return what {@link #addAndGetIntUpdater} returns
     * @since 1.15.0
     */
    public static int addAndGetIntUpdaterUnrelated(AtomicIntegerFieldUpdater<?> updater, Object receiver, int delta) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.fieldOf(updater));
        return addAndGetIntUpdater(updater, receiver, delta);
    }

    /**
     * Weaves {@code AtomicIntegerFieldUpdater.getAndAdd} no read of its method decides (#1654), as {@link #getAndAddIntUpdater} after ending the
     * thread's read of the slot.
     *
     * @param updater the updater the call site invoked
     * @param receiver the object whose field the slot is
     * @param delta the value to add
     * @return what {@link #getAndAddIntUpdater} returns
     * @since 1.15.0
     */
    public static int getAndAddIntUpdaterUnrelated(AtomicIntegerFieldUpdater<?> updater, Object receiver, int delta) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.fieldOf(updater));
        return getAndAddIntUpdater(updater, receiver, delta);
    }

    /**
     * Weaves {@code AtomicLongFieldUpdater.incrementAndGet} no read of its method decides (#1654), as {@link #incrementAndGetLongUpdater} after ending the
     * thread's read of the slot.
     *
     * @param updater the updater the call site invoked
     * @param receiver the object whose field the slot is
     * @return what {@link #incrementAndGetLongUpdater} returns
     * @since 1.15.0
     */
    public static long incrementAndGetLongUpdaterUnrelated(AtomicLongFieldUpdater<?> updater, Object receiver) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.longFieldOf(updater));
        return incrementAndGetLongUpdater(updater, receiver);
    }

    /**
     * Weaves {@code AtomicLongFieldUpdater.getAndIncrement} no read of its method decides (#1654), as {@link #getAndIncrementLongUpdater} after ending the
     * thread's read of the slot.
     *
     * @param updater the updater the call site invoked
     * @param receiver the object whose field the slot is
     * @return what {@link #getAndIncrementLongUpdater} returns
     * @since 1.15.0
     */
    public static long getAndIncrementLongUpdaterUnrelated(AtomicLongFieldUpdater<?> updater, Object receiver) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.longFieldOf(updater));
        return getAndIncrementLongUpdater(updater, receiver);
    }

    /**
     * Weaves {@code AtomicLongFieldUpdater.decrementAndGet} no read of its method decides (#1654), as {@link #decrementAndGetLongUpdater} after ending the
     * thread's read of the slot.
     *
     * @param updater the updater the call site invoked
     * @param receiver the object whose field the slot is
     * @return what {@link #decrementAndGetLongUpdater} returns
     * @since 1.15.0
     */
    public static long decrementAndGetLongUpdaterUnrelated(AtomicLongFieldUpdater<?> updater, Object receiver) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.longFieldOf(updater));
        return decrementAndGetLongUpdater(updater, receiver);
    }

    /**
     * Weaves {@code AtomicLongFieldUpdater.getAndDecrement} no read of its method decides (#1654), as {@link #getAndDecrementLongUpdater} after ending the
     * thread's read of the slot.
     *
     * @param updater the updater the call site invoked
     * @param receiver the object whose field the slot is
     * @return what {@link #getAndDecrementLongUpdater} returns
     * @since 1.15.0
     */
    public static long getAndDecrementLongUpdaterUnrelated(AtomicLongFieldUpdater<?> updater, Object receiver) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.longFieldOf(updater));
        return getAndDecrementLongUpdater(updater, receiver);
    }

    /**
     * Weaves {@code AtomicLongFieldUpdater.addAndGet} no read of its method decides (#1654), as {@link #addAndGetLongUpdater} after ending the
     * thread's read of the slot.
     *
     * @param updater the updater the call site invoked
     * @param receiver the object whose field the slot is
     * @param delta the value to add
     * @return what {@link #addAndGetLongUpdater} returns
     * @since 1.15.0
     */
    public static long addAndGetLongUpdaterUnrelated(AtomicLongFieldUpdater<?> updater, Object receiver, long delta) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.longFieldOf(updater));
        return addAndGetLongUpdater(updater, receiver, delta);
    }

    /**
     * Weaves {@code AtomicLongFieldUpdater.getAndAdd} no read of its method decides (#1654), as {@link #getAndAddLongUpdater} after ending the
     * thread's read of the slot.
     *
     * @param updater the updater the call site invoked
     * @param receiver the object whose field the slot is
     * @param delta the value to add
     * @return what {@link #getAndAddLongUpdater} returns
     * @since 1.15.0
     */
    public static long getAndAddLongUpdaterUnrelated(AtomicLongFieldUpdater<?> updater, Object receiver, long delta) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.longFieldOf(updater));
        return getAndAddLongUpdater(updater, receiver, delta);
    }

    /**
     * Weaves an {@code int} {@code VarHandle.getAndAdd} no read of its method decides (#1654), as {@link #getAndAddInt} after ending the
     * thread's read of the slot.
     *
     * @param handle the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @param delta the value to add
     * @return what {@link #getAndAddInt} returns
     * @since 1.15.0
     */
    public static int getAndAddIntUnrelated(VarHandle handle, Object receiver, int delta) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.fieldOf(handle));
        return getAndAddInt(handle, receiver, delta);
    }

    /**
     * Weaves an {@code int} {@code VarHandle.getAndAddAcquire} no read of its method decides (#1654), as {@link #getAndAddAcquireInt} after ending the
     * thread's read of the slot.
     *
     * @param handle the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @param delta the value to add
     * @return what {@link #getAndAddAcquireInt} returns
     * @since 1.15.0
     */
    public static int getAndAddAcquireIntUnrelated(VarHandle handle, Object receiver, int delta) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.fieldOf(handle));
        return getAndAddAcquireInt(handle, receiver, delta);
    }

    /**
     * Weaves an {@code int} {@code VarHandle.getAndAddRelease} no read of its method decides (#1654), as {@link #getAndAddReleaseInt} after ending the
     * thread's read of the slot.
     *
     * @param handle the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @param delta the value to add
     * @return what {@link #getAndAddReleaseInt} returns
     * @since 1.15.0
     */
    public static int getAndAddReleaseIntUnrelated(VarHandle handle, Object receiver, int delta) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.fieldOf(handle));
        return getAndAddReleaseInt(handle, receiver, delta);
    }

    /**
     * Weaves a {@code long} {@code VarHandle.getAndAdd} no read of its method decides (#1654), as {@link #getAndAddLong} after ending the
     * thread's read of the slot.
     *
     * @param handle the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @param delta the value to add
     * @return what {@link #getAndAddLong} returns
     * @since 1.15.0
     */
    public static long getAndAddLongUnrelated(VarHandle handle, Object receiver, long delta) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, ReferenceSlots.fieldOf(handle));
        return getAndAddLong(handle, receiver, delta);
    }

    /**
     * Weaves a {@code long} {@code VarHandle.getAndAddAcquire} no read of its method decides (#1654), as {@link #getAndAddAcquireLong} after ending the
     * thread's read of the slot.
     *
     * @param handle the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @param delta the value to add
     * @return what {@link #getAndAddAcquireLong} returns
     * @since 1.15.0
     */
    public static long getAndAddAcquireLongUnrelated(VarHandle handle, Object receiver, long delta) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, ReferenceSlots.fieldOf(handle));
        return getAndAddAcquireLong(handle, receiver, delta);
    }

    /**
     * Weaves a {@code long} {@code VarHandle.getAndAddRelease} no read of its method decides (#1654), as {@link #getAndAddReleaseLong} after ending the
     * thread's read of the slot.
     *
     * @param handle the handle the call site invoked
     * @param receiver the object whose field the slot is
     * @param delta the value to add
     * @return what {@link #getAndAddReleaseLong} returns
     * @since 1.15.0
     */
    public static long getAndAddReleaseLongUnrelated(VarHandle handle, Object receiver, long delta) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, ReferenceSlots.fieldOf(handle));
        return getAndAddReleaseLong(handle, receiver, delta);
    }

    /**
     * Weaves {@code AtomicInteger.lazySet}; storing 0 releases.
     *
     * @param count the atomic
     * @param value the value stored in {@code count}
     * @since 1.12.1
     */
    public static void lazySetAtomicInteger(AtomicInteger count, int value) {
        AgentConcurrencyUtilHooks.atomicStored(count);
        ControlledSchedule.point();
        if (value == 0) {
            SpinLocks.release(count);
        }
        primitiveSlotStoring(count, value);
        int previous = count.getPlain(); // for the drain gate only: orders nothing
        count.lazySet(value);
        drainSwapped(count, previous, value);
    }

    // ---- Releases through the value-returning forms (#658) --------------------------------------
    //
    // A holder that ended its hold through one of these used to be invisible: a contender that had
    // just read the flag locked could land its swap before the stale hold was re-confirmed, and the
    // old holder then passed re-confirmation until the contender wrote its stamp (#658). Each hook
    // performs the original operation first and returns its result unchanged, then releases on the
    // calling thread when the operation left the flag at anything but the locked value. Releasing
    // after the operation opens no window of its own: the releasing thread is inside the hook, so
    // it records no access between the two, and a release only ever clears this thread's own hold.

    /**
     * Weaves {@code VarHandle.getAndSet} on an {@code int} field; storing anything but 1 releases (#658).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field is written
     * @param value    the value to store
     * @return the previous value
     * @since 1.12.1
     */
    public static int getAndSetInt(VarHandle handle, Object receiver, int value) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.fieldOf(handle));
        ControlledSchedule.point();
        handleStoring(handle, receiver, value);
        int previous = (int) handle.withInvokeBehavior().getAndSet(receiver, value);
        handleLoaded(handle, receiver, previous);
        if (value != 1) {
            releaseIfSpinLockField(handle, receiver);
        }
        return previous;
    }

    /**
     * Weaves {@code VarHandle.getAndAdd} on an {@code int} field; a result other than 1 releases (#658).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field is written
     * @param delta    the value to add
     * @return the previous value
     * @since 1.12.1
     */
    public static int getAndAddInt(VarHandle handle, Object receiver, int delta) {
        AgentConcurrencyUtilHooks.updaterIncremented(receiver, SpinLocks.fieldOf(handle));
        ControlledSchedule.point();
        String field = handle.varType() == int.class && receiver != null ? SpinLocks.fieldOf(handle) : null;
        int previous = field == null
                ? (int) handle.withInvokeBehavior().getAndAdd(receiver, delta)
                : handleUpdatePublishing(handle, receiver, field, HANDLE_ADD, delta);
        if (previous + delta != 1) {
            releaseIfSpinLockField(handle, receiver);
        }
        return previous;
    }

    /**
     * Weaves {@code VarHandle.compareAndExchange} on an {@code int} field; a won exchange to
     * anything but 1 releases (#658).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field is swapped
     * @param expected the value the field must hold
     * @param update   the value to store
     * @return the witness value
     * @since 1.12.1
     */
    public static int compareAndExchangeInt(VarHandle handle, Object receiver, int expected,
                                            int update) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.fieldOf(handle));
        ControlledSchedule.point();
        if (handle.varType().isAssignableFrom(Integer.class)) {
            return asInt(exchangeBoxed(handle, receiver, SpinLocks.fieldOf(handle), expected, update, "compareAndExchange"));
        }
        int witness = (int) exchangeValue(NumberIn.HANDLED_FIELD, receiver, SpinLocks.fieldOf(handle), expected, update, true,
                intSlot(handle, receiver),
                () -> (int) handle.withInvokeBehavior().compareAndExchange(receiver, expected, update));
        if (witness == expected) {
            releaseUnlessLocked(handle, receiver, update);
        }
        return witness;
    }

    /**
     * Weaves {@code VarHandle.weakCompareAndSet} on an {@code int} field; a won swap to anything
     * but 1 releases (#658).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field is swapped
     * @param expected the value the field must hold
     * @param update   the value to store
     * @return whether the swap happened
     * @since 1.12.1
     */
    public static boolean weakCompareAndSetInt(VarHandle handle, Object receiver, int expected,
                                               int update) {
        if (handle.varType() == long.class) {
            return weakCompareAndSetLong(handle, receiver, expected, update);
        }
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.fieldOf(handle));
        ControlledSchedule.point();
        boolean won = swapValue(NumberIn.HANDLED_FIELD, receiver, SpinLocks.fieldOf(handle), expected, update, true, intSlot(handle, receiver),
                () -> handle.withInvokeBehavior().weakCompareAndSet(receiver, expected, update));
        if (won && update != 1) {
            releaseIfSpinLockField(handle, receiver);
        }
        return won;
    }

    /**
     * Weaves {@code VarHandle.weakCompareAndSetPlain} on an {@code int} field; a won swap to
     * anything but 1 releases (#658).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field is swapped
     * @param expected the value the field must hold
     * @param update   the value to store
     * @return whether the swap happened
     * @since 1.12.1
     */
    public static boolean weakCompareAndSetPlainInt(VarHandle handle, Object receiver, int expected,
                                                    int update) {
        if (handle.varType() == long.class) {
            return weakCompareAndSetPlainLong(handle, receiver, expected, update);
        }
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.fieldOf(handle));
        ControlledSchedule.point();
        boolean won = handle.withInvokeBehavior().weakCompareAndSetPlain(receiver, expected, update);
        if (won && update != 1) {
            releaseIfSpinLockField(handle, receiver);
        }
        return won;
    }

    /**
     * Weaves {@code AtomicIntegerFieldUpdater.getAndSet}; storing anything but 1 releases (#658).
     *
     * @param updater  the updater the call site invoked
     * @param receiver the object whose field is written
     * @param value    the value to store
     * @return the previous value
     * @since 1.12.1
     */
    public static int getAndSetIntUpdater(AtomicIntegerFieldUpdater<?> updater, Object receiver,
                                          int value) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.fieldOf(updater));
        ControlledSchedule.point();
        String field = SpinLocks.fieldOf(updater);
        updaterStoring(receiver, field, value);
        int previous = erased(updater).getAndSet(receiver, value);
        updaterLoaded(receiver, field, previous);
        drainFieldSwapped(receiver, updater, previous, value);
        if (value != 1) {
            releaseIfSpinLockField(updater, receiver);
        }
        return previous;
    }

    /**
     * Weaves {@code AtomicIntegerFieldUpdater.getAndAdd}; a result other than 1 releases (#658).
     *
     * @param updater  the updater the call site invoked
     * @param receiver the object whose field is written
     * @param delta    the value to add
     * @return the previous value
     * @since 1.12.1
     */
    public static int getAndAddIntUpdater(AtomicIntegerFieldUpdater<?> updater, Object receiver,
                                          int delta) {
        AgentConcurrencyUtilHooks.updaterIncremented(receiver, SpinLocks.fieldOf(updater));
        ControlledSchedule.point();
        int previous = updaterAddPublishing(erased(updater), receiver, SpinLocks.fieldOf(updater), delta, true);
        if (previous + delta != 1) {
            releaseIfSpinLockField(updater, receiver);
        }
        return previous;
    }

    /**
     * Weaves {@code AtomicIntegerFieldUpdater.get}, a volatile read and the check half of a
     * check-then-act on the field, as {@link #getAtomicInteger} is on an atomic (#1275).
     *
     * @param updater  the updater the call site invoked
     * @param receiver the object whose field is read
     * @return the field's value
     * @since 1.14.4
     */
    public static int getIntUpdater(AtomicIntegerFieldUpdater<?> updater, Object receiver) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.updaterRead(receiver, SpinLocks.fieldOf(updater));
        int value = erased(updater).get(receiver);
        updaterLoaded(receiver, SpinLocks.fieldOf(updater), value);
        return value;
    }

    /**
     * Weaves {@code AtomicIntegerFieldUpdater.incrementAndGet}, the act half of a check-then-act
     * on the field (#1275); a result other than 1 releases, as {@link #addAndGetIntUpdater}.
     *
     * @param updater  the updater the call site invoked
     * @param receiver the object whose field is written
     * @return the updated value
     * @since 1.14.4
     */
    public static int incrementAndGetIntUpdater(AtomicIntegerFieldUpdater<?> updater, Object receiver) {
        AgentConcurrencyUtilHooks.updaterIncremented(receiver, SpinLocks.fieldOf(updater));
        ControlledSchedule.point();
        int current = updaterAddPublishing(erased(updater), receiver, SpinLocks.fieldOf(updater), 1, false);
        if (current != 1) {
            releaseIfSpinLockField(updater, receiver);
        }
        return current;
    }

    /**
     * Weaves {@code AtomicIntegerFieldUpdater.getAndIncrement}, as
     * {@link #incrementAndGetIntUpdater} (#1275).
     *
     * @param updater  the updater the call site invoked
     * @param receiver the object whose field is written
     * @return the previous value
     * @since 1.14.4
     */
    public static int getAndIncrementIntUpdater(AtomicIntegerFieldUpdater<?> updater, Object receiver) {
        AgentConcurrencyUtilHooks.updaterIncremented(receiver, SpinLocks.fieldOf(updater));
        ControlledSchedule.point();
        int previous = updaterAddPublishing(erased(updater), receiver, SpinLocks.fieldOf(updater), 1, true);
        if (previous + 1 != 1) {
            releaseIfSpinLockField(updater, receiver);
        }
        return previous;
    }

    /**
     * Weaves {@code AtomicIntegerFieldUpdater.addAndGet}; a result other than 1 releases (#658).
     *
     * @param updater  the updater the call site invoked
     * @param receiver the object whose field is written
     * @param delta    the value to add
     * @return the updated value
     * @since 1.12.1
     */
    public static int addAndGetIntUpdater(AtomicIntegerFieldUpdater<?> updater, Object receiver,
                                          int delta) {
        AgentConcurrencyUtilHooks.updaterIncremented(receiver, SpinLocks.fieldOf(updater));
        ControlledSchedule.point();
        int current = updaterAddPublishing(erased(updater), receiver, SpinLocks.fieldOf(updater), delta, false);
        if (current != 1) {
            releaseIfSpinLockField(updater, receiver);
        }
        return current;
    }

    /**
     * Weaves {@code AtomicIntegerFieldUpdater.getAndDecrement}; a result other than 1 releases (#658).
     *
     * @param updater  the updater the call site invoked
     * @param receiver the object whose field is written
     * @return the previous value
     * @since 1.12.1
     */
    public static int getAndDecrementIntUpdater(AtomicIntegerFieldUpdater<?> updater,
                                                Object receiver) {
        AgentConcurrencyUtilHooks.updaterIncremented(receiver, SpinLocks.fieldOf(updater));
        ControlledSchedule.point();
        int previous = updaterAddPublishing(erased(updater), receiver, SpinLocks.fieldOf(updater), -1, true);
        if (previous != 2) {
            releaseIfSpinLockField(updater, receiver);
        }
        return previous;
    }

    /**
     * Weaves {@code AtomicIntegerFieldUpdater.decrementAndGet}; a result other than 1 releases (#658).
     *
     * @param updater  the updater the call site invoked
     * @param receiver the object whose field is written
     * @return the updated value
     * @since 1.12.1
     */
    public static int decrementAndGetIntUpdater(AtomicIntegerFieldUpdater<?> updater,
                                                Object receiver) {
        AgentConcurrencyUtilHooks.updaterIncremented(receiver, SpinLocks.fieldOf(updater));
        ControlledSchedule.point();
        int current = updaterAddPublishing(erased(updater), receiver, SpinLocks.fieldOf(updater), -1, false);
        if (current != 1) {
            releaseIfSpinLockField(updater, receiver);
        }
        return current;
    }

    /**
     * Weaves {@code AtomicIntegerFieldUpdater.weakCompareAndSet}; a won swap to anything but 1
     * releases (#658).
     *
     * @param updater  the updater the call site invoked
     * @param receiver the object whose field is swapped
     * @param expected the value the field must hold
     * @param update   the value to store
     * @return whether the swap happened
     * @since 1.12.1
     */
    public static boolean weakCompareAndSetIntUpdater(AtomicIntegerFieldUpdater<?> updater,
                                                      Object receiver, int expected, int update) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.fieldOf(updater));
        ControlledSchedule.point();
        if (erased(updater).get(receiver) == expected) {
            HappensBefore.raising(receiver, SpinLocks.fieldOf(updater), expected, update);
        }
        boolean won = erased(updater).weakCompareAndSet(receiver, expected, update);
        if (won) {
            drainFieldSwapped(receiver, updater, expected, update);
        }
        if (won && update != 1) {
            releaseIfSpinLockField(updater, receiver);
        }
        return won;
    }

    /**
     * Weaves {@code AtomicInteger.getAndSet}; storing anything but 1 releases (#658).
     *
     * @param count the atomic the call site invoked
     * @param value the value to store
     * @return the previous value
     * @since 1.12.1
     */
    public static int getAndSetAtomicInteger(AtomicInteger count, int value) {
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        ControlledSchedule.point();
        primitiveSlotStoring(count, value);
        int previous = count.getAndSet(value);
        HappensBefore.acquireVolatile(count, SLOT_VALUE, previous);
        drainSwapped(count, previous, value);
        if (value != 1) {
            SpinLocks.release(count);
        }
        return previous;
    }

    /**
     * Weaves {@code AtomicInteger.getAndAdd}; a result other than 1 releases (#658).
     *
     * @param count the atomic the call site invoked
     * @param delta the value to add
     * @return the previous value
     * @since 1.12.1
     */
    public static int getAndAddAtomicInteger(AtomicInteger count, int delta) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicIncremented(count);
        int previous = addPublishing(count, delta) - delta;
        AgentConcurrencyUtilHooks.counterAdded(count, previous, delta);
        if (previous + delta != 1) {
            SpinLocks.release(count);
        }
        return previous;
    }

    /**
     * Weaves {@code AtomicInteger.addAndGet}; a result other than 1 releases (#658).
     *
     * @param count the atomic the call site invoked
     * @param delta the value to add
     * @return the updated value
     * @since 1.12.1
     */
    public static int addAndGetAtomicInteger(AtomicInteger count, int delta) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicIncremented(count);
        int current = addPublishing(count, delta);
        AgentConcurrencyUtilHooks.counterAdded(count, current - delta, delta);
        if (current != 1) {
            SpinLocks.release(count);
        }
        return current;
    }

    /**
     * Weaves {@code AtomicInteger.getAndDecrement}; a result other than 1 releases (#658).
     *
     * @param count the atomic the call site invoked
     * @return the previous value
     * @since 1.12.1
     */
    public static int getAndDecrementAtomicInteger(AtomicInteger count) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicIncremented(count);
        int previous = addPublishing(count, -1) + 1;
        AgentConcurrencyUtilHooks.counterAdded(count, previous, -1);
        if (previous != 2) {
            SpinLocks.release(count);
        }
        return previous;
    }

    /**
     * Weaves {@code AtomicInteger.decrementAndGet}; a result other than 1 releases (#658).
     *
     * @param count the atomic the call site invoked
     * @return the updated value
     * @since 1.12.1
     */
    public static int decrementAndGetAtomicInteger(AtomicInteger count) {
        ControlledSchedule.point();
        AgentConcurrencyUtilHooks.atomicIncremented(count);
        int current = addPublishing(count, -1);
        AgentConcurrencyUtilHooks.counterAdded(count, current + 1, -1);
        if (current != 1) {
            SpinLocks.release(count);
        }
        return current;
    }

    /**
     * Weaves {@code AtomicInteger.compareAndExchange}; a won exchange to anything but 1 releases (#658).
     *
     * @param count    the atomic the call site invoked
     * @param expected the value it must hold
     * @param update   the value to store
     * @return the witness value
     * @since 1.12.1
     */
    public static int compareAndExchangeAtomicInteger(AtomicInteger count, int expected, int update) {
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        ControlledSchedule.point();
        int witness = (int) exchangeValue(NumberIn.COUNTER, count, SLOT_VALUE, expected, update, true, count::get,
                () -> count.compareAndExchange(expected, update));
        if (witness == expected) {
            drainSwapped(count, expected, update);
        }
        if (witness == expected && update != 1) {
            SpinLocks.release(count);
        }
        return witness;
    }

    /**
     * Weaves {@code AtomicInteger.weakCompareAndSetPlain}; a won swap to anything but 1 releases (#658).
     *
     * @param count    the atomic the call site invoked
     * @param expected the value it must hold
     * @param update   the value to store
     * @return whether the swap happened
     * @since 1.12.1
     */
    public static boolean weakCompareAndSetPlainAtomicInteger(AtomicInteger count, int expected,
                                                              int update) {
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        ControlledSchedule.point();
        if (count.get() == expected) {
            HappensBefore.raising(count, SLOT_VALUE, expected, update);
        }
        boolean won = count.weakCompareAndSetPlain(expected, update);
        if (won) {
            drainSwapped(count, expected, update);
        }
        if (won && update != 1) {
            SpinLocks.release(count);
        }
        return won;
    }

    /**
     * Weaves {@code AtomicInteger.weakCompareAndSetVolatile}; a won swap to anything but 1
     * releases (#658).
     *
     * @param count    the atomic the call site invoked
     * @param expected the value it must hold
     * @param update   the value to store
     * @return whether the swap happened
     * @since 1.12.1
     */
    public static boolean weakCompareAndSetVolatileAtomicInteger(AtomicInteger count, int expected,
                                                                 int update) {
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        ControlledSchedule.point();
        boolean won = swapValue(NumberIn.COUNTER, count, SLOT_VALUE, expected, update, true, count::get,
                () -> count.weakCompareAndSetVolatile(expected, update));
        if (won) {
            drainSwapped(count, expected, update);
        }
        if (won && update != 1) {
            SpinLocks.release(count);
        }
        return won;
    }

    /**
     * Weaves {@code AtomicBoolean.compareAndExchange}; a won exchange to {@code false} releases (#658).
     *
     * @param flag     the atomic the call site invoked
     * @param expected the value it must hold
     * @param update   the value to store
     * @return the witness value
     * @since 1.12.1
     */
    public static boolean compareAndExchangeAtomicBoolean(AtomicBoolean flag, boolean expected,
                                                          boolean update) {
        ControlledSchedule.point();
        boolean witness = exchangeValue(NumberIn.ATOMIC, flag, SLOT_VALUE, expected ? 1 : 0, update ? 1 : 0, true, () -> flag.get() ? 1 : 0,
                () -> flag.compareAndExchange(expected, update) ? 1 : 0) != 0L;
        if (witness == expected && !update) {
            SpinLocks.release(flag);
        }
        return witness;
    }

    /**
     * Weaves {@code AtomicBoolean.weakCompareAndSetPlain}; a won swap to {@code false} releases (#658).
     *
     * @param flag     the atomic the call site invoked
     * @param expected the value it must hold
     * @param update   the value to store
     * @return whether the swap happened
     * @since 1.12.1
     */
    public static boolean weakCompareAndSetPlainAtomicBoolean(AtomicBoolean flag, boolean expected,
                                                              boolean update) {
        ControlledSchedule.point();
        boolean won = flag.weakCompareAndSetPlain(expected, update);
        if (won && !update) {
            SpinLocks.release(flag);
        }
        return won;
    }

    /**
     * Weaves {@code AtomicBoolean.weakCompareAndSetVolatile}; a won swap to {@code false} releases (#658).
     *
     * @param flag     the atomic the call site invoked
     * @param expected the value it must hold
     * @param update   the value to store
     * @return whether the swap happened
     * @since 1.12.1
     */
    public static boolean weakCompareAndSetVolatileAtomicBoolean(AtomicBoolean flag,
                                                                 boolean expected, boolean update) {
        ControlledSchedule.point();
        boolean won = swapValue(NumberIn.ATOMIC, flag, SLOT_VALUE, expected ? 1 : 0, update ? 1 : 0, true, () -> flag.get() ? 1 : 0,
                () -> flag.weakCompareAndSetVolatile(expected, update));
        if (won && !update) {
            SpinLocks.release(flag);
        }
        return won;
    }

    // ---- Releases through the remaining int forms (#667) ----------------------------------------
    //
    // The same contract as the #658 hooks above: perform the original operation, return its result
    // unchanged, and release on the calling thread when the operation left the flag at anything
    // but the locked value. A release only ever clears this thread's own hold, so reading "not
    // locked" wrongly can only end a hold early, which reports rather than hides.

    /**
     * Weaves {@code VarHandle.getAndSetAcquire} on an {@code int} field; storing anything but 1 releases (#667).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field is written
     * @param value    the value to store
     * @return the previous value
     * @since 1.12.2
     */
    public static int getAndSetAcquireInt(VarHandle handle, Object receiver, int value) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.fieldOf(handle));
        ControlledSchedule.point();
        int previous = (int) handle.withInvokeBehavior().getAndSetAcquire(receiver, value);
        handleLoaded(handle, receiver, previous);
        releaseUnlessLocked(handle, receiver, value);
        return previous;
    }

    /**
     * Weaves {@code VarHandle.getAndSetRelease} on an {@code int} field; storing anything but 1 releases (#667).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field is written
     * @param value    the value to store
     * @return the previous value
     * @since 1.12.2
     */
    public static int getAndSetReleaseInt(VarHandle handle, Object receiver, int value) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.fieldOf(handle));
        ControlledSchedule.point();
        handleStoring(handle, receiver, value);
        int previous = (int) handle.withInvokeBehavior().getAndSetRelease(receiver, value);
        releaseUnlessLocked(handle, receiver, value);
        return previous;
    }

    /**
     * Weaves {@code VarHandle.getAndAddAcquire} on an {@code int} field; a result other than 1 releases (#667).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field is written
     * @param delta    the value to add
     * @return the previous value
     * @since 1.12.2
     */
    public static int getAndAddAcquireInt(VarHandle handle, Object receiver, int delta) {
        AgentConcurrencyUtilHooks.updaterIncremented(receiver, SpinLocks.fieldOf(handle));
        ControlledSchedule.point();
        int previous = (int) handle.withInvokeBehavior().getAndAddAcquire(receiver, delta);
        releaseUnlessLocked(handle, receiver, previous + delta);
        return previous;
    }

    /**
     * Weaves {@code VarHandle.getAndAddRelease} on an {@code int} field; a result other than 1 releases (#667).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field is written
     * @param delta    the value to add
     * @return the previous value
     * @since 1.12.2
     */
    public static int getAndAddReleaseInt(VarHandle handle, Object receiver, int delta) {
        AgentConcurrencyUtilHooks.updaterIncremented(receiver, SpinLocks.fieldOf(handle));
        ControlledSchedule.point();
        String field = handle.varType() == int.class && receiver != null ? SpinLocks.fieldOf(handle) : null;
        int previous = field == null
                ? (int) handle.withInvokeBehavior().getAndAddRelease(receiver, delta)
                : handleUpdatePublishing(handle, receiver, field, HANDLE_ADD, delta);
        releaseUnlessLocked(handle, receiver, previous + delta);
        return previous;
    }

    /**
     * Weaves {@code VarHandle.compareAndExchangeAcquire} on an {@code int} field; a won exchange to
     * anything but 1 releases (#667).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field is swapped
     * @param expected the value the field must hold
     * @param update   the value to store
     * @return the witness value
     * @since 1.12.2
     */
    public static int compareAndExchangeAcquireInt(VarHandle handle, Object receiver, int expected,
                                                   int update) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.fieldOf(handle));
        ControlledSchedule.point();
        int witness = (int) handle.withInvokeBehavior()
                .compareAndExchangeAcquire(receiver, expected, update);
        handleLoaded(handle, receiver, witness);
        if (witness == expected) {
            releaseUnlessLocked(handle, receiver, update);
        }
        return witness;
    }

    /**
     * Weaves {@code VarHandle.compareAndExchangeRelease} on an {@code int} field; a won exchange to
     * anything but 1 releases (#667).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field is swapped
     * @param expected the value the field must hold
     * @param update   the value to store
     * @return the witness value
     * @since 1.12.2
     */
    public static int compareAndExchangeReleaseInt(VarHandle handle, Object receiver, int expected,
                                                   int update) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.fieldOf(handle));
        ControlledSchedule.point();
        if (handle.varType().isAssignableFrom(Integer.class)) {
            return asInt(exchangeBoxed(handle, receiver, SpinLocks.fieldOf(handle), expected, update, "compareAndExchangeRelease"));
        }
        int witness = (int) exchangeValue(NumberIn.HANDLED_FIELD, receiver, SpinLocks.fieldOf(handle), expected, update, false, intSlot(handle, receiver),
                () -> (int) handle.withInvokeBehavior().compareAndExchangeRelease(receiver, expected, update));
        if (witness == expected) {
            releaseUnlessLocked(handle, receiver, update);
        }
        return witness;
    }

    /**
     * Weaves {@code VarHandle.weakCompareAndSetAcquire} on an {@code int} field; a won swap to
     * anything but 1 releases (#667).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field is swapped
     * @param expected the value the field must hold
     * @param update   the value to store
     * @return whether the swap happened
     * @since 1.12.2
     */
    public static boolean weakCompareAndSetAcquireInt(VarHandle handle, Object receiver, int expected,
                                                      int update) {
        if (handle.varType() == long.class) {
            return weakCompareAndSetAcquireLong(handle, receiver, expected, update);
        }
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.fieldOf(handle));
        ControlledSchedule.point();
        boolean won = handle.withInvokeBehavior().weakCompareAndSetAcquire(receiver, expected, update);
        if (won) {
            handleLoaded(handle, receiver, expected);
            releaseUnlessLocked(handle, receiver, update);
        }
        return won;
    }

    /**
     * Weaves {@code VarHandle.weakCompareAndSetRelease} on an {@code int} field; a won swap to
     * anything but 1 releases (#667).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field is swapped
     * @param expected the value the field must hold
     * @param update   the value to store
     * @return whether the swap happened
     * @since 1.12.2
     */
    public static boolean weakCompareAndSetReleaseInt(VarHandle handle, Object receiver, int expected,
                                                      int update) {
        if (handle.varType() == long.class) {
            return weakCompareAndSetReleaseLong(handle, receiver, expected, update);
        }
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.fieldOf(handle));
        ControlledSchedule.point();
        boolean won = swapValue(NumberIn.HANDLED_FIELD, receiver, SpinLocks.fieldOf(handle), expected, update, false, intSlot(handle, receiver),
                () -> handle.withInvokeBehavior().weakCompareAndSetRelease(receiver, expected, update));
        if (won) {
            releaseUnlessLocked(handle, receiver, update);
        }
        return won;
    }

    /**
     * Weaves {@code VarHandle.getAndBitwiseOr} on an {@code int} field; a result other than 1 releases (#667).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field is written
     * @param mask     the bits to set
     * @return the previous value
     * @since 1.12.2
     */
    public static int getAndBitwiseOrInt(VarHandle handle, Object receiver, int mask) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.fieldOf(handle));
        ControlledSchedule.point();
        String field = handle.varType() == int.class && receiver != null ? SpinLocks.fieldOf(handle) : null;
        int previous = field == null
                ? (int) handle.withInvokeBehavior().getAndBitwiseOr(receiver, mask)
                : handleUpdatePublishing(handle, receiver, field, HANDLE_OR, mask);
        releaseUnlessLocked(handle, receiver, previous | mask);
        return previous;
    }

    /**
     * Weaves {@code VarHandle.getAndBitwiseOrAcquire} on an {@code int} field; a result other than 1 releases (#667).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field is written
     * @param mask     the bits to set
     * @return the previous value
     * @since 1.12.2
     */
    public static int getAndBitwiseOrAcquireInt(VarHandle handle, Object receiver, int mask) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.fieldOf(handle));
        ControlledSchedule.point();
        int previous = (int) handle.withInvokeBehavior().getAndBitwiseOrAcquire(receiver, mask);
        releaseUnlessLocked(handle, receiver, previous | mask);
        return previous;
    }

    /**
     * Weaves {@code VarHandle.getAndBitwiseOrRelease} on an {@code int} field; a result other than 1 releases (#667).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field is written
     * @param mask     the bits to set
     * @return the previous value
     * @since 1.12.2
     */
    public static int getAndBitwiseOrReleaseInt(VarHandle handle, Object receiver, int mask) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.fieldOf(handle));
        ControlledSchedule.point();
        String field = handle.varType() == int.class && receiver != null ? SpinLocks.fieldOf(handle) : null;
        int previous = field == null
                ? (int) handle.withInvokeBehavior().getAndBitwiseOrRelease(receiver, mask)
                : handleUpdatePublishing(handle, receiver, field, HANDLE_OR, mask);
        releaseUnlessLocked(handle, receiver, previous | mask);
        return previous;
    }

    /**
     * Weaves {@code VarHandle.getAndBitwiseAnd} on an {@code int} field; a result other than 1 releases (#667).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field is written
     * @param mask     the bits to keep
     * @return the previous value
     * @since 1.12.2
     */
    public static int getAndBitwiseAndInt(VarHandle handle, Object receiver, int mask) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.fieldOf(handle));
        ControlledSchedule.point();
        String field = handle.varType() == int.class && receiver != null ? SpinLocks.fieldOf(handle) : null;
        int previous = field == null
                ? (int) handle.withInvokeBehavior().getAndBitwiseAnd(receiver, mask)
                : handleUpdatePublishing(handle, receiver, field, HANDLE_AND, mask);
        releaseUnlessLocked(handle, receiver, previous & mask);
        return previous;
    }

    /**
     * Weaves {@code VarHandle.getAndBitwiseAndAcquire} on an {@code int} field; a result other than 1 releases (#667).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field is written
     * @param mask     the bits to keep
     * @return the previous value
     * @since 1.12.2
     */
    public static int getAndBitwiseAndAcquireInt(VarHandle handle, Object receiver, int mask) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.fieldOf(handle));
        ControlledSchedule.point();
        int previous = (int) handle.withInvokeBehavior().getAndBitwiseAndAcquire(receiver, mask);
        releaseUnlessLocked(handle, receiver, previous & mask);
        return previous;
    }

    /**
     * Weaves {@code VarHandle.getAndBitwiseAndRelease} on an {@code int} field; a result other than 1 releases (#667).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field is written
     * @param mask     the bits to keep
     * @return the previous value
     * @since 1.12.2
     */
    public static int getAndBitwiseAndReleaseInt(VarHandle handle, Object receiver, int mask) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.fieldOf(handle));
        ControlledSchedule.point();
        String field = handle.varType() == int.class && receiver != null ? SpinLocks.fieldOf(handle) : null;
        int previous = field == null
                ? (int) handle.withInvokeBehavior().getAndBitwiseAndRelease(receiver, mask)
                : handleUpdatePublishing(handle, receiver, field, HANDLE_AND, mask);
        releaseUnlessLocked(handle, receiver, previous & mask);
        return previous;
    }

    /**
     * Weaves {@code VarHandle.getAndBitwiseXor} on an {@code int} field; a result other than 1 releases (#667).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field is written
     * @param mask     the bits to flip
     * @return the previous value
     * @since 1.12.2
     */
    public static int getAndBitwiseXorInt(VarHandle handle, Object receiver, int mask) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.fieldOf(handle));
        ControlledSchedule.point();
        String field = handle.varType() == int.class && receiver != null ? SpinLocks.fieldOf(handle) : null;
        int previous = field == null
                ? (int) handle.withInvokeBehavior().getAndBitwiseXor(receiver, mask)
                : handleUpdatePublishing(handle, receiver, field, HANDLE_XOR, mask);
        releaseUnlessLocked(handle, receiver, previous ^ mask);
        return previous;
    }

    /**
     * Weaves {@code VarHandle.getAndBitwiseXorAcquire} on an {@code int} field; a result other than 1 releases (#667).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field is written
     * @param mask     the bits to flip
     * @return the previous value
     * @since 1.12.2
     */
    public static int getAndBitwiseXorAcquireInt(VarHandle handle, Object receiver, int mask) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.fieldOf(handle));
        ControlledSchedule.point();
        int previous = (int) handle.withInvokeBehavior().getAndBitwiseXorAcquire(receiver, mask);
        releaseUnlessLocked(handle, receiver, previous ^ mask);
        return previous;
    }

    /**
     * Weaves {@code VarHandle.getAndBitwiseXorRelease} on an {@code int} field; a result other than 1 releases (#667).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field is written
     * @param mask     the bits to flip
     * @return the previous value
     * @since 1.12.2
     */
    public static int getAndBitwiseXorReleaseInt(VarHandle handle, Object receiver, int mask) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.fieldOf(handle));
        ControlledSchedule.point();
        String field = handle.varType() == int.class && receiver != null ? SpinLocks.fieldOf(handle) : null;
        int previous = field == null
                ? (int) handle.withInvokeBehavior().getAndBitwiseXorRelease(receiver, mask)
                : handleUpdatePublishing(handle, receiver, field, HANDLE_XOR, mask);
        releaseUnlessLocked(handle, receiver, previous ^ mask);
        return previous;
    }

    /** Releases {@code receiver}'s flag through {@code handle} unless {@code now} is the locked value. */
    private static void releaseUnlessLocked(VarHandle handle, Object receiver, int now) {
        if (now != 1) {
            releaseIfSpinLockField(handle, receiver);
        }
    }

    /**
     * Weaves {@code AtomicIntegerFieldUpdater.getAndUpdate}; the flag reading anything but 1 after
     * the call releases (#667).
     *
     * <p>The function's result is not on the stack, and running it again could have side effects,
     * so the flag is read once the call has returned. Another thread's acquire landing in between
     * reads as still locked and skips the release, which leaves the hold to re-confirmation, the
     * behaviour before this hook existed.
     *
     * @param updater  the updater the call site invoked
     * @param receiver the object whose field is updated
     * @param function the update function
     * @return the previous value
     * @since 1.12.2
     */
    public static int getAndUpdateIntUpdater(AtomicIntegerFieldUpdater<?> updater, Object receiver,
                                             IntUnaryOperator function) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.fieldOf(updater));
        ControlledSchedule.point();
        AtomicIntegerFieldUpdater<Object> target = erased(updater);
        int previous = updaterUpdatePublishing(target, receiver, SpinLocks.fieldOf(updater), function, true);
        if (target.get(receiver) != 1) {
            releaseIfSpinLockField(updater, receiver);
        }
        return previous;
    }

    /**
     * Weaves {@code AtomicIntegerFieldUpdater.updateAndGet}; a result other than 1 releases (#667).
     *
     * @param updater  the updater the call site invoked
     * @param receiver the object whose field is updated
     * @param function the update function
     * @return the updated value
     * @since 1.12.2
     */
    public static int updateAndGetIntUpdater(AtomicIntegerFieldUpdater<?> updater, Object receiver,
                                             IntUnaryOperator function) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.fieldOf(updater));
        ControlledSchedule.point();
        int current = updaterUpdatePublishing(erased(updater), receiver, SpinLocks.fieldOf(updater), function, false);
        if (current != 1) {
            releaseIfSpinLockField(updater, receiver);
        }
        return current;
    }

    /**
     * Weaves {@code AtomicIntegerFieldUpdater.getAndAccumulate}; the flag reading anything but 1
     * after the call releases (#667), for the reason {@link #getAndUpdateIntUpdater} gives.
     *
     * @param updater  the updater the call site invoked
     * @param receiver the object whose field is updated
     * @param operand  the value to accumulate
     * @param function the accumulator
     * @return the previous value
     * @since 1.12.2
     */
    public static int getAndAccumulateIntUpdater(AtomicIntegerFieldUpdater<?> updater,
                                                 Object receiver, int operand,
                                                 IntBinaryOperator function) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.fieldOf(updater));
        ControlledSchedule.point();
        AtomicIntegerFieldUpdater<Object> target = erased(updater);
        int previous = updaterUpdatePublishing(target, receiver, SpinLocks.fieldOf(updater),
                c -> function.applyAsInt(c, operand), true);
        if (target.get(receiver) != 1) {
            releaseIfSpinLockField(updater, receiver);
        }
        return previous;
    }

    /**
     * Weaves {@code AtomicIntegerFieldUpdater.accumulateAndGet}; a result other than 1 releases (#667).
     *
     * @param updater  the updater the call site invoked
     * @param receiver the object whose field is updated
     * @param operand  the value to accumulate
     * @param function the accumulator
     * @return the updated value
     * @since 1.12.2
     */
    public static int accumulateAndGetIntUpdater(AtomicIntegerFieldUpdater<?> updater,
                                                 Object receiver, int operand,
                                                 IntBinaryOperator function) {
        AgentConcurrencyUtilHooks.updaterSwapped(receiver, SpinLocks.fieldOf(updater));
        ControlledSchedule.point();
        int current = updaterUpdatePublishing(erased(updater), receiver, SpinLocks.fieldOf(updater),
                c -> function.applyAsInt(c, operand), false);
        if (current != 1) {
            releaseIfSpinLockField(updater, receiver);
        }
        return current;
    }

    /**
     * Weaves {@code AtomicInteger.setPlain}; storing 0 releases (#667).
     *
     * @param count the atomic the call site invoked
     * @param value the value to store
     * @since 1.12.2
     */
    public static void setPlainAtomicInteger(AtomicInteger count, int value) {
        AgentConcurrencyUtilHooks.atomicStored(count);
        ControlledSchedule.point();
        if (value == 0) {
            SpinLocks.release(count);
        }
        int previous = count.getPlain(); // for the drain gate only: orders nothing
        count.setPlain(value);
        drainSwapped(count, previous, value);
    }

    /**
     * Weaves {@code AtomicInteger.setOpaque}; storing 0 releases (#667).
     *
     * @param count the atomic the call site invoked
     * @param value the value to store
     * @since 1.12.2
     */
    public static void setOpaqueAtomicInteger(AtomicInteger count, int value) {
        AgentConcurrencyUtilHooks.atomicStored(count);
        ControlledSchedule.point();
        if (value == 0) {
            SpinLocks.release(count);
        }
        int previous = count.getPlain(); // for the drain gate only: orders nothing
        count.setOpaque(value);
        drainSwapped(count, previous, value);
    }

    /**
     * Weaves {@code AtomicInteger.setRelease}; storing 0 releases (#667).
     *
     * @param count the atomic the call site invoked
     * @param value the value to store
     * @since 1.12.2
     */
    public static void setReleaseAtomicInteger(AtomicInteger count, int value) {
        AgentConcurrencyUtilHooks.atomicStored(count);
        ControlledSchedule.point();
        if (value == 0) {
            SpinLocks.release(count);
        }
        primitiveSlotStoring(count, value);
        int previous = count.getPlain(); // for the drain gate only: orders nothing
        count.setRelease(value);
        drainSwapped(count, previous, value);
    }

    /**
     * Weaves the deprecated {@code AtomicInteger.weakCompareAndSet}; a won swap to anything but 1
     * releases (#667).
     *
     * @param count    the atomic the call site invoked
     * @param expected the value it must hold
     * @param update   the value to store
     * @return whether the swap happened
     * @since 1.12.2
     */
    @SuppressWarnings("deprecation")
    public static boolean weakCompareAndSetAtomicInteger(AtomicInteger count, int expected, int update) {
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        ControlledSchedule.point();
        if (count.get() == expected) {
            HappensBefore.raising(count, SLOT_VALUE, expected, update);
        }
        boolean won = count.weakCompareAndSet(expected, update);
        if (won) {
            drainSwapped(count, expected, update);
        }
        if (won && update != 1) {
            SpinLocks.release(count);
        }
        return won;
    }

    /**
     * Weaves {@code AtomicInteger.weakCompareAndSetAcquire}; a won swap to anything but 1 releases (#667).
     *
     * @param count    the atomic the call site invoked
     * @param expected the value it must hold
     * @param update   the value to store
     * @return whether the swap happened
     * @since 1.12.2
     */
    public static boolean weakCompareAndSetAcquireAtomicInteger(AtomicInteger count, int expected,
                                                                int update) {
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        ControlledSchedule.point();
        if (count.get() == expected) {
            HappensBefore.raising(count, SLOT_VALUE, expected, update);
        }
        boolean won = count.weakCompareAndSetAcquire(expected, update);
        if (won) {
            primitiveSlotLoaded(count, expected);
            drainSwapped(count, expected, update);
        }
        if (won && update != 1) {
            SpinLocks.release(count);
        }
        return won;
    }

    /**
     * Weaves {@code AtomicInteger.weakCompareAndSetRelease}; a won swap to anything but 1 releases (#667).
     *
     * @param count    the atomic the call site invoked
     * @param expected the value it must hold
     * @param update   the value to store
     * @return whether the swap happened
     * @since 1.12.2
     */
    public static boolean weakCompareAndSetReleaseAtomicInteger(AtomicInteger count, int expected,
                                                                int update) {
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        ControlledSchedule.point();
        boolean won = swapValue(NumberIn.COUNTER, count, SLOT_VALUE, expected, update, false, count::get,
                () -> count.weakCompareAndSetRelease(expected, update));
        if (won) {
            drainSwapped(count, expected, update);
        }
        if (won && update != 1) {
            SpinLocks.release(count);
        }
        return won;
    }

    /**
     * Weaves {@code AtomicInteger.compareAndExchangeAcquire}; a won exchange to anything but 1 releases (#667).
     *
     * @param count    the atomic the call site invoked
     * @param expected the value it must hold
     * @param update   the value to store
     * @return the witness value
     * @since 1.12.2
     */
    public static int compareAndExchangeAcquireAtomicInteger(AtomicInteger count, int expected,
                                                             int update) {
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        ControlledSchedule.point();
        if (count.get() == expected) {
            HappensBefore.raising(count, SLOT_VALUE, expected, update);
        }
        int witness = count.compareAndExchangeAcquire(expected, update);
        HappensBefore.acquireVolatile(count, SLOT_VALUE, witness);
        if (witness == expected) {
            drainSwapped(count, expected, update);
        }
        if (witness == expected && update != 1) {
            SpinLocks.release(count);
        }
        return witness;
    }

    /**
     * Weaves {@code AtomicInteger.compareAndExchangeRelease}; a won exchange to anything but 1 releases (#667).
     *
     * @param count    the atomic the call site invoked
     * @param expected the value it must hold
     * @param update   the value to store
     * @return the witness value
     * @since 1.12.2
     */
    public static int compareAndExchangeReleaseAtomicInteger(AtomicInteger count, int expected,
                                                             int update) {
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        ControlledSchedule.point();
        int witness = (int) exchangeValue(NumberIn.COUNTER, count, SLOT_VALUE, expected, update, false, count::get,
                () -> count.compareAndExchangeRelease(expected, update));
        if (witness == expected) {
            drainSwapped(count, expected, update);
        }
        if (witness == expected && update != 1) {
            SpinLocks.release(count);
        }
        return witness;
    }

    /**
     * Weaves {@code AtomicInteger.getAndUpdate}; the atomic reading anything but 1 after the call
     * releases (#667), for the reason {@link #getAndUpdateIntUpdater} gives.
     *
     * @param count    the atomic the call site invoked
     * @param function the update function
     * @return the previous value
     * @since 1.12.2
     */
    public static int getAndUpdateAtomicInteger(AtomicInteger count, IntUnaryOperator function) {
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        ControlledSchedule.point();
        int previous = updatePublishing(count, function, true);
        if (count.get() != 1) {
            SpinLocks.release(count);
        }
        return previous;
    }

    /**
     * Weaves {@code AtomicInteger.updateAndGet}; a result other than 1 releases (#667).
     *
     * @param count    the atomic the call site invoked
     * @param function the update function
     * @return the updated value
     * @since 1.12.2
     */
    public static int updateAndGetAtomicInteger(AtomicInteger count, IntUnaryOperator function) {
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        ControlledSchedule.point();
        int current = updatePublishing(count, function, false);
        if (current != 1) {
            SpinLocks.release(count);
        }
        return current;
    }

    /**
     * Weaves {@code AtomicInteger.getAndAccumulate}; the atomic reading anything but 1 after the
     * call releases (#667), for the reason {@link #getAndUpdateIntUpdater} gives.
     *
     * @param count    the atomic the call site invoked
     * @param operand  the value to accumulate
     * @param function the accumulator
     * @return the previous value
     * @since 1.12.2
     */
    public static int getAndAccumulateAtomicInteger(AtomicInteger count, int operand,
                                                    IntBinaryOperator function) {
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        ControlledSchedule.point();
        int previous = updatePublishing(count, c -> function.applyAsInt(c, operand), true);
        if (count.get() != 1) {
            SpinLocks.release(count);
        }
        return previous;
    }

    /**
     * Weaves {@code AtomicInteger.accumulateAndGet}; a result other than 1 releases (#667).
     *
     * @param count    the atomic the call site invoked
     * @param operand  the value to accumulate
     * @param function the accumulator
     * @return the updated value
     * @since 1.12.2
     */
    public static int accumulateAndGetAtomicInteger(AtomicInteger count, int operand,
                                                    IntBinaryOperator function) {
        AgentConcurrencyUtilHooks.atomicSwapped(count);
        ControlledSchedule.point();
        int current = updatePublishing(count, c -> function.applyAsInt(c, operand), false);
        if (current != 1) {
            SpinLocks.release(count);
        }
        return current;
    }

    /**
     * Weaves {@code AtomicBoolean.setPlain}; storing {@code false} releases (#667).
     *
     * @param flag  the atomic the call site invoked
     * @param value the value to store
     * @since 1.12.2
     */
    public static void setPlainAtomicBoolean(AtomicBoolean flag, boolean value) {
        ControlledSchedule.point();
        if (!value) {
            SpinLocks.release(flag);
        }
        flag.setPlain(value);
    }

    /**
     * Weaves {@code AtomicBoolean.setOpaque}; storing {@code false} releases (#667).
     *
     * @param flag  the atomic the call site invoked
     * @param value the value to store
     * @since 1.12.2
     */
    public static void setOpaqueAtomicBoolean(AtomicBoolean flag, boolean value) {
        ControlledSchedule.point();
        if (!value) {
            SpinLocks.release(flag);
        }
        flag.setOpaque(value);
    }

    /**
     * Weaves {@code AtomicBoolean.setRelease}; storing {@code false} releases (#667).
     *
     * @param flag  the atomic the call site invoked
     * @param value the value to store
     * @since 1.12.2
     */
    public static void setReleaseAtomicBoolean(AtomicBoolean flag, boolean value) {
        ControlledSchedule.point();
        if (!value) {
            SpinLocks.release(flag);
        }
        primitiveSlotStoring(flag, value ? 1 : 0);
        flag.setRelease(value);
    }

    /**
     * Weaves the deprecated {@code AtomicBoolean.weakCompareAndSet}; a won swap to {@code false}
     * releases (#667).
     *
     * @param flag     the atomic the call site invoked
     * @param expected the value it must hold
     * @param update   the value to store
     * @return whether the swap happened
     * @since 1.12.2
     */
    @SuppressWarnings("deprecation")
    public static boolean weakCompareAndSetAtomicBoolean(AtomicBoolean flag, boolean expected,
                                                         boolean update) {
        ControlledSchedule.point();
        boolean won = flag.weakCompareAndSet(expected, update);
        if (won && !update) {
            SpinLocks.release(flag);
        }
        return won;
    }

    /**
     * Weaves {@code AtomicBoolean.weakCompareAndSetAcquire}; a won swap to {@code false} releases (#667).
     *
     * @param flag     the atomic the call site invoked
     * @param expected the value it must hold
     * @param update   the value to store
     * @return whether the swap happened
     * @since 1.12.2
     */
    public static boolean weakCompareAndSetAcquireAtomicBoolean(AtomicBoolean flag, boolean expected,
                                                                boolean update) {
        ControlledSchedule.point();
        boolean won = flag.weakCompareAndSetAcquire(expected, update);
        if (won) {
            primitiveSlotLoaded(flag, expected ? 1 : 0);
        }
        if (won && !update) {
            SpinLocks.release(flag);
        }
        return won;
    }

    /**
     * Weaves {@code AtomicBoolean.weakCompareAndSetRelease}; a won swap to {@code false} releases (#667).
     *
     * @param flag     the atomic the call site invoked
     * @param expected the value it must hold
     * @param update   the value to store
     * @return whether the swap happened
     * @since 1.12.2
     */
    public static boolean weakCompareAndSetReleaseAtomicBoolean(AtomicBoolean flag, boolean expected,
                                                                boolean update) {
        ControlledSchedule.point();
        boolean won = swapValue(NumberIn.ATOMIC, flag, SLOT_VALUE, expected ? 1 : 0, update ? 1 : 0, false, () -> flag.get() ? 1 : 0,
                () -> flag.weakCompareAndSetRelease(expected, update));
        if (won && !update) {
            SpinLocks.release(flag);
        }
        return won;
    }

    /**
     * Weaves {@code AtomicBoolean.compareAndExchangeAcquire}; a won exchange to {@code false} releases (#667).
     *
     * @param flag     the atomic the call site invoked
     * @param expected the value it must hold
     * @param update   the value to store
     * @return the witness value
     * @since 1.12.2
     */
    public static boolean compareAndExchangeAcquireAtomicBoolean(AtomicBoolean flag, boolean expected,
                                                                 boolean update) {
        ControlledSchedule.point();
        boolean witness = flag.compareAndExchangeAcquire(expected, update);
        HappensBefore.acquireVolatile(flag, SLOT_VALUE, witness ? 1 : 0);
        if (witness == expected && !update) {
            SpinLocks.release(flag);
        }
        return witness;
    }

    /**
     * Weaves {@code AtomicBoolean.compareAndExchangeRelease}; a won exchange to {@code false} releases (#667).
     *
     * @param flag     the atomic the call site invoked
     * @param expected the value it must hold
     * @param update   the value to store
     * @return the witness value
     * @since 1.12.2
     */
    public static boolean compareAndExchangeReleaseAtomicBoolean(AtomicBoolean flag, boolean expected,
                                                                 boolean update) {
        ControlledSchedule.point();
        boolean witness = exchangeValue(NumberIn.ATOMIC, flag, SLOT_VALUE, expected ? 1 : 0, update ? 1 : 0, false, () -> flag.get() ? 1 : 0,
                () -> flag.compareAndExchangeRelease(expected, update) ? 1 : 0) != 0L;
        if (witness == expected && !update) {
            SpinLocks.release(flag);
        }
        return witness;
    }

    /**
     * The target an ownership-taken event carries instead of a field identifier.
     *
     * <p>The ring buffer has one event shape, a field access, and adding a second shape to its
     * pre-allocated slots would cost every access a discriminator. A reserved name costs nothing
     * on the access path: no field identifier starts with {@code '#'}, the one other producer that
     * builds names ({@code Class#method}) never puts it first, and the bridge checks for this
     * before it treats the name as a field.
     */
    static final String OWNERSHIP_TAKEN = "#ownership-taken";

    /**
     * Records that the calling thread took {@code taken} out of a queue or an atomic slot.
     *
     * <p>Emitted by the weaver after a reference {@code getAndSet} on a {@code VarHandle} that
     * reaches a static field or an array element, where no container is on the stack. Every other
     * take names its container through {@link #ownershipTaken(Object, Object)}. The value that came
     * back is no longer in the slot or the queue, so the structure hands it to this thread and to
     * no other; the detector uses that to judge an object that moves between owners per owner
     * rather than across all of them (#555). A {@code null} result took nothing and records
     * nothing.
     *
     * <p>Allocation-free and non-throwing like every other hook on this path: it runs inside the
     * user's code.
     *
     * @param taken the object that left the slot or queue, or {@code null}
     * @since 1.12.1
     */
    public static void ownershipTaken(@Nullable Object taken) {
        ownershipTaken(taken, null);
    }

    /**
     * Records that the calling thread took {@code taken} out of {@code container}.
     *
     * <p>{@link #ownershipTaken(Object)} for the hooks that have the queue in hand. The container's
     * identity rides in the event's stored-identity slot, which an ownership event does not
     * otherwise use, so it can be matched against the {@link #ownershipOffered offer} that put the
     * object there (#630). The reference-slot {@code getAndSet} hooks pass the slot, and the woven
     * JCTools {@code poll}/{@code relaxedPoll} passes its queue (#664); only a {@code VarHandle}
     * {@code getAndSet} on a static field or an array element passes none.
     *
     * <p>A container that orders nothing itself, an {@code ArrayDeque} (see {@link #ordersNothing}),
     * hands an element over only under a lock its callers share, so its take is flagged in the
     * event's write slot and carries the locks this thread holds; the validator drops the edge when
     * those and the matching offer's locks share no member, an empty set sharing none (#751).
     *
     * @param taken     the object that left the queue, or {@code null}
     * @param container the queue it left, or {@code null} when unknown
     * @since 1.12.1
     */
    public static void ownershipTaken(@Nullable Object taken, @Nullable Object container) {
        ownershipTaken(taken, container, null);
    }

    /**
     * {@link #ownershipTaken(Object, Object)} with the enclosing method's own monitor in hand.
     *
     * <p>A {@code synchronized} method's monitor comes from its access flag, with no instruction
     * for {@link HeldLocks} to see, so the weaver passes it to the queue hooks and it joins the
     * locks a take from a container that orders nothing carries (#796). Without it a
     * {@code synchronized}-method pool would read as unguarded. Any other instance method passes
     * its {@code this} as well, which counts only when this thread holds it: a
     * {@code synchronized} method that polls through a helper holds it there too (#751).
     *
     * @param taken     the object that left the queue, or {@code null}
     * @param container the queue it left, or {@code null} when unknown
     * @param monitor   the enclosing method's own monitor, counted when this thread holds it;
     *                  {@code null} for none
     * @since 1.12.3
     */
    public static void ownershipTaken(@Nullable Object taken, @Nullable Object container,
                                      @Nullable Object monitor) {
        if (taken == null) {
            return;
        }
        AgentPoolHooks.taken(taken, container); // a borrow from a confirmed pool (#2183)
        // Synchronous, on the taking thread, ahead of the buffer: the lock-aware detectors record
        // on the accessing thread as it runs, so the take must be visible to them before this
        // thread's next access rather than whenever the ring drains. Allocation-free unless the
        // run tracks some instance; see SelfGuard.Scope.ownershipTaken.
        SelfGuard.Scope.ownershipTaken(taken);
        // The acquire half of a hand-off, where the container's contract makes one (HappensBefore).
        // Before the STOPPED check, which guards only the ring below (#891).
        if (HappensBefore.publishesElements(container)) {
            HappensBefore.acquire(taken);
        }
        if (STOPPED.get()) {
            return;
        }
        boolean ordersNothing = ordersNothing(container);
        BUFFER.publish(Thread.currentThread().threadId(), OWNERSHIP_TAKEN, ordersNothing,
                ordersNothing ? HeldLocks.registeredLockFingerprint(ifHeld(monitor), true) : 0L, false,
                Integer.MIN_VALUE, System.identityHashCode(taken), false, 0, 0,
                container == null ? 0 : System.identityHashCode(container));
        RepeatedReads.forgetAll();
    }

    /**
     * The target an event carries when a thread starts a {@code StampedLock} optimistic read; see
     * {@link #OWNERSHIP_TAKEN} for why a reserved name (#740).
     */
    static final String OPTIMISTIC_READ_STARTED = "#optimistic-read";

    /**
     * The target an event carries when a thread's {@code StampedLock.validate} answered, with the
     * answer in the write slot (#740).
     */
    static final String OPTIMISTIC_READ_VALIDATED = "#optimistic-validated";

    /**
     * The target an event carries when a thread discarded the answer of the {@code validate} it
     * just made, which had refuted its speculation (#823).
     */
    static final String OPTIMISTIC_READ_IGNORED = "#optimistic-ignored";

    /**
     * Records that the calling thread discarded the answer of its last {@code validate}, which was
     * {@code false} (#823). The drain side then delivers that speculation's reads as plain reads:
     * they may be torn, and the caller used them anyway. Allocation-free and non-throwing.
     *
     * @since 1.12.4
     */
    public static void optimisticReadIgnored() {
        if (STOPPED.get()) {
            return;
        }
        BUFFER.publish(Thread.currentThread().threadId(), OPTIMISTIC_READ_IGNORED, false, 0L, false,
                Integer.MIN_VALUE, 0, false, 0, 0, 0);
        RepeatedReads.forgetAll();
    }

    /**
     * Records that the calling thread took an optimistic stamp from {@code lock} (#740).
     *
     * <p>Nothing is held: a {@code StampedLock} optimistic read is a speculation that
     * {@link #optimisticReadValidated} later confirms or refutes. The drain side holds this thread's
     * reads from here until that answer arrives, so the start is published after the stamp is
     * taken and before any read it covers. The lock's identity rides in the identity slot.
     *
     * <p>Allocation-free and non-throwing like every other hook on this path.
     *
     * @param lock the lock the stamp came from, or {@code null}
     * @since 1.12.3
     */
    public static void optimisticReadStarted(@Nullable Object lock) {
        if (lock == null || STOPPED.get()) {
            return;
        }
        BUFFER.publish(Thread.currentThread().threadId(), OPTIMISTIC_READ_STARTED, false, 0L, false,
                Integer.MIN_VALUE, System.identityHashCode(lock), false, 0, 0, 0);
        RepeatedReads.forgetAll();
    }

    /**
     * Records what the calling thread's {@code validate} on {@code lock} answered (#740).
     *
     * <p>Published after the answer, so it drains after every read of the speculation it closes.
     * {@code true} means no write lock was taken since the stamp, and the reads in between saw
     * what a reader holding the lock in shared mode would have seen; {@code false} means the
     * caller discards what it read.
     *
     * @param lock  the lock that was asked, or {@code null}
     * @param valid what {@code validate} returned
     * @since 1.12.3
     */
    public static void optimisticReadValidated(@Nullable Object lock, boolean valid) {
        if (lock == null || STOPPED.get()) {
            return;
        }
        BUFFER.publish(Thread.currentThread().threadId(), OPTIMISTIC_READ_VALIDATED, valid, 0L, false,
                Integer.MIN_VALUE, System.identityHashCode(lock), false, 0, 0, 0);
        RepeatedReads.forgetAll();
    }

    /**
     * The target an ownership-offered event carries; see {@link #OWNERSHIP_TAKEN}.
     */
    static final String OWNERSHIP_OFFERED = "#ownership-offered";

    /**
     * Records that the calling thread is about to offer {@code offered} to {@code container}.
     *
     * <p>Emitted by the queue hooks, the reference-slot store hooks and the woven JCTools
     * {@code offer}/{@code relaxedOffer} (#664) before the structure is asked to accept the element, never
     * after: the slot this claims in the buffer is then ahead of any take that removes the element,
     * so the drain always sees the offer first. That order is what lets a take that is the first
     * event recorded for an object name the thread that handed it over (#630). An offer the queue
     * rejects still records, and is harmless: nothing takes that element out of that queue. An offer
     * to a container that orders nothing is flagged and carries this thread's locks, like the
     * {@link #ownershipTaken(Object, Object) take} it has to be matched with (#751).
     * A rejected offer's happens-before release is not harmless, and the hook withdraws it with
     * {@link #ownershipRefused} (#742).
     *
     * <p>Non-throwing like every other hook on this path, and allocation-free until a confirmed
     * pool took something back on this thread, or a pool that extends a trusted one but is not
     * confirmed did (one per-thread record): from then on, while a return is marked, every offer
     * walks the stack to forget returns that ended, and a return to a confirmed pool walks it to
     * find the call site ({@code AgentPoolHooks}, #2141).
     *
     * @param offered   the element being offered, or {@code null}
     * @param container the queue it is offered to
     * @since 1.12.1
     */
    public static void ownershipOffered(@Nullable Object offered, @Nullable Object container) {
        ownershipOffered(offered, container, null);
    }

    /**
     * {@link #ownershipOffered(Object, Object)} for a {@code returnObject} typed by commons-pool2's
     * {@code ObjectPool} or {@code KeyedObjectPool} interface, or by {@code BaseObjectPool}
     * (#2121). Such a call may reach any implementation, so the offer is recorded only when
     * {@link HappensBefore#lendsAsAPool} confirms the pool's class; otherwise nothing is, and the
     * thread's pool-return marks are forgotten ({@code AgentPoolHooks.offeredToUnconfirmedPool}).
     *
     * @param offered the object given back, or {@code null}
     * @param pool    the object {@code returnObject} was called on
     * @since 1.15.3
     */
    public static void ownershipOfferedToPool(@Nullable Object offered, @Nullable Object pool) {
        if (HappensBefore.lendsAsAPool(pool)) {
            ownershipOffered(offered, pool);
        } else {
            AgentPoolHooks.offeredToUnconfirmedPool(pool); // so its passivate step cannot match a mark (#2141)
        }
    }

    /**
     * {@link #ownershipTaken(Object, Object)} for a {@code borrowObject} typed as
     * {@link #ownershipOfferedToPool} describes (#2121): the take starts a new owner's generation,
     * so it is recorded only when the pool's class is confirmed, and an implementation that lends
     * without a lock is left to report its races.
     *
     * @param taken the object lent, or {@code null}
     * @param pool  the object {@code borrowObject} was called on
     * @since 1.15.3
     */
    public static void ownershipTakenFromPool(@Nullable Object taken, @Nullable Object pool) {
        if (HappensBefore.lendsAsAPool(pool)) {
            ownershipTaken(taken, pool);
        }
    }

    /**
     * {@link #ownershipTaken(Object, Object)} for a {@code borrowObject} typed by one of the trusted pool
     * classes, whose receiver may override it (#2209). When this call ran a woven override
     * ({@link #poolBorrowOverridden}) that borrowed from nothing itself, nothing is recorded: it handed
     * nothing over. One that passed the call on is told by the borrow it made or, when that was made in code
     * the agent does not weave, by the pool, which counts one loan more and has the object on loan (#2217). The take is then recorded
     * as it always was, and so it is for an override the agent did not weave.
     *
     * @param taken the object lent, or {@code null}
     * @param pool  the object {@code borrowObject} was called on
     * @since 1.17.0
     */
    public static void ownershipTakenFromPoolClass(@Nullable Object taken, @Nullable Object pool) {
        if (!AgentPoolHooks.lentByAnOverride(taken, pool)) {
            ownershipTaken(taken, pool);
        }
    }

    /**
     * Called before every woven call and method reference named {@code borrowObject} (#2209): an override
     * entered earlier is not this call's, and one that is running borrows rather than lending by itself.
     * One volatile read until a woven override has run.
     *
     * @since 1.17.0
     */
    public static void poolBorrowStarting() {
        AgentPoolHooks.borrowStarting();
    }

    /**
     * Called at the entry of a woven method that overrides a trusted pool's {@code borrowObject} (#2209).
     *
     * @param pool the pool the method runs on
     * @since 1.17.0
     */
    public static void poolBorrowOverridden(Object pool) {
        AgentPoolHooks.borrowOverridden(pool);
    }

    /**
     * Called at the entry of a pool factory's woven {@code activateObject} or {@code validateObject}
     * (#2208). When the {@code borrowObject} of one of the pools {@link HappensBefore#isTrustedPool}
     * names made the call, this thread acquires what was released with the object, as the pool's idle
     * deque has already handed it over ({@code AgentPoolHooks.callbackEntered}). It is the frame's
     * class that counts, so a subclass that calls {@code super.borrowObject} gets the order too: that
     * code did take the object off the deque.
     *
     * @param pooled the {@code PooledObject} the callback was given
     * @since 1.16.0
     */
    public static void poolCallbackEntered(@Nullable Object pooled) {
        AgentPoolHooks.callbackEntered(pooled);
    }

    /**
     * Called at the entry of an object's ordinary method, neither a getter nor a setter, where field
     * accesses are not woven (#2207): a use of the object, when a pool lent it
     * ({@code AgentPoolHooks.called}). One volatile read until a confirmed pool has lent something.
     *
     * @param receiver      the object the method runs on
     * @param qualifiedName the method, {@code declaringClass.name}, for the report
     * @since 1.16.0
     */
    public static void methodEntered(@Nullable Object receiver, String qualifiedName) {
        AgentPoolHooks.called(receiver, qualifiedName);
    }

    /**
     * {@link #ownershipOffered(Object, Object)} with the enclosing method's own monitor in hand,
     * which joins the locks the offer carries when held; see
     * {@link #ownershipTaken(Object, Object, Object)} (#796).
     *
     * @param offered   the element being offered, or {@code null}
     * @param container the queue it is offered to
     * @param monitor   the enclosing method's own monitor, counted when this thread holds it;
     *                  {@code null} for none
     * @since 1.12.3
     */
    public static void ownershipOffered(@Nullable Object offered, @Nullable Object container,
                                        @Nullable Object monitor) {
        if (offered == null || container == null) {
            return;
        }
        AgentPoolHooks.offered(offered, container); // a return to a confirmed pool (#2183)
        // The release half: published before the container accepts the element, so every take
        // that can return it finds the release. Not behind STOPPED, which guards the ring below:
        // the model is in memory and needs no drain (#891).
        if (HappensBefore.publishesElements(container)) {
            HappensBefore.release(offered);
        }
        if (STOPPED.get()) {
            return;
        }
        boolean ordersNothing = ordersNothing(container);
        BUFFER.publish(Thread.currentThread().threadId(), OWNERSHIP_OFFERED, ordersNothing,
                ordersNothing ? HeldLocks.registeredLockFingerprint(ifHeld(monitor), true) : 0L, false,
                Integer.MIN_VALUE, System.identityHashCode(offered), false, 0, 0,
                System.identityHashCode(container));
        RepeatedReads.forgetAll();
    }

    /**
     * {@return {@code monitor} when this thread holds it, else {@code null}}
     *
     * <p>Inside a {@code synchronized} method the answer is yes by construction. Elsewhere the
     * weaver passes {@code this} on the chance that a {@code synchronized} caller holds it (#751),
     * and only asking tells the two apart. Asked only for a container that orders nothing.
     */
    private static @Nullable Object ifHeld(@Nullable Object monitor) {
        return monitor != null && Thread.holdsLock(monitor) ? monitor : null;
    }

    /**
     * {@return whether {@code container} is a {@code java.util} collection that promises no thread
     * safety, so passing an element through it is a hand-off only under a lock} (#751)
     *
     * <p>A take is an ownership edge because the structure hands the element to the taker and to
     * no other. An {@code ArrayDeque}, a {@code LinkedList} or a {@code PriorityQueue} promises that
     * only while its callers serialise it: shared with no lock, two threads can poll the same
     * element. Only the JDK's own unsynchronized collections are known to be such; a
     * {@code java.util.concurrent} type, a synchronized wrapper, and anything outside
     * {@code java.util}, a JCTools queue or a reference slot, keep their unconditional edge. The
     * JDK types are listed as {@code java.util} types that {@link HappensBefore#publishesElements}
     * rejects. {@link Class#getName()} is cached, so this allocates nothing.
     */
    private static boolean ordersNothing(@Nullable Object container) {
        return container != null
                && container.getClass().getName().startsWith("java.util.")
                && !HappensBefore.publishesElements(container);
    }

    /**
     * Records that {@code container} refused {@code offered}, right after the offer
     * {@link #ownershipOffered} announced: a bounded queue was full, a {@code compareAndSet} found
     * another value, a blocking offer was interrupted.
     *
     * <p>The offered event stays, as harmless as it always was. What goes is the happens-before
     * release published ahead of the offer: a refused offer hands nothing over, and leaving the
     * release in place would order whoever later acquires the element after this thread, hiding a
     * race (#742). Call it on the offering thread, before it records anything else.
     *
     * @param offered   the element that was refused, or {@code null}
     * @param container the container that refused it
     * @since 1.12.3
     */
    public static void ownershipRefused(@Nullable Object offered, @Nullable Object container) {
        if (offered != null && container != null && HappensBefore.publishesElements(container)) {
            HappensBefore.retract(offered);
        }
    }

    // ---- Reference slots: offers and takes with their container (#664) -------------------------
    //
    // A reference slot is a container of one: an AtomicReference, an AtomicReferenceArray element,
    // or a reference field reached through an AtomicReferenceFieldUpdater or a VarHandle. The
    // weaver substitutes these hooks for the call sites, so the slot is in hand at both ends: a
    // store publishes the stored reference as offered to the slot before it lands, and a getAndSet
    // publishes the reference it returns as taken out of the same slot. The container is the atomic
    // itself for an AtomicReference. For the other three the holder alone is too coarse (#692): two
    // reference fields of one object, or two elements of one array, would read as one container,
    // and an offer into one would name the owner of an object taken out of its sibling. So the
    // holder is combined with what selects the slot inside it, which both ends have in hand: the
    // updater or the VarHandle, one instance per field, or the element's index. A slot reached
    // through two different handles reads as two containers, which can only lose a match and fall
    // back to the #557 excuse. Each hook performs the original operation with its own exceptions
    // and result. On a thread whose test has an ABAProblemDetector, an AtomicReference hook
    // performs it through the detector's view of that atomic, which records it inside the same
    // lock (#817).

    /** {@return the container identity of the slot {@code within} selects inside {@code holder}} */
    private static int slotIdentity(Object holder, int within) {
        int identity = 31 * System.identityHashCode(holder) + within;
        return identity == 0 ? 1 : identity; // 0 means unknown to the validator
    }

    /** {@link #ownershipOffered} for a slot inside {@code holder}, keyed by field or index. */
    private static void slotOffered(@Nullable Object offered, @Nullable Object holder, int within) {
        if (offered == null || holder == null || STOPPED.get()) {
            return;
        }
        BUFFER.publish(Thread.currentThread().threadId(), OWNERSHIP_OFFERED, false, 0L, false,
                Integer.MIN_VALUE, System.identityHashCode(offered), false, 0, 0,
                slotIdentity(holder, within));
        RepeatedReads.forgetAll();
    }

    /** {@link #ownershipTaken(Object, Object)} for a slot inside {@code holder}. */
    private static void slotTaken(@Nullable Object taken, @Nullable Object holder, int within) {
        if (taken == null || STOPPED.get()) {
            return;
        }
        BUFFER.publish(Thread.currentThread().threadId(), OWNERSHIP_TAKEN, false, 0L, false,
                Integer.MIN_VALUE, System.identityHashCode(taken), false, 0, 0,
                holder == null ? 0 : slotIdentity(holder, within));
        RepeatedReads.forgetAll();
    }

    /**
     * Weaves {@code AtomicReference.set}: an offer of {@code value} to {@code slot} (#664),
     * and a release to a get that returns it (#741).
     *
     * @param slot  the atomic the call site invoked
     * @param value the reference to store
     * @since 1.12.2
     */
    public static void setAtomicReference(AtomicReference<Object> slot, @Nullable Object value) {
        AgentConcurrencyUtilHooks.atomicReferenceStored(slot, value);
        ControlledSchedule.point();
        ownershipOffered(value, slot);
        slotStored(slot, value);
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(slot);
        if (aba == null) {
            slot.set(value);
        } else {
            aba.set(slot, value);
        }
    }

    /**
     * Weaves {@code AtomicReference.lazySet}: an offer of {@code value} to {@code slot} (#664),
     * and a release to a get that returns it (#741).
     *
     * @param slot  the atomic the call site invoked
     * @param value the reference to store
     * @since 1.12.2
     */
    public static void lazySetAtomicReference(AtomicReference<Object> slot, @Nullable Object value) {
        AgentConcurrencyUtilHooks.atomicReferenceStored(slot, value);
        ControlledSchedule.point();
        ownershipOffered(value, slot);
        slotStored(slot, value);
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(slot);
        if (aba == null) {
            slot.lazySet(value);
        } else {
            aba.lazySet(slot, value);
        }
    }

    /**
     * Weaves {@code AtomicReference.setRelease}: an offer of {@code value} to {@code slot} (#664),
     * and a release to a get that returns it (#741).
     *
     * @param slot  the atomic the call site invoked
     * @param value the reference to store
     * @since 1.12.2
     */
    public static void setReleaseAtomicReference(AtomicReference<Object> slot, @Nullable Object value) {
        AgentConcurrencyUtilHooks.atomicReferenceStored(slot, value);
        ControlledSchedule.point();
        ownershipOffered(value, slot);
        slotStored(slot, value);
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(slot);
        if (aba == null) {
            slot.setRelease(value);
        } else {
            aba.setRelease(slot, value);
        }
    }

    /**
     * Weaves {@code AtomicReference.compareAndSet}: an offer of {@code update} to {@code slot}
     * (#664), published before the swap like every offer. A failed swap withdraws the offer's
     * happens-before release (#742).
     *
     * @param slot     the atomic the call site invoked
     * @param expected the reference the slot must hold
     * @param update   the reference to store
     * @return whether the swap happened
     * @since 1.12.2
     */
    public static boolean compareAndSetAtomicReference(AtomicReference<Object> slot,
                                                       @Nullable Object expected,
                                                       @Nullable Object update) {
        boolean swapped = swapAtomicReference(slot, expected, update);
        if (swapped) {
            AgentConcurrencyUtilHooks.atomicPublished(slot, update);
        }
        return swapped;
    }

    /**
     * {@link #compareAndSetAtomicReference} without announcing a publication (#1961): the update and
     * accumulate forms swap through it, and a value a function computed is not a state transition
     * a caller published.
     */
    private static boolean swapAtomicReference(AtomicReference<Object> slot, @Nullable Object expected,
                                               @Nullable Object update) {
        AgentConcurrencyUtilHooks.atomicSwapped(slot);
        ControlledSchedule.point();
        return swapReference(ReferenceIn.ATOMIC, slot, null, 0, SLOT_VALUE, AgentConcurrencyUtilHooks.abaSlot(slot),
                expected, update, true,
                (h, s, i) -> asReference(h).get(), (h, s, i, e, u) -> asReference(h).compareAndSet(e, u));
    }

    /**
     * Weaves {@code AtomicReference.getAndSet}: the reference returned is taken out of {@code slot}
     * (#555, #664), and the one stored is published to a get that returns it (#741).
     *
     * @param slot  the atomic the call site invoked
     * @param value the reference to store
     * @return the previous reference
     * @since 1.12.2
     */
    public static @Nullable Object getAndSetAtomicReference(AtomicReference<Object> slot,
                                                            @Nullable Object value) {
        AgentConcurrencyUtilHooks.atomicSwapped(slot);
        ControlledSchedule.point();
        slotStored(slot, value);
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(slot);
        Object previous = aba == null ? slot.getAndSet(value) : aba.getAndSet(slot, value);
        ownershipTaken(previous, slot);
        AgentConcurrencyUtilHooks.atomicReplaced(slot);
        return previous;
    }

    /**
     * The name an {@code AtomicReference}'s value is kept under in the happens-before model, as
     * if it were the volatile field it is inside the JDK (#741).
     */
    private static final String SLOT_VALUE = "value";

    /**
     * The release half of a store into an {@code AtomicReference}, which has volatile-write
     * semantics: everything this thread did so far is published to a get of the same slot that
     * returns {@code value}, the model a volatile field has (#741, #742). Kept per slot rather
     * than per stored object, so the same object read out of another slot receives nothing.
     */
    private static void slotStored(AtomicReference<Object> slot, @Nullable Object value) {
        HappensBefore.releaseVolatileReference(slot, SLOT_VALUE, value);
    }

    /**
     * Weaves {@code AtomicReference.get}, a volatile read: the reading thread receives what the
     * store of the value it returned published, and nothing a store it did not see published
     * (#741). The acquire half of {@link #slotStored}, as {@link #volatileLoad} is of a
     * volatile field's store.
     *
     * @param slot the atomic the call site invoked
     * @return the reference the slot held
     * @since 1.12.3
     */
    public static @Nullable Object getAtomicReference(AtomicReference<Object> slot) {
        AgentConcurrencyUtilHooks.atomicRead(slot);
        ControlledSchedule.point();
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(slot);
        Object released = HappensBefore.releasedSoFar(slot, SLOT_VALUE);
        Object value = aba == null ? slot.get() : aba.get(slot);
        HappensBefore.acquireVolatileReference(slot, SLOT_VALUE, value, released);
        AgentConcurrencyUtilHooks.atomicObserved(slot, value);
        return value;
    }

    /**
     * Weaves {@code AtomicReference.getAcquire}, an acquiring read, as
     * {@link #getAtomicReference}.
     *
     * @param slot the atomic the call site invoked
     * @return the reference the slot held
     * @since 1.12.3
     */
    public static @Nullable Object getAcquireAtomicReference(AtomicReference<Object> slot) {
        AgentConcurrencyUtilHooks.atomicRead(slot);
        ControlledSchedule.point();
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(slot);
        Object released = HappensBefore.releasedSoFar(slot, SLOT_VALUE);
        Object value = aba == null ? slot.getAcquire() : aba.getAcquire(slot);
        HappensBefore.acquireVolatileReference(slot, SLOT_VALUE, value, released);
        AgentConcurrencyUtilHooks.atomicObserved(slot, value);
        return value;
    }

    /**
     * Weaves {@code AtomicReference.updateAndGet} as the loop the JDK runs inside it, made of the
     * woven read and the woven swap: the function's argument comes from a get that acquires what
     * the store of that value published, and the reference it returns is published by a
     * compareAndSet like any other (#1334). Unwoven, the call stored with a volatile write that
     * released nothing, so an object built in the function and read through the slot by another
     * thread looked unordered.
     *
     * @param slot   the atomic the call site invoked
     * @param update the function applied to the current reference, again after a lost swap
     * @return the reference stored
     * @since 1.14.3
     */
    public static @Nullable Object updateAndGetAtomicReference(AtomicReference<Object> slot,
                                                               UnaryOperator<Object> update) {
        for (;;) {
            Object seen = getAtomicReference(slot);
            Object next = update.apply(seen);
            if (swapAtomicReference(slot, seen, next)) {
                AgentConcurrencyUtilHooks.atomicReplaced(slot);
                return next;
            }
        }
    }

    /**
     * Weaves {@code AtomicReference.getAndUpdate}, as {@link #updateAndGetAtomicReference}.
     *
     * @param slot   the atomic the call site invoked
     * @param update the function applied to the current reference, again after a lost swap
     * @return the reference replaced
     * @since 1.14.3
     */
    public static @Nullable Object getAndUpdateAtomicReference(AtomicReference<Object> slot,
                                                               UnaryOperator<Object> update) {
        for (;;) {
            Object seen = getAtomicReference(slot);
            if (swapAtomicReference(slot, seen, update.apply(seen))) {
                AgentConcurrencyUtilHooks.atomicReplaced(slot);
                return seen;
            }
        }
    }

    /**
     * Weaves {@code AtomicReference.accumulateAndGet}, as {@link #updateAndGetAtomicReference}.
     *
     * @param slot        the atomic the call site invoked
     * @param given       the function's second argument
     * @param accumulator the function applied to the current reference and {@code given}
     * @return the reference stored
     * @since 1.14.3
     */
    public static @Nullable Object accumulateAndGetAtomicReference(AtomicReference<Object> slot,
                                                                   @Nullable Object given,
                                                                   BinaryOperator<Object> accumulator) {
        for (;;) {
            Object seen = getAtomicReference(slot);
            Object next = accumulator.apply(seen, given);
            if (swapAtomicReference(slot, seen, next)) {
                AgentConcurrencyUtilHooks.atomicReplaced(slot);
                return next;
            }
        }
    }

    /**
     * Weaves {@code AtomicReference.getAndAccumulate}, as {@link #updateAndGetAtomicReference}.
     *
     * @param slot        the atomic the call site invoked
     * @param given       the function's second argument
     * @param accumulator the function applied to the current reference and {@code given}
     * @return the reference replaced
     * @since 1.14.3
     */
    public static @Nullable Object getAndAccumulateAtomicReference(AtomicReference<Object> slot,
                                                                   @Nullable Object given,
                                                                   BinaryOperator<Object> accumulator) {
        for (;;) {
            Object seen = getAtomicReference(slot);
            if (swapAtomicReference(slot, seen, accumulator.apply(seen, given))) {
                AgentConcurrencyUtilHooks.atomicReplaced(slot);
                return seen;
            }
        }
    }

    /**
     * Weaves {@code AtomicReference.compareAndExchange}: a won exchange is the woven
     * compareAndSet, publishing {@code update}; a lost one publishes nothing and returns a
     * reference the slot held instead, read with the woven get, so it acquires what the store
     * of that reference published (#1334). The witness is read after the swap failed, not by it;
     * one equal to {@code expected} means the slot went back, and the swap is tried again.
     *
     * @param slot     the atomic the call site invoked
     * @param expected the reference the slot must hold
     * @param update   the reference to store
     * @return {@code expected} when the exchange happened, otherwise what the slot held
     * @since 1.14.3
     */
    @SuppressWarnings("ReferenceEquality") // the slot compares by identity
    public static @Nullable Object compareAndExchangeAtomicReference(AtomicReference<Object> slot,
                                                                     @Nullable Object expected,
                                                                     @Nullable Object update) {
        for (;;) {
            if (compareAndSetAtomicReference(slot, expected, update)) {
                return expected;
            }
            Object witness = getAtomicReference(slot);
            if (witness != expected) { // NOPMD CompareObjectsWithEquals - the slot compares by identity
                return witness;
            }
        }
    }

    /**
     * Weaves {@code AtomicReference.weakCompareAndSetVolatile} as the strong swap, which a weak
     * one may always be: it stores with a volatile write and publishes like
     * {@link #compareAndSetAtomicReference} (#1334). {@code weakCompareAndSetPlain} and the
     * deprecated {@code weakCompareAndSet} have plain memory semantics and stay unwoven.
     *
     * @param slot     the atomic the call site invoked
     * @param expected the reference the slot must hold
     * @param update   the reference to store
     * @return whether the swap happened
     * @since 1.14.3
     */
    public static boolean weakCompareAndSetVolatileAtomicReference(AtomicReference<Object> slot,
                                                                   @Nullable Object expected,
                                                                   @Nullable Object update) {
        return compareAndSetAtomicReference(slot, expected, update);
    }

    /**
     * Weaves {@code AtomicReferenceArray.updateAndGet} as {@link #updateAndGetAtomicReference}
     * does the atomic's: the woven get of the element, then the woven compareAndSet, so the
     * reference the function returns is published and its argument acquired (#1336).
     *
     * @param slots  the array the call site invoked
     * @param index  the element
     * @param update the function applied to the current reference, again after a lost swap
     * @return the reference stored
     * @since 1.14.4
     */
    public static @Nullable Object updateAndGetReferenceArray(AtomicReferenceArray<Object> slots, int index,
                                                              UnaryOperator<Object> update) {
        for (;;) {
            Object seen = getReferenceArray(slots, index);
            Object next = update.apply(seen);
            if (compareAndSetReferenceArray(slots, index, seen, next)) {
                return next;
            }
        }
    }

    /**
     * Weaves {@code AtomicReferenceArray.getAndUpdate}, as {@link #updateAndGetReferenceArray}.
     *
     * @param slots  the array the call site invoked
     * @param index  the element
     * @param update the function applied to the current reference, again after a lost swap
     * @return the reference replaced
     * @since 1.14.4
     */
    public static @Nullable Object getAndUpdateReferenceArray(AtomicReferenceArray<Object> slots, int index,
                                                              UnaryOperator<Object> update) {
        for (;;) {
            Object seen = getReferenceArray(slots, index);
            if (compareAndSetReferenceArray(slots, index, seen, update.apply(seen))) {
                return seen;
            }
        }
    }

    /**
     * Weaves {@code AtomicReferenceArray.accumulateAndGet}, as {@link #updateAndGetReferenceArray}.
     *
     * @param slots       the array the call site invoked
     * @param index       the element
     * @param given       the function's second argument
     * @param accumulator the function applied to the current reference and {@code given}
     * @return the reference stored
     * @since 1.14.4
     */
    public static @Nullable Object accumulateAndGetReferenceArray(AtomicReferenceArray<Object> slots, int index,
                                                                  @Nullable Object given,
                                                                  BinaryOperator<Object> accumulator) {
        for (;;) {
            Object seen = getReferenceArray(slots, index);
            Object next = accumulator.apply(seen, given);
            if (compareAndSetReferenceArray(slots, index, seen, next)) {
                return next;
            }
        }
    }

    /**
     * Weaves {@code AtomicReferenceArray.getAndAccumulate}, as {@link #updateAndGetReferenceArray}.
     *
     * @param slots       the array the call site invoked
     * @param index       the element
     * @param given       the function's second argument
     * @param accumulator the function applied to the current reference and {@code given}
     * @return the reference replaced
     * @since 1.14.4
     */
    public static @Nullable Object getAndAccumulateReferenceArray(AtomicReferenceArray<Object> slots, int index,
                                                                  @Nullable Object given,
                                                                  BinaryOperator<Object> accumulator) {
        for (;;) {
            Object seen = getReferenceArray(slots, index);
            if (compareAndSetReferenceArray(slots, index, seen, accumulator.apply(seen, given))) {
                return seen;
            }
        }
    }

    /**
     * Weaves {@code AtomicReferenceArray.compareAndExchange} as
     * {@link #compareAndExchangeAtomicReference} does the atomic's (#1336): a won exchange is the
     * woven compareAndSet; a lost one returns what the element held, read with the woven get.
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @param expected the reference the element must hold
     * @param update   the reference to store
     * @return {@code expected} when the exchange happened, otherwise what the element held
     * @since 1.14.4
     */
    @SuppressWarnings("ReferenceEquality") // the element compares by identity
    public static @Nullable Object compareAndExchangeReferenceArray(AtomicReferenceArray<Object> slots, int index,
                                                                    @Nullable Object expected,
                                                                    @Nullable Object update) {
        for (;;) {
            if (compareAndSetReferenceArray(slots, index, expected, update)) {
                return expected;
            }
            Object witness = getReferenceArray(slots, index);
            if (witness != expected) { // NOPMD CompareObjectsWithEquals - the element compares by identity
                return witness;
            }
        }
    }

    /**
     * Weaves {@code AtomicReferenceArray.weakCompareAndSetVolatile} as the strong swap, which a
     * weak one may always be (#1336). {@code weakCompareAndSetPlain} and the deprecated
     * {@code weakCompareAndSet} have plain memory semantics and stay unwoven.
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @param expected the reference the element must hold
     * @param update   the reference to store
     * @return whether the swap happened
     * @since 1.14.4
     */
    public static boolean weakCompareAndSetVolatileReferenceArray(AtomicReferenceArray<Object> slots, int index,
                                                                  @Nullable Object expected,
                                                                  @Nullable Object update) {
        return compareAndSetReferenceArray(slots, index, expected, update);
    }

    /**
     * Weaves {@code AtomicReferenceFieldUpdater.updateAndGet} as
     * {@link #updateAndGetAtomicReference} does the atomic's: the woven get of the receiver's
     * slot, then the woven compareAndSet (#1336).
     *
     * @param updater  the updater the call site invoked
     * @param receiver the object whose field is the slot
     * @param update   the function applied to the current reference, again after a lost swap
     * @return the reference stored
     * @since 1.14.4
     */
    public static @Nullable Object updateAndGetReferenceUpdater(AtomicReferenceFieldUpdater<Object, Object> updater,
                                                                Object receiver, UnaryOperator<Object> update) {
        for (;;) {
            Object seen = getReferenceUpdater(updater, receiver);
            Object next = update.apply(seen);
            if (compareAndSetReferenceUpdater(updater, receiver, seen, next)) {
                return next;
            }
        }
    }

    /**
     * Weaves {@code AtomicReferenceFieldUpdater.getAndUpdate}, as {@link #updateAndGetReferenceUpdater}.
     *
     * @param updater  the updater the call site invoked
     * @param receiver the object whose field is the slot
     * @param update   the function applied to the current reference, again after a lost swap
     * @return the reference replaced
     * @since 1.14.4
     */
    public static @Nullable Object getAndUpdateReferenceUpdater(AtomicReferenceFieldUpdater<Object, Object> updater,
                                                                Object receiver, UnaryOperator<Object> update) {
        for (;;) {
            Object seen = getReferenceUpdater(updater, receiver);
            if (compareAndSetReferenceUpdater(updater, receiver, seen, update.apply(seen))) {
                return seen;
            }
        }
    }

    /**
     * Weaves {@code AtomicReferenceFieldUpdater.accumulateAndGet}, as
     * {@link #updateAndGetReferenceUpdater}.
     *
     * @param updater     the updater the call site invoked
     * @param receiver    the object whose field is the slot
     * @param given       the function's second argument
     * @param accumulator the function applied to the current reference and {@code given}
     * @return the reference stored
     * @since 1.14.4
     */
    public static @Nullable Object accumulateAndGetReferenceUpdater(
            AtomicReferenceFieldUpdater<Object, Object> updater, Object receiver,
            @Nullable Object given, BinaryOperator<Object> accumulator) {
        for (;;) {
            Object seen = getReferenceUpdater(updater, receiver);
            Object next = accumulator.apply(seen, given);
            if (compareAndSetReferenceUpdater(updater, receiver, seen, next)) {
                return next;
            }
        }
    }

    /**
     * Weaves {@code AtomicReferenceFieldUpdater.getAndAccumulate}, as
     * {@link #updateAndGetReferenceUpdater}.
     *
     * @param updater     the updater the call site invoked
     * @param receiver    the object whose field is the slot
     * @param given       the function's second argument
     * @param accumulator the function applied to the current reference and {@code given}
     * @return the reference replaced
     * @since 1.14.4
     */
    public static @Nullable Object getAndAccumulateReferenceUpdater(
            AtomicReferenceFieldUpdater<Object, Object> updater, Object receiver,
            @Nullable Object given, BinaryOperator<Object> accumulator) {
        for (;;) {
            Object seen = getReferenceUpdater(updater, receiver);
            if (compareAndSetReferenceUpdater(updater, receiver, seen, accumulator.apply(seen, given))) {
                return seen;
            }
        }
    }

    /**
     * Weaves a reference {@code VarHandle.compareAndExchange} on an instance field as
     * {@link #compareAndExchangeAtomicReference} does the atomic's (#1336): a won exchange is the
     * woven compareAndSet; a lost one returns what the field held, read with the woven
     * {@code getVolatile}.
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field is the slot
     * @param expected the reference the field must hold
     * @param update   the reference to store
     * @return {@code expected} when the exchange happened, otherwise what the field held
     * @since 1.14.4
     */
    @SuppressWarnings("ReferenceEquality") // the field compares by identity
    public static @Nullable Object compareAndExchangeReferenceHandle(VarHandle handle, Object receiver,
                                                                     @Nullable Object expected,
                                                                     @Nullable Object update) {
        if (!readsWhatItSwaps(handle)) {
            return exchangeOnce(ReferenceIn.FIELD, handle, receiver, handle, 0, ReferenceSlots.fieldOf(handle),
                    AgentConcurrencyUtilHooks.abaSlot(receiver, handle), expected, update, true,
                    () -> handle.withInvokeBehavior().compareAndExchange(receiver, expected, update));
        }
        for (;;) {
            if (compareAndSetReferenceHandle(handle, receiver, expected, update)) {
                return expected;
            }
            Object witness = getVolatileReferenceHandle(handle, receiver);
            if (witness != expected) { // NOPMD CompareObjectsWithEquals - the field compares by identity
                return witness;
            }
        }
    }

    /**
     * Weaves a reference {@code VarHandle.weakCompareAndSet} on an instance field, which has
     * volatile semantics on a handle, as the strong swap a weak one may always be (#1336).
     * {@code weakCompareAndSetPlain} stays unwoven.
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field is the slot
     * @param expected the reference the field must hold
     * @param update   the reference to store
     * @return whether the swap happened
     * @since 1.14.4
     */
    public static boolean weakCompareAndSetReferenceHandle(VarHandle handle, Object receiver,
                                                           @Nullable Object expected,
                                                           @Nullable Object update) {
        return compareAndSetReferenceHandle(handle, receiver, expected, update);
    }

    /**
     * {@link #compareAndExchangeReferenceHandle} for a static field (#1336).
     *
     * @param handle   the handle the call site invoked
     * @param expected the reference the field must hold
     * @param update   the reference to store
     * @return {@code expected} when the exchange happened, otherwise what the field held
     * @since 1.14.4
     */
    @SuppressWarnings("ReferenceEquality") // the field compares by identity
    public static @Nullable Object compareAndExchangeStaticReferenceHandle(VarHandle handle,
                                                                           @Nullable Object expected,
                                                                           @Nullable Object update) {
        if (!readsWhatItSwaps(handle)) {
            return exchangeOnce(ReferenceIn.HANDLED, handle, handle, null, 0, SLOT_VALUE,
                    AgentConcurrencyUtilHooks.abaSlot(handle), expected, update, true,
                    () -> handle.withInvokeBehavior().compareAndExchange(expected, update));
        }
        for (;;) {
            if (compareAndSetStaticReferenceHandle(handle, expected, update)) {
                return expected;
            }
            Object witness = getVolatileStaticReferenceHandle(handle);
            if (witness != expected) { // NOPMD CompareObjectsWithEquals - the field compares by identity
                return witness;
            }
        }
    }

    /**
     * {@link #weakCompareAndSetReferenceHandle} for a static field (#1336).
     *
     * @param handle   the handle the call site invoked
     * @param expected the reference the field must hold
     * @param update   the reference to store
     * @return whether the swap happened
     * @since 1.14.4
     */
    public static boolean weakCompareAndSetStaticReferenceHandle(VarHandle handle,
                                                                 @Nullable Object expected,
                                                                 @Nullable Object update) {
        return compareAndSetStaticReferenceHandle(handle, expected, update);
    }

    /**
     * {@link #compareAndExchangeReferenceHandle} for an array element (#1336).
     *
     * @param handle   the handle the call site invoked
     * @param array    the array whose element at {@code index} is the slot
     * @param index    the element
     * @param expected the reference the element must hold
     * @param update   the reference to store
     * @return {@code expected} when the exchange happened, otherwise what the element held
     * @since 1.14.4
     */
    @SuppressWarnings("ReferenceEquality") // the element compares by identity
    public static @Nullable Object compareAndExchangeArrayReferenceHandle(VarHandle handle, Object array,
                                                                          int index, @Nullable Object expected,
                                                                          @Nullable Object update) {
        if (!readsWhatItSwaps(handle)) {
            return exchangeOnce(ReferenceIn.HANDLED, handle, array, handle, index, ReferenceSlots.element(index),
                    AgentConcurrencyUtilHooks.abaSlot(array, index), expected, update, true,
                    () -> handle.withInvokeBehavior().compareAndExchange(array, index, expected, update));
        }
        for (;;) {
            if (compareAndSetArrayReferenceHandle(handle, array, index, expected, update)) {
                return expected;
            }
            Object witness = getVolatileArrayReferenceHandle(handle, array, index);
            if (witness != expected) { // NOPMD CompareObjectsWithEquals - the element compares by identity
                return witness;
            }
        }
    }

    /**
     * {@link #weakCompareAndSetReferenceHandle} for an array element (#1336).
     *
     * @param handle   the handle the call site invoked
     * @param array    the array whose element at {@code index} is the slot
     * @param index    the element
     * @param expected the reference the element must hold
     * @param update   the reference to store
     * @return whether the swap happened
     * @since 1.14.4
     */
    public static boolean weakCompareAndSetArrayReferenceHandle(VarHandle handle, Object array, int index,
                                                                @Nullable Object expected,
                                                                @Nullable Object update) {
        return compareAndSetArrayReferenceHandle(handle, array, index, expected, update);
    }

    // ---- One-sided swaps of the reference slots (#1336) ------------------------------------------
    //
    // A release swap publishes what it stored, as compareAndSet does, and acquires nothing, so the
    // witness of a lost compareAndExchangeRelease orders nothing. An acquire swap is the other half:
    // it acquires what the store of the reference it read published, and the one it stores is
    // published to nobody. Each runs the JDK's own one-sided call, never a stronger swap; a weak one of
    // an atomic or an array runs as the strong exchange of the same side, which a weak one may always be.

    /** What holds a reference a hook swaps. */
    private enum ReferenceIn {

        /** An {@code AtomicReference}. */
        ATOMIC(true),

        /** An element of an {@code AtomicReferenceArray}. */
        ELEMENT(true),

        /** A field an updater or a {@code VarHandle} reaches. */
        FIELD(false),

        /** An array element a {@code VarHandle} reaches, or a static field, for which its handle stands. */
        HANDLED(false);

        /** As {@link NumberIn#readDecides}; an updater refuses an object of the wrong type whatever its field holds. */
        final boolean readDecides;

        ReferenceIn(boolean readDecides) {
            this.readDecides = readDecides;
        }

        /**
         * Offers {@code update} to the slot, named as {@link #slotOffered} is told. Called for a swap about to be made
         * and not for one a read has decided: an offer costs more than the swap does.
         */
        void offered(@Nullable Object update, Object holder, @Nullable Object selector, int index) {
            switch (this) {
                case ATOMIC -> ownershipOffered(update, holder);
                case FIELD -> slotOffered(update, holder, System.identityHashCode(selector));
                case ELEMENT, HANDLED -> slotOffered(update, holder, index);
            }
        }

        /** Takes back what {@link #offered} released, where it does release, because the swap lost. */
        void refused(@Nullable Object update, Object holder) {
            if (this == ATOMIC) {
                ownershipRefused(update, holder);
            }
        }
    }

    /**
     * Performs {@code swap}, a compare-and-set of the slot {@code field} names inside {@code holder}, and
     * orders the calling thread after the store of what it found there, whether it won or not.
     *
     * <p>It reads the slot first, as a {@code get} does. That is what keeps a slot handed back and forth ordered: a
     * store of the object that is still to be released is waited for here, where nobody can be waiting for this
     * thread, and whoever swaps the expected object back in later reads this thread's own store first, and waits for
     * its release in turn. The program's own call is made whatever that read says when it may throw whatever the
     * slot holds ({@link ReferenceIn#readDecides}). One that loses although the slot held what it expected goes round
     * again: the store that beat it is then what the read finds, and the calling thread, which knows that somebody
     * did, comes after it.
     *
     * @param kind  what holds the reference
     * @param reads whether the swap reads as a {@code get} does; a release swap does not (#1336), and the read before
     *              it tells only whether it can win
     * @param read  reads the object the swap will compare, or {@code null} when that cannot be read ({@link #readBy})
     */
    @SuppressWarnings("ReferenceEquality") // the slot compares by identity
    private static boolean swapReference(ReferenceIn kind, Object holder, @Nullable Object selector, int index,
                                         @Nullable String field, ABAProblemDetector.@Nullable AgentSlot aba,
                                         @Nullable Object expected, @Nullable Object update, boolean reads,
                                         ABAProblemDetector.AgentSlot.@Nullable SlotRead read,
                                         ABAProblemDetector.AgentSlot.SlotSwap swap) {
        for (;;) {
            Object released = HappensBefore.releasedSoFar(holder, field);
            boolean held = true;
            if (read != null && field != null) {
                Object seen = read.read(holder, selector, index);
                if (reads) {
                    slotAcquired(holder, field, seen, released);
                }
                held = seen == expected; // NOPMD CompareObjectsWithEquals - the slot compares by identity
            }
            if ((held || !kind.readDecides) && swapOnce(kind, holder, selector, index, field, aba, expected, update, reads,
                    held ? released : HappensBefore.DOUBTFUL, swap)) {
                return true;
            }
            if (!held || read == null || field == null || !reads) {
                if (aba != null) {
                    aba.refused();
                }
                return false;
            }
        }
    }

    /**
     * {@return {@code read}, or {@code null} when what it reads through {@code handle} is not what a swap through it
     * compares} A handle that converts what it reads makes another object of it each time, and one of a primitive
     * boxes it.
     */
    private static ABAProblemDetector.AgentSlot.@Nullable SlotRead readBy(
            VarHandle handle, ABAProblemDetector.AgentSlot.SlotRead read) {
        return readsWhatItSwaps(handle) ? read : null;
    }

    private static boolean readsWhatItSwaps(VarHandle handle) {
        return !handle.varType().isPrimitive() && ReferenceSlots.isDirect(handle);
    }

    /**
     * One attempt of a compare-and-set, announced beforehand and released once it has won.
     *
     * <p>After the swap, not before: a release a failed swap left behind would match a later read of the same
     * object stored by somebody else. A read that returns the object before the release lands finds the swap
     * announced, waits for it to end, and then finds the release (#1328).
     *
     * <p>A swap that won looks once more for the store of what it expected: since {@link #swapReference} read it,
     * another thread may have taken the object out and put it back. That one may still be about to release it, and
     * then this thread waits only once it has released its own.
     *
     * @param reads    whether the swap reads as a {@code get} does; a release swap does not
     * @param released what the slot had released before it was seen to hold what is expected, or
     *                 {@link HappensBefore#DOUBTFUL} when it held something else
     */
    private static boolean swapOnce(ReferenceIn kind, Object holder, @Nullable Object selector, int index,
                                    @Nullable String field, ABAProblemDetector.@Nullable AgentSlot aba,
                                    @Nullable Object expected, @Nullable Object update, boolean reads,
                                    @Nullable Object released, ABAProblemDetector.AgentSlot.SlotSwap swap) {
        boolean swapped;
        boolean late = false;
        kind.offered(update, holder, selector, index);
        HappensBefore.swapping(holder, field, update, released);
        try {
            swapped = aba == null ? swap.swap(holder, selector, index, expected, update)
                    : aba.compareAndSet(holder, selector, index, expected, update, swap);
            if (swapped) {
                late = reads && !HappensBefore.acquireReferenceIfReleased(holder, field, expected);
                slotReleased(holder, field, update);
            }
        } finally {
            // A swap that throws stored nothing, and its announcement must not outlive it (#1356).
            HappensBefore.swapEnded();
        }
        if (late) {
            slotAcquired(holder, field, expected, null);
        }
        if (!swapped) {
            kind.refused(update, holder);
        }
        return swapped;
    }

    /**
     * Performs {@code exchange}, a compare-and-exchange through a handle whose reads do not say what it compares
     * ({@link #readsWhatItSwaps}), once: read again, such a slot may seem to hold what was expected although the
     * exchange lost, which no loop of swaps ends on. It won as far as its witness tells.
     *
     * @param reads    whether it reads as a {@code get} does; one that only releases does not
     * @param exchange the call as the program wrote it, of which the witness is returned
     */
    @SuppressWarnings("ReferenceEquality") // the slot compares by identity, except where it holds a primitive
    private static @Nullable Object exchangeOnce(ReferenceIn kind, VarHandle handle, Object holder,
                                                 @Nullable Object selector, int index, @Nullable String field,
                                                 ABAProblemDetector.@Nullable AgentSlot aba, @Nullable Object expected,
                                                 @Nullable Object update, boolean reads,
                                                 Supplier<@Nullable Object> exchange) {
        ControlledSchedule.point();
        @Nullable Object[] witness = new Object[1];
        boolean won = swapOnce(kind, holder, selector, index, field, aba, expected, update, reads,
                HappensBefore.releasedSoFar(holder, field), (h, s, i, e, u) -> {
                    Object found = exchange.get();
                    witness[0] = found;
                    return found == e // NOPMD CompareObjectsWithEquals - the slot compares by identity
                            || (handle.varType().isPrimitive() && found != null && found.equals(e));
                });
        if (!won && reads) {
            slotAcquired(holder, field, witness[0], null);
        }
        if (!won && aba != null) {
            aba.refused();
        }
        return witness[0];
    }

    /**
     * Performs {@code swap}, an acquire swap of the slot {@code field} names inside {@code holder}:
     * a won one read {@code expected}, so it acquires what the store of that reference published,
     * and releases nothing.
     */
    private static boolean swapAcquiring(Object holder, @Nullable Object selector, int index,
                                         @Nullable String field, ABAProblemDetector.@Nullable AgentSlot aba,
                                         @Nullable Object expected, @Nullable Object update,
                                         ABAProblemDetector.AgentSlot.SlotSwap swap) {
        Object released = HappensBefore.releasedSoFar(holder, field);
        boolean swapped = aba == null ? swap.swap(holder, selector, index, expected, update)
                : aba.compareAndSet(holder, selector, index, expected, update, swap);
        if (swapped) {
            slotAcquired(holder, field, expected, released);
        } else if (aba != null) {
            aba.refused();
        }
        return swapped;
    }

    @SuppressWarnings("unchecked") // the hook that passed it holds the atomic as this type
    private static AtomicReference<Object> asReference(Object holder) {
        return (AtomicReference<Object>) holder;
    }

    /**
     * Weaves {@code AtomicReference.weakCompareAndSetRelease}: a won swap publishes
     * {@code update} to a read that returns it (#1336).
     *
     * @param slot     the atomic the call site invoked
     * @param expected the reference the slot must hold
     * @param update   the reference to store
     * @return whether the swap happened
     * @since 1.17.0
     */
    @SuppressWarnings("ReferenceEquality") // the slot compares by identity
    public static boolean weakCompareAndSetReleaseAtomicReference(
            AtomicReference<Object> slot,
            @Nullable Object expected, @Nullable Object update) {
        AgentConcurrencyUtilHooks.atomicSwapped(slot);
        ControlledSchedule.point();
        boolean swapped = swapReference(ReferenceIn.ATOMIC, slot, null, 0, SLOT_VALUE,
                AgentConcurrencyUtilHooks.abaSlot(slot), expected, update, false, (h, s, i) -> asReference(h).get(),
                (h, s, i, e, u) -> asReference(h).compareAndExchangeRelease(e, u) == e); // NOPMD CompareObjectsWithEquals - the slot compares by identity
        if (swapped) {
            AgentConcurrencyUtilHooks.atomicPublished(slot, update);
        }
        return swapped;
    }

    /**
     * Weaves {@code AtomicReference.weakCompareAndSetAcquire}: a won swap acquires
     * what the store of {@code expected} published, and publishes nothing itself (#1336).
     *
     * @param slot     the atomic the call site invoked
     * @param expected the reference the slot must hold
     * @param update   the reference to store
     * @return whether the swap happened
     * @since 1.17.0
     */
    @SuppressWarnings("ReferenceEquality") // the slot compares by identity
    public static boolean weakCompareAndSetAcquireAtomicReference(
            AtomicReference<Object> slot,
            @Nullable Object expected, @Nullable Object update) {
        AgentConcurrencyUtilHooks.atomicSwapped(slot);
        ControlledSchedule.point();
        ownershipOffered(update, slot);
        ownershipRefused(update, slot); // the offer stays, its release does not: this swap publishes nothing
        boolean swapped = swapAcquiring(slot, null, 0, SLOT_VALUE, AgentConcurrencyUtilHooks.abaSlot(slot), expected, update,
                (h, s, i, e, u) -> asReference(h).compareAndExchangeAcquire(e, u) == e); // NOPMD CompareObjectsWithEquals - the slot compares by identity
        if (swapped) {
            AgentConcurrencyUtilHooks.atomicReplaced(slot);
        }
        return swapped;
    }

    /**
     * Weaves {@code AtomicReference.compareAndExchangeRelease}, as
     * {@link #weakCompareAndSetReleaseAtomicReference}. The witness of a lost exchange is read
     * after it and acquires nothing (#1336); one equal to {@code expected} means the slot went back,
     * and the exchange is tried again.
     *
     * @param slot     the atomic the call site invoked
     * @param expected the reference the slot must hold
     * @param update   the reference to store
     * @return {@code expected} when the exchange happened, otherwise what the slot held
     * @since 1.17.0
     */
    @SuppressWarnings("ReferenceEquality") // the slot compares by identity
    public static @Nullable Object compareAndExchangeReleaseAtomicReference(
            AtomicReference<Object> slot,
            @Nullable Object expected, @Nullable Object update) {
        for (;;) {
            if (weakCompareAndSetReleaseAtomicReference(slot, expected, update)) {
                return expected;
            }
            AgentConcurrencyUtilHooks.atomicRead(slot);
            ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(slot);
            Object witness = aba == null ? slot.getOpaque()
                    : aba.read(slot, null, 0, (h, s, i) -> asReference(h).getOpaque());
            AgentConcurrencyUtilHooks.atomicObserved(slot, witness);
            if (witness != expected) { // NOPMD CompareObjectsWithEquals - the slot compares by identity
                return witness;
            }
        }
    }

    /**
     * Weaves {@code AtomicReference.compareAndExchangeAcquire}, as
     * {@link #weakCompareAndSetAcquireAtomicReference}. The witness of a lost exchange is read
     * with the woven acquiring read, so it acquires what the store of that reference published (#1336).
     *
     * @param slot     the atomic the call site invoked
     * @param expected the reference the slot must hold
     * @param update   the reference to store
     * @return {@code expected} when the exchange happened, otherwise what the slot held
     * @since 1.17.0
     */
    @SuppressWarnings("ReferenceEquality") // the slot compares by identity
    public static @Nullable Object compareAndExchangeAcquireAtomicReference(
            AtomicReference<Object> slot,
            @Nullable Object expected, @Nullable Object update) {
        for (;;) {
            if (weakCompareAndSetAcquireAtomicReference(slot, expected, update)) {
                return expected;
            }
            Object witness = getAcquireAtomicReference(slot);
            if (witness != expected) { // NOPMD CompareObjectsWithEquals - the slot compares by identity
                return witness;
            }
        }
    }

    /**
     * Weaves {@code AtomicReferenceArray.weakCompareAndSetRelease}: a won swap publishes
     * {@code update} to a read that returns it (#1336).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @param expected the reference the element must hold
     * @param update   the reference to store
     * @return whether the swap happened
     * @since 1.17.0
     */
    @SuppressWarnings("ReferenceEquality") // the element compares by identity
    public static boolean weakCompareAndSetReleaseReferenceArray(
            AtomicReferenceArray<Object> slots, int index,
            @Nullable Object expected, @Nullable Object update) {
        ControlledSchedule.point();
        return swapReference(ReferenceIn.ELEMENT, slots, null, index, ReferenceSlots.element(index),
                AgentConcurrencyUtilHooks.abaSlot(slots, index), expected, update, false, (h, s, i) -> asArray(h).get(i),
                (h, s, i, e, u) -> asArray(h).compareAndExchangeRelease(i, e, u) == e); // NOPMD CompareObjectsWithEquals - the element compares by identity
    }

    /**
     * Weaves {@code AtomicReferenceArray.weakCompareAndSetAcquire}: a won swap acquires
     * what the store of {@code expected} published, and publishes nothing itself (#1336).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @param expected the reference the element must hold
     * @param update   the reference to store
     * @return whether the swap happened
     * @since 1.17.0
     */
    @SuppressWarnings("ReferenceEquality") // the element compares by identity
    public static boolean weakCompareAndSetAcquireReferenceArray(
            AtomicReferenceArray<Object> slots, int index,
            @Nullable Object expected, @Nullable Object update) {
        ControlledSchedule.point();
        slotOffered(update, slots, index);
        return swapAcquiring(slots, null, index, ReferenceSlots.element(index), AgentConcurrencyUtilHooks.abaSlot(slots, index), expected, update,
                (h, s, i, e, u) -> asArray(h).compareAndExchangeAcquire(i, e, u) == e); // NOPMD CompareObjectsWithEquals - the element compares by identity
    }

    /**
     * Weaves {@code AtomicReferenceArray.compareAndExchangeRelease}, as
     * {@link #weakCompareAndSetReleaseReferenceArray}. The witness of a lost exchange is read
     * after it and acquires nothing (#1336); one equal to {@code expected} means the element went back,
     * and the exchange is tried again.
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @param expected the reference the element must hold
     * @param update   the reference to store
     * @return {@code expected} when the exchange happened, otherwise what the element held
     * @since 1.17.0
     */
    @SuppressWarnings("ReferenceEquality") // the element compares by identity
    public static @Nullable Object compareAndExchangeReleaseReferenceArray(
            AtomicReferenceArray<Object> slots, int index,
            @Nullable Object expected, @Nullable Object update) {
        for (;;) {
            if (weakCompareAndSetReleaseReferenceArray(slots, index, expected, update)) {
                return expected;
            }
            ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(slots, index);
            Object witness = aba == null ? slots.getOpaque(index)
                    : aba.read(slots, null, index, (h, s, i) -> asArray(h).getOpaque(i));
            if (witness != expected) { // NOPMD CompareObjectsWithEquals - the element compares by identity
                return witness;
            }
        }
    }

    /**
     * Weaves {@code AtomicReferenceArray.compareAndExchangeAcquire}, as
     * {@link #weakCompareAndSetAcquireReferenceArray}. The witness of a lost exchange is read
     * with the woven acquiring read, so it acquires what the store of that reference published (#1336).
     *
     * @param slots    the array the call site invoked
     * @param index    the element
     * @param expected the reference the element must hold
     * @param update   the reference to store
     * @return {@code expected} when the exchange happened, otherwise what the element held
     * @since 1.17.0
     */
    @SuppressWarnings("ReferenceEquality") // the element compares by identity
    public static @Nullable Object compareAndExchangeAcquireReferenceArray(
            AtomicReferenceArray<Object> slots, int index,
            @Nullable Object expected, @Nullable Object update) {
        for (;;) {
            if (weakCompareAndSetAcquireReferenceArray(slots, index, expected, update)) {
                return expected;
            }
            Object witness = getAcquireReferenceArray(slots, index);
            if (witness != expected) { // NOPMD CompareObjectsWithEquals - the element compares by identity
                return witness;
            }
        }
    }

    /**
     * Weaves {@code VarHandle.weakCompareAndSetRelease} on a reference instance field: a won swap publishes
     * {@code update} to a read that returns it (#1336).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field is the slot
     * @param expected the reference the field must hold
     * @param update   the reference to store
     * @return whether the swap happened
     * @since 1.17.0
     */
    @SuppressWarnings("ReferenceEquality") // the field compares by identity
    public static boolean weakCompareAndSetReleaseReferenceHandle(
            VarHandle handle, Object receiver,
            @Nullable Object expected, @Nullable Object update) {
        ControlledSchedule.point();
        return swapReference(ReferenceIn.FIELD, receiver, handle, 0, ReferenceSlots.fieldOf(handle),
                AgentConcurrencyUtilHooks.abaSlot(receiver, handle), expected, update, false,
                readBy(handle, (h, s, i) -> (Object) asHandle(s).withInvokeBehavior().getVolatile(h)),
                (h, s, i, e, u) -> (boolean) asHandle(s).withInvokeBehavior().weakCompareAndSetRelease(h, e, u));
    }

    /**
     * Weaves {@code VarHandle.weakCompareAndSetAcquire} on a reference instance field: a won swap acquires
     * what the store of {@code expected} published, and publishes nothing itself (#1336).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field is the slot
     * @param expected the reference the field must hold
     * @param update   the reference to store
     * @return whether the swap happened
     * @since 1.17.0
     */
    @SuppressWarnings("ReferenceEquality") // the field compares by identity
    public static boolean weakCompareAndSetAcquireReferenceHandle(
            VarHandle handle, Object receiver,
            @Nullable Object expected, @Nullable Object update) {
        ControlledSchedule.point();
        slotOffered(update, receiver, System.identityHashCode(handle));
        return swapAcquiring(receiver, handle, 0, ReferenceSlots.fieldOf(handle), AgentConcurrencyUtilHooks.abaSlot(receiver, handle), expected, update,
                (h, s, i, e, u) -> (boolean) asHandle(s).withInvokeBehavior().weakCompareAndSetAcquire(h, e, u));
    }

    /**
     * Weaves {@code VarHandle.compareAndExchangeRelease} on a reference instance field, as
     * {@link #weakCompareAndSetReleaseReferenceHandle}. The witness of a lost exchange is read
     * after it and acquires nothing (#1336); one equal to {@code expected} means the field went back,
     * and the exchange is tried again.
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field is the slot
     * @param expected the reference the field must hold
     * @param update   the reference to store
     * @return {@code expected} when the exchange happened, otherwise what the field held
     * @since 1.17.0
     */
    @SuppressWarnings("ReferenceEquality") // the field compares by identity
    public static @Nullable Object compareAndExchangeReleaseReferenceHandle(
            VarHandle handle, Object receiver,
            @Nullable Object expected, @Nullable Object update) {
        if (!readsWhatItSwaps(handle)) {
            return exchangeOnce(ReferenceIn.FIELD, handle, receiver, handle, 0, ReferenceSlots.fieldOf(handle),
                    AgentConcurrencyUtilHooks.abaSlot(receiver, handle), expected, update, false,
                    () -> handle.withInvokeBehavior().compareAndExchangeRelease(receiver, expected, update));
        }
        for (;;) {
            if (weakCompareAndSetReleaseReferenceHandle(handle, receiver, expected, update)) {
                return expected;
            }
            ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(receiver, handle);
            Object witness = aba == null ? handle.withInvokeBehavior().getOpaque(receiver)
                    : aba.read(receiver, handle, 0, (h, s, i) -> asHandle(s).withInvokeBehavior().getOpaque(h));
            if (witness != expected) { // NOPMD CompareObjectsWithEquals - the field compares by identity
                return witness;
            }
        }
    }

    /**
     * Weaves {@code VarHandle.compareAndExchangeAcquire} on a reference instance field, as
     * {@link #weakCompareAndSetAcquireReferenceHandle}. The witness of a lost exchange is read
     * with the woven acquiring read, so it acquires what the store of that reference published (#1336).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field is the slot
     * @param expected the reference the field must hold
     * @param update   the reference to store
     * @return {@code expected} when the exchange happened, otherwise what the field held
     * @since 1.17.0
     */
    @SuppressWarnings("ReferenceEquality") // the field compares by identity
    public static @Nullable Object compareAndExchangeAcquireReferenceHandle(
            VarHandle handle, Object receiver,
            @Nullable Object expected, @Nullable Object update) {
        if (!readsWhatItSwaps(handle)) {
            ControlledSchedule.point();
            Object released = HappensBefore.releasedSoFar(receiver, ReferenceSlots.fieldOf(handle));
            Object witness = handle.withInvokeBehavior().compareAndExchangeAcquire(receiver, expected, update);
            slotAcquired(receiver, ReferenceSlots.fieldOf(handle), witness, released);
            return witness;
        }
        for (;;) {
            if (weakCompareAndSetAcquireReferenceHandle(handle, receiver, expected, update)) {
                return expected;
            }
            Object witness = getAcquireReferenceHandle(handle, receiver);
            if (witness != expected) { // NOPMD CompareObjectsWithEquals - the field compares by identity
                return witness;
            }
        }
    }

    /**
     * Weaves {@code VarHandle.weakCompareAndSetRelease} on a reference static field: a won swap publishes
     * {@code update} to a read that returns it (#1336).
     *
     * @param handle   the handle the call site invoked
     * @param expected the reference the field must hold
     * @param update   the reference to store
     * @return whether the swap happened
     * @since 1.17.0
     */
    @SuppressWarnings("ReferenceEquality") // the field compares by identity
    public static boolean weakCompareAndSetReleaseStaticReferenceHandle(
            VarHandle handle,
            @Nullable Object expected, @Nullable Object update) {
        ControlledSchedule.point();
        return swapReference(ReferenceIn.HANDLED, handle, null, 0, SLOT_VALUE, AgentConcurrencyUtilHooks.abaSlot(handle),
                expected, update, false, readBy(handle, (h, s, i) -> (Object) asHandle(h).withInvokeBehavior().getVolatile()),
                (h, s, i, e, u) -> (boolean) asHandle(h).withInvokeBehavior().weakCompareAndSetRelease(e, u));
    }

    /**
     * Weaves {@code VarHandle.weakCompareAndSetAcquire} on a reference static field: a won swap acquires
     * what the store of {@code expected} published, and publishes nothing itself (#1336).
     *
     * @param handle   the handle the call site invoked
     * @param expected the reference the field must hold
     * @param update   the reference to store
     * @return whether the swap happened
     * @since 1.17.0
     */
    @SuppressWarnings("ReferenceEquality") // the field compares by identity
    public static boolean weakCompareAndSetAcquireStaticReferenceHandle(
            VarHandle handle,
            @Nullable Object expected, @Nullable Object update) {
        ControlledSchedule.point();
        slotOffered(update, handle, 0);
        return swapAcquiring(handle, null, 0, SLOT_VALUE, AgentConcurrencyUtilHooks.abaSlot(handle), expected, update,
                (h, s, i, e, u) -> (boolean) asHandle(h).withInvokeBehavior().weakCompareAndSetAcquire(e, u));
    }

    /**
     * Weaves {@code VarHandle.compareAndExchangeRelease} on a reference static field, as
     * {@link #weakCompareAndSetReleaseStaticReferenceHandle}. The witness of a lost exchange is read
     * after it and acquires nothing (#1336); one equal to {@code expected} means the field went back,
     * and the exchange is tried again.
     *
     * @param handle   the handle the call site invoked
     * @param expected the reference the field must hold
     * @param update   the reference to store
     * @return {@code expected} when the exchange happened, otherwise what the field held
     * @since 1.17.0
     */
    @SuppressWarnings("ReferenceEquality") // the field compares by identity
    public static @Nullable Object compareAndExchangeReleaseStaticReferenceHandle(
            VarHandle handle,
            @Nullable Object expected, @Nullable Object update) {
        if (!readsWhatItSwaps(handle)) {
            return exchangeOnce(ReferenceIn.HANDLED, handle, handle, null, 0, SLOT_VALUE,
                    AgentConcurrencyUtilHooks.abaSlot(handle), expected, update, false,
                    () -> handle.withInvokeBehavior().compareAndExchangeRelease(expected, update));
        }
        for (;;) {
            if (weakCompareAndSetReleaseStaticReferenceHandle(handle, expected, update)) {
                return expected;
            }
            ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(handle);
            Object witness = aba == null ? handle.withInvokeBehavior().getOpaque()
                    : aba.read(handle, null, 0, (h, s, i) -> asHandle(h).withInvokeBehavior().getOpaque());
            if (witness != expected) { // NOPMD CompareObjectsWithEquals - the field compares by identity
                return witness;
            }
        }
    }

    /**
     * Weaves {@code VarHandle.compareAndExchangeAcquire} on a reference static field, as
     * {@link #weakCompareAndSetAcquireStaticReferenceHandle}. The witness of a lost exchange is read
     * with the woven acquiring read, so it acquires what the store of that reference published (#1336).
     *
     * @param handle   the handle the call site invoked
     * @param expected the reference the field must hold
     * @param update   the reference to store
     * @return {@code expected} when the exchange happened, otherwise what the field held
     * @since 1.17.0
     */
    @SuppressWarnings("ReferenceEquality") // the field compares by identity
    public static @Nullable Object compareAndExchangeAcquireStaticReferenceHandle(
            VarHandle handle,
            @Nullable Object expected, @Nullable Object update) {
        if (!readsWhatItSwaps(handle)) {
            ControlledSchedule.point();
            Object released = HappensBefore.releasedSoFar(handle, SLOT_VALUE);
            Object witness = handle.withInvokeBehavior().compareAndExchangeAcquire(expected, update);
            slotAcquired(handle, SLOT_VALUE, witness, released);
            return witness;
        }
        for (;;) {
            if (weakCompareAndSetAcquireStaticReferenceHandle(handle, expected, update)) {
                return expected;
            }
            Object witness = getAcquireStaticReferenceHandle(handle);
            if (witness != expected) { // NOPMD CompareObjectsWithEquals - the field compares by identity
                return witness;
            }
        }
    }

    /**
     * Weaves {@code VarHandle.weakCompareAndSetRelease} on a reference array element: a won swap publishes
     * {@code update} to a read that returns it (#1336).
     *
     * @param handle   the handle the call site invoked
     * @param array    the array whose element at {@code index} is the slot
     * @param index    the element
     * @param expected the reference the element must hold
     * @param update   the reference to store
     * @return whether the swap happened
     * @since 1.17.0
     */
    @SuppressWarnings("ReferenceEquality") // the element compares by identity
    public static boolean weakCompareAndSetReleaseArrayReferenceHandle(
            VarHandle handle, Object array, int index,
            @Nullable Object expected, @Nullable Object update) {
        ControlledSchedule.point();
        return swapReference(ReferenceIn.HANDLED, array, handle, index, ReferenceSlots.element(index),
                AgentConcurrencyUtilHooks.abaSlot(array, index), expected, update, false,
                readBy(handle, (h, s, i) -> (Object) asHandle(s).withInvokeBehavior().getVolatile(h, i)),
                (h, s, i, e, u) -> (boolean) asHandle(s).withInvokeBehavior().weakCompareAndSetRelease(h, i, e, u));
    }

    /**
     * Weaves {@code VarHandle.weakCompareAndSetAcquire} on a reference array element: a won swap acquires
     * what the store of {@code expected} published, and publishes nothing itself (#1336).
     *
     * @param handle   the handle the call site invoked
     * @param array    the array whose element at {@code index} is the slot
     * @param index    the element
     * @param expected the reference the element must hold
     * @param update   the reference to store
     * @return whether the swap happened
     * @since 1.17.0
     */
    @SuppressWarnings("ReferenceEquality") // the element compares by identity
    public static boolean weakCompareAndSetAcquireArrayReferenceHandle(
            VarHandle handle, Object array, int index,
            @Nullable Object expected, @Nullable Object update) {
        ControlledSchedule.point();
        slotOffered(update, array, index);
        return swapAcquiring(array, handle, index, ReferenceSlots.element(index), AgentConcurrencyUtilHooks.abaSlot(array, index), expected, update,
                (h, s, i, e, u) -> (boolean) asHandle(s).withInvokeBehavior().weakCompareAndSetAcquire(h, i, e, u));
    }

    /**
     * Weaves {@code VarHandle.compareAndExchangeRelease} on a reference array element, as
     * {@link #weakCompareAndSetReleaseArrayReferenceHandle}. The witness of a lost exchange is read
     * after it and acquires nothing (#1336); one equal to {@code expected} means the element went back,
     * and the exchange is tried again.
     *
     * @param handle   the handle the call site invoked
     * @param array    the array whose element at {@code index} is the slot
     * @param index    the element
     * @param expected the reference the element must hold
     * @param update   the reference to store
     * @return {@code expected} when the exchange happened, otherwise what the element held
     * @since 1.17.0
     */
    @SuppressWarnings("ReferenceEquality") // the element compares by identity
    public static @Nullable Object compareAndExchangeReleaseArrayReferenceHandle(
            VarHandle handle, Object array, int index,
            @Nullable Object expected, @Nullable Object update) {
        if (!readsWhatItSwaps(handle)) {
            return exchangeOnce(ReferenceIn.HANDLED, handle, array, handle, index, ReferenceSlots.element(index),
                    AgentConcurrencyUtilHooks.abaSlot(array, index), expected, update, false,
                    () -> handle.withInvokeBehavior().compareAndExchangeRelease(array, index, expected, update));
        }
        for (;;) {
            if (weakCompareAndSetReleaseArrayReferenceHandle(handle, array, index, expected, update)) {
                return expected;
            }
            ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(array, index);
            Object witness = aba == null ? handle.withInvokeBehavior().getOpaque(array, index)
                    : aba.read(array, handle, index, (h, s, i) -> asHandle(s).withInvokeBehavior().getOpaque(h, i));
            if (witness != expected) { // NOPMD CompareObjectsWithEquals - the element compares by identity
                return witness;
            }
        }
    }

    /**
     * Weaves {@code VarHandle.compareAndExchangeAcquire} on a reference array element, as
     * {@link #weakCompareAndSetAcquireArrayReferenceHandle}. The witness of a lost exchange is read
     * with the woven acquiring read, so it acquires what the store of that reference published (#1336).
     *
     * @param handle   the handle the call site invoked
     * @param array    the array whose element at {@code index} is the slot
     * @param index    the element
     * @param expected the reference the element must hold
     * @param update   the reference to store
     * @return {@code expected} when the exchange happened, otherwise what the element held
     * @since 1.17.0
     */
    @SuppressWarnings("ReferenceEquality") // the element compares by identity
    public static @Nullable Object compareAndExchangeAcquireArrayReferenceHandle(
            VarHandle handle, Object array, int index,
            @Nullable Object expected, @Nullable Object update) {
        if (!readsWhatItSwaps(handle)) {
            ControlledSchedule.point();
            Object released = HappensBefore.releasedSoFar(array, ReferenceSlots.element(index));
            Object witness = handle.withInvokeBehavior().compareAndExchangeAcquire(array, index, expected, update);
            slotAcquired(array, ReferenceSlots.element(index), witness, released);
            return witness;
        }
        for (;;) {
            if (weakCompareAndSetAcquireArrayReferenceHandle(handle, array, index, expected, update)) {
                return expected;
            }
            Object witness = getAcquireArrayReferenceHandle(handle, array, index);
            if (witness != expected) { // NOPMD CompareObjectsWithEquals - the element compares by identity
                return witness;
            }
        }
    }

    /**
     * Weaves {@code AtomicReferenceFieldUpdater.set}: an offer of {@code value} to the receiver's
     * slot (#664).
     *
     * @param updater  the updater the call site invoked
     * @param receiver the object whose field is the slot
     * @param value    the reference to store
     * @since 1.12.2
     */
    public static void setReferenceUpdater(AtomicReferenceFieldUpdater<Object, Object> updater,
                                           Object receiver, @Nullable Object value) {
        ControlledSchedule.point();
        slotOffered(value, receiver, System.identityHashCode(updater));
        slotReleased(receiver, ReferenceSlots.fieldOf(updater), value);
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(receiver, updater);
        if (aba == null) {
            updater.set(receiver, value);
        } else {
            aba.store(receiver, updater, 0, value, (h, s, i) -> asUpdater(s).get(h), (h, s, i, v) -> asUpdater(s).set(h, v));
        }
    }

    /**
     * Weaves {@code AtomicReferenceFieldUpdater.lazySet}: an offer of {@code value} to the
     * receiver's slot (#664).
     *
     * @param updater  the updater the call site invoked
     * @param receiver the object whose field is the slot
     * @param value    the reference to store
     * @since 1.12.2
     */
    public static void lazySetReferenceUpdater(AtomicReferenceFieldUpdater<Object, Object> updater,
                                               Object receiver, @Nullable Object value) {
        ControlledSchedule.point();
        slotOffered(value, receiver, System.identityHashCode(updater));
        slotReleased(receiver, ReferenceSlots.fieldOf(updater), value);
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(receiver, updater);
        if (aba == null) {
            updater.lazySet(receiver, value);
        } else {
            aba.store(receiver, updater, 0, value, (h, s, i) -> asUpdater(s).get(h), (h, s, i, v) -> asUpdater(s).lazySet(h, v));
        }
    }

    /**
     * Weaves {@code AtomicReferenceFieldUpdater.compareAndSet}: an offer of {@code update} to the
     * receiver's slot (#664).
     *
     * @param updater  the updater the call site invoked
     * @param receiver the object whose field is the slot
     * @param expected the reference the slot must hold
     * @param update   the reference to store
     * @return whether the swap happened
     * @since 1.12.2
     */
    public static boolean compareAndSetReferenceUpdater(
            AtomicReferenceFieldUpdater<Object, Object> updater, Object receiver,
            @Nullable Object expected, @Nullable Object update) {
        ControlledSchedule.point();
        return swapReference(ReferenceIn.FIELD, receiver, updater, 0, ReferenceSlots.fieldOf(updater),
                AgentConcurrencyUtilHooks.abaSlot(receiver, updater), expected, update, true,
                (h, s, i) -> asUpdater(s).get(h), (h, s, i, e, u) -> asUpdater(s).compareAndSet(h, e, u));
    }

    /**
     * Weaves {@code AtomicReferenceFieldUpdater.getAndSet}: the reference returned is taken out of
     * the receiver's slot (#555, #664). netty moves a chunk out of a magazine this way.
     *
     * @param updater  the updater the call site invoked
     * @param receiver the object whose field is the slot
     * @param value    the reference to store
     * @return the previous reference
     * @since 1.12.2
     */
    public static @Nullable Object getAndSetReferenceUpdater(
            AtomicReferenceFieldUpdater<Object, Object> updater, Object receiver,
            @Nullable Object value) {
        ControlledSchedule.point();
        slotReleased(receiver, ReferenceSlots.fieldOf(updater), value);
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(receiver, updater);
        Object previous = aba == null ? updater.getAndSet(receiver, value)
                : aba.getAndSet(receiver, updater, 0, value, (h, s, i, v) -> asUpdater(s).getAndSet(h, v));
        slotTaken(previous, receiver, System.identityHashCode(updater));
        return previous;
    }

    /**
     * Weaves {@code AtomicReferenceArray.set}: an offer of {@code value} to the array (#664).
     *
     * @param slots the array the call site invoked
     * @param index the element's index
     * @param value the reference to store
     * @since 1.12.2
     */
    public static void setReferenceArray(AtomicReferenceArray<Object> slots, int index,
                                         @Nullable Object value) {
        ControlledSchedule.point();
        slotOffered(value, slots, index);
        slotReleased(slots, ReferenceSlots.element(index), value);
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(slots, index);
        if (aba == null) {
            slots.set(index, value);
        } else {
            aba.store(slots, null, index, value, (h, s, i) -> asArray(h).get(i), (h, s, i, v) -> asArray(h).set(i, v));
        }
    }

    /**
     * Weaves {@code AtomicReferenceArray.lazySet}: an offer of {@code value} to the array (#664).
     *
     * @param slots the array the call site invoked
     * @param index the element's index
     * @param value the reference to store
     * @since 1.12.2
     */
    public static void lazySetReferenceArray(AtomicReferenceArray<Object> slots, int index,
                                             @Nullable Object value) {
        ControlledSchedule.point();
        slotOffered(value, slots, index);
        slotReleased(slots, ReferenceSlots.element(index), value);
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(slots, index);
        if (aba == null) {
            slots.lazySet(index, value);
        } else {
            aba.store(slots, null, index, value, (h, s, i) -> asArray(h).get(i), (h, s, i, v) -> asArray(h).lazySet(i, v));
        }
    }

    /**
     * Weaves {@code AtomicReferenceArray.setRelease}: an offer of {@code value} to the array (#664).
     *
     * @param slots the array the call site invoked
     * @param index the element's index
     * @param value the reference to store
     * @since 1.12.2
     */
    public static void setReleaseReferenceArray(AtomicReferenceArray<Object> slots, int index,
                                                @Nullable Object value) {
        ControlledSchedule.point();
        slotOffered(value, slots, index);
        slotReleased(slots, ReferenceSlots.element(index), value);
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(slots, index);
        if (aba == null) {
            slots.setRelease(index, value);
        } else {
            aba.store(slots, null, index, value, (h, s, i) -> asArray(h).get(i), (h, s, i, v) -> asArray(h).setRelease(i, v));
        }
    }

    /**
     * Weaves {@code AtomicReferenceArray.compareAndSet}: an offer of {@code update} to the array (#664).
     *
     * @param slots    the array the call site invoked
     * @param index    the element's index
     * @param expected the reference the element must hold
     * @param update   the reference to store
     * @return whether the swap happened
     * @since 1.12.2
     */
    public static boolean compareAndSetReferenceArray(AtomicReferenceArray<Object> slots, int index,
                                                      @Nullable Object expected,
                                                      @Nullable Object update) {
        ControlledSchedule.point();
        return swapReference(ReferenceIn.ELEMENT, slots, null, index, ReferenceSlots.element(index),
                AgentConcurrencyUtilHooks.abaSlot(slots, index), expected, update, true,
                (h, s, i) -> asArray(h).get(i), (h, s, i, e, u) -> asArray(h).compareAndSet(i, e, u));
    }

    /**
     * Weaves {@code AtomicReferenceArray.getAndSet}: the reference returned is taken out of the
     * array (#555, #664).
     *
     * @param slots the array the call site invoked
     * @param index the element's index
     * @param value the reference to store
     * @return the previous reference
     * @since 1.12.2
     */
    public static @Nullable Object getAndSetReferenceArray(AtomicReferenceArray<Object> slots,
                                                           int index, @Nullable Object value) {
        ControlledSchedule.point();
        slotReleased(slots, ReferenceSlots.element(index), value);
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(slots, index);
        Object previous = aba == null ? slots.getAndSet(index, value)
                : aba.getAndSet(slots, null, index, value, (h, s, i, v) -> asArray(h).getAndSet(i, v));
        slotTaken(previous, slots, index);
        return previous;
    }

    /**
     * Weaves {@code VarHandle.set} on a reference instance field: an offer of {@code value} to the
     * receiver's slot (#664).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field is the slot
     * @param value    the reference to store
     * @since 1.12.2
     */
    public static void setReferenceHandle(VarHandle handle, Object receiver, @Nullable Object value) {
        ControlledSchedule.point();
        slotOffered(value, receiver, System.identityHashCode(handle));
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(receiver, handle);
        if (aba == null) {
            handle.withInvokeBehavior().set(receiver, value);
        } else {
            aba.store(receiver, handle, 0, value, (h, s, i) -> asHandle(s).withInvokeBehavior().getVolatile(h), (h, s, i, v) -> asHandle(s).withInvokeBehavior().set(h, v));
        }
    }

    /**
     * Weaves {@code VarHandle.setVolatile} on a reference instance field: an offer (#664).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field is the slot
     * @param value    the reference to store
     * @since 1.12.2
     */
    public static void setVolatileReferenceHandle(VarHandle handle, Object receiver,
                                                  @Nullable Object value) {
        ControlledSchedule.point();
        slotOffered(value, receiver, System.identityHashCode(handle));
        slotReleased(receiver, ReferenceSlots.fieldOf(handle), value);
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(receiver, handle);
        if (aba == null) {
            handle.withInvokeBehavior().setVolatile(receiver, value);
        } else {
            aba.store(receiver, handle, 0, value, (h, s, i) -> asHandle(s).withInvokeBehavior().getVolatile(h), (h, s, i, v) -> asHandle(s).withInvokeBehavior().setVolatile(h, v));
        }
    }

    /**
     * Weaves {@code VarHandle.setRelease} on a reference instance field: an offer (#664).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field is the slot
     * @param value    the reference to store
     * @since 1.12.2
     */
    public static void setReleaseReferenceHandle(VarHandle handle, Object receiver,
                                                 @Nullable Object value) {
        ControlledSchedule.point();
        slotOffered(value, receiver, System.identityHashCode(handle));
        slotReleased(receiver, ReferenceSlots.fieldOf(handle), value);
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(receiver, handle);
        if (aba == null) {
            handle.withInvokeBehavior().setRelease(receiver, value);
        } else {
            aba.store(receiver, handle, 0, value, (h, s, i) -> asHandle(s).withInvokeBehavior().getVolatile(h), (h, s, i, v) -> asHandle(s).withInvokeBehavior().setRelease(h, v));
        }
    }

    /**
     * Weaves {@code VarHandle.setOpaque} on a reference instance field: an offer (#664).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field is the slot
     * @param value    the reference to store
     * @since 1.12.2
     */
    public static void setOpaqueReferenceHandle(VarHandle handle, Object receiver,
                                                @Nullable Object value) {
        ControlledSchedule.point();
        slotOffered(value, receiver, System.identityHashCode(handle));
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(receiver, handle);
        if (aba == null) {
            handle.withInvokeBehavior().setOpaque(receiver, value);
        } else {
            aba.store(receiver, handle, 0, value, (h, s, i) -> asHandle(s).withInvokeBehavior().getVolatile(h), (h, s, i, v) -> asHandle(s).withInvokeBehavior().setOpaque(h, v));
        }
    }

    /**
     * Weaves {@code VarHandle.compareAndSet} on a reference instance field: an offer of
     * {@code update} to the receiver's slot (#664).
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field is the slot
     * @param expected the reference the field must hold
     * @param update   the reference to store
     * @return whether the swap happened
     * @since 1.12.2
     */
    public static boolean compareAndSetReferenceHandle(VarHandle handle, Object receiver,
                                                       @Nullable Object expected,
                                                       @Nullable Object update) {
        ControlledSchedule.point();
        return swapReference(ReferenceIn.FIELD, receiver, handle, 0, ReferenceSlots.fieldOf(handle),
                AgentConcurrencyUtilHooks.abaSlot(receiver, handle), expected, update, true,
                readBy(handle, (h, s, i) -> (Object) asHandle(s).withInvokeBehavior().getVolatile(h)),
                (h, s, i, e, u) -> (boolean) asHandle(s).withInvokeBehavior().compareAndSet(h, e, u));
    }

    /**
     * Weaves {@code VarHandle.getAndSet} on a reference instance field: the reference returned is
     * taken out of the receiver's slot (#555, #664). The weaver casts the result back to the type
     * the call site declared, which is the cast the handle's own invocation would have made.
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field is the slot
     * @param value    the reference to store
     * @return the previous reference
     * @since 1.12.2
     */
    public static @Nullable Object getAndSetReferenceHandle(VarHandle handle, Object receiver,
                                                            @Nullable Object value) {
        ControlledSchedule.point();
        slotReleased(receiver, ReferenceSlots.fieldOf(handle), value);
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(receiver, handle);
        Object previous = aba == null ? handle.withInvokeBehavior().getAndSet(receiver, value)
                : aba.getAndSet(receiver, handle, 0, value, (h, s, i, v) -> asHandle(s).withInvokeBehavior().getAndSet(h, v));
        slotTaken(previous, receiver, System.identityHashCode(handle));
        return previous;
    }

    // ---- VarHandle on static fields (#692) -----------------------------------------------------

    /**
     * Weaves {@code VarHandle.set} on a reference static field: an offer of {@code value} (#692).
     *
     * @param handle the handle the call site invoked
     * @param value  the reference to store
     * @since 1.12.2
     */
    public static void setStaticReferenceHandle(VarHandle handle, @Nullable Object value) {
        ControlledSchedule.point();
        slotOffered(value, handle, 0);
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(handle);
        if (aba == null) {
            handle.withInvokeBehavior().set(value);
        } else {
            aba.store(handle, null, 0, value, (h, s, i) -> asHandle(h).withInvokeBehavior().getVolatile(), (h, s, i, v) -> asHandle(h).withInvokeBehavior().set(v));
        }
    }

    /**
     * Weaves {@code VarHandle.setVolatile} on a reference static field: an offer (#692).
     *
     * @param handle the handle the call site invoked
     * @param value  the reference to store
     * @since 1.12.2
     */
    public static void setVolatileStaticReferenceHandle(VarHandle handle, @Nullable Object value) {
        ControlledSchedule.point();
        slotOffered(value, handle, 0);
        slotReleased(handle, SLOT_VALUE, value);
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(handle);
        if (aba == null) {
            handle.withInvokeBehavior().setVolatile(value);
        } else {
            aba.store(handle, null, 0, value, (h, s, i) -> asHandle(h).withInvokeBehavior().getVolatile(), (h, s, i, v) -> asHandle(h).withInvokeBehavior().setVolatile(v));
        }
    }

    /**
     * Weaves {@code VarHandle.setRelease} on a reference static field: an offer (#692).
     *
     * @param handle the handle the call site invoked
     * @param value  the reference to store
     * @since 1.12.2
     */
    public static void setReleaseStaticReferenceHandle(VarHandle handle, @Nullable Object value) {
        ControlledSchedule.point();
        slotOffered(value, handle, 0);
        slotReleased(handle, SLOT_VALUE, value);
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(handle);
        if (aba == null) {
            handle.withInvokeBehavior().setRelease(value);
        } else {
            aba.store(handle, null, 0, value, (h, s, i) -> asHandle(h).withInvokeBehavior().getVolatile(), (h, s, i, v) -> asHandle(h).withInvokeBehavior().setRelease(v));
        }
    }

    /**
     * Weaves {@code VarHandle.setOpaque} on a reference static field: an offer (#692).
     *
     * @param handle the handle the call site invoked
     * @param value  the reference to store
     * @since 1.12.2
     */
    public static void setOpaqueStaticReferenceHandle(VarHandle handle, @Nullable Object value) {
        ControlledSchedule.point();
        slotOffered(value, handle, 0);
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(handle);
        if (aba == null) {
            handle.withInvokeBehavior().setOpaque(value);
        } else {
            aba.store(handle, null, 0, value, (h, s, i) -> asHandle(h).withInvokeBehavior().getVolatile(), (h, s, i, v) -> asHandle(h).withInvokeBehavior().setOpaque(v));
        }
    }

    /**
     * Weaves {@code VarHandle.compareAndSet} on a reference static field: an offer of
     * {@code update} (#692).
     *
     * @param handle   the handle the call site invoked
     * @param expected the reference the field must hold
     * @param update   the reference to store
     * @return whether the swap happened
     * @since 1.12.2
     */
    public static boolean compareAndSetStaticReferenceHandle(VarHandle handle,
                                                             @Nullable Object expected,
                                                             @Nullable Object update) {
        ControlledSchedule.point();
        return swapReference(ReferenceIn.HANDLED, handle, null, 0, SLOT_VALUE, AgentConcurrencyUtilHooks.abaSlot(handle),
                expected, update, true,
                readBy(handle, (h, s, i) -> (Object) asHandle(h).withInvokeBehavior().getVolatile()),
                (h, s, i, e, u) -> (boolean) asHandle(h).withInvokeBehavior().compareAndSet(e, u));
    }

    /**
     * Weaves {@code VarHandle.getAndSet} on a reference static field: the reference returned is
     * taken (#692).
     *
     * @param handle the handle the call site invoked
     * @param value  the reference to store
     * @return the previous reference
     * @since 1.12.2
     */
    public static @Nullable Object getAndSetStaticReferenceHandle(VarHandle handle,
                                                                 @Nullable Object value) {
        ControlledSchedule.point();
        slotReleased(handle, SLOT_VALUE, value);
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(handle);
        Object previous = aba == null ? handle.withInvokeBehavior().getAndSet(value)
                : aba.getAndSet(handle, null, 0, value, (h, s, i, v) -> asHandle(h).withInvokeBehavior().getAndSet(v));
        slotTaken(previous, handle, 0);
        return previous;
    }

    // ---- VarHandle on array elements (#692) -----------------------------------------------------

    /**
     * Weaves {@code VarHandle.set} on a reference array element: an offer (#692).
     *
     * @param handle the handle the call site invoked
     * @param array  the array whose element is the slot
     * @param index  the index of the element
     * @param value  the reference to store
     * @since 1.12.2
     */
    public static void setArrayReferenceHandle(VarHandle handle, Object array, int index,
                                               @Nullable Object value) {
        ControlledSchedule.point();
        slotOffered(value, array, index);
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(array, index);
        if (aba == null) {
            handle.withInvokeBehavior().set(array, index, value);
        } else {
            aba.store(array, handle, index, value, (h, s, i) -> asHandle(s).withInvokeBehavior().getVolatile(h, i), (h, s, i, v) -> asHandle(s).withInvokeBehavior().set(h, i, v));
        }
    }

    /**
     * Weaves {@code VarHandle.setVolatile} on a reference array element: an offer (#692).
     *
     * @param handle the handle the call site invoked
     * @param array  the array whose element is the slot
     * @param index  the index of the element
     * @param value  the reference to store
     * @since 1.12.2
     */
    public static void setVolatileArrayReferenceHandle(VarHandle handle, Object array, int index,
                                                       @Nullable Object value) {
        ControlledSchedule.point();
        slotOffered(value, array, index);
        slotReleased(array, ReferenceSlots.element(index), value);
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(array, index);
        if (aba == null) {
            handle.withInvokeBehavior().setVolatile(array, index, value);
        } else {
            aba.store(array, handle, index, value, (h, s, i) -> asHandle(s).withInvokeBehavior().getVolatile(h, i), (h, s, i, v) -> asHandle(s).withInvokeBehavior().setVolatile(h, i, v));
        }
    }

    /**
     * Weaves {@code VarHandle.setRelease} on a reference array element: an offer (#692).
     *
     * @param handle the handle the call site invoked
     * @param array  the array whose element is the slot
     * @param index  the index of the element
     * @param value  the reference to store
     * @since 1.12.2
     */
    public static void setReleaseArrayReferenceHandle(VarHandle handle, Object array, int index,
                                                      @Nullable Object value) {
        ControlledSchedule.point();
        slotOffered(value, array, index);
        slotReleased(array, ReferenceSlots.element(index), value);
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(array, index);
        if (aba == null) {
            handle.withInvokeBehavior().setRelease(array, index, value);
        } else {
            aba.store(array, handle, index, value, (h, s, i) -> asHandle(s).withInvokeBehavior().getVolatile(h, i), (h, s, i, v) -> asHandle(s).withInvokeBehavior().setRelease(h, i, v));
        }
    }

    /**
     * Weaves {@code VarHandle.setOpaque} on a reference array element: an offer (#692).
     *
     * @param handle the handle the call site invoked
     * @param array  the array whose element is the slot
     * @param index  the index of the element
     * @param value  the reference to store
     * @since 1.12.2
     */
    public static void setOpaqueArrayReferenceHandle(VarHandle handle, Object array, int index,
                                                     @Nullable Object value) {
        ControlledSchedule.point();
        slotOffered(value, array, index);
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(array, index);
        if (aba == null) {
            handle.withInvokeBehavior().setOpaque(array, index, value);
        } else {
            aba.store(array, handle, index, value, (h, s, i) -> asHandle(s).withInvokeBehavior().getVolatile(h, i), (h, s, i, v) -> asHandle(s).withInvokeBehavior().setOpaque(h, i, v));
        }
    }

    /**
     * Weaves {@code VarHandle.compareAndSet} on a reference array element: an offer (#692).
     *
     * @param handle   the handle the call site invoked
     * @param array    the array whose element is the slot
     * @param index    the index of the element
     * @param expected the reference the element must hold
     * @param update   the reference to store
     * @return whether the swap happened
     * @since 1.12.2
     */
    public static boolean compareAndSetArrayReferenceHandle(VarHandle handle, Object array,
                                                            int index, @Nullable Object expected,
                                                            @Nullable Object update) {
        ControlledSchedule.point();
        return swapReference(ReferenceIn.HANDLED, array, handle, index, ReferenceSlots.element(index),
                AgentConcurrencyUtilHooks.abaSlot(array, index), expected, update, true,
                readBy(handle, (h, s, i) -> (Object) asHandle(s).withInvokeBehavior().getVolatile(h, i)),
                (h, s, i, e, u) -> (boolean) asHandle(s).withInvokeBehavior().compareAndSet(h, i, e, u));
    }

    /**
     * Weaves {@code VarHandle.getAndSet} on a reference array element: a take (#692).
     *
     * @param handle the handle the call site invoked
     * @param array  the array whose element is the slot
     * @param index  the index of the element
     * @param value  the reference to store
     * @return the previous reference
     * @since 1.12.2
     */
    public static @Nullable Object getAndSetArrayReferenceHandle(VarHandle handle, Object array,
                                                                 int index, @Nullable Object value) {
        ControlledSchedule.point();
        slotReleased(array, ReferenceSlots.element(index), value);
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(array, index);
        Object previous = aba == null ? handle.withInvokeBehavior().getAndSet(array, index, value)
                : aba.getAndSet(array, handle, index, value, (h, s, i, v) -> asHandle(s).withInvokeBehavior().getAndSet(h, i, v));
        slotTaken(previous, array, index);
        return previous;
    }

    // ---- AtomicStampedReference (#817) ---------------------------------------------------------
    //
    // Its value is a (reference, stamp) pair. A store releases the slot and a read acquires the
    // store of the very pair it found, as an AtomicReference's acquires the store of its reference;
    // on a thread whose test has an ABAProblemDetector each operation runs through the detector's
    // view of the pair. A subclass may override any of the calls, also by way of one another, so on
    // one the hook makes the call it was asked for and no other: a read that does not show the whole
    // pair then comes after every store so far, and the detector is not asked.

    /** {@return whether the pair {@code slot} holds can be read with a call other than the program's own} */
    private static boolean isPlain(AtomicStampedReference<Object> slot) {
        return slot.getClass() == AtomicStampedReference.class;
    }

    private static ABAProblemDetector.@Nullable AgentSlot stampedAbaSlot(AtomicStampedReference<Object> slot) {
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(slot);
        return aba == null || isPlain(slot) ? aba : null;
    }

    /**
     * Weaves {@code AtomicStampedReference.get(int[])}.
     *
     * @param slot        the atomic the call site invoked
     * @param stampHolder receives the stamp
     * @return the reference
     * @since 1.12.4
     */
    public static @Nullable Object getStampedReference(AtomicStampedReference<Object> slot, int[] stampHolder) {
        ControlledSchedule.point();
        ABAProblemDetector.AgentSlot aba = stampedAbaSlot(slot);
        Object released = HappensBefore.releasedSoFar(slot, SLOT_VALUE);
        Object value = aba == null ? slot.get(stampHolder) : aba.getStamped(slot, stampHolder);
        pairRead(slot, isPlain(slot), value, isPlain(slot) ? stampHolder[0] : 0, released);
        return value;
    }

    /**
     * Weaves {@code AtomicStampedReference.getReference()}.
     *
     * @param slot the atomic the call site invoked
     * @return the reference
     * @since 1.12.4
     */
    public static @Nullable Object getReferenceStampedReference(AtomicStampedReference<Object> slot) {
        ControlledSchedule.point();
        if (!isPlain(slot)) {
            Object answer = slot.getReference();
            pairRead(slot, false, null, 0, null);
            return answer;
        }
        ABAProblemDetector.AgentSlot aba = stampedAbaSlot(slot);
        Object released = HappensBefore.releasedSoFar(slot, SLOT_VALUE);
        int[] stamp = new int[1];
        Object value = aba == null ? slot.get(stamp) : aba.getStamped(slot, stamp);
        pairRead(slot, true, value, stamp[0], released);
        return value;
    }

    /** Orders the calling thread, which read {@code slot}, after the store of the pair it found, if that is known. */
    private static void pairRead(Object slot, boolean known, @Nullable Object value, int stamp,
                                 @Nullable Object released) {
        if (known) {
            HappensBefore.acquirePair(slot, SLOT_VALUE, value, stamp, released);
        } else {
            HappensBefore.acquireVolatile(slot, SLOT_VALUE);
        }
    }

    /**
     * Weaves {@code AtomicStampedReference.getStamp()}: whoever reads a stamp comes after the store that left it,
     * as after a {@link #getReferenceStampedReference}. The stamp alone says nothing of the reference, so no
     * detector takes it for a read of that.
     *
     * @param slot the atomic the call site invoked
     * @return the stamp
     * @since 1.17.0
     */
    public static int getStampStampedReference(AtomicStampedReference<Object> slot) {
        ControlledSchedule.point();
        if (!isPlain(slot)) {
            int answer = slot.getStamp();
            pairRead(slot, false, null, 0, null);
            return answer;
        }
        Object released = HappensBefore.releasedSoFar(slot, SLOT_VALUE);
        int[] stamp = new int[1];
        Object value = slot.get(stamp);
        pairRead(slot, true, value, stamp[0], released);
        return stamp[0];
    }

    /**
     * Weaves {@code AtomicStampedReference.set}.
     *
     * @param slot  the atomic the call site invoked
     * @param value the reference to store
     * @param stamp the stamp to store
     * @since 1.12.4
     */
    public static void setStampedReference(AtomicStampedReference<Object> slot, @Nullable Object value, int stamp) {
        ControlledSchedule.point();
        ABAProblemDetector.AgentSlot aba = stampedAbaSlot(slot);
        // A set of the pair that is there stores nothing and so publishes nothing. The swap tells that in one step:
        // read first and set afterwards, another thread's pair may come in between, and then the set does store.
        if (isPlain(slot) && slot.compareAndSet(value, value, stamp, stamp)) {
            if (aba != null) {
                aba.setAgain(value, stamp);
            }
            return;
        }
        HappensBefore.releasePair(slot, SLOT_VALUE, value, stamp);
        if (aba == null) {
            slot.set(value, stamp);
        } else {
            aba.setStamped(slot, value, stamp);
        }
    }

    /**
     * Weaves {@code AtomicStampedReference.compareAndSet}.
     *
     * @param slot          the atomic the call site invoked
     * @param expected      the reference it must hold
     * @param update        the reference to store
     * @param expectedStamp the stamp it must hold
     * @param newStamp      the stamp to store
     * @return whether it swapped
     * @since 1.12.4
     */
    public static boolean compareAndSetStampedReference(AtomicStampedReference<Object> slot, @Nullable Object expected,
                                                        @Nullable Object update, int expectedStamp, int newStamp) {
        ControlledSchedule.point();
        return stampedSwap(slot, expected, update, expectedStamp, newStamp, false);
    }

    /**
     * Weaves {@code AtomicStampedReference.weakCompareAndSet}.
     *
     * @param slot          the atomic the call site invoked
     * @param expected      the reference it must hold
     * @param update        the reference to store
     * @param expectedStamp the stamp it must hold
     * @param newStamp      the stamp to store
     * @return whether it swapped
     * @since 1.12.4
     */
    public static boolean weakCompareAndSetStampedReference(AtomicStampedReference<Object> slot,
                                                            @Nullable Object expected, @Nullable Object update,
                                                            int expectedStamp, int newStamp) {
        ControlledSchedule.point();
        return stampedSwap(slot, expected, update, expectedStamp, newStamp, true);
    }

    /** As {@link #swapReference}, for the pair. */
    @SuppressWarnings("ReferenceEquality") // the slot compares identity
    private static boolean stampedSwap(AtomicStampedReference<Object> slot, @Nullable Object expected,
                                       @Nullable Object update, int expectedStamp, int newStamp, boolean weak) {
        ABAProblemDetector.AgentSlot aba = stampedAbaSlot(slot);
        boolean known = isPlain(slot);
        for (;;) {
            Object released = HappensBefore.releasedSoFar(slot, SLOT_VALUE);
            if (known) {
                int[] stamp = new int[1];
                Object seen = slot.get(stamp);
                pairRead(slot, true, seen, stamp[0], released);
                if (seen != expected || stamp[0] != expectedStamp) { // NOPMD CompareObjectsWithEquals - identity
                    if (aba != null) {
                        aba.refused();
                    }
                    return false; // as the swap would: the JDK's does nothing but compare the same two
                }
            }
            boolean swapped;
            boolean late = false;
            HappensBefore.swappingPair(slot, SLOT_VALUE, update, newStamp, released);
            try {
                if (aba == null) {
                    swapped = weak ? slot.weakCompareAndSet(expected, update, expectedStamp, newStamp)
                            : slot.compareAndSet(expected, update, expectedStamp, newStamp);
                } else {
                    swapped = aba.compareAndSetStamped(slot, expected, update, expectedStamp, newStamp, weak);
                }
                if (swapped) {
                    late = !pairFound(slot, known, expected, expectedStamp);
                    if (expected != update || expectedStamp != newStamp) { // NOPMD CompareObjectsWithEquals - identity
                        HappensBefore.releasePair(slot, SLOT_VALUE, update, newStamp);
                    }
                }
            } finally {
                // A swap that throws stored nothing, and its announcement must not outlive it (#1356).
                HappensBefore.swapEnded();
            }
            if (late) {
                HappensBefore.acquirePair(slot, SLOT_VALUE, expected, expectedStamp, null);
            }
            if (swapped || !known) {
                return swapped;
            }
        }
    }

    /**
     * Orders the calling thread, whose swap or {@code attemptStamp} or {@code attemptMark} won, after the store of the
     * pair it found. The JDK's classes store nothing when that is the very pair to store, so a caller releases only
     * a pair that differs.
     *
     * @param known whether the class is the JDK's own, so the caller has read what the swap was to find; a class of
     *              the program's own may have found anything, and its thread comes after every store so far
     * @return whether that is done; when not, the store of the pair is still to be released, and the caller is to
     *         come back for it once it has released its own, as {@link #swapOnce} says
     */
    private static boolean pairFound(Object slot, boolean known, @Nullable Object found, int stamp) {
        if (known) {
            return HappensBefore.acquirePairIfReleased(slot, SLOT_VALUE, found, stamp);
        }
        HappensBefore.acquireVolatile(slot, SLOT_VALUE);
        return true;
    }

    /**
     * Weaves {@code AtomicStampedReference.attemptStamp}.
     *
     * @param slot     the atomic the call site invoked
     * @param expected the reference it must hold
     * @param newStamp the stamp to store
     * @return whether the stamp was set
     * @since 1.12.4
     */
    @SuppressWarnings("ReferenceEquality") // the slot compares identity
    public static boolean attemptStampStampedReference(AtomicStampedReference<Object> slot, @Nullable Object expected,
                                                       int newStamp) {
        ControlledSchedule.point();
        ABAProblemDetector.AgentSlot aba = stampedAbaSlot(slot);
        boolean known = isPlain(slot);
        int[] stamp = {~newStamp};
        for (;;) {
            Object released = HappensBefore.releasedSoFar(slot, SLOT_VALUE);
            if (known) {
                Object seen = slot.get(stamp);
                pairRead(slot, true, seen, stamp[0], released);
                if (seen != expected) { // NOPMD CompareObjectsWithEquals - identity
                    return false;
                }
            }
            boolean set;
            boolean late = false;
            HappensBefore.swappingPair(slot, SLOT_VALUE, expected, newStamp, released);
            try {
                set = aba == null ? slot.attemptStamp(expected, newStamp) : aba.attemptStamp(slot, expected, newStamp);
                if (set) {
                    late = !pairFound(slot, known, expected, stamp[0]);
                    if (stamp[0] != newStamp) {
                        HappensBefore.releasePair(slot, SLOT_VALUE, expected, newStamp);
                    }
                }
            } finally {
                HappensBefore.swapEnded(); // as after a swap (#1356)
            }
            if (late) {
                HappensBefore.acquirePair(slot, SLOT_VALUE, expected, stamp[0], null);
            }
            if (set || !known) {
                return set;
            }
        }
    }

    // ---- AtomicMarkableReference ----------------------------------------------------------------
    //
    // The stamped reference's model on a (reference, mark) pair, the mark being a stamp of 0 or 1.

    /** As for a stamped reference. */
    private static boolean isPlain(AtomicMarkableReference<Object> slot) {
        return slot.getClass() == AtomicMarkableReference.class;
    }

    private static int stampOf(boolean mark) {
        return mark ? 1 : 0;
    }

    /**
     * Weaves {@code AtomicMarkableReference.get(boolean[])}.
     *
     * @param slot       the atomic the call site invoked
     * @param markHolder receives the mark
     * @return the reference
     * @since 1.17.0
     */
    public static @Nullable Object getMarkableReference(AtomicMarkableReference<Object> slot, boolean[] markHolder) {
        ControlledSchedule.point();
        Object released = HappensBefore.releasedSoFar(slot, SLOT_VALUE);
        Object value = slot.get(markHolder);
        pairRead(slot, isPlain(slot), value, isPlain(slot) ? stampOf(markHolder[0]) : 0, released);
        return value;
    }

    /**
     * Weaves {@code AtomicMarkableReference.getReference()}.
     *
     * @param slot the atomic the call site invoked
     * @return the reference
     * @since 1.17.0
     */
    public static @Nullable Object getReferenceMarkableReference(AtomicMarkableReference<Object> slot) {
        if (isPlain(slot)) {
            return getMarkableReference(slot, new boolean[1]);
        }
        ControlledSchedule.point();
        Object answer = slot.getReference();
        pairRead(slot, false, null, 0, null);
        return answer;
    }

    /**
     * Weaves {@code AtomicMarkableReference.isMarked()}: whoever reads the mark comes after the store that left it.
     *
     * @param slot the atomic the call site invoked
     * @return the mark
     * @since 1.17.0
     */
    public static boolean isMarkedMarkableReference(AtomicMarkableReference<Object> slot) {
        if (isPlain(slot)) {
            boolean[] mark = new boolean[1];
            getMarkableReference(slot, mark);
            return mark[0];
        }
        ControlledSchedule.point();
        boolean answer = slot.isMarked();
        pairRead(slot, false, null, 0, null);
        return answer;
    }

    /**
     * Weaves {@code AtomicMarkableReference.set}.
     *
     * @param slot  the atomic the call site invoked
     * @param value the reference to store
     * @param mark  the mark to store
     * @since 1.17.0
     */
    @SuppressWarnings("ReferenceEquality") // the slot compares identity
    public static void setMarkableReference(AtomicMarkableReference<Object> slot, @Nullable Object value, boolean mark) {
        ControlledSchedule.point();
        if (isPlain(slot) && slot.compareAndSet(value, value, mark, mark)) {
            return; // the pair that is there: nothing is stored, as in setStampedReference
        }
        HappensBefore.releasePair(slot, SLOT_VALUE, value, stampOf(mark));
        slot.set(value, mark);
    }

    /**
     * Weaves {@code AtomicMarkableReference.compareAndSet}.
     *
     * @param slot         the atomic the call site invoked
     * @param expected     the reference it must hold
     * @param update       the reference to store
     * @param expectedMark the mark it must hold
     * @param newMark      the mark to store
     * @return whether it swapped
     * @since 1.17.0
     */
    public static boolean compareAndSetMarkableReference(AtomicMarkableReference<Object> slot, @Nullable Object expected,
                                                         @Nullable Object update, boolean expectedMark,
                                                         boolean newMark) {
        ControlledSchedule.point();
        return markedSwap(slot, expected, update, expectedMark, newMark, false);
    }

    /**
     * Weaves {@code AtomicMarkableReference.weakCompareAndSet}.
     *
     * @param slot         the atomic the call site invoked
     * @param expected     the reference it must hold
     * @param update       the reference to store
     * @param expectedMark the mark it must hold
     * @param newMark      the mark to store
     * @return whether it swapped
     * @since 1.17.0
     */
    public static boolean weakCompareAndSetMarkableReference(AtomicMarkableReference<Object> slot,
                                                             @Nullable Object expected, @Nullable Object update,
                                                             boolean expectedMark, boolean newMark) {
        ControlledSchedule.point();
        return markedSwap(slot, expected, update, expectedMark, newMark, true);
    }

    /** As {@link #stampedSwap}. */
    @SuppressWarnings("ReferenceEquality") // the slot compares identity
    private static boolean markedSwap(AtomicMarkableReference<Object> slot, @Nullable Object expected,
                                      @Nullable Object update, boolean expectedMark, boolean newMark, boolean weak) {
        boolean known = isPlain(slot);
        for (;;) {
            Object released = HappensBefore.releasedSoFar(slot, SLOT_VALUE);
            if (known) {
                boolean[] mark = new boolean[1];
                Object seen = slot.get(mark);
                pairRead(slot, true, seen, stampOf(mark[0]), released);
                if (seen != expected || mark[0] != expectedMark) { // NOPMD CompareObjectsWithEquals - identity
                    return false; // as in stampedSwap
                }
            }
            boolean swapped;
            boolean late = false;
            HappensBefore.swappingPair(slot, SLOT_VALUE, update, stampOf(newMark), released);
            try {
                swapped = weak ? slot.weakCompareAndSet(expected, update, expectedMark, newMark)
                        : slot.compareAndSet(expected, update, expectedMark, newMark);
                if (swapped) {
                    late = !pairFound(slot, known, expected, stampOf(expectedMark));
                    if (expected != update || expectedMark != newMark) { // NOPMD CompareObjectsWithEquals - identity
                        HappensBefore.releasePair(slot, SLOT_VALUE, update, stampOf(newMark));
                    }
                }
            } finally {
                HappensBefore.swapEnded(); // as after a stamped swap (#1356)
            }
            if (late) {
                HappensBefore.acquirePair(slot, SLOT_VALUE, expected, stampOf(expectedMark), null);
            }
            if (swapped || !known) {
                return swapped;
            }
        }
    }

    /**
     * Weaves {@code AtomicMarkableReference.attemptMark}.
     *
     * @param slot     the atomic the call site invoked
     * @param expected the reference it must hold
     * @param newMark  the mark to store
     * @return whether the mark was set
     * @since 1.17.0
     */
    @SuppressWarnings("ReferenceEquality") // the slot compares identity
    public static boolean attemptMarkMarkableReference(AtomicMarkableReference<Object> slot, @Nullable Object expected,
                                                       boolean newMark) {
        ControlledSchedule.point();
        boolean known = isPlain(slot);
        boolean[] mark = {!newMark};
        for (;;) {
            Object released = HappensBefore.releasedSoFar(slot, SLOT_VALUE);
            if (known) {
                Object seen = slot.get(mark);
                pairRead(slot, true, seen, stampOf(mark[0]), released);
                if (seen != expected) { // NOPMD CompareObjectsWithEquals - identity
                    return false;
                }
            }
            boolean set;
            boolean late = false;
            HappensBefore.swappingPair(slot, SLOT_VALUE, expected, stampOf(newMark), released);
            try {
                set = slot.attemptMark(expected, newMark);
                if (set) {
                    late = !pairFound(slot, known, expected, stampOf(mark[0]));
                    if (mark[0] != newMark) {
                        HappensBefore.releasePair(slot, SLOT_VALUE, expected, stampOf(newMark));
                    }
                }
            } finally {
                HappensBefore.swapEnded(); // as after a stamped swap (#1356)
            }
            if (late) {
                HappensBefore.acquirePair(slot, SLOT_VALUE, expected, stampOf(mark[0]), null);
            }
            if (set || !known) {
                return set;
            }
        }
    }

    // ---- The slot operations the hooks above hand ABAProblemDetector (#817) ---------------------
    //
    // Each lambda passed to an AgentSlot is non-capturing, so it is one shared instance and the hook
    // allocates nothing for it; these name the selector or holder back as its real type.

    @SuppressWarnings("unchecked") // the hook that passed it holds the updater as this type
    private static AtomicReferenceFieldUpdater<Object, Object> asUpdater(@Nullable Object selector) {
        if (selector == null) {
            throw new IllegalStateException("an updater slot was handed no updater");
        }
        return (AtomicReferenceFieldUpdater<Object, Object>) selector;
    }

    @SuppressWarnings("unchecked") // the hook that passed it holds the array as this type
    private static AtomicReferenceArray<Object> asArray(Object holder) {
        return (AtomicReferenceArray<Object>) holder;
    }

    private static VarHandle asHandle(@Nullable Object selector) {
        if (selector == null) {
            throw new IllegalStateException("a handle slot was handed no handle");
        }
        return (VarHandle) selector;
    }

    // ---- Acquiring reads of the reference slots above (#741) ------------------------------------
    //
    // A store into one of these slots releases what the storing thread did so far to the slot's
    // own volatile clock, as an AtomicReference's does, and an acquiring read takes what the store
    // whose value it returned published. Plain and opaque accesses order nothing and stay unwoven
    // or unreleased. A slot is named by the field it reaches, as a direct access to that field is
    // (#813), or by its index; one whose field cannot be told keeps no clock.

    /** The release half of a store into a reference slot; nothing when the slot cannot be named. */
    private static void slotReleased(@Nullable Object owner, @Nullable String field,
                                     @Nullable Object value) {
        if (owner != null && field != null) {
            HappensBefore.releaseVolatileReference(owner, field, value);
        }
    }

    /**
     * The acquire half of {@link #slotReleased}, for the value an acquiring read returned and
     * what the slot had released before that read ({@link HappensBefore#releasedSoFar}, #1328).
     */
    private static void slotAcquired(@Nullable Object owner, @Nullable String field,
                                     @Nullable Object value, @Nullable Object released) {
        if (owner != null && field != null) {
            HappensBefore.acquireVolatileReference(owner, field, value, released);
        }
    }

    /**
     * Weaves {@code AtomicReferenceFieldUpdater.get}, a volatile read of the receiver's field.
     *
     * @param updater  the updater the call site invoked
     * @param receiver the object whose field is the slot
     * @return the reference the field held
     * @since 1.12.4
     */
    public static @Nullable Object getReferenceUpdater(AtomicReferenceFieldUpdater<Object, Object> updater,
                                                       Object receiver) {
        ControlledSchedule.point();
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(receiver, updater);
        Object released = HappensBefore.releasedSoFar(receiver, ReferenceSlots.fieldOf(updater));
        Object value = aba == null ? updater.get(receiver)
                : aba.read(receiver, updater, 0, (h, s, i) -> asUpdater(s).get(h));
        slotAcquired(receiver, ReferenceSlots.fieldOf(updater), value, released);
        return value;
    }

    /**
     * Weaves {@code AtomicReferenceArray.get}, a volatile read of one element.
     *
     * @param slots the array the call site invoked
     * @param index the element's index
     * @return the reference the element held
     * @since 1.12.4
     */
    public static @Nullable Object getReferenceArray(AtomicReferenceArray<Object> slots, int index) {
        ControlledSchedule.point();
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(slots, index);
        Object released = HappensBefore.releasedSoFar(slots, ReferenceSlots.element(index));
        Object value = aba == null ? slots.get(index)
                : aba.read(slots, null, index, (h, s, i) -> asArray(h).get(i));
        slotAcquired(slots, ReferenceSlots.element(index), value, released);
        return value;
    }

    /**
     * Weaves {@code AtomicReferenceArray.getAcquire}, an acquiring read of one element.
     *
     * @param slots the array the call site invoked
     * @param index the element's index
     * @return the reference the element held
     * @since 1.12.4
     */
    public static @Nullable Object getAcquireReferenceArray(AtomicReferenceArray<Object> slots, int index) {
        ControlledSchedule.point();
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(slots, index);
        Object released = HappensBefore.releasedSoFar(slots, ReferenceSlots.element(index));
        Object value = aba == null ? slots.getAcquire(index)
                : aba.read(slots, null, index, (h, s, i) -> asArray(h).getAcquire(i));
        slotAcquired(slots, ReferenceSlots.element(index), value, released);
        return value;
    }

    /**
     * Weaves {@code VarHandle.getVolatile} on a reference instance field.
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field is the slot
     * @return the reference the field held
     * @since 1.12.4
     */
    public static @Nullable Object getVolatileReferenceHandle(VarHandle handle, Object receiver) {
        ControlledSchedule.point();
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(receiver, handle);
        Object released = HappensBefore.releasedSoFar(receiver, ReferenceSlots.fieldOf(handle));
        Object value = aba == null ? handle.withInvokeBehavior().getVolatile(receiver)
                : aba.read(receiver, handle, 0, (h, s, i) -> asHandle(s).withInvokeBehavior().getVolatile(h));
        slotAcquired(receiver, ReferenceSlots.fieldOf(handle), value, released);
        return value;
    }

    /**
     * Weaves {@code VarHandle.getAcquire} on a reference instance field.
     *
     * @param handle   the handle the call site invoked
     * @param receiver the object whose field is the slot
     * @return the reference the field held
     * @since 1.12.4
     */
    public static @Nullable Object getAcquireReferenceHandle(VarHandle handle, Object receiver) {
        ControlledSchedule.point();
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(receiver, handle);
        Object released = HappensBefore.releasedSoFar(receiver, ReferenceSlots.fieldOf(handle));
        Object value = aba == null ? handle.withInvokeBehavior().getAcquire(receiver)
                : aba.read(receiver, handle, 0, (h, s, i) -> asHandle(s).withInvokeBehavior().getAcquire(h));
        slotAcquired(receiver, ReferenceSlots.fieldOf(handle), value, released);
        return value;
    }

    /**
     * Weaves {@code VarHandle.getVolatile} on a reference static field, keyed on the handle.
     *
     * @param handle the handle the call site invoked
     * @return the reference the field held
     * @since 1.12.4
     */
    public static @Nullable Object getVolatileStaticReferenceHandle(VarHandle handle) {
        ControlledSchedule.point();
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(handle);
        Object released = HappensBefore.releasedSoFar(handle, SLOT_VALUE);
        Object value = aba == null ? handle.withInvokeBehavior().getVolatile()
                : aba.read(handle, null, 0, (h, s, i) -> asHandle(h).withInvokeBehavior().getVolatile());
        slotAcquired(handle, SLOT_VALUE, value, released);
        return value;
    }

    /**
     * Weaves {@code VarHandle.getAcquire} on a reference static field, keyed on the handle.
     *
     * @param handle the handle the call site invoked
     * @return the reference the field held
     * @since 1.12.4
     */
    public static @Nullable Object getAcquireStaticReferenceHandle(VarHandle handle) {
        ControlledSchedule.point();
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(handle);
        Object released = HappensBefore.releasedSoFar(handle, SLOT_VALUE);
        Object value = aba == null ? handle.withInvokeBehavior().getAcquire()
                : aba.read(handle, null, 0, (h, s, i) -> asHandle(h).withInvokeBehavior().getAcquire());
        slotAcquired(handle, SLOT_VALUE, value, released);
        return value;
    }

    /**
     * Weaves {@code VarHandle.getVolatile} on a reference array element.
     *
     * @param handle the handle the call site invoked
     * @param array  the array whose element is the slot, keyed with the index
     * @param index  the element's index
     * @return the reference the element held
     * @since 1.12.4
     */
    public static @Nullable Object getVolatileArrayReferenceHandle(VarHandle handle, Object array, int index) {
        ControlledSchedule.point();
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(array, index);
        Object released = HappensBefore.releasedSoFar(array, ReferenceSlots.element(index));
        Object value = aba == null ? handle.withInvokeBehavior().getVolatile(array, index)
                : aba.read(array, handle, index, (h, s, i) -> asHandle(s).withInvokeBehavior().getVolatile(h, i));
        slotAcquired(array, ReferenceSlots.element(index), value, released);
        return value;
    }

    /**
     * Weaves {@code VarHandle.getAcquire} on a reference array element.
     *
     * @param handle the handle the call site invoked
     * @param array  the array whose element is the slot, keyed with the index
     * @param index  the element's index
     * @return the reference the element held
     * @since 1.12.4
     */
    public static @Nullable Object getAcquireArrayReferenceHandle(VarHandle handle, Object array, int index) {
        ControlledSchedule.point();
        ABAProblemDetector.AgentSlot aba = AgentConcurrencyUtilHooks.abaSlot(array, index);
        Object released = HappensBefore.releasedSoFar(array, ReferenceSlots.element(index));
        Object value = aba == null ? handle.withInvokeBehavior().getAcquire(array, index)
                : aba.read(array, handle, index, (h, s, i) -> asHandle(s).withInvokeBehavior().getAcquire(h, i));
        slotAcquired(array, ReferenceSlots.element(index), value, released);
        return value;
    }

    /**
     * The target a container-drained event carries instead of a field identifier (#664); see
     * {@link #OWNERSHIP_TAKEN} for why a reserved name costs nothing on the access path.
     */
    static final String OWNERSHIP_DRAINED = "#ownership-drained";

    /**
     * Records that the calling thread drained {@code container}, removing elements the event does
     * not name one by one.
     *
     * <p>Emitted by the {@code BlockingQueue.drainTo} hooks after the drain returns. Every offer
     * recorded into that container before this event is stale from here on, and the detector drops
     * them, so an element drained and put back through a call nothing observes cannot keep naming
     * its first offerer as owner (#664). Published after the drain, so an offer that drains before
     * it is dropped even when its element was not drained, which can only withhold a finding.
     *
     * <p>Allocation-free and non-throwing like every other hook on this path.
     *
     * @param container the queue that was drained, or {@code null}
     * @since 1.12.2
     */
    public static void ownershipDrained(@Nullable Object container) {
        if (container == null || STOPPED.get()) {
            return;
        }
        int identity = System.identityHashCode(container);
        BUFFER.publish(Thread.currentThread().threadId(), OWNERSHIP_DRAINED, false, 0L, false,
                Integer.MIN_VALUE, identity, false, 0, 0, identity);
        RepeatedReads.forgetAll();
    }

    /**
     * The target an event carries when a thread is about to start another, with the child's id in
     * the lock-fingerprint slot (#745); see {@link #OWNERSHIP_TAKEN} for why a reserved name.
     */
    static final String THREAD_STARTING = "#thread-starting";

    /**
     * The target an event carries when a thread hands a task to an executor, with the task's
     * token in the lock-fingerprint slot (#745).
     */
    static final String TASK_SUBMITTED = "#task-submitted";

    /**
     * The target an event carries when a thread begins a handed task, with its token (#745) and,
     * in the constant slot, how many handed tasks the thread was already running (#834).
     */
    static final String TASK_STARTED = "#task-started";

    /**
     * The target an event carries when a thread has finished the handed task it began (#745),
     * with how many it is still running in the constant slot (#834).
     */
    static final String TASK_ENDED = "#task-ended";

    /**
     * Records that the calling thread is about to start {@code child} (#745).
     *
     * <p>The bridge filters by thread, and the threads it knows are the runner's workers, so a
     * thread a worker starts used to be dropped with every access it made. This event tells the
     * bridge which thread started which: a thread started by one the bridge forwards is forwarded
     * too, from its first access. Published before the start, so it drains ahead of anything the
     * child publishes. Which run a thread belongs to is decided on the drain side, by the bridge of
     * the run that sees this event, so nothing here is left behind on the thread for a later run
     * to find.
     *
     * <p>Allocation-free and non-throwing like every other hook on this path.
     *
     * @param child the thread about to be started, not yet started; {@code null} records nothing
     * @since 1.12.3
     */
    public static void threadStarting(@Nullable Thread child) {
        if (child == null || STOPPED.get()) {
            return;
        }
        BUFFER.publish(Thread.currentThread().threadId(), THREAD_STARTING, false, child.threadId());
        RepeatedReads.forgetAll();
    }

    /**
     * Records that the calling thread hands the task {@code token} names to an executor (#745).
     *
     * <p>The executor starts its threads in code the agent does not weave, and the same thread runs
     * tasks for anyone, so a pool thread is attributed per task rather than per thread: a task
     * submitted by a thread the bridge forwards is forwarded while it runs, and nothing the thread
     * does before or after it is.
     *
     * @param token the task's token, unique in the JVM; see {@link #taskStarted}
     * @since 1.12.3
     */
    public static void taskSubmitted(long token) {
        if (STOPPED.get()) {
            return;
        }
        BUFFER.publish(Thread.currentThread().threadId(), TASK_SUBMITTED, false, token);
        RepeatedReads.forgetAll();
    }

    /**
     * How many handed tasks each thread is running, one inside another (#834). Kept whether or not
     * the registry runs, so the count stays true across a stop and a start.
     */
    private static final ThreadLocal<int[]> TASK_DEPTH = ThreadLocal.withInitial(() -> new int[1]);

    /**
     * Records that the calling thread begins running the task {@code token} names (#745); must be
     * followed by {@link #taskEnded()} on the same thread when the task ends, however it ends.
     *
     * <p>The event also carries how many handed tasks the thread was already running (#834). The
     * ring gives up on an event only after a sustained stall, and a lost end used to leave a pool
     * thread working for the run that submitted the task until that run ended; the next start or
     * end on the thread now says how deep it really is, and the bridge drops what it missed.
     *
     * @param token the token {@link #taskSubmitted} published for the task
     * @since 1.12.3
     */
    public static void taskStarted(long token) {
        int[] depth = TASK_DEPTH.get();
        int running = depth[0];
        depth[0] = running + 1;
        if (STOPPED.get()) {
            return;
        }
        BUFFER.publish(Thread.currentThread().threadId(), TASK_STARTED, false, token, false,
                running);
        RepeatedReads.forgetAll();
    }

    /**
     * Records that the calling thread finished the task it began last (#745), and how many handed
     * tasks it is still running (#834).
     *
     * @since 1.12.3
     */
    public static void taskEnded() {
        int[] depth = TASK_DEPTH.get();
        int running = Math.max(depth[0] - 1, 0);
        depth[0] = running;
        if (STOPPED.get()) {
            return;
        }
        BUFFER.publish(Thread.currentThread().threadId(), TASK_ENDED, false, 0L, false, running);
        RepeatedReads.forgetAll();
    }

    /**
     * Declares that a volatile write in the same method publishes {@code qualifiedName}.
     *
     * <p>Emitted by the weaver at the volatile write, once per plain field that method wrote before
     * it. The fact is static, so recording it repeatedly is harmless and the set only grows.
     *
     * @param qualifiedName the plain field a volatile write publishes
     * @since 1.9.8
     */
    public static void publishedByVolatile(String qualifiedName) {
        if (PUBLISHED_BY_VOLATILE.add(qualifiedName)) {
            RepeatedReads.forgetAll();
        }
    }

    /**
     * Declares that {@code qualifiedName} is mutated through a {@code VarHandle} or an atomic field
     * updater.
     *
     * <p>Such a field belongs to a lock-free protocol: correctness comes from compare-and-swap and
     * from the algorithm's own argument, never from a lock. A lockset has nothing to intersect
     * there, so the honest answer for that field is silence rather than a finding on every access.
     * The weaver emits this where it sees the binding, which is a static fact about the class.
     *
     * @param qualifiedName the field bound to atomic access
     * @since 1.9.8
     */
    public static void atomicallyManaged(String qualifiedName) {
        if (ATOMICALLY_MANAGED.add(qualifiedName)) {
            RepeatedReads.forgetAll();
        }
    }

    /**
     * {@return whether {@code qualifiedName} is mutated through atomic operations}
     *
     * @param qualifiedName the field to ask about
     * @since 1.9.8
     */
    public static boolean isAtomicallyManaged(String qualifiedName) {
        return ATOMICALLY_MANAGED.contains(qualifiedName);
    }

    /**
     * {@return whether a volatile write is known to publish {@code qualifiedName}}
     *
     * @param qualifiedName the field to ask about
     * @since 1.9.8
     */
    public static boolean isPublishedByVolatile(String qualifiedName) {
        return PUBLISHED_BY_VOLATILE.contains(qualifiedName);
    }

    /**
     * Records that the calling thread is leaving a {@code synchronized} block on {@code monitor}.
     *
     * <p>Woven before every {@code MONITOREXIT}, including the one the compiler emits on the
     * exception path out of a {@code synchronized} block, so an exception unwinding through the
     * block releases the lock here too.
     *
     * @param monitor the object whose monitor is being exited
     * @since 1.9.6
     */
    public static void monitorExited(Object monitor) {
        BlockingCleanerActionDetector.wovenMonitorReleasing(monitor); // a Cleaner waiting for it (#2243)
        ControlledSchedule.released(monitor);
        HeldLocks.released(monitor);
        AgentMonitorHooks.lockOrderMonitorExited(monitor);
    }

    /**
     * Starts the background drain thread.  Idempotent — safe to call multiple times.
     *
     * @param callback consumer invoked on each drained event; may be {@code null} to
     *                 use a no-op default (events are simply discarded after drain)
     */
    // The scheduleAtFixedRate ScheduledFuture is intentionally not retained: the periodic
    // drain is stopped by shutting down drainExecutor in stop(), not by cancelling the Future.
    @SuppressWarnings("FutureReturnValueIgnored")
    public static void start(TelemetryEventBuffer.@Nullable DrainCallback callback) {
        // A run starts here, whichever path installs its consumer. Locksets registered for an
        // earlier run's fingerprints were resolved as that run's events arrived, so the table can
        // start empty; a worker thread that cached a registration re-registers on its next access.
        HeldLocks.forgetRegisteredLocksets();
        if (!RUNNING.compareAndSet(false, true)) {
            // Already running, but allow updating the callback.
            setCallback(callback);
            return;
        }
        WrappedStreams.clear(); // not while another run is in one of them
        FlagLocks.clear();
        SynchronizerLocks.clear();
        // Re-arm recordAccess before the drain exists: events published in this window
        // are buffered (the pre-start capture behavior), not dropped.
        STOPPED.set(false);
        drainCallback = callback;
        RepeatedReads.forgetAll();
        drainExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "async-test-telemetry-drain");
            t.setDaemon(true);
            return t;
        });
        drainExecutor.scheduleAtFixedRate(TelemetryRegistry::drainOnce, 0, 1, TimeUnit.MILLISECONDS);
        shutdownHook = new Thread(TelemetryRegistry::stop, "async-test-telemetry-shutdown");
        Runtime.getRuntime().addShutdownHook(shutdownHook);
    }

    /**
     * Starts the registry with a no-op drain callback (events counted but not forwarded).
     */
    public static void start() {
        start(null);
    }

    /**
     * Replaces the active drain callback without affecting the running/stopped state of the
     * registry.
     *
     * <p>The callback field is {@code volatile} and the drain reads it for every event, so an
     * event recorded after the swap goes to the new callback even when a drain was already under
     * way. Passing {@code null} restores the no-op
     * default (drained events are discarded). This is the clear, intention-revealing hook
     * that {@link #start(TelemetryEventBuffer.DrainCallback)} delegates to when it is called
     * while the registry is already running, and the mechanism
     * {@code se.deversity.asynctest.telemetry.TelemetryBridge} uses to attach and detach
     * itself.
     *
     * <p>Because the registry holds a single callback, callers share it: the last
     * {@code setCallback} wins. It does not start or stop the drain thread — pair it with
     * {@link #start()} / {@link #stop()} for lifecycle control.
     *
     * @param callback the new drain callback, or {@code null} for the no-op default
     * @since 1.7.0
     */
    public static void setCallback(TelemetryEventBuffer.@Nullable DrainCallback callback) {
        drainCallback = callback;
        RepeatedReads.forgetAll();
    }

    /**
     * Clears the callback only if it is still {@code expected}, and reports whether it was.
     *
     * <p><strong>Why a conditional clear.</strong> The registry holds one callback, so two
     * {@code @AsyncTest} runs sharing a JVM take it from each other. That much is a documented,
     * accepted trade-off: the per-run thread filter means the run that loses the slot
     * under-reports rather than mis-attributing another run's threads. The unacceptable part was
     * the teardown. An unconditional {@code setCallback(null)} let the run that lost the slot
     * clear the callback belonging to the run that won it, whenever the loser happened to finish
     * first — so the <em>winner</em> went blind for the rest of its execution, its detectors saw
     * nothing, and its test passed green with no warning. The absence hint could not fire either,
     * because the drain thread was still running.
     *
     * <p>Comparing by identity before clearing makes teardown affect only the registration the
     * caller actually made, which turns that silent failure into the documented under-report.
     *
     * @param expected the callback the caller believes it registered
     * @return {@code true} if the callback was cleared, {@code false} if another caller had
     *         already replaced it — in which case the current holder is left untouched
     * @since 1.9.2
     */
    // Identity, not equals: the question is "is this the exact registration I made", and a
    // callback that merely compares equal to ours is a different registration whose slot we have
    // no business clearing. Value equality here would reintroduce the bug this method fixes.
    @SuppressWarnings("ReferenceEquality")
    public static boolean clearCallbackIf(
            TelemetryEventBuffer.@Nullable DrainCallback expected) {
        // A private lock rather than `static synchronized`. The latter takes the monitor of the
        // class object, which any code holding TelemetryRegistry.class can also take, so an
        // unrelated caller could stall this compare-and-clear. It runs during test teardown,
        // where a stall is a hang in somebody's suite rather than a slow method.
        synchronized (CALLBACK_LOCK) {
            if (drainCallback == expected) { // NOPMD CompareObjectsWithEquals - identity is the point
                drainCallback = null;
                return true;
            }
            return false;
        }
    }

    /**
     * The analysing agent options the attached agent runs without, {@code null} until an agent
     * installed (#2045).
     */
    private static volatile @Nullable Set<String> agentOptionsOff;

    /**
     * Called by the agent once, after it installed its transformer, with the options that widen
     * what it weaves (#2045). A clean run then says which were off, since the default mode's
     * silence was read as "nothing there" in eight libraries where {@code fields=true} or
     * {@code collections=true} named a defect.
     *
     * @param fields      whether field instructions are woven ({@code fields=true})
     * @param collections whether collection and thread calls are woven ({@code collections=true}); lock calls are with either
     * @since 1.15.2
     */
    public static void agentInstalled(boolean fields, boolean collections) {
        List<String> off = new ArrayList<>();
        if (!fields) {
            off.add("fields");
        }
        if (!collections) {
            off.add("collections");
        }
        agentOptionsOff = Set.copyOf(off);
    }

    /**
     * {@return the names of the analysing agent options the attached agent runs without, among
     * {@code fields} and {@code collections}} Empty when no agent installed, or when both are set.
     */
    public static Set<String> agentOptionsNotSet() {
        Set<String> off = agentOptionsOff;
        return off == null ? Set.of() : off;
    }

    /** The arguments the agent was attached with, or {@code null} when none said so (#2047). */
    private static volatile @Nullable String agentArguments;

    /**
     * Called by the agent once, after it installed its transformer, with the arguments it was attached
     * with (#2047), so that a report can say what to pass to see it again.
     *
     * @param arguments what followed the {@code =} of {@code -javaagent:}, or what a runtime attach
     *                  passed; {@code null} when there was nothing
     * @since 1.17.0
     */
    public static void agentAttachedWith(@Nullable String arguments) {
        agentArguments = arguments == null ? "" : arguments;
    }

    /**
     * {@return the arguments the agent was attached with}, the empty string when it was given none, and
     * {@code null} when no agent is attached
     *
     * @since 1.17.0
     */
    public static @Nullable String agentArguments() {
        return agentArguments;
    }

    /** The agent's {@code includes=} prefixes, empty when it was given none (#2044). */
    private static volatile List<String> includePrefixes = List.of();

    /** How many classes the agent has woven so far under a prefix of {@link #includePrefixes}. */
    private static volatile @Nullable ToIntFunction<String> wovenUnder;

    /** The prefixes {@link #claimUnmatchedIncludes()} has already handed out. */
    private static final Set<String> UNMATCHED_CLAIMED = ConcurrentHashMap.newKeySet();

    /**
     * Called by the agent once, after it installed its transformer with an {@code includes=}
     * list (#2044): {@code wovenUnder} answers, at the time it is asked, how many classes the agent
     * has woven whose name starts with the given prefix.
     *
     * <p>A misspelt or stale {@code includes=} entry weaves nothing, and a run over the package it
     * meant to name is silently clean. The runner reads these counts at the end of each run to say
     * so.
     *
     * @param prefixes   the {@code includes=} prefixes, in the order given
     * @param wovenUnder the live count of classes woven under one of {@code prefixes}
     * @since 1.15.2
     */
    public static void includesWoven(List<String> prefixes, ToIntFunction<String> wovenUnder) {
        TelemetryRegistry.wovenUnder = wovenUnder;
        includePrefixes = List.copyOf(prefixes);
    }

    /**
     * {@return the {@code includes=} prefixes no woven class has matched so far and that no earlier
     * call returned} Empty when the agent gave no {@code includes=} or is not attached. Each prefix
     * is returned at most once per JVM, so a suite hears about it once.
     */
    public static List<String> claimUnmatchedIncludes() {
        ToIntFunction<String> counts = wovenUnder;
        if (counts == null) {
            return List.of();
        }
        List<String> unmatched = new ArrayList<>();
        for (String prefix : includePrefixes) {
            if (counts.applyAsInt(prefix) == 0 && UNMATCHED_CLAIMED.add(prefix)) {
                unmatched.add(prefix);
            }
        }
        return unmatched;
    }

    /** Forgets what {@link #includesWoven} registered and what was claimed; tests only. */
    static void resetIncludesForTesting() {
        includePrefixes = List.of();
        wovenUnder = null;
        UNMATCHED_CLAIMED.clear();
    }

    /**
     * {@return whether the drain thread is running} True between {@link #start()} and
     * {@link #stop()}, which in practice means "the agent is attached", since
     * {@code AsyncTestAgent.premain} is what starts the registry. Callers that only want to
     * do telemetry work when there is telemetry to do — {@code ConcurrencyRunner} deciding
     * whether to attach a {@link TelemetryBridge} for a run — can gate on this rather than
     * paying for a bridge nothing will ever feed.
     *
     * @since 1.7.0
     */
    public static boolean isRunning() {
        return RUNNING.get();
    }

    /**
     * {@return how many access events this JVM published and then threw away}
     *
     * <p>The ring buffer is bounded. When it stays full and the drain makes no progress,
     * {@link TelemetryEventBuffer#publish} eventually drops the event rather than holding a
     * worker thread hostage, which is the right trade for the program under test and the wrong
     * one to keep quiet about: every dropped event is an access a detector never saw, so a run
     * with a nonzero count here has weaker evidence than its finding list suggests, in both
     * directions. A missing write can hide a race; a missing lock acquisition can invent one.
     *
     * <p>Cumulative for the life of the JVM and never reset, so a harness that reports it should
     * read it once at the end of the run.
     *
     * @since 1.9.8
     */
    public static long droppedEvents() {
        return BUFFER.droppedCount();
    }

    /**
     * {@return how many access events this JVM published}
     *
     * <p>The denominator for {@link #droppedEvents()}, and the first thing to compare when two
     * runs of the same suite reach different conclusions: two runs that published the same number
     * of events and dropped none of them saw the same evidence, so a difference between them is
     * in the analysis rather than in the reach of the weaving.
     *
     * <p>Cumulative for the life of the JVM.
     *
     * @since 1.9.8
     */
    public static long publishedEvents() {
        return BUFFER.publishedCount();
    }

    /**
     * {@return about how many access events woven code made in this JVM}, the repeated reads that
     * were not published included (#1729)
     *
     * @since 1.15.1
     */
    public static long trackedAccesses() {
        return BUFFER.publishedCount() + RepeatedReads.leftOut();
    }

    /**
     * Drains everything published so far to the active callback, and returns once that
     * drain has completed.
     *
     * <p>The buffer is MPSC: {@link TelemetryEventBuffer#drain} may only ever run on one
     * thread. This method therefore does not drain on the calling thread — it submits the
     * drain to the same single-threaded executor that runs the periodic one and waits for
     * it, so the single-consumer contract still holds with the caller blocked rather than
     * competing.
     *
     * <p>The reason it exists: the periodic drain runs every millisecond, so at the moment a
     * run finishes its last round there is up to a millisecond of captured accesses still
     * sitting in the buffer. Analysis that reads the detectors before those arrive sees a
     * truncated picture, and which accesses made it would depend on timing. Flushing
     * immediately before analysis makes the result deterministic.
     *
     * <p>Best-effort and never throws: if the registry is not running there is nothing to
     * drain, and a drain that is rejected, interrupted or slow leaves the pending events for
     * the next periodic cycle rather than failing the test that asked for the flush.
     *
     * <p>Returns at once when nothing has been published since the last flush settled: every
     * event was already drained and the callback already told (#2054). The runner flushes before
     * every round, so with the agent off this was a wait on another thread per round for nothing.
     *
     * @since 1.7.0
     */
    public static void flush() {
        ScheduledExecutorService executor = drainExecutor;
        if (!RUNNING.get() || executor == null) {
            return;
        }
        // Nothing published since the last settled flush was drained and settled, and nothing
        // since: the drain thread has nothing to do, and asking it costs a round trip to another
        // thread, 0.2 to 0.3 ms a round with the agent off on Windows (#2054).
        if (BUFFER.publishedCount() == settledThrough) {
            return;
        }
        try {
            executor.submit(TelemetryRegistry::drainAndSettle).get(FLUSH_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException | RejectedExecutionException ignored) { // NOPMD EmptyCatchBlock — best-effort flush, same rule as drainOnce below
            // The periodic drain will pick these up on its next cycle. Failing here would turn a
            // telemetry hiccup into a test failure, which is the wrong trade for a detector feed.
        }
    }

    /**
     * Flushes remaining events and shuts down the drain thread.  Idempotent.
     *
     * <p>The reads and writes of {@code shutdownHook} / {@code drainExecutor} are not
     * protected by classic singleton synchronization because the {@code RUNNING} CAS
     * above serializes start/stop transitions — only one thread can pass the gate per
     * transition, so the seemingly racy null-check + null-out pattern is safe here.
     */
    @SuppressWarnings("PMD.NonThreadSafeSingleton")
    public static void stop() {
        if (!RUNNING.compareAndSet(true, false)) {
            return;
        }
        // Set before tearing anything down so producers stop feeding the ring as early
        // as possible; recordAccess discards from here on.
        STOPPED.set(true);
        if (shutdownHook != null) {
            try {
                Runtime.getRuntime().removeShutdownHook(shutdownHook);
            } catch (IllegalStateException ignored) {
                // JVM shutdown in progress — hook cannot be removed, which is fine.
                shutdownHook = null;
            }
            shutdownHook = null;
        }
        if (drainExecutor != null) {
            drainExecutor.shutdown();
            try {
                drainExecutor.awaitTermination(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            drainExecutor = null;
        }
        drainOnce(); // final flush
    }

    /**
     * Exposes the shared buffer for testing and advanced consumers.
     *
     * @return the buffer producers publish into
     */
    public static TelemetryEventBuffer buffer() {
        return BUFFER;
    }

    /**
     * {@link #drainOnce()}, then tells the callback the flush it asked for is complete, on the
     * drain thread as every callback method runs (#740). Only a requested flush settles: the
     * periodic drain runs while producers are still running, and settling there would close a
     * speculation whose validation had not been published yet.
     */
    private static void drainAndSettle() {
        drainOnce();
        TelemetryEventBuffer.DrainCallback cb = drainCallback;
        if (cb == null) {
            return;
        }
        try {
            cb.onFlush();
        } catch (RuntimeException | StackOverflowError ignored) { // NOPMD EmptyCatchBlock - same containment rule as drainOnce
            // Best-effort like the drain itself: a failing consumer must not fail the flush.
        }
        // What the drain consumed, not what producers claimed: a slot claimed and not yet written
        // is not drained, and the next flush must still come for it.
        settledThrough = BUFFER.drainedCount();
    }

    /**
     * How many events had been drained when the last requested flush settled, {@code -1} before
     * the first (#2054). Written on the drain thread after the callback's {@code onFlush}, so a
     * caller that reads it also sees what that flush did.
     */
    private static volatile long settledThrough = -1;

    /**
     * Delivers each drained event to the callback installed when that event is drained, not the
     * one installed when the drain began. A drain runs until the ring is empty, so one that read
     * the callback once and was then preempted gave every event the next run published meanwhile
     * to the callback that run had replaced, and the run's detectors never saw them
     * (VolatilePublicationWeavingTest silent on CI, 2026-10-08). Read per event, the callback is
     * the one whose installation happened before the producer published: the run installs its
     * bridge, then starts the threads whose events it wants, and the drain acquires each event.
     */
    private static final TelemetryEventBuffer.DrainCallback CURRENT = new TelemetryEventBuffer.DrainCallback() {
        @Override
        public void onEvent(long threadId, @Nullable String targetField, boolean isWrite) {
            TelemetryEventBuffer.DrainCallback cb = drainCallback;
            if (cb != null) {
                cb.onEvent(threadId, targetField, isWrite);
            }
        }

        @Override
        public void onEvent(long threadId, @Nullable String targetField, boolean isWrite,
                            long lockFingerprint, boolean volatileField, int constantTag,
                            int identity, boolean afterVolatileRead, int ownMonitor,
                            int methodMonitor, int storedIdentity, @Nullable Object receiver,
                            HappensBefore.@Nullable Stamp stamp, long round) {
            TelemetryEventBuffer.DrainCallback cb = drainCallback;
            if (cb != null) {
                cb.onEvent(threadId, targetField, isWrite, lockFingerprint, volatileField, constantTag,
                        identity, afterVolatileRead, ownMonitor, methodMonitor, storedIdentity,
                        receiver, stamp, round);
            }
        }
    };

    private static void drainOnce() {
        try {
            BUFFER.drain(CURRENT);
        } catch (RuntimeException | StackOverflowError ignored) { // NOPMD EmptyCatchBlock — best-effort drain must survive a misbehaving callback
            // scheduleAtFixedRate cancels all future executions if the task throws;
            // telemetry is best-effort, so swallow and keep the periodic drainer alive.
            // StackOverflowError is included (same containment rule as DetectorRegistry
            // .ifIssue): callbacks feed detector code that accumulates user-driven state,
            // and one blown stack must not kill the drain for the rest of the JVM —
            // undrained events would then stall every instrumented thread at the buffer.
        }
    }
}
