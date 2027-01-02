package se.deversity.asynctest.telemetry;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.diagnostics.HappensBefore;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

/**
 * MPSC (multi-producer, single-consumer) lock-free ring buffer for field-access telemetry.
 *
 * <p>The baseline approach of recording detector events via synchronous writes to thread-local
 * lists changes scheduling behaviour: the overhead of capturing a stack trace or acquiring a
 * lock slows the recording thread enough to prevent the race from manifesting — a classic
 * <em>Heisenbug</em> / observer effect.
 *
 * <p>This buffer eliminates that observer effect by keeping the producer path allocation-free
 * and lock-free. Each {@link #publish} call:
 * <ol>
 *   <li>Claims a ring-buffer slot with a single {@link java.util.concurrent.atomic.AtomicLong#getAndIncrement()}</li>
 *   <li>Writes the event fields into the pre-allocated {@link AccessEvent} at that slot</li>
 *   <li>Publishes the slot's sequence number via a VarHandle release fence, signalling
 *       the single consumer that the slot is ready</li>
 * </ol>
 *
 * <p>The single consumer (typically a background drain thread created by
 * {@link TelemetryRegistry}) calls {@link #drain(DrainCallback)} to process all
 * available events without blocking producers.
 *
 * <p><strong>Capacity:</strong> must be a power of two. When the buffer fills, producers
 * apply backpressure by spin-waiting in {@link #publish} until the single consumer drains a
 * slot — events are never overwritten. If the buffer stays full with no consumer progress
 * for a sustained period (no drain thread is running any more), {@link #publish} drops the
 * event instead of spinning forever — see {@link #droppedCount()}. For typical async-test
 * invocation sizes the buffer is never full and neither path is taken.
 *
 * @since 1.6.0
 */
public final class TelemetryEventBuffer {

    /**
     * The {@code constantTag} of an access to a field its method caches a computed value in, whose
     * store carries that value as its stored identity (#1252). The agent's
     * {@code FieldAccessWeaver.SINGLE_CHECK_CACHE}.
     */
    private static final int SINGLE_CHECK_CACHE = Integer.MIN_VALUE + 1;

    /** Callback invoked by the consumer for each drained event. */
    @FunctionalInterface
    public interface DrainCallback {
        /**
         * Invoked for a drained event.
         *
         * @param threadId    {@code Thread.currentThread().threadId()} of the producer that recorded
         *                    the access
         * @param targetField field or method identifier (e.g. {@code "com.example.OrderService.setCount"})
         *                    as produced by the agent's {@code @Advice.Origin("#t.#m")} pattern
         * @param isWrite     true if it was a write access, false otherwise
         */
        void onEvent(long threadId, @Nullable String targetField, boolean isWrite);

        /**
         * Invoked for a drained event, with the locks the producer held when it recorded.
         *
         * <p>A {@code default} rather than a second abstract method on purpose: this is a
         * {@link FunctionalInterface} that callers implement with a lambda, and adding a second
         * abstract method would break every one of them, source and binary alike. Overriding this
         * is how an implementation opts in to the lock information; not overriding it keeps
         * exactly the old behaviour.
         *
         * @param threadId        {@code Thread.currentThread().threadId()} of the producer
         * @param targetField     field or method identifier
         * @param isWrite         true if it was a write access
         * @param lockFingerprint identifies the set of locks the producer held at the access, 0
         *                        for none; see {@code HeldLocks.lockFingerprint()}
         * @since 1.9.6
         */
        default void onEvent(long threadId, @Nullable String targetField, boolean isWrite,
                             long lockFingerprint) {
            onEvent(threadId, targetField, isWrite);
        }

        /**
         * Invoked for a drained event, also saying whether the field is declared {@code volatile}.
         *
         * <p>{@code default} for the same reason as the overload above: implementations are
         * lambdas, and a second abstract method would break all of them. Not overriding it keeps
         * the previous behaviour exactly.
         *
         * @param threadId        {@code Thread.currentThread().threadId()} of the producer
         * @param targetField     field or method identifier
         * @param isWrite         true if it was a write access
         * @param lockFingerprint identifies the set of locks the producer held at the access
         * @param volatileField   whether the accessed field is declared {@code volatile}
         * @since 1.9.8
         */
        default void onEvent(long threadId, @Nullable String targetField, boolean isWrite,
                             long lockFingerprint, boolean volatileField) {
            onEvent(threadId, targetField, isWrite, lockFingerprint);
        }

