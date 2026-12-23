package se.deversity.asynctest.telemetry;

import java.util.Set;
import java.util.function.LongPredicate;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.diagnostics.AtomicityValidator;
import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.HeldLocks;
import se.deversity.asynctest.diagnostics.VisibilityMonitor;
import se.deversity.vibetags.annotations.AIKeepInSync;

/**
 * Bridges agent-captured field-access telemetry into the library's live per-test
 * detectors, closing the loop between the {@code AsyncTestAgent} instrumentation pipeline
 * and concurrency analysis.
 *
 * <p>The agent weaves getter/setter accessors so that every intercepted access publishes
 * a {@code (threadId, qualifiedName, isWrite)} event into the {@link TelemetryEventBuffer}.
 * A background drain thread flushes those events via {@link TelemetryRegistry}. Without a
 * consumer the events are discarded; this bridge is that consumer. Registered as the
 * registry's {@link TelemetryEventBuffer.DrainCallback}, it forwards the events, filtered
 * to the stress-test worker threads, into an {@link AtomicityValidator} so that
 * agent-observed accesses participate in the same cross-thread analysis as manually
 * recorded ones — with no {@code recordFieldAccess()} calls in the code under test.
 *
 * <h2>Routing decision</h2>
 * The agent has method-name granularity only: it knows <em>that</em> a getter/setter ran
 * and on which thread, but it has no field <em>value</em>. Events are therefore routed to
 * exactly one detector:
 * <ul>
 *   <li><b>{@link AtomicityValidator}</b> — routed. Its cross-thread mixed read/write
 *       analysis ({@link AtomicityValidator#analyzeAtomicity()}) depends only on the
 *       thread id and the read/write flag, both of which the agent supplies, and it
 *       tolerates a {@code null} value. Events are forwarded through the explicit-thread-id
 *       overload {@link AtomicityValidator#recordFieldAccess(String, Object, boolean, long)}
 *       so the access is attributed to the originating <em>worker</em> thread and not to
 *       the drain thread that replays it.</li>
 *   <li><b>{@link VisibilityMonitor}</b> — <em>not</em> routed. Its visibility analysis is
 *       value-equality based (it flags a field whose observed values diverge across
 *       invocation rounds), so an access stream with no values carries no signal for it.
 *       Worse, {@code VisibilityMonitor.recordFieldAccess(id, null)} throws
 *       {@link NullPointerException} because it stores the value in a
 *       {@code ConcurrentHashMap}-backed set, which forbids {@code null}. Should a future
 *       agent version capture values, a value-aware overload of {@code activate} can be
 *       added without breaking this one.</li>
 * </ul>
 *
 * <h2>Which threads are forwarded</h2>
 * The worker threads the bridge is given, and the threads they hand work to (#745): a thread a
 * forwarded thread starts through a woven {@code Thread.start}, {@code Thread.Builder} start or
 * {@code Thread.startVirtualThread} (#834), from its first access, and a pool
 * thread while it runs a task a forwarded thread submitted to a JDK executor or to
 * {@code CompletableFuture.supplyAsync}/{@code runAsync}, and at no other time. Both are learned
 * from events the hooks publish into the same ring as the accesses, ahead of anything the new
 * thread or task publishes, and are judged on the drain side by this bridge alone. A bridge is one
 * run, so a thread that outlives the run that started it, or a pool thread shared by several runs,
 * contributes to a later run only what that run's own workers hand it. Anything else is dropped
 * and counted ({@link #droppedNonWorkerEvents()}): a thread started in code the agent does not
 * weave, and a task handed to a {@code ThreadPoolExecutor}'s {@code execute} or to a non-JDK
 * executor.
 *
 * <h2>Thread safety</h2>
 * {@link #onEvent} runs on the single telemetry drain thread, while {@link #activate}
 * and {@link #close()} are called from test threads. The bridge holds its enabled state
 * in a {@code volatile} flag, so a {@code close()} on a test thread is promptly visible to
 * the drain thread; the worker-thread-id set is immutable ({@link Set#copyOf}) and the
 * target detector is itself thread-safe. The bridge allocates nothing per event beyond the
 * detector's own bookkeeping.
 *
 * <h2>Lifecycle</h2>
 * {@link #activate(AtomicityValidator, Set)} registers the bridge as the
 * registry callback and returns it; {@link #close()} (equivalently {@link #deactivate()})
 * detaches it by restoring the registry's no-op callback. {@code close()} is idempotent, so
 * the bridge is usable with try-with-resources:
 *
 * <pre>{@code
 * Set<Long> workerIds = ...;            // ids of the stress-test worker threads
 * AtomicityValidator av = ...;          // the live per-test detector
 * try (TelemetryBridge bridge = TelemetryBridge.activate(av, workerIds)) {
 *     // ... run the code under test; agent events flow into av ...
 * }                                     // bridge detaches here
 * }</pre>
 *
 * <p>The registry holds a single callback, so at most one bridge should be active at a
 * time; {@code close()} restores the no-op callback unconditionally.
 *
 * @since 1.7.0
 */
@AIKeepInSync(
    mirrors = {
        "se.deversity.asynctest.diagnostics.DetectorFeeds",
        "docs/DETECTOR_CATALOG.md"
    },
    reason = "DetectorFeeds.fedBy(AGENT) must equal the detectors the woven streams actually "
           + "reach, and this class is one of those streams. The gate reflects over this "
           + "class's declared constructors and methods and asserts the detector types it is "
           + "compile-wired to are exactly {AtomicityValidator}. Routing a second detector "
           + "here without adding its AGENT row leaves the catalog telling users the agent "
           + "buys them nothing for that detector.",
    enforcedBy = "se.deversity.asynctest.architecture.DetectorFeedCoverageTest"
)
public final class TelemetryBridge implements TelemetryEventBuffer.DrainCallback, AutoCloseable {

    private final AtomicityValidator atomicityValidator;
    private final LongPredicate workerFilter;

    /**
     * Enabled flag. Written by {@link #close()} on a test thread and read by
     * {@link #onEvent} on the drain thread, hence {@code volatile}. Once cleared the bridge
     * forwards no further events even if the registry has not yet swapped the callback.
     */
    private volatile boolean active;

    /**
     * Accesses dropped because the thread that made them is neither one of the runner's workers
     * nor one they handed work to.
     *
     * <p>A thread the body starts through a woven {@code Thread.start}, and a pool thread running a
     * task the body submitted, are attributed (#745). Work handed over any other way, a thread
     * started in unwoven code or a task passed to a {@code ThreadPoolExecutor}'s {@code execute},
     * produces accesses the
     * bridge cannot attribute to the run, and it discards them. That is the honest thing to do,
     * but a clean atomicity report then means "nothing was observed" rather than "nothing was
     * wrong" for that work, and nothing used to say so. Counting them lets the runner announce the
     * gap (#500).
     */
    private final java.util.concurrent.atomic.LongAdder droppedNonWorkerEvents =
            new java.util.concurrent.atomic.LongAdder();

