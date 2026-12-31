package se.deversity.asynctest.telemetry;

import org.jspecify.annotations.Nullable;

import se.deversity.asynctest.AgentConcurrencyUtilHooks;
import se.deversity.asynctest.AgentPoolHooks;
import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.HeldLocks;
import se.deversity.asynctest.diagnostics.SelfGuard;

/**
 * The events on the ring that are no access: an object offered to a container or taken out of one, an optimistic read, and
 * a thread or a task that starts or ends. Each travels under a name no field has, which {@link TelemetryBridge} reads.
 * {@link TelemetryRegistry} has the hooks woven code calls.
 */
final class HandOffEvents {

    private HandOffEvents() { }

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

    /** Behind the three {@code ownershipTaken} hooks. */
    static void ownershipTaken(@Nullable Object taken, @Nullable Object container,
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
            AgentConcurrencyUtilHooks.tookFrom(container, taken);
        }
        if (TelemetryDrain.STOPPED.get()) {
            return;
        }
        boolean ordersNothing = ordersNothing(container);
        TelemetryDrain.BUFFER.publish(Thread.currentThread().threadId(), OWNERSHIP_TAKEN, ordersNothing,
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

    /** Behind {@link TelemetryRegistry#optimisticReadIgnored}. */
    static void optimisticReadIgnored() {
        if (TelemetryDrain.STOPPED.get()) {
            return;
        }
        TelemetryDrain.BUFFER.publish(Thread.currentThread().threadId(), OPTIMISTIC_READ_IGNORED, false, 0L, false,
                Integer.MIN_VALUE, 0, false, 0, 0, 0);
        RepeatedReads.forgetAll();
    }

    /** Behind {@link TelemetryRegistry#optimisticReadStarted}. */
    static void optimisticReadStarted(@Nullable Object lock) {
        if (lock == null || TelemetryDrain.STOPPED.get()) {
            return;
        }
        TelemetryDrain.BUFFER.publish(Thread.currentThread().threadId(), OPTIMISTIC_READ_STARTED, false, 0L, false,
                Integer.MIN_VALUE, System.identityHashCode(lock), false, 0, 0, 0);
        RepeatedReads.forgetAll();
    }

    /** Behind {@link TelemetryRegistry#optimisticReadValidated}. */
    static void optimisticReadValidated(@Nullable Object lock, boolean valid) {
        if (lock == null || TelemetryDrain.STOPPED.get()) {
            return;
        }
        TelemetryDrain.BUFFER.publish(Thread.currentThread().threadId(), OPTIMISTIC_READ_VALIDATED, valid, 0L, false,
                Integer.MIN_VALUE, System.identityHashCode(lock), false, 0, 0, 0);
        RepeatedReads.forgetAll();
    }

    /**
     * The target an ownership-offered event carries; see {@link #OWNERSHIP_TAKEN}.
     */
    static final String OWNERSHIP_OFFERED = "#ownership-offered";

    /** Behind the two {@code ownershipOffered} hooks. */
    static void ownershipOffered(@Nullable Object offered, @Nullable Object container,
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
        if (TelemetryDrain.STOPPED.get()) {
            return;
        }
        boolean ordersNothing = ordersNothing(container);
        TelemetryDrain.BUFFER.publish(Thread.currentThread().threadId(), OWNERSHIP_OFFERED, ordersNothing,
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

    /** {@return the container identity of the slot {@code within} selects inside {@code holder}} */
    private static int slotIdentity(Object holder, int within) {
        int identity = 31 * System.identityHashCode(holder) + within;
        return identity == 0 ? 1 : identity; // 0 means unknown to the validator
    }

    /** {@link #ownershipOffered} for a slot inside {@code holder}, keyed by field or index. */
    static void slotOffered(@Nullable Object offered, @Nullable Object holder, int within) {
        if (offered == null || holder == null || TelemetryDrain.STOPPED.get()) {
            return;
        }
        TelemetryDrain.BUFFER.publish(Thread.currentThread().threadId(), OWNERSHIP_OFFERED, false, 0L, false,
                Integer.MIN_VALUE, System.identityHashCode(offered), false, 0, 0,
                slotIdentity(holder, within));
        RepeatedReads.forgetAll();
    }

    /** {@link TelemetryRegistry#ownershipTaken(Object, Object)} for a slot inside {@code holder}. */
    static void slotTaken(@Nullable Object taken, @Nullable Object holder, int within) {
        if (taken == null || TelemetryDrain.STOPPED.get()) {
            return;
        }
        TelemetryDrain.BUFFER.publish(Thread.currentThread().threadId(), OWNERSHIP_TAKEN, false, 0L, false,
                Integer.MIN_VALUE, System.identityHashCode(taken), false, 0, 0,
                holder == null ? 0 : slotIdentity(holder, within));
        RepeatedReads.forgetAll();
    }

    /**
     * The target a container-drained event carries instead of a field identifier (#664); see
     * {@link #OWNERSHIP_TAKEN} for why a reserved name costs nothing on the access path.
     */
    static final String OWNERSHIP_DRAINED = "#ownership-drained";

    /** Behind {@link TelemetryRegistry#ownershipDrained}. */
    static void ownershipDrained(@Nullable Object container) {
        if (container == null || TelemetryDrain.STOPPED.get()) {
            return;
        }
        int identity = System.identityHashCode(container);
        TelemetryDrain.BUFFER.publish(Thread.currentThread().threadId(), OWNERSHIP_DRAINED, false, 0L, false,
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

    /** Behind {@link TelemetryRegistry#threadStarting}. */
    static void threadStarting(@Nullable Thread child) {
        if (child == null || TelemetryDrain.STOPPED.get()) {
            return;
        }
        TelemetryDrain.BUFFER.publish(Thread.currentThread().threadId(), THREAD_STARTING, false, child.threadId());
        RepeatedReads.forgetAll();
    }

    /** Behind {@link TelemetryRegistry#taskSubmitted}. */
    static void taskSubmitted(long token) {
        if (TelemetryDrain.STOPPED.get()) {
            return;
        }
        TelemetryDrain.BUFFER.publish(Thread.currentThread().threadId(), TASK_SUBMITTED, false, token);
        RepeatedReads.forgetAll();
    }

    /**
     * How many handed tasks each thread is running, one inside another (#834). Kept whether or not
     * the registry runs, so the count stays true across a stop and a start.
     */
    private static final ThreadLocal<int[]> TASK_DEPTH = ThreadLocal.withInitial(() -> new int[1]);

    /** Behind {@link TelemetryRegistry#taskStarted}. */
    static void taskStarted(long token) {
        int[] depth = TASK_DEPTH.get();
        int running = depth[0];
        depth[0] = running + 1;
        if (TelemetryDrain.STOPPED.get()) {
            return;
        }
        TelemetryDrain.BUFFER.publish(Thread.currentThread().threadId(), TASK_STARTED, false, token, false,
                running);
        RepeatedReads.forgetAll();
    }

    /** Behind {@link TelemetryRegistry#taskSetAside}. */
    static boolean taskSetAside() {
        if (TASK_DEPTH.get()[0] == 0) {
            return false;
        }
        taskStarted(NO_TASK);
        return true;
    }

    /** The token of no task: nobody submits it, so what a thread does under it is no run's. */
    private static final long NO_TASK = 0L;

    /** Behind {@link TelemetryRegistry#taskEnded}. */
    static void taskEnded() {
        int[] depth = TASK_DEPTH.get();
        int running = Math.max(depth[0] - 1, 0);
        depth[0] = running;
        if (TelemetryDrain.STOPPED.get()) {
            return;
        }
        TelemetryDrain.BUFFER.publish(Thread.currentThread().threadId(), TASK_ENDED, false, 0L, false, running);
        RepeatedReads.forgetAll();
    }
}