        /**
         * Invoked for a drained event, also carrying what a constant write stored.
         *
         * @param threadId        producer thread
         * @param targetField     field or method identifier
         * @param isWrite         true for a write
         * @param lockFingerprint locks held at the access
         * @param volatileField   whether the field is declared {@code volatile}
         * @param constantTag     the constant stored, or {@code Integer.MIN_VALUE} for "not a
         *                        knowable constant"
         * @since 1.9.8
         */
        default void onEvent(long threadId, @Nullable String targetField, boolean isWrite,
                             long lockFingerprint, boolean volatileField, int constantTag) {
            onEvent(threadId, targetField, isWrite, lockFingerprint, volatileField);
        }

        /**
         * Invoked for a drained event, also identifying the instance the field belongs to.
         *
         * @param threadId        producer thread
         * @param targetField     field or method identifier
         * @param isWrite         true for a write
         * @param lockFingerprint locks held at the access
         * @param volatileField   whether the field is declared {@code volatile}
         * @param constantTag     the constant stored, {@code Integer.MIN_VALUE} for none
         * @param identity        {@code System.identityHashCode} of the owner, 0 for statics
         * @since 1.9.8
         */
        default void onEvent(long threadId, @Nullable String targetField, boolean isWrite,
                             long lockFingerprint, boolean volatileField, int constantTag,
                             int identity) {
            onEvent(threadId, targetField, isWrite, lockFingerprint, volatileField, constantTag);
        }

        /**
         * Invoked for a drained event, with the volatile-read ordering bit as well.
         *
         * @param threadId          producer thread
         * @param targetField       field or method identifier
         * @param isWrite           true for a write
         * @param lockFingerprint   locks held at the access
         * @param volatileField     whether the field is declared {@code volatile}
         * @param constantTag       the constant stored, {@code Integer.MIN_VALUE} for none
         * @param identity          identity hash of the owner, 0 for statics
         * @param afterVolatileRead whether a volatile field of the owner was read first
         * @since 1.9.8
         */
        default void onEvent(long threadId, @Nullable String targetField, boolean isWrite,
                             long lockFingerprint, boolean volatileField, int constantTag,
                             int identity, boolean afterVolatileRead) {
            onEvent(threadId, targetField, isWrite, lockFingerprint, volatileField, constantTag,
                    identity);
        }

        /**
         * Invoked for a drained event, with the monitors the producer held that its lockset
         * could not know about.
         *
         * <p>Two of them, and both are identity hashes or 0: the monitor of the object the field
         * belongs to, when the producer held it, and the monitor a {@code synchronized} method
         * holds for its whole body, which compiles to no instruction the weaver could see. They
         * travel apart from the fingerprint because they vary per instance and a fingerprint is
         * registered per distinct set; folding them in would register one set per object.
         *
         * @param threadId          producer thread
         * @param targetField       field or method identifier
         * @param isWrite           true for a write
         * @param lockFingerprint   locks held at the access
         * @param volatileField     whether the field is declared {@code volatile}
         * @param constantTag       the constant stored, {@code Integer.MIN_VALUE} for none
         * @param identity          identity hash of the owner, 0 for statics
         * @param afterVolatileRead whether a volatile field of the owner was read first
         * @param ownMonitor        identity hash of the receiver when its monitor was held, else 0
         * @param methodMonitor     identity hash of the synchronized method's monitor, else 0
         * @since 1.9.8
         */
        default void onEvent(long threadId, @Nullable String targetField, boolean isWrite,
                             long lockFingerprint, boolean volatileField, int constantTag,
                             int identity, boolean afterVolatileRead, int ownMonitor,
                             int methodMonitor) {
            onEvent(threadId, targetField, isWrite, lockFingerprint, volatileField, constantTag,
                    identity, afterVolatileRead);
        }