    /**
     * Whether this run is the only one in progress, when an access on a thread no run owns is
     * attributed to it, opted in with {@code -Dasynctest.attributeUnownedThreads=true} (#2096);
     * {@code null} when not opted in. Set once by the runner before its first round; read on the
     * drain thread.
     */
    private volatile java.util.function.@Nullable BooleanSupplier unownedWhileAlone;

    /** The runner's own thread, never attributed as a stranger: it runs the per-invocation hooks. */
    private volatile long unownedExcluded = -1;

    /** Accesses on threads no run owns that {@link #unownedWhileAlone} attributed to this run. */
    private final java.util.concurrent.atomic.LongAdder attributedUnownedEvents =
            new java.util.concurrent.atomic.LongAdder();

    /**
     * {@link #fieldIdentifier} results, per run. The agent's identifiers are weave-time constants,
     * so the distinct set is the woven fields and accessors, and recomputing one per drained event
     * was 10% of an event's cost for a field instruction and 23% for an accessor name (measured,
     * #704): time the drain thread does not have when the ring is filling.
     *
     * <p>Capped, because manual {@code TelemetryRegistry.recordAccess} callers reach this too and
     * their names are not bounded by anything. Past the cap a name is computed as before.
     */
    private final java.util.concurrent.ConcurrentMap<String, String> fieldIdentifiers =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** A soft bound on a per-run map; chosen as generous, not derived from a measured field count. */
    static final int MAX_MEMOIZED_IDENTIFIERS = 4096;

    /**
     * How many reads one {@code StampedLock} speculation holds back before they are delivered as
     * plain reads (#740). Reaching it delivers every read the thread holds back as plain, which
     * reports the reads a later {@code validate} would have covered, so it is set well past the
     * idiom: 256 was reached by a loop of reads under one stamp (#823). The bound only matters for
     * an unbroken run of reads, since anything else the thread records ends its speculations (but a
     * write to an object none of its reads touched, #1498), and
     * holds at most this many reads per open speculation. Chosen as generous, not measured.
     */
    static final int MAX_SPECULATIVE_READS = 4096;

    /**
     * How many {@code StampedLock} speculations one thread may have open at once, nested on
     * different locks (#823). Past it the outermost is delivered as plain reads, which can only add
     * a finding.
     */
    static final int MAX_NESTED_SPECULATIONS = 8;

    /**
     * The open {@code StampedLock} speculations, by producer thread, innermost first (#740, #823):
     * the reads a thread made after {@code tryOptimisticRead}, held back until its
     * {@code validate} says whether they count. A speculation on a second lock nests inside the
     * first rather than closing it. Only the drain thread touches it, from {@link #onEvent} and
     * {@link #onFlush}, so it needs no synchronization; {@link #close()} never reads it.
     */
    private final java.util.Map<Long, java.util.Deque<Speculation>> speculations =
            new java.util.HashMap<>();

    /**
     * The speculation each thread's last {@code validate} refuted, kept until that thread's next
     * event (#823). The weaver follows a {@code validate} whose answer the caller discards with an
     * {@link TelemetryRegistry#OPTIMISTIC_READ_IGNORED} event, the thread's very next one: then the
     * reads were used although they may be torn, and are delivered as plain reads. Any other next
     * event means the caller looked at the answer, and the reads stay dropped. Drain thread only,
     * like {@link #speculations}.
     */
    private final java.util.Map<Long, Speculation> refuted = new java.util.HashMap<>();

    /** One thread's optimistic read in progress: the lock's identity and the reads so far. */
    private static final class Speculation {
        final int lock;
        final java.util.List<HeldRead> reads = new java.util.ArrayList<>();

        Speculation(int lock) {
            this.lock = lock;
        }
    }

    /**
     * Threads started by a thread this bridge forwards, forwarded as well (#745).
     *
     * <p>Only the drain thread touches it, from {@link #onEvent}. It lives and dies with this
     * bridge, and a bridge is one run, so a thread that outlives the run that started it is
     * forwarded to no later run: that run's bridge never saw it start.
     */
    private final Set<Long> startedThreads = new java.util.HashSet<>();

    /**
     * Tokens of the tasks a forwarded thread handed to an executor, until a thread begins them
     * (#745). Drain thread only. A task an executor refused is never begun, and its token goes
     * with the bridge.
     */
    private final Set<Long> submittedTasks = new java.util.HashSet<>();

    /**
     * The handed tasks each pool thread is running, for the threads running at least one of this
     * run's (#745). A pool thread runs tasks for anyone, so it is forwarded while it runs one of
     * this run's tasks and at no other time. Drain thread only.
     */
    private final java.util.Map<Long, TaskFrames> runningTasks = new java.util.HashMap<>();

    /**
     * One thread's nested handed tasks, innermost in the lowest bit, a bit set for a task of this
     * run. A task runs inside another when an executor runs it on the submitting thread, or a
     * fork-join worker helps while it waits; past 64 levels the outer bits are lost, which only
     * stops forwarding. {@code base} is how many handed tasks the thread was already running when
     * the first of these began, so {@code base + depth} is its nesting as the thread counts it,
     * which each task event carries (#834).
     */
    private static final class TaskFrames {
        long ours;
        int depth;
        int base;
    }

    /** The depth a task event carries when it was published without one. */
    private static final int DEPTH_UNKNOWN = Integer.MIN_VALUE;

    /** A read held back until its speculation is judged: the arguments it will be recorded with. */
    private record HeldRead(String field, long threadId, long lockFingerprint, int ownMonitor,
                            int methodMonitor, boolean volatileField, int constantTag, int identity,
                            int storedIdentity, @Nullable Object receiver,
                            HappensBefore.@Nullable Stamp stamp, long round) {

        /** {@return this read, recorded as made under {@code lock} as well} */
        HeldRead underLock(int lock) {
            return new HeldRead(field, threadId, HeldLocks.withLock(lockFingerprint, lock), ownMonitor,
                    methodMonitor, volatileField, constantTag, identity, storedIdentity, receiver,
                    stamp, round);
        }
    }

    private TelemetryBridge(AtomicityValidator atomicityValidator, LongPredicate workerFilter) {
        this.atomicityValidator = atomicityValidator;
        this.workerFilter = workerFilter;
    }