        /**
         * Invoked for a drained event, also carrying the identity of the reference it stored.
         *
         * <p>{@code default} for the same reason as every overload above: implementations are
         * lambdas, and a second abstract method would break all of them. Not overriding it keeps
         * the previous behaviour exactly, which also means an older agent - one whose weaver does
         * not capture stored values - degrades to it rather than to something wrong.
         *
         * @param threadId          producer thread
         * @param targetField       field or method identifier
         * @param isWrite           true for a write
         * @param lockFingerprint   locks held at the access
         * @param volatileField     whether the field is declared {@code volatile}
         * @param constantTag       the constant stored, {@code Integer.MIN_VALUE} for none
         * @param identity          identity hash of the owner, 0 for statics
         * @param afterVolatileRead whether a volatile field of the owner was read first
         * @param ownMonitor        identity hash of the receiver when its monitor was held, else 0
         * @param methodMonitor     identity hash of the synchronized method's monitor, else 0
         * @param storedIdentity    identity hash of the reference this write stored, 0 when the
         *                          write stored no reference or the weaver could not reach it
         * @since 1.9.8
         */
        default void onEvent(long threadId, @Nullable String targetField, boolean isWrite,
                             long lockFingerprint, boolean volatileField, int constantTag,
                             int identity, boolean afterVolatileRead, int ownMonitor,
                             int methodMonitor, int storedIdentity) {
            onEvent(threadId, targetField, isWrite, lockFingerprint, volatileField, constantTag,
                    identity, afterVolatileRead, ownMonitor, methodMonitor);
        }

        /**
         * Invoked for a drained event, also carrying the object the field belongs to.
         *
         * <p>{@code identity} is an identity hash, and two live objects share one often enough to
         * matter once many are tracked. The receiver itself is what tells them apart. It is only
         * lent for the duration of this call: the buffer clears its slot once the callback returns,
         * so an implementation that keeps it decides for itself how long the object stays alive.
         *
         * @param threadId          producer thread
         * @param targetField       field or method identifier
         * @param isWrite           true for a write
         * @param lockFingerprint   locks held at the access
         * @param volatileField     whether the field is declared {@code volatile}
         * @param constantTag       the constant stored, {@code Integer.MIN_VALUE} for none
         * @param identity          identity hash of the owner, 0 for statics
         * @param afterVolatileRead whether a volatile field of the owner was read first
         * @param ownMonitor        identity hash of the receiver when its monitor was held, else 0
         * @param methodMonitor     identity hash of the synchronized method's monitor, else 0
         * @param storedIdentity    identity hash of the reference this write stored, 0 when unknown;
         *                          the stored {@code int} itself when {@code constantTag} is
         *                          {@code Integer.MIN_VALUE + 1}, the mark of an access to a field
         *                          its method caches a computed value in (#1252). The overloads
         *                          without {@code receiver} never see that mark: they get 0 and
         *                          {@code Integer.MIN_VALUE}
         * @param receiver          the object the field belongs to, {@code null} for a static
         *                          field or when the producer did not have it
         * @param stamp             the producer's {@link HappensBefore} clock at the access,
         *                          {@code null} when none was taken
         * @param round             {@link HappensBefore#round()} when the event was published, so
         *                          a consumer can attribute it to the round that produced it
         *                          however late it drains; 0 when unknown
         * @since 1.12.3
         */
        default void onEvent(long threadId, @Nullable String targetField, boolean isWrite,
                             long lockFingerprint, boolean volatileField, int constantTag,
                             int identity, boolean afterVolatileRead, int ownMonitor,
                             int methodMonitor, int storedIdentity, @Nullable Object receiver,
                             HappensBefore.@Nullable Stamp stamp, long round) {
            boolean cached = constantTag == SINGLE_CHECK_CACHE;
            onEvent(threadId, targetField, isWrite, lockFingerprint, volatileField,
                    cached ? Integer.MIN_VALUE : constantTag,
                    identity, afterVolatileRead, ownMonitor, methodMonitor, cached ? 0 : storedIdentity);
        }

        /**
         * Invoked on the drain thread after a drain that {@code TelemetryRegistry.flush()} asked
         * for, once every event published before the flush has been delivered.
         *
         * <p>A flush marks a point where the caller has stopped its producers, the end of a round
         * or of a run, so anything a consumer is still holding back for a later event from the
         * same producer will not get that event. The bridge uses it to deliver the reads of a
         * {@code StampedLock} speculation that was never validated (#740). {@code default} for the
         * reason the overloads above are: not overriding it keeps the previous behaviour.
         *
         * @since 1.12.3
         */
        default void onFlush() {
            // Nothing held back, nothing to settle.
        }
    }