    /**
     * {@return an active bridge that {@link TelemetryRegistry} has never been told about}
     *
     * <p>Every public factory ends in {@link TelemetryRegistry#start}, because a bridge only earns
     * its keep once agent events flow into it. That also makes a bridge impossible to exercise on
     * its own: obtaining one installs it as the process-wide drain callback, so a test that puts a
     * bridge under contention hijacks the telemetry of the run driving the test. This builds one
     * the registry never sees, so the bridge's own behaviour, in particular that {@link #close()}
     * is a hard stop, can be put under contention without touching global state.
     *
     * <p>Package-private on purpose. This is a seam for the tests in this package, not API: a
     * bridge that forwards nowhere is of no use to a caller outside them.
     *
     * @param atomicityValidator the detector to feed
     * @param workerFilter       which thread ids to forward
     */
    static TelemetryBridge detached(AtomicityValidator atomicityValidator,
                                    LongPredicate workerFilter) {
        TelemetryBridge bridge = new TelemetryBridge(atomicityValidator, workerFilter);
        bridge.active = true;
        return bridge;
    }

    /**
     * Creates a bridge and registers it as the {@link TelemetryRegistry} drain callback so
     * that agent field-access events begin flowing into {@code atomicityValidator}.
     *
     * <p>Only events whose {@code threadId} is in {@code workerThreadIds}, or from a thread one of
     * them handed work to (see the class javadoc), are forwarded; accesses from other application
     * threads during the round are treated as noise for per-round analysis and dropped. The set is
     * defensively copied ({@link Set#copyOf}) so later mutation of the caller's set has no effect.
     *
     * @param atomicityValidator the live detector to feed; must not be {@code null}
     * @param workerThreadIds    ids of the stress-test worker threads whose events should be
     *                           forwarded; must not be {@code null} (may be empty, which
     *                           forwards nothing)
     * @return the activated bridge, registered as the drain callback
     * @throws NullPointerException if {@code atomicityValidator} or {@code workerThreadIds}
     *                              is {@code null}
     * @since 1.7.0
     */
    public static TelemetryBridge activate(AtomicityValidator atomicityValidator,
                                           Set<Long> workerThreadIds) {
        if (atomicityValidator == null) {
            throw new NullPointerException("atomicityValidator must not be null");
        }
        if (workerThreadIds == null) {
            throw new NullPointerException("workerThreadIds must not be null");
        }
        TelemetryBridge bridge = new TelemetryBridge(atomicityValidator, Set.copyOf(workerThreadIds)::contains);
        bridge.active = true;
        TelemetryRegistry.start(bridge);
        return bridge;
    }

    /**
     * Creates a bridge that forwards events from any thread the supplied filter accepts, and
     * registers it as the {@link TelemetryRegistry} drain callback.
     *
     * <p>Unlike {@link #activate(AtomicityValidator, Set)}, which snapshots the ids up front,
     * this overload consults {@code workerFilter} per event. That is what the runner needs:
     * a round's worker threads do not exist yet when the bridge has to be attached, and with
     * virtual threads each round brings new ones. The runner therefore passes a filter backed
     * by a concurrent set that each worker adds itself to as it starts, so a thread begins
     * being observed the moment it joins the run. The threads the accepted ones hand work to are
     * forwarded as well, as the class javadoc describes.
     *
     * <p>{@code workerFilter} is called on the telemetry drain thread, once per drained
     * event, so it must be thread-safe and cheap. A {@code Set::contains} on a concurrent
     * set is both.
     *
     * @param atomicityValidator the live detector to feed; must not be {@code null}
     * @param workerFilter       accepts the thread ids whose events should be forwarded;
     *                           must not be {@code null}
     * @return the activated bridge, registered as the drain callback
     * @throws NullPointerException if either argument is {@code null}
     * @since 1.7.0
     */
    public static TelemetryBridge activateWithFilter(AtomicityValidator atomicityValidator,
                                                     LongPredicate workerFilter) {
        if (atomicityValidator == null) {
            throw new NullPointerException("atomicityValidator must not be null");
        }
        if (workerFilter == null) {
            throw new NullPointerException("workerFilter must not be null");
        }
        TelemetryBridge bridge = new TelemetryBridge(atomicityValidator, workerFilter);
        bridge.active = true;
        TelemetryRegistry.start(bridge);
        return bridge;
    }

    /**
     * Convenience factory that wires a bridge to the detectors of the {@code @AsyncTest}
     * context active on the current thread, for use inside a per-invocation hook.
     *
     * <p>Resolves the live {@link AtomicityValidator} via
     * {@link AsyncTestContext#atomicityValidator()} and activates a bridge for the supplied
     * worker-thread ids.
     *
     * @param workerThreadIds ids of the stress-test worker threads whose events should be
     *                        forwarded; must not be {@code null}
     * @return the activated bridge
     * @throws IllegalStateException if there is no active {@code @AsyncTest} context on the
     *                               current thread, or {@code detectAtomicityViolations} is
     *                               disabled for it
     * @throws NullPointerException  if {@code workerThreadIds} is {@code null}
     * @since 1.7.0
     */
    public static TelemetryBridge forCurrentContext(Set<Long> workerThreadIds) {
        return activate(AsyncTestContext.atomicityValidator(), workerThreadIds);
    }

    /**
     * Forwards a single drained agent event into the target detector, filtered by worker
     * thread id. Invoked by the telemetry drain thread.
     *
     * <p>No-op once the bridge is {@linkplain #close() closed}, and no-op for events whose
     * {@code threadId} is not among the configured worker threads. Forwarded events carry a
     * {@code null} value and are attributed to {@code threadId} via the explicit-thread-id
     * overload, so analysis reflects the originating worker thread rather than this drain
     * thread.
     *
     * @param threadId      the id of the thread that performed the access
     * @param qualifiedName the {@code declaringClass.methodName} accessor identifier
     * @param isWrite       {@code true} for a setter (write), {@code false} for a getter (read)
     */
    @Override
    public void onEvent(long threadId, @Nullable String qualifiedName, boolean isWrite) {
        onEvent(threadId, qualifiedName, isWrite, 0L);
    }

    /**
     * Routes one drained access, carrying the locks the worker held when it happened.
     *
     * <p>The lock information cannot be recovered here: this runs on the drain thread, which
     * holds none of what the worker held. It is captured at publish time on the worker and rides
     * through the ring buffer as a fingerprint, which is what that allocation-free producer path
     * can carry. A field always accessed under the same locks is not reported; one accessed under
     * differing locks, or none, is.
     *
     * @param threadId        worker thread the access came from
     * @param qualifiedName   the {@code declaringClass.methodName} accessor identifier
     * @param isWrite         {@code true} for a setter (write), {@code false} for a getter (read)
     * @param lockFingerprint identifies the locks held at the access, 0 for none
     * @since 1.9.6
     */
    @Override
    public void onEvent(long threadId, @Nullable String qualifiedName, boolean isWrite,
                        long lockFingerprint) {
        onEvent(threadId, qualifiedName, isWrite, lockFingerprint, false);
    }