    /**
     * Pre-allocated event slot. Fields are written by producers; {@code sequence} is the
     * last field written and acts as the publication signal for the consumer.
     */
    static final class AccessEvent {
        volatile long sequence = -1;
        long threadId;
        @Nullable String targetField;
        boolean isWrite;
        long lockFingerprint;
        boolean volatileField;
        int constantTag;
        int identity;
        boolean afterVolatileRead;
        int ownMonitor;
        int methodMonitor;
        int storedIdentity;
        /** Lent to the consumer for one callback, then cleared so the ring keeps nothing alive. */
        @Nullable Object receiver;
        /** The producer's ordering clock at the access; immutable, so sharing it is safe. */
        HappensBefore.@Nullable Stamp stamp;
        /** The harness round current when the event was published. */
        long round;
    }

    private static final VarHandle SEQ_VH;

    static {
        try {
            SEQ_VH = MethodHandles.lookup()
                    .findVarHandle(AccessEvent.class, "sequence", long.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private final int bufferSize;
    private final int mask;
    private final AccessEvent[] ringBuffer;

    // Producers claim slots with a compareAndSet (so a full-buffer give-up can abandon
    // the attempt without claiming); only the sequence number stored in the slot itself
    // signals to the consumer that the slot is fully written.
    private final java.util.concurrent.atomic.AtomicLong producerCursor =
            new java.util.concurrent.atomic.AtomicLong(-1);

    // Consumer cursor — only touched by the single drain thread.
    private volatile long consumerCursor = -1;

    /**
     * How long {@link #publish} keeps retrying against a full buffer with no consumer
     * progress before dropping the event. A live drain runs every millisecond, so any
     * healthy full-buffer episode resolves about three orders of magnitude faster than
     * this bound; reaching it means no consumer exists any more.
     */
    private static final long FULL_BUFFER_GIVE_UP_NANOS = 1_000_000_000L;

    // Events abandoned by publish() after FULL_BUFFER_GIVE_UP_NANOS of zero consumer
    // progress. See droppedCount().
    private final java.util.concurrent.atomic.AtomicLong droppedEvents =
            new java.util.concurrent.atomic.AtomicLong();

    /**
     * Creates a TelemetryEventBuffer.
     *
     * @param capacityPowerOfTwo ring-buffer capacity; must be a power of two (e.g. 1024, 4096)
     */
    public TelemetryEventBuffer(int capacityPowerOfTwo) {
        if (capacityPowerOfTwo <= 0 || Integer.bitCount(capacityPowerOfTwo) != 1) {
            throw new IllegalArgumentException(
                    "capacityPowerOfTwo must be a positive power of two, got: " + capacityPowerOfTwo);
        }
        this.bufferSize = capacityPowerOfTwo;
        this.mask = capacityPowerOfTwo - 1;
        this.ringBuffer = new AccessEvent[capacityPowerOfTwo];
        for (int i = 0; i < capacityPowerOfTwo; i++) {
            ringBuffer[i] = new AccessEvent();
        }
    }

    /**
     * Publishes a field-access event from any producer thread.
     *
     * <p>This method is designed for the hot recordAccess path: it performs no allocation,
     * no lock acquisition, and no blocking. The claim is a compare-and-set rather than an
     * unconditional increment so that a full buffer can be abandoned without claiming a
     * sequence: the consumer treats the first unpublished sequence as the end of the
     * stream, so a claimed-but-never-published slot would silently truncate every later
     * event and wedge every later producer.
     *
     * @param threadId    {@code Thread.currentThread().threadId()}
     * @param targetField field or method identifier (e.g.
     *                    {@code "com.example.OrderService.setCount"} as produced by the
     *                    agent's {@code @Advice.Origin("#t.#m")} pattern)
     * @param isWrite     {@code true} for a write access, {@code false} for a read
     */
    public void publish(long threadId, String targetField, boolean isWrite) {
        publish(threadId, targetField, isWrite, 0L);
    }

    /**
     * Publishes a field-access event together with the locks the producer holds.
     *
     * @param threadId        {@code Thread.currentThread().threadId()}
     * @param targetField     field or method identifier
     * @param isWrite         {@code true} for a write access, {@code false} for a read
     * @param lockFingerprint identifies the locks held at the access, 0 for none
     * @since 1.9.6
     */
    public void publish(long threadId, String targetField, boolean isWrite, long lockFingerprint) {
        publish(threadId, targetField, isWrite, lockFingerprint, false);
    }

    /**
     * Publishes a field-access event that also says whether the field is declared {@code volatile}.
     *
     * <p>The flag is resolved at weave time and baked into the call, so it costs nothing here. It
     * exists because a volatile field whose writes all happened under one lock is safe publication,
     * not a race: that is the double-checked-locking idiom, and without this bit every correct use
     * of it reads as a check-then-act violation.
     *
     * @param threadId        {@code Thread.currentThread().threadId()}
     * @param targetField     field or method identifier
     * @param isWrite         {@code true} for a write access, {@code false} for a read
     * @param lockFingerprint identifies the locks held at the access, 0 for none
     * @param volatileField   whether the accessed field is declared {@code volatile}
     * @since 1.9.8
     */
    public void publish(long threadId, String targetField, boolean isWrite, long lockFingerprint,
                        boolean volatileField) {
        publish(threadId, targetField, isWrite, lockFingerprint, volatileField, Integer.MIN_VALUE);
    }

    /**
     * Publishes a field-access event that also carries what a constant write put in the field.
     *
     * @param threadId        {@code Thread.currentThread().threadId()}
     * @param targetField     field or method identifier
     * @param isWrite         {@code true} for a write access
     * @param lockFingerprint identifies the locks held at the access, 0 for none
     * @param volatileField   whether the accessed field is declared {@code volatile}
     * @param constantTag     the constant this write stored, or {@code Integer.MIN_VALUE} when the
     *                        write stored something the weaver could not read as a constant
     * @since 1.9.8
     */
    public void publish(long threadId, String targetField, boolean isWrite, long lockFingerprint,
                        boolean volatileField, int constantTag) {
        publish(threadId, targetField, isWrite, lockFingerprint, volatileField, constantTag, 0);
    }

    /**
     * Publishes a field-access event that also identifies the instance the field belongs to.
     *
     * @param threadId        {@code Thread.currentThread().threadId()}
     * @param targetField     field or method identifier
     * @param isWrite         {@code true} for a write access
     * @param lockFingerprint identifies the locks held at the access, 0 for none
     * @param volatileField   whether the accessed field is declared {@code volatile}
     * @param constantTag     the constant this write stored, {@code Integer.MIN_VALUE} for none
     * @param identity        {@code System.identityHashCode} of the owning instance, 0 for statics
     * @since 1.9.8
     */
    public void publish(long threadId, String targetField, boolean isWrite, long lockFingerprint,
                        boolean volatileField, int constantTag, int identity) {
        publish(threadId, targetField, isWrite, lockFingerprint, volatileField, constantTag,
                identity, false);
    }

    /**
     * Publishes an event that also says whether a volatile field of the same object was read first.
     *
     * @param threadId          producer thread
     * @param targetField       field or method identifier
     * @param isWrite           {@code true} for a write access
     * @param lockFingerprint   locks held at the access, 0 for none
     * @param volatileField     whether the accessed field is declared {@code volatile}
     * @param constantTag       the constant stored, {@code Integer.MIN_VALUE} for none
     * @param identity          identity hash of the owner, 0 for statics
     * @param afterVolatileRead whether a volatile field of the owner was read first
     * @since 1.9.8
     */
    public void publish(long threadId, String targetField, boolean isWrite, long lockFingerprint,
                        boolean volatileField, int constantTag, int identity,
                        boolean afterVolatileRead) {
        publish(threadId, targetField, isWrite, lockFingerprint, volatileField, constantTag,
                identity, afterVolatileRead, 0, 0);
    }

    /**
     * Publishes an event that also carries the monitors the lockset could not see.
     *
     * @param threadId          producer thread
     * @param targetField       field or method identifier
     * @param isWrite           {@code true} for a write access
     * @param lockFingerprint   locks held at the access, 0 for none
     * @param volatileField     whether the accessed field is declared {@code volatile}
     * @param constantTag       the constant stored, {@code Integer.MIN_VALUE} for none
     * @param identity          identity hash of the owner, 0 for statics
     * @param afterVolatileRead whether a volatile field of the owner was read first
     * @param ownMonitor        identity hash of the receiver when its monitor was held, else 0
     * @param methodMonitor     identity hash of the enclosing synchronized method's monitor, else 0
     * @since 1.9.8
     */
    public void publish(long threadId, String targetField, boolean isWrite, long lockFingerprint,
                        boolean volatileField, int constantTag, int identity,
                        boolean afterVolatileRead, int ownMonitor, int methodMonitor) {
        publish(threadId, targetField, isWrite, lockFingerprint, volatileField, constantTag,
                identity, afterVolatileRead, ownMonitor, methodMonitor, 0);
    }

    /**
     * Publishes an event that also carries the identity of the reference it stored.
     *
     * <p>An access stream that carries no values cannot tell an idempotent value apart from a
     * side effect, and that is the whole blind spot in the settled-cache excuse: a double-submit
     * shaped like a view cache - {@code if (job == null) job = submit()} - converges on the field
     * exactly like a cache does, because convergence is a property of the field and the defect is
     * a property of what was stored. One int of value evidence is what lets the analysis ask
     * whether the published object then went quiet, which is what an idempotent value does and a
     * live job does not.
     *
     * @param threadId          producer thread
     * @param targetField       field or method identifier
     * @param isWrite           {@code true} for a write access
     * @param lockFingerprint   locks held at the access, 0 for none
     * @param volatileField     whether the accessed field is declared {@code volatile}
     * @param constantTag       the constant stored, {@code Integer.MIN_VALUE} for none
     * @param identity          identity hash of the owner, 0 for statics
     * @param afterVolatileRead whether a volatile field of the owner was read first
     * @param ownMonitor        identity hash of the receiver when its monitor was held, else 0
     * @param methodMonitor     identity hash of the enclosing synchronized method's monitor, else 0
     * @param storedIdentity    identity hash of the reference this write stored, 0 when the write
     *                          stored no reference or the weaver could not reach it
     * @since 1.9.8
     */
    public void publish(long threadId, String targetField, boolean isWrite, long lockFingerprint,
                        boolean volatileField, int constantTag, int identity,
                        boolean afterVolatileRead, int ownMonitor, int methodMonitor,
                        int storedIdentity) {
        publish(threadId, targetField, isWrite, lockFingerprint, volatileField, constantTag,
                identity, afterVolatileRead, ownMonitor, methodMonitor, storedIdentity, null, null,
                0L);
    }

    /**
     * Publishes an event that also carries the object the field belongs to.
     *
     * <p>Storing the reference in the pre-allocated slot allocates nothing. The slot holds it only
     * until {@link #drain} has handed it to the consumer, so the ring never keeps an object alive
     * past the drain that reported it.
     *
     * @param threadId          producer thread
     * @param targetField       field or method identifier
     * @param isWrite           {@code true} for a write access
     * @param lockFingerprint   locks held at the access, 0 for none
     * @param volatileField     whether the accessed field is declared {@code volatile}
     * @param constantTag       the constant stored, {@code Integer.MIN_VALUE} for none
     * @param identity          identity hash of the owner, 0 for statics
     * @param afterVolatileRead whether a volatile field of the owner was read first
     * @param ownMonitor        identity hash of the receiver when its monitor was held, else 0
     * @param methodMonitor     identity hash of the enclosing synchronized method's monitor, else 0
     * @param storedIdentity    identity hash of the reference this write stored, 0 when unknown
     * @param receiver          the object the field belongs to, {@code null} for a static field
     * @param stamp             the producer's {@link HappensBefore} clock at the access, taken on
     *                          the producer because the drain thread's own clock orders nothing
     * @param round             {@link HappensBefore#round()} at publish time, 0 when unknown. The
     *                          drain can run after the harness has started the next round, and an
     *                          event attributed at drain time would then join the wrong one.
     * @since 1.12.3
     */
    public void publish(long threadId, String targetField, boolean isWrite, long lockFingerprint,
                        boolean volatileField, int constantTag, int identity,
                        boolean afterVolatileRead, int ownMonitor, int methodMonitor,
                        int storedIdentity, @Nullable Object receiver,
                        HappensBefore.@Nullable Stamp stamp, long round) {
        long fullSinceNanos = 0L;
        int spins = 0;
        for (;;) {
            long claimed = producerCursor.get();
            long seq = claimed + 1;
            if (seq - consumerCursor > bufferSize) {
                // Buffer full. Spin briefly — a live consumer drains every millisecond, so
                // this clears in microseconds — but give up after a bound: with no consumer
                // left (registry stopped, drain thread dead) nothing ever advances the
                // cursor, and an unbounded spin here turns every instrumented thread in the
                // JVM into a busy-spinning hostage. Dropping after a sustained full-buffer
                // period with zero progress is strictly better than hanging the caller.
                if (fullSinceNanos == 0L) {
                    fullSinceNanos = System.nanoTime();
                } else {
                    spins++;
                    if ((spins & 255) == 0
                            && System.nanoTime() - fullSinceNanos > FULL_BUFFER_GIVE_UP_NANOS) {
                        droppedEvents.incrementAndGet();
                        return;
                    }
                }
                Thread.onSpinWait();
                continue;
            }
            fullSinceNanos = 0L; // not full — a later full episode times itself afresh
            if (producerCursor.compareAndSet(claimed, seq)) {
                // The full-check above used the same `claimed` this CAS validated, and
                // consumerCursor only ever advances, so the claimed slot is free: its
                // previous occupant (sequence seq - bufferSize) is already consumed.
                int index = (int) (seq & mask);
                AccessEvent event = ringBuffer[index];
                // Write data fields before the sequence, which acts as the publication signal.
                event.threadId = threadId;
                event.targetField = targetField;
                event.isWrite = isWrite;
                event.lockFingerprint = lockFingerprint;
                event.volatileField = volatileField;
                event.constantTag = constantTag;
                event.identity = identity;
                event.afterVolatileRead = afterVolatileRead;
                event.ownMonitor = ownMonitor;
                event.methodMonitor = methodMonitor;
                event.storedIdentity = storedIdentity;
                event.receiver = receiver;
                event.stamp = stamp;
                event.round = round;
                // Release fence: consumer will not observe the event until this store completes.
                SEQ_VH.setRelease(event, seq);
                return;
            }
        }
    }

    /**
     * Claims a slot as {@link #publish} does, for a test that has the thread stop there.
     *
     * @param targetField the field of the event
     * @return what writes the slot
     */
    Runnable claimForTest(String targetField) {
        long seq = producerCursor.incrementAndGet();
        AccessEvent event = ringBuffer[(int) (seq & mask)];
        return () -> {
            event.targetField = targetField;
            SEQ_VH.setRelease(event, seq);
        };
    }

    /**
     * Number of events {@link #publish} dropped after the full-buffer wait bound expired,
     * i.e. after ~1s of a full buffer with no consumer progress. Zero in any healthy
     * pipeline; nonzero means events were being published with no live drain thread.
     *
     * @return the number of events dropped since this buffer was created
     * @since 1.7.3
     */
    public long droppedCount() {
        return droppedEvents.get();
    }

    /**
     * Drains all available events to {@code callback} from the consumer thread.
     *
     * <p>Must be called from a single thread only (single-consumer contract).
     *
     * @param callback invoked once per available event in publication order
     * @return number of events drained
     */
    public int drain(DrainCallback callback) {
        int count = 0;
        long localCursor = consumerCursor;
        long next = localCursor + 1;
        while (true) {
            int index = (int) (next & mask);
            AccessEvent event = ringBuffer[index];
            // Acquire fence: ensure we see the data written before the sequence store.
            long publishedSeq = (long) SEQ_VH.getAcquire(event);
            if (publishedSeq < next) {
                break; // slot not yet published by any producer
            }
            try {
                callback.onEvent(event.threadId, event.targetField, event.isWrite,
                        event.lockFingerprint, event.volatileField, event.constantTag,
                        event.identity, event.afterVolatileRead, event.ownMonitor,
                        event.methodMonitor, event.storedIdentity, event.receiver, event.stamp,
                        event.round);
            } finally {
                // Before the cursor moves past the slot, so no producer can be writing it yet.
                event.receiver = null;
            }
            localCursor = next;
            next++;
            count++;
        }
        // Publish the cursor advance only once, at the end. Publishing it after every
        // event would release a backpressured producer mid-drain, which could race
        // ahead and overwrite a slot the drain loop is about to read — yielding a
        // duplicated event count on slow runners.
        if (count > 0) {
            consumerCursor = localCursor;
        }
        return count;
    }

    /**
     * {@return how many events {@link #drain} has handed to a callback so far} Read on any thread;
     * the consumer moves it at the end of each drain (#2054).
     *
     * @since 1.15.1
     */
    public long drainedCount() {
        return consumerCursor + 1;
    }

    /**
     * Returns the number of events published so far (monotonically increasing).
     *
     * <p>The denominator {@link #droppedCount()} needs. Zero drops means nothing on its own: a run
     * that published a tenth of the accesses another run published saw a tenth of the evidence and
     * dropped none of it, and the two runs are not comparable. Read from the producer cursor, so
     * it costs the hot path nothing.
     *
     * @return the number of events published since this buffer was created
     */
    public long publishedCount() {
        return producerCursor.get() + 1;
    }
}