    /**
     * Forwards a drained access that also says whether the field is declared {@code volatile}.
     *
     * @param threadId        the worker that recorded the access
     * @param qualifiedName   the field identifier the weaver emitted
     * @param isWrite         {@code true} for a write access
     * @param lockFingerprint the locks that worker held at the access, 0 for none
     * @param volatileField   whether the field is declared {@code volatile}
     * @since 1.9.8
     */
    @Override
    public void onEvent(long threadId, @Nullable String qualifiedName, boolean isWrite,
                        long lockFingerprint, boolean volatileField) {
        onEvent(threadId, qualifiedName, isWrite, lockFingerprint, volatileField, Integer.MIN_VALUE);
    }

    /**
     * Forwards a drained access that also carries what a constant write stored.
     *
     * @param threadId        the worker that recorded the access
     * @param qualifiedName   the field identifier the weaver emitted
     * @param isWrite         {@code true} for a write access
     * @param lockFingerprint the locks that worker held at the access, 0 for none
     * @param volatileField   whether the field is declared {@code volatile}
     * @param constantTag     the constant stored, or {@code Integer.MIN_VALUE} for "not a constant"
     * @since 1.9.8
     */
    @Override
    public void onEvent(long threadId, @Nullable String qualifiedName, boolean isWrite,
                        long lockFingerprint, boolean volatileField, int constantTag) {
        onEvent(threadId, qualifiedName, isWrite, lockFingerprint, volatileField, constantTag, 0);
    }

    /**
     * Forwards a drained access that also identifies the instance the field belongs to.
     *
     * @param threadId        the worker that recorded the access
     * @param qualifiedName   the field identifier the weaver emitted
     * @param isWrite         {@code true} for a write access
     * @param lockFingerprint the locks that worker held at the access, 0 for none
     * @param volatileField   whether the field is declared {@code volatile}
     * @param constantTag     the constant stored, {@code Integer.MIN_VALUE} for none
     * @param identity        {@code System.identityHashCode} of the owner, 0 for statics
     * @since 1.9.8
     */
    @Override
    public void onEvent(long threadId, @Nullable String qualifiedName, boolean isWrite,
                        long lockFingerprint, boolean volatileField, int constantTag,
                        int identity) {
        onEvent(threadId, qualifiedName, isWrite, lockFingerprint, volatileField, constantTag,
                identity, false);
    }

    /**
     * Forwards a drained access with the volatile-read ordering bit as well.
     *
     * @param threadId          the worker that recorded the access
     * @param qualifiedName     the field identifier the weaver emitted
     * @param isWrite           {@code true} for a write access
     * @param lockFingerprint   the locks that worker held, 0 for none
     * @param volatileField     whether the field is declared {@code volatile}
     * @param constantTag       the constant stored, {@code Integer.MIN_VALUE} for none
     * @param identity          identity hash of the owner, 0 for statics
     * @param afterVolatileRead whether a volatile field of the owner was read first
     * @since 1.9.8
     */
    @Override
    public void onEvent(long threadId, @Nullable String qualifiedName, boolean isWrite,
                        long lockFingerprint, boolean volatileField, int constantTag,
                        int identity, boolean afterVolatileRead) {
        onEvent(threadId, qualifiedName, isWrite, lockFingerprint, volatileField, constantTag,
                identity, afterVolatileRead, 0, 0);
    }

    /**
     * Forwards an agent-captured access, with the monitors the lockset could not see, to the
     * {@link AtomicityValidator}.
     *
     * @param threadId          producer thread
     * @param qualifiedName     field identifier as the weaver emitted it
     * @param isWrite           true for a write
     * @param lockFingerprint   locks held at the access, 0 for none
     * @param volatileField     whether the field is declared {@code volatile}
     * @param constantTag       the constant stored, {@code Integer.MIN_VALUE} for none
     * @param identity          identity hash of the owner, 0 for statics
     * @param afterVolatileRead whether a volatile field of the owner was read first
     * @param ownMonitor        identity hash of the receiver when its monitor was held, else 0
     * @param methodMonitor     identity hash of the enclosing synchronized method's monitor, else 0
     * @since 1.9.8
     */
    @Override
    public void onEvent(long threadId, @Nullable String qualifiedName, boolean isWrite,
                        long lockFingerprint, boolean volatileField, int constantTag,
                        int identity, boolean afterVolatileRead, int ownMonitor,
                        int methodMonitor) {
        onEvent(threadId, qualifiedName, isWrite, lockFingerprint, volatileField, constantTag,
                identity, afterVolatileRead, ownMonitor, methodMonitor, 0);
    }

    /**
     * Forwards an agent-captured access, also carrying the reference the write stored.
     *
     * @param threadId          producer thread
     * @param qualifiedName     field identifier as the weaver emitted it
     * @param isWrite           true for a write
     * @param lockFingerprint   locks held at the access, 0 for none
     * @param volatileField     whether the field is declared {@code volatile}
     * @param constantTag       the constant stored, {@code Integer.MIN_VALUE} for none
     * @param identity          identity hash of the owner, 0 for statics
     * @param afterVolatileRead whether a volatile field of the owner was read first
     * @param ownMonitor        identity hash of the receiver when its monitor was held, else 0
     * @param methodMonitor     identity hash of the enclosing synchronized method's monitor, else 0
     * @param storedIdentity    identity hash of the reference this write stored, 0 when unknown
     * @since 1.9.8
     */
    @Override
    public void onEvent(long threadId, @Nullable String qualifiedName, boolean isWrite,
                        long lockFingerprint, boolean volatileField, int constantTag,
                        int identity, boolean afterVolatileRead, int ownMonitor,
                        int methodMonitor, int storedIdentity) {
        onEvent(threadId, qualifiedName, isWrite, lockFingerprint, volatileField, constantTag,
                identity, afterVolatileRead, ownMonitor, methodMonitor, storedIdentity, null, null,
                0L);
    }

    /**
     * Forwards an agent-captured access together with the object its field belongs to.
     *
     * <p>The receiver is what keeps two objects apart whose identity hashes collide; the detector
     * resolves it to an identity of its own and does not keep the object alive.
     *
     * @param threadId          producer thread
     * @param qualifiedName     field identifier as the weaver emitted it
     * @param isWrite           true for a write
     * @param lockFingerprint   locks held at the access, 0 for none
     * @param volatileField     whether the field is declared {@code volatile}
     * @param constantTag       the constant stored, {@code Integer.MIN_VALUE} for none
     * @param identity          identity hash of the owner, 0 for statics
     * @param afterVolatileRead whether a volatile field of the owner was read first
     * @param ownMonitor        identity hash of the receiver when its monitor was held, else 0
     * @param methodMonitor     identity hash of the enclosing synchronized method's monitor, else 0
     * @param storedIdentity    identity hash of the reference this write stored, 0 when unknown
     * @param receiver          the object the field belongs to, {@code null} when not known
     * @param stamp             the worker's ordering clock at the access, {@code null} when none
     * @param round             the harness round token at publish time, 0 when unknown
     * @since 1.12.3
     */
    @Override
    public void onEvent(long threadId, @Nullable String qualifiedName, boolean isWrite,
                        long lockFingerprint, boolean volatileField, int constantTag,
                        int identity, boolean afterVolatileRead, int ownMonitor,
                        int methodMonitor, int storedIdentity, @Nullable Object receiver,
                        HappensBefore.@Nullable Stamp stamp, long round) {
        if (!active) {
            return;
        }
        if (qualifiedName != null && !qualifiedName.isEmpty() && qualifiedName.charAt(0) == '#'
                && attribution(threadId, qualifiedName, lockFingerprint, constantTag)) {
            return;
        }
        if (!forwards(threadId)) {
            // Opted in, a thread no run owns is this run's while no other run is in progress, which
            // is the only moment it cannot be another run's (#2096). It may still be a thread an
            // earlier run left behind; that is the trade the option documents.
            java.util.function.BooleanSupplier alone = unownedWhileAlone;
            if (alone == null || threadId == unownedExcluded || !alone.getAsBoolean()) {
                droppedNonWorkerEvents.increment();
                return;
            }
            attributedUnownedEvents.increment();
        }
        if (qualifiedName == null) return;
        if (settleRefutedSpeculation(threadId, qualifiedName)) {
            return;
        }
        if (TelemetryRegistry.OPTIMISTIC_READ_STARTED.equals(qualifiedName)) {
            speculationStarted(threadId, identity);
            return;
        }
        if (TelemetryRegistry.OPTIMISTIC_READ_VALIDATED.equals(qualifiedName)) {
            speculationValidated(threadId, identity, isWrite);
            return;
        }
        if (!speculations.isEmpty()) {
            // Anything but a read ends this thread's speculations first, so their reads stay
            // ahead of what followed them, except a write to a field of an object none of their
            // reads touched: no read can reorder against it, and ending the speculation there
            // delivered reads its validate went on to cover, the copy into a result holder before
            // validate (#1498). The write itself is recorded now, as made.
            boolean marker = qualifiedName.startsWith("#");
            Speculation innermost = isWrite || marker ? null : openSpeculationWithRoom(threadId);
            if (innermost != null) {
                holdBack(innermost, threadId, qualifiedName, lockFingerprint, volatileField,
                        constantTag, identity, afterVolatileRead, ownMonitor, methodMonitor,
                        storedIdentity, receiver, stamp, round);
                return;
            }
            if (marker || !isWrite || heldReadOf(threadId, qualifiedName, identity, receiver)) {
                endSpeculations(threadId);
            }
        }
        if (ownershipEvent(qualifiedName, threadId, isWrite, lockFingerprint, identity, storedIdentity)) {
            return;
        }
        recordField(threadId, qualifiedName, isWrite, lockFingerprint, volatileField, constantTag,
                identity, afterVolatileRead, ownMonitor, methodMonitor, storedIdentity, receiver,
                stamp, round);
    }

    /**
     * Settles the speculation a validate on this thread refuted, and {@return whether the event
     * was the marker that settles it}
     *
     * <p>A refuted speculation's reads are dropped, unless the thread's very next event says the
     * validate's answer was thrown away: then what it refuted was used anyway, plain reads racing
     * the writer, and the reads are delivered (#823). Any other next event drops them.
     */
    private boolean settleRefutedSpeculation(long threadId, String qualifiedName) {
        boolean answerIgnored = TelemetryRegistry.OPTIMISTIC_READ_IGNORED.equals(qualifiedName);
        if (refuted.isEmpty() && !answerIgnored) {
            return false;
        }
        Speculation lastRefuted = refuted.remove(threadId);
        if (!answerIgnored) {
            return false;
        }
        if (lastRefuted != null) {
            deliver(lastRefuted, false);
        }
        return true;
    }

    /**
     * A StampedLock speculation starts: this thread's reads wait for its validate (#740). One still
     * open on the same lock was never validated, so its reads, and those of any opened inside it,
     * were used as read. One open on another lock stays open: the new one nests inside it (#823).
     */
    private void speculationStarted(long threadId, int lock) {
        java.util.Deque<Speculation> open =
                speculations.computeIfAbsent(threadId, id -> new java.util.ArrayDeque<>());
        Speculation same = innermostOn(open, lock);
        if (same != null) {
            Speculation closed;
            do {
                closed = open.pop();
                deliver(closed, false);
            } while (!closed.equals(same));
        }
        if (open.size() >= MAX_NESTED_SPECULATIONS) {
            deliver(open.removeLast(), false);
        }
        open.push(new Speculation(lock));
    }

    /**
     * A validate answered this thread's speculation on {@code lock}; {@code valid} is the answer,
     * carried in the write slot. A validate on a lock this thread has no speculation on judges
     * nothing the bridge held back. A valid speculation's reads are delivered, or handed to the
     * speculation it is nested in, with which they now stand or fall; an invalid one's reads wait
     * for the thread's next event ({@link #settleRefutedSpeculation}).
     */
    private void speculationValidated(long threadId, int lock, boolean valid) {
        java.util.Deque<Speculation> open = speculations.get(threadId);
        if (open == null) {
            return;
        }
        Speculation judged = innermostOn(open, lock);
        if (judged == null) {
            return;
        }
        Speculation enclosing = enclosing(open, judged);
        open.removeFirstOccurrence(judged);
        if (open.isEmpty()) {
            speculations.remove(threadId);
        }
        if (valid) {
            if (enclosing == null) {
                deliver(judged, true);
            } else {
                handOver(judged, enclosing);
            }
        } else if (!judged.reads.isEmpty()) {
            refuted.put(threadId, judged);
        }
    }

    /** {@return this thread's innermost open speculation while it can hold one more read, else {@code null}} */
    private @Nullable Speculation openSpeculationWithRoom(long threadId) {
        java.util.Deque<Speculation> open = speculations.get(threadId);
        if (open == null) {
            return null;
        }
        Speculation innermost = open.peek();
        return innermost != null && innermost.reads.size() < MAX_SPECULATIVE_READS ? innermost : null;
    }

    /**
     * {@return whether one of this thread's open speculations holds a read of the field
     * {@code qualifiedName} names, on the object {@code identity} names}
     */
    private boolean heldReadOf(long threadId, String qualifiedName, int identity,
                               @Nullable Object receiver) {
        java.util.Deque<Speculation> open = speculations.get(threadId);
        if (open == null) {
            return false;
        }
        String field = memoizedFieldIdentifier(qualifiedName, receiver);
        for (Speculation speculation : open) {
            for (HeldRead read : speculation.reads) {
                if (read.identity() == identity && read.field().equals(field)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Ends every open speculation of this thread unvalidated: their reads were used as read. */
    private void endSpeculations(long threadId) {
        java.util.Deque<Speculation> ended = speculations.remove(threadId);
        if (ended != null) {
            for (Speculation speculation : ended) {
                deliver(speculation, false);
            }
        }
    }

    /**
     * Routes an ownership event to the validator and {@return whether {@code qualifiedName} was
     * one} None is a field access: each says a worker moved an object between owners.
     *
     * <ul>
     *   <li>A take: the object with this identity came out of a queue or an atomic slot, which
     *       starts a new ownership generation for it (#555). The write slot flags a container that
     *       orders nothing, whose take counts only under a lock the offer shared; the lock
     *       fingerprint rides with it (#751).</li>
     *   <li>An offer: the object is handed to the queue whose identity rides in the stored-identity
     *       slot (#630), flagged like a take (#751).</li>
     *   <li>A drain: the queue in the stored-identity slot was emptied, so offers into it are stale
     *       from here on (#664).</li>
     * </ul>
     */
    private boolean ownershipEvent(String qualifiedName, long threadId, boolean isWrite, long lockFingerprint,
                                   int identity, int storedIdentity) {
        if (TelemetryRegistry.OWNERSHIP_TAKEN.equals(qualifiedName)) {
            if (isWrite) {
                atomicityValidator.recordOwnershipTakenUnderLocks(identity, storedIdentity,
                        threadId, lockFingerprint);
            } else {
                atomicityValidator.recordOwnershipTaken(identity, storedIdentity, threadId);
            }
            return true;
        }
        if (TelemetryRegistry.OWNERSHIP_OFFERED.equals(qualifiedName)) {
            if (isWrite) {
                atomicityValidator.recordOwnershipOfferedUnderLocks(identity, storedIdentity,
                        threadId, lockFingerprint);
            } else {
                atomicityValidator.recordOwnershipOffered(identity, storedIdentity, threadId);
            }
            return true;
        }
        if (TelemetryRegistry.OWNERSHIP_DRAINED.equals(qualifiedName)) {
            atomicityValidator.recordContainerDrained(storedIdentity, threadId);
            return true;
        }
        return false;
    }

    /**
     * Takes in an event that says which thread works for which (#745), and returns whether it was
     * one. Such an event is no access, so it is never counted as dropped.
     *
     * <p>Each is judged when it drains, against what this bridge forwards at that point in the
     * ring, which is where the thread that published it stood when it did: a start or a submission
     * made inside one of this run's tasks counts, one made after it ended does not.
     *
     * <p>A task start or end also says how many handed tasks its thread runs besides (#834). The
     * ring drops an event only after a sustained stall, and a lost end used to leave the frame of
     * a task of this run on a pool thread that had long finished it, forwarding whatever the thread
     * did next until the run ended. The frames deeper than the count are ended here instead.
     */
    private boolean attribution(long threadId, String name, long other, int depth) {
        if (TelemetryRegistry.THREAD_STARTING.equals(name)) {
            if (forwards(threadId)) {
                startedThreads.add(other);
            }
            return true;
        }
        if (TelemetryRegistry.TASK_SUBMITTED.equals(name)) {
            if (forwards(threadId)) {
                submittedTasks.add(other);
            }
            return true;
        }
        if (TelemetryRegistry.TASK_STARTED.equals(name)) {
            boolean ours = submittedTasks.remove(other);
            TaskFrames frames = runningTasks.get(threadId);
            if (frames != null && depth != DEPTH_UNKNOWN) {
                frames = endFramesBeyond(threadId, frames, depth);
            }
            if (frames == null && ours) {
                frames = new TaskFrames();
                frames.base = depth == DEPTH_UNKNOWN ? 0 : depth;
                runningTasks.put(threadId, frames);
            }
            // A thread with no task of ours running needs no frame for another run's task: its
            // end finds no frame and changes nothing.
            if (frames != null) {
                // A start deeper than the frames reach: tasks began whose starts never drained,
                // and none of them can be shown to be this run's.
                int missed = depth == DEPTH_UNKNOWN ? 0 : depth - frames.base - frames.depth;
                if (missed > 0) {
                    frames.ours = missed >= Long.SIZE ? 0L : frames.ours << missed;
                    frames.depth += missed;
                }
                frames.ours = frames.ours << 1 | (ours ? 1L : 0L);
                frames.depth++;
            }
            return true;
        }
        if (TelemetryRegistry.TASK_ENDED.equals(name)) {
            TaskFrames frames = runningTasks.get(threadId);
            if (frames != null && depth != DEPTH_UNKNOWN) {
                endFramesBeyond(threadId, frames, depth);
            } else if (frames != null) {
                frames.ours >>>= 1;
                frames.depth--;
                if (frames.depth == 0) {
                    runningTasks.remove(threadId);
                }
            }
            return true;
        }
        return false;
    }

    /**
     * Ends every frame of {@code threadId} nested deeper than {@code running}, the number of
     * handed tasks its latest task event says it is running (#834), and {@return what is left, or
     * {@code null} when nothing is}.
     */
    private @Nullable TaskFrames endFramesBeyond(long threadId, TaskFrames frames, int running) {
        int ended = frames.base + frames.depth - running;
        if (ended <= 0) {
            return frames;
        }
        if (ended >= frames.depth) {
            runningTasks.remove(threadId);
            return null;
        }
        frames.ours = ended >= Long.SIZE ? 0L : frames.ours >>> ended;
        frames.depth -= ended;
        return frames;
    }

    /**
     * {@return whether this bridge forwards what {@code threadId} does now}: a worker the filter
     * accepts, a thread one of them started, or a pool thread running a task one of them handed
     * over (#745).
     */
    private boolean forwards(long threadId) {
        if (workerFilter.test(threadId)) {
            return true;
        }
        if (!startedThreads.isEmpty() && startedThreads.contains(threadId)) {
            return true;
        }
        if (runningTasks.isEmpty()) {
            return false;
        }
        TaskFrames frames = runningTasks.get(threadId);
        return frames != null && (frames.ours & 1L) != 0;
    }

    /**
     * Holds back one read of an open speculation, filtered and resolved as {@link #recordField}
     * would record it (#740). A field under a lock-free protocol is forgotten here and now, exactly
     * as it would be there.
     */
    private void holdBack(Speculation open, long threadId, String qualifiedName,
                          long lockFingerprint, boolean volatileField, int constantTag,
                          int identity, boolean afterVolatileRead, int ownMonitor,
                          int methodMonitor, int storedIdentity, @Nullable Object receiver,
                          HappensBefore.@Nullable Stamp stamp, long round) {
        String field = memoizedFieldIdentifier(qualifiedName, receiver);
        if (TelemetryRegistry.isAtomicallyManaged(qualifiedName)
                || TelemetryRegistry.isAtomicallyManaged(field)) {
            atomicityValidator.forgetField(field);
            return;
        }
        boolean safelyPublished = afterVolatileRead
                && TelemetryRegistry.isPublishedByVolatile(qualifiedName);
        open.reads.add(new HeldRead(field, threadId, lockFingerprint, ownMonitor, methodMonitor,
                volatileField || safelyPublished, constantTag, identity, storedIdentity, receiver,
                stamp, round));
    }

    /** {@return the innermost of {@code open} on {@code lock}, or {@code null}} */
    private static @Nullable Speculation innermostOn(java.util.Deque<Speculation> open, int lock) {
        for (Speculation speculation : open) {
            if (speculation.lock == lock) {
                return speculation;
            }
        }
        return null;
    }

    /** {@return the speculation {@code inner} was opened inside, or {@code null} for the outermost} */
    private static @Nullable Speculation enclosing(java.util.Deque<Speculation> open, Speculation inner) {
        boolean found = false;
        for (Speculation speculation : open) {
            if (found) {
                return speculation;
            }
            found = speculation.equals(inner);
        }
        return null;
    }

    /**
     * Moves the reads of a validated speculation into the one it was opened inside, as made under
     * its lock (#823): they were also made under the enclosing stamp, so that validate judges them
     * as well. Reads the enclosing one has no room for are delivered now, with the lock.
     */
    private void handOver(Speculation validated, Speculation enclosing) {
        for (HeldRead read : validated.reads) {
            HeldRead locked = read.underLock(validated.lock);
            if (enclosing.reads.size() < MAX_SPECULATIVE_READS) {
                enclosing.reads.add(locked);
            } else {
                record(locked, locked.lockFingerprint());
            }
        }
    }

    /**
     * Delivers a closed speculation's reads (#740). When its {@code StampedLock.validate} held, no write lock
     * was taken while they ran, so they saw what a reader holding the lock in shared mode sees,
     * and they are recorded with that lock added; a failed {@code StampedLock.validate} reaches here only when
     * the caller discarded its answer (#823), since otherwise the caller discards what it read.
     * Otherwise they were used as read and are recorded exactly as they were made.
     */
    private void deliver(Speculation speculation, boolean validated) {
        for (HeldRead read : speculation.reads) {
            record(read, validated
                    ? HeldLocks.withLock(read.lockFingerprint(), speculation.lock)
                    : read.lockFingerprint());
        }
    }

    /** Records one held-back read under {@code locks}. */
    private void record(HeldRead read, long locks) {
        atomicityValidator.recordFieldAccessUnderLocks(read.field(), null, false,
                read.threadId(), locks, read.ownMonitor(), read.methodMonitor(),
                read.volatileField(), read.constantTag(), read.identity(),
                read.storedIdentity(), read.receiver(), read.stamp(), read.round());
    }

    /**
     * Delivers every speculation still open: a flush means the producers stopped, so none of them
     * is going to be validated, and each was used as read (#740). Runs on the drain thread.
     */
    @Override
    public void onFlush() {
        refuted.clear();
        if (speculations.isEmpty()) {
            return;
        }
        if (active) {
            for (java.util.Deque<Speculation> open : speculations.values()) {
                for (Speculation speculation : open) {
                    deliver(speculation, false);
                }
            }
        }
        speculations.clear();
    }

    /** The field path of {@link #onEvent}: filters, resolves and records one access. */
    private void recordField(long threadId, String qualifiedName, boolean isWrite,
                             long lockFingerprint, boolean volatileField, int constantTag,
                             int identity, boolean afterVolatileRead, int ownMonitor,
                             int methodMonitor, int storedIdentity, @Nullable Object receiver,
                             HappensBefore.@Nullable Stamp stamp, long round) {
        String field = memoizedFieldIdentifier(qualifiedName, receiver);
        // A field under a lock-free protocol is not something a lockset can judge. Dropping the
        // event rather than passing it on keeps that honest: the detectors say nothing about the
        // field instead of saying the wrong thing about every access to it.
        //
        // Asked with both names on purpose. A field instruction reports the field itself, while a
        // woven accessor reports "Type#setNext" and only becomes "Type.next" after normalisation,
        // so checking the raw name alone silently misses every access that arrived through an
        // accessor - which is how these fields are usually touched.
        if (TelemetryRegistry.isAtomicallyManaged(qualifiedName)
                || TelemetryRegistry.isAtomicallyManaged(field)) {
            // Drop this access, and everything already recorded about the field. The binding that
            // proves the field is lock-free lives in a static initializer, which can run after the
            // first accesses were forwarded, and those early accesses are exactly what produces
            // the finding. Retracting makes the answer independent of that ordering.
            atomicityValidator.forgetField(field);
            return;
        }
        // Both halves of the publish-via-volatile idiom, resolved here so the detector sees one
        // answer rather than two facts it would have to combine itself.
        boolean safelyPublished = !isWrite
                && afterVolatileRead
                && TelemetryRegistry.isPublishedByVolatile(qualifiedName);
        atomicityValidator.recordFieldAccessUnderLocks(field, null, isWrite, threadId,
                lockFingerprint, ownMonitor, methodMonitor, volatileField || safelyPublished,
                constantTag, identity, storedIdentity, receiver, stamp, round);
    }

    /**
     * {@return how many accesses were dropped because their thread is not a runner worker}
     *
     * <p>Non-zero means the agent saw field accesses this run cannot attribute: they came from
     * threads that are neither workers nor started or handed a task by one through a woven call
     * (see the class javadoc). The atomicity evidence for those accesses is absent from the
     * report, so a clean report covers the workers and the work they handed over, and nothing
     * else.
     *
     * @since 1.11.2
     */
    public long droppedNonWorkerEvents() {
        return droppedNonWorkerEvents.sum();
    }

    /**
     * Forwards an access on a thread no run owns while {@code alone} answers true (#2096): the
     * runner's opt-in {@code -Dasynctest.attributeUnownedThreads=true}. A thread the run's workers
     * started or handed a task to through a woven call is the run's either way.
     *
     * @param alone          whether no other run has been in progress at any moment of this one
     * @param runnerThreadId the thread running the run, which is never attributed: its
     *                       before/after-invocation hooks run between rounds, ordered with no worker
     */
    public void attributeUnownedThreads(java.util.function.BooleanSupplier alone, long runnerThreadId) {
        unownedExcluded = runnerThreadId;
        unownedWhileAlone = alone;
    }

    /** {@return how many accesses on threads no run owns were attributed to this run (#2096)} */
    public long attributedUnownedEvents() {
        return attributedUnownedEvents.sum();
    }

    /**
     * Detaches the bridge from the {@link TelemetryRegistry}, restoring its no-op drain
     * callback so no further events are forwarded. Equivalent to {@link #close()}.
     *
     * @since 1.7.0
     */
    public void deactivate() {
        close();
    }

    /**
     * Detaches the bridge from the telemetry pipeline. Idempotent: the first call clears the
     * {@code volatile} enabled flag (so an in-flight {@link #onEvent} on the drain thread
     * stops forwarding) and releases the registry's callback slot <em>if this bridge is still
     * holding it</em>; subsequent calls return immediately. Mirrors the idempotency pattern of
     * {@code AsyncTestListenerRegistry.Registration.close()}.
     *
     * <p><strong>Why the release is conditional.</strong> The registry holds one callback, so
     * two {@code @AsyncTest} runs in one JVM take the slot from each other and the loser
     * under-reports — a documented trade-off. Clearing unconditionally turned that into
     * something worse: when the loser finished first it wiped the winner's callback, and the
     * run that legitimately held the slot received no further events, detected nothing, and
     * passed green. Releasing only our own registration keeps the damage on the bridge that is
     * actually shutting down.
     *
     * <p>Does not stop the registry drain thread; that lifecycle stays with
     * {@link TelemetryRegistry#stop()}.
     */
    @Override
    public void close() {
        if (!active) {
            return;
        }
        active = false;
        TelemetryRegistry.clearCallbackIf(this);
    }

    /**
     * Maps an accessor identifier to the field it accesses, so a getter and its setter
     * correlate.
     *
     * <p><strong>Why this exists.</strong> The advice identifies an access by
     * {@code declaringType.methodName}, which means {@code Account.getBalance} and
     * {@code Account.setBalance} arrive as two unrelated identifiers. {@code AtomicityValidator}
     * keys its history by identifier and reports a field seen by more than one thread with both
     * a read and a write — and a getter identifier only ever carries reads while a setter
     * identifier only ever carries writes. That finding, the one the analysis exists for, could
     * therefore never fire from agent data no matter how racy the code was. Only the weaker
     * write-only branch could.
     *
     * <p>Normalising both to {@code Account.balance} puts them in one bucket, so a field one
     * thread reads while another writes is reported as what it is.
     *
     * <p>Done here, on the drain thread, rather than in the advice: the advice prologue is
     * deliberately allocation-free and its identifier is a constant-pool string, so stripping a
     * prefix there would put string work on every intercepted access.
     *
     * <p>Conservative by design. Only {@code get}/{@code is}/{@code set} followed by an
     * upper-case letter is treated as an accessor, so {@code getter()} or {@code isolate()} —
     * which the weaver's JavaBean matchers can also select — keep their own identifier rather
     * than being folded into a nonsense field name. Anything unrecognised is returned unchanged,
     * which also leaves identifiers from manual {@code TelemetryRegistry.recordAccess} callers
     * alone.
     *
     * @param qualifiedName the {@code declaringType.methodName} identifier from the advice
     * @return the field-level identifier, or {@code qualifiedName} if it is not an accessor
     */
    static String fieldIdentifier(String qualifiedName) {
        int dot = qualifiedName.lastIndexOf('.');
        if (dot < 0 || dot == qualifiedName.length() - 1) {
            return qualifiedName;
        }
        String method = qualifiedName.substring(dot + 1);
        String property = propertyName(method);
        return property == null ? qualifiedName : qualifiedName.substring(0, dot + 1) + property;
    }

    /**
     * {@link #fieldIdentifier}, unless the declaring class has a field of the accessor-like name
     * itself, remembered per run up to {@link #MAX_MEMOIZED_IDENTIFIERS} names.
     *
     * <p>A woven field instruction and a woven accessor send the same {@code Type.name} form, so
     * only the class can tell them apart. A field called {@code isDeleted} keeps its name, where
     * folding it reported a field {@code deleted} that does not exist (#1858). The class is asked
     * through the event's receiver, once per name that looks like an accessor; without a receiver
     * the name is folded as before and the answer is not remembered, so a later event that has one
     * still decides it. An accessor of a field with its own name, {@code isDeleted()} returning
     * {@code isDeleted}, lands in the same bucket as the field, which is the field it reads.
     */
    private String memoizedFieldIdentifier(String qualifiedName, @Nullable Object receiver) {
        String known = fieldIdentifiers.get(qualifiedName);
        if (known != null) {
            return known;
        }
        String folded = fieldIdentifier(qualifiedName);
        if (folded.equals(qualifiedName)) {
            return remember(qualifiedName, folded);
        }
        if (receiver == null) {
            return folded;
        }
        return remember(qualifiedName, declaresField(receiver, qualifiedName) ? qualifiedName : folded);
    }

    /**
     * {@return whether the class {@code qualifiedName} names, found among {@code receiver}'s class
     * and its superclasses (or {@code receiver} itself for a static field), declares a field of the
     * name after the last dot}
     */
    private static boolean declaresField(Object receiver, String qualifiedName) {
        int dot = qualifiedName.lastIndexOf('.');
        String type = qualifiedName.substring(0, dot);
        String name = qualifiedName.substring(dot + 1);
        for (Class<?> k = receiver instanceof Class<?> c ? c : receiver.getClass(); k != null; k = k.getSuperclass()) {
            if (k.getName().equals(type)) {
                try {
                    return k.getDeclaredField(name).getDeclaringClass() == k;
                } catch (NoSuchFieldException | SecurityException | LinkageError absent) {
                    return false;
                }
            }
        }
        return false;
    }

    private String remember(String qualifiedName, String field) {
        // A racing put stores the same value, so this needs no atomicity; the size check is only
        // approximate under contention, which a soft cap can afford.
        if (fieldIdentifiers.size() < MAX_MEMOIZED_IDENTIFIERS) {
            fieldIdentifiers.put(qualifiedName, field);
        }
        return field;
    }

    /**
     * {@return the JavaBean property {@code method} accesses, or {@code null} if it is not a
     * bean accessor}
     */
    private static @Nullable String propertyName(String method) {
        if (method.startsWith("get") || method.startsWith("set")) {
            return afterPrefix(method, 3);
        }
        if (method.startsWith("is")) {
            return afterPrefix(method, 2);
        }
        return null;
    }

    private static @Nullable String afterPrefix(String method, int prefixLength) {
        if (method.length() <= prefixLength) {
            return null;
        }
        char first = method.charAt(prefixLength);
        if (!Character.isUpperCase(first)) {
            return null;
        }
        return Character.toLowerCase(first) + method.substring(prefixLength + 1);
    }
}
