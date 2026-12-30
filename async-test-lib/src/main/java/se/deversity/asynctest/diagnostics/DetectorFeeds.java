package se.deversity.asynctest.diagnostics;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;

import se.deversity.asynctest.DetectorType;
import se.deversity.vibetags.annotations.AIKeepInSync;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * The feed of every built-in detector: what has to happen before it can produce a finding.
 *
 * <p><strong>Why this exists.</strong> The corpus eval attached the agent to 42 unmodified
 * third-party classes under {@code detectAll = true} and exactly two detectors of
 * {@value DetectorTrust#DETECTOR_COUNT} produced findings. That is a property of the feeds, not a
 * defect: most detectors are told what happened by the test body, some watch the JVM on their
 * own, and two read the agent's woven streams. A user attaching the agent to an existing suite is
 * buying exactly the {@link DetectorFeed#AGENT} set plus whatever {@link DetectorFeed#ZERO_CONFIG}
 * already measured, and until this table existed that set was nowhere enumerated.
 *
 * <p><strong>How the table is kept honest.</strong> Membership is by exception: every detector is
 * {@link DetectorFeed#RECORDING} unless listed here, so the table cannot silently miss a type.
 * The {@link DetectorFeed#AGENT} rows are pinned to the classes the woven streams are
 * compile-wired into, and {@code DetectorFeedCoverageTest} fails on a row that drifts from that
 * wiring or from the listing in {@code docs/DETECTOR_CATALOG.md}. The
 * {@link DetectorFeed#ZERO_CONFIG} rows carry the same weight a {@code PROMPT} trust tier does:
 * stated, reviewed, and cheap to challenge, with the deciding source named in the catalog.
 *
 * @since 1.9.8
 */
@AIKeepInSync(
    mirrors = {
        "se.deversity.asynctest.DetectorType",
        "se.deversity.asynctest.diagnostics.DetectorTrust",
        "docs/DETECTOR_CATALOG.md"
    },
    reason = "Every DetectorType resolves to exactly one feed, the AGENT set must equal the "
           + "detectors the telemetry bridge and collection hooks are compile-wired into, and the "
           + "catalog's feed listing must name the same classes this table classifies. A feed "
           + "that drifts misleads the user deciding whether attaching the agent buys them "
           + "anything.",
    enforcedBy = "se.deversity.asynctest.architecture.DetectorFeedCoverageTest"
)
@API(status = Status.EXPERIMENTAL)
public final class DetectorFeeds {

    /** Fed by the agent's woven field, collection and lock streams. */
    private static final Set<DetectorType> AGENT_FED = EnumSet.of(
            DetectorType.ATOMICITY_VIOLATIONS,
            DetectorType.SHARED_COLLECTIONS,
            // Each woven Runtime.addShutdownHook and removeShutdownHook (#2330): the hook, the round and the thread.
            DetectorType.SHUTDOWN_HOOK_MISUSE,
            // Each woven ClassLoader.loadClass(String) and Class.forName(String, boolean, ClassLoader) (#2329): the
            // thread, and the loaders it is already loading with while it holds their locks.
            DetectorType.NON_PARALLEL_CAPABLE_CLASSLOADER,
            // Each woven swap of an AtomicReference, AtomicReferenceArray, AtomicStampedReference and
            // AtomicMarkableReference that is refused, and what each store puts there and replaces (#2332).
            DetectorType.ATOMIC_REFERENCE_VALUE_IDENTITY_CAS,
            // Each woven LockSupport.park, parkNanos and parkUntil (#2331): the locks its thread holds, as the locks
            // themselves say, and whether it was interrupted when it called.
            DetectorType.LOCK_SUPPORT_MISUSE,
            // Each woven SSLEngine.wrap and unwrap (#2328), the two directions apart, under the locks and the
            // happens-before clock of the calling thread. The handshake and close calls are not recorded.
            DetectorType.SHARED_SSL_ENGINE,
            // Each woven Cleaner.register (#2324): the fields of the action are followed to the object it is
            // registered for. The object and the action are the ones the program uses, by hand as well.
            DetectorType.CLEANER_SELF_REFERENCE_LEAK,
            // Each task the run hands to an executor (#2326): the context class loader of its thread is read
            // before and after it, and the woven setContextClassLoader names the call. The test body needs no agent.
            DetectorType.THREAD_CONTEXT_CLASSLOADER_LEAK,
            // Every woven call on a collection or map of java.util (#2323): a receiver that is a view, such as
            // unmodifiableList, subList or keySet, is resolved to its collection through the field that holds it.
            DetectorType.UNMODIFIABLE_VIEW_BACKING_MUTATION,
            // complete, completeExceptionally, cancel and the obtrude methods of a CompletableFuture (#2327): each
            // is watched while it runs with a lock held, and so is the synchronous dependent it runs, which a woven
            // lock acquisition or blocking call reports.
            DetectorType.COMPLETABLE_FUTURE_COMPLETE_UNDER_LOCK,
            // compute, computeIfAbsent, computeIfPresent and merge of a ConcurrentHashMap (#2325): the call
            // is watched while it runs, and a woven sleep, wait, join, permit, database, network or file
            // call, or a contended lock, reports it when it runs inside the map's own method.
            DetectorType.CONCURRENT_MAP_BLOCKING_COMPUTE,
            // Files.exists, notExists and File.exists, the Files reads, and the Files writes, copies and
            // moves (#2034, #1975): each with its path, in the order they happened.
            DetectorType.FILE_CHECK_THEN_ACT,
            // Cleaner.register (#2233): the action runs marked, and a woven sleep, wait, join, database or
            // network call, or a contended lock, reports it when it runs on the Cleaner's own thread.
            DetectorType.BLOCKING_CLEANER_ACTION,
            // submit, execute, supplyAsync and runAsync on a ThreadPoolExecutor (#2234): the pool is asked
            // for its sizes and its queue right after the call.
            DetectorType.UNREACHABLE_MAX_POOL_SIZE,
            // iterator, stream, findFirst and reload on one ServiceLoader (#2235).
            DetectorType.SHARED_SERVICE_LOADER,
            // submit, supplyAsync and runAsync on a ThreadPoolExecutor, and the get or join that waits
            // (#2232): the pool, its queue and the future are asked whether the task can still run.
            DetectorType.DISCARDED_TASK_FUTURE,
            // synchronized (lock), condition.wait() and the lock and condition calls (#2231): the monitor
            // and the API of one synchronizer are both seen, so using both is seen too.
            DetectorType.INTRINSIC_MONITOR_ON_SYNCHRONIZER,
            // The lock substitutions were reaching HeldLocks only, which answers "was this
            // access guarded". These three ask different questions of the same event stream and
            // were reachable by hand-written record calls alone, so attaching the agent and
            // writing no instrumentation produced silence from them on genuinely inverted lock
            // order. AgentLockHooks now delivers to each, and AgentMonitorHooks delivers woven
            // synchronized blocks and methods to LOCK_ORDER as well (#1243).
            DetectorType.LOCK_ORDER,
            DetectorType.LOCK_LEAKS,
            DetectorType.TRY_LOCK_MISUSE,
            // A woven write acquire under the caller's own read hold (#1255). The lock answers
            // getReadHoldCount() for the calling thread, so the hook needs no state of its own,
            // and the blocking form is recorded before it hangs.
            DetectorType.LOCK_UPGRADE_DEADLOCK,
            // The shared-instance family. Each of these three JDK types keeps mutable state, is
            // documented as unsafe to share, and is routinely cached in a field because building
            // one is expensive - which is how a confined object becomes a shared one. The
            // substitution sees the call site, which is the only place the instance and the
            // calling thread are both in hand.
            DetectorType.SIMPLE_DATE_FORMAT,
            DetectorType.SHARED_MATCHER,
            DetectorType.SHARED_MESSAGE_DIGEST,
            // Mac, Signature and Cipher: the update, doFinal, sign, verify and updateAAD calls
            // of a primitive held in a field (#1321).
            DetectorType.SHARED_STATEFUL_CRYPTO,
            DetectorType.CALENDAR,
            DetectorType.STRING_BUILDER,
            DetectorType.SHARED_DECIMAL_FORMAT,
            DetectorType.SHARED_FORMATTER,
            DetectorType.SHARED_DEFLATER,
            DetectorType.SHARED_BYTE_BUFFER,
            DetectorType.SHARED_CHARSET_CODER,
            DetectorType.SHARED_CHECKSUM,
            DetectorType.SHARED_SPLITTABLE_RANDOM,
            // A StringTokenizer or BreakIterator held in a field: one cursor, every call moves or
            // reads it (#1322).
            DetectorType.SHARED_ITERATOR,
            // The coordination primitives. Sharing is the point of these, so what the detectors
            // report is protocol misuse - a permit that never came back, an offer whose false
            // return was discarded. Nobody instruments a semaphore three layers down in the
            // class under test, which is why these were unreachable in practice.
            DetectorType.SEMAPHORE,
            DetectorType.COUNTDOWN_LATCH,
            DetectorType.LATCH_MISUSE,
            DetectorType.BLOCKING_QUEUE,
            // Thread.sleep is the agent's first static substitution. Whether a sleep is a bug
            // depends entirely on whether a lock was held, which the lockset already knew and no
            // stack trace records, so the two halves only had to be introduced.
            DetectorType.SLEEP_IN_LOCK,
            // Object.wait, notify and notifyAll (#694). Object exposes neither its waiters nor
            // whether a notify reached one, so the detector could only judge what a body said
            // about itself. Woven, both calls are seen under the monitor they hold, and the loop
            // around a wait is seen as the backward jump that comes back over it.
            DetectorType.MISSED_SIGNAL,
            // The same woven wait and back-edge (#1255): a wait that returned and whose thread
            // left it with no back-edge was an if's, which a spurious wakeup walks straight past.
            DetectorType.SPURIOUS_WAKEUP_HAZARD,
            // Condition.await and signal, woven in the monitor table with the same back-edge
            // (#1255), are judged by the monitor rule; a stuck waiter is still read from the lock.
            DetectorType.CONDITION_VARIABLES,
            // System.gc is the second static substitution, and unlike the sleep it needs no
            // guard: an explicit collection is a full stop-the-world pause that distorts every
            // latency the run measures and reschedules the interleavings it exists to explore,
            // whether or not a lock was held.
            DetectorType.EXPLICIT_GC,
            // Thread.start() and Thread.setDaemon(boolean) (#731). Woven, these track explicit
            // setDaemon decisions and observe thread starts directly, resolving the blind spot
            // where threads created on daemon test runner workers inherited daemon status.
            DetectorType.DAEMON_THREAD_HYGIENE,
            // The same woven Thread.start (#1056): the detector checks at analysis whether each
            // started thread is still alive, so the start is the only event it needs.
            DetectorType.THREAD_LEAKS,
            // The woven submit and execute (#1055): a RejectedExecutionException passing through
            // is recorded before it is rethrown, so one the calling code drops is still reported.
            DetectorType.THREAD_POOL,
            // A woven new CompletableFuture<>() (#1054): the built future is handed over, and the
            // detector learns of its completion from the future itself.
            DetectorType.COMPLETABLE_FUTURE_COMPLETION_LEAKS,
            // AtomicReference get, set and compareAndSet (#817), substituted already for the
            // ownership and happens-before models. Recorded by hand, a toggle recorded after a
            // read it ran before reads as an A-B-A; run through the detector, each record is taken
            // inside its operation, so record order is operation order.
            DetectorType.ABA_PROBLEM,
            // synchronized (owner.field) (#793). Recorded without the owner, one instance whose
            // lock was reassigned and several instances with a lock each record the same thing.
            // The woven MONITORENTER passes the owner it was read from, which decides it.
            DetectorType.SYNCHRONIZED_NON_FINAL,
            // containsKey or get, then put or remove, on a map whose calls are each atomic. The
            // map hooks saw every one of those calls and dropped a ConcurrentMap receiver, because
            // each call alone is safe; the pair is what is not, and the hooks now hand both halves
            // to the detector, which pairs them per thread, map and key.
            DetectorType.CONCURRENT_MAP_CHECK_THEN_ACT,
            // The Executors factories (#387). The shutdown detector reports only an executor it
            // was told the code created, and a static factory call is the one place that is
            // known; a pool built in a static initializer is not declared. The woven submit and
            // execute count its tasks.
            DetectorType.EXECUTOR_SHUTDOWN,
            // A submit whose future the caller pops. Nothing can inspect it afterwards, so the
            // detector reports it when the future says its task failed.
            DetectorType.FUTURE_IGNORED,
            // The CompletableFuture hooks of the happens-before model (#741). A root future the
            // caller pops is judged by whether its task failed; a woven stage marks its callback's
            // entry and exit, and a woven blocking call inside it, or inside a common-pool task,
            // is recorded where it happens.
            DetectorType.COMPLETABLE_FUTURE_EXCEPTIONS,
            DetectorType.COMPLETABLE_FUTURE_BLOCKING_CALLBACK,
            DetectorType.CF_COMMON_POOL_BLOCKING,
            // A catch of InterruptedException that neither rethrows nor restores the flag. A
            // handler runs only when an interrupt arrives, which a test seldom delivers, so the
            // weaver reads the handler's bytecode instead and names it when its method runs.
            DetectorType.INTERRUPT_SWALLOWING,
            DetectorType.INTERRUPT_MISHANDLING,
            // Iterating a Collections.synchronized* wrapper: the woven iterator() and stream() ask
            // Thread.holdsLock of the monitor the wrapper uses, the map's for a view of a map.
            DetectorType.SYNCHRONIZED_COLLECTION_ITERATION,
            // System.setProperty and clearProperty, and the JVM's default Locale and TimeZone,
            // which every thread reads and nothing else in the library covered.
            DetectorType.SYSTEM_PROPERTY_MUTATION,
            // The woven AtomicInteger, AtomicLong and AtomicReference calls (#1157, #1174): a get then
            // a set from two threads of a round, with nothing in common held, loses an update. On a
            // reference an enum, a Boolean or null is a status rather than something built from the read.
            DetectorType.ATOMIC_NON_ATOMIC_UPDATE,
            // The woven get (#1160): a task blocking on a task of its own pool, with no thread free
            // to run it.
            DetectorType.EXECUTOR_DEADLOCK,
            // Process.waitFor, and the getters that take a child's stdout or stderr pipe: a wait
            // no other thread drains for is a hang once the child writes a pipe's worth.
            DetectorType.PROCESS_STREAM_STARVATION,
            // The woven obtrudeValue and obtrudeException, which the happens-before model already
            // read: the call overwrites what a stage may already have seen, so it is the finding.
            DetectorType.COMPLETABLE_FUTURE_OBTRUDE_ABUSE,
            // Every call on a JPA EntityManager or Hibernate Session, matched by name, since
            // neither may be on the agent's class path (#992).
            DetectorType.JDBC_CONNECTION_SHARED,
            // ThreadLocal get, set and remove inside the pooled tasks a woven submit hands over:
            // a value an earlier task left on the thread, read by the next (#995).
            DetectorType.THREAD_LOCAL_LEAKS,
            // The MDC at the start and end of each pooled task the woven submit hands over (#995).
            DetectorType.MDC_CONTEXT_LEAK,
            // Every woven blocking call, on a thread a framework made for not blocking (#991, #993).
            DetectorType.BLOCKING_ON_NON_BLOCKING_THREAD,
            // Every woven kotlinx Mutex lock, unlock and tryLock, matched by name, since kotlinx may
            // not be on the agent's class path (#1007).
            DetectorType.KOTLIN_MUTEX_REENTRANCY,
            // File, socket, HTTP, DNS and JDBC calls woven in AgentIoHooks (#2185), judged against
            // the lockset the woven monitors and Lock calls already kept.
            DetectorType.BLOCKING_IO_UNDER_LOCK,
            // FileChannel and AsynchronousFileChannel lock calls woven in AgentIoHooks (#2188), the
            // file read from the channel itself.
            DetectorType.NIO_FILE_LOCK_CONCURRENCY,
            // Selector, SelectableChannel.register and SelectionKey interest setters woven in
            // AgentIoHooks (#2189).
            DetectorType.NIO_SELECTOR_CONCURRENCY,
            // Asynchronous channel reads and writes, group factories and woven ByteBuffer calls,
            // through AgentIoHooks (#2190).
            DetectorType.NIO_ASYNC_CHANNEL_CONCURRENCY,
            // FileChannel.map, truncate, the ByteBuffer views and accessors, and
            // Unsafe.invokeCleaner, through AgentIoHooks (#2191).
            DetectorType.MAPPED_BYTE_BUFFER_LIFECYCLE_RACE,
            // The functional-interface dispatches made under a lock open its callback frames, and
            // the woven lock acquisitions and blocking calls inside reach it (#2184).
            DetectorType.ALIEN_CALL_UNDER_LOCK,
            // A woven orTimeout, completeOnTimeout or timed get puts a deadline on the task a woven
            // supplyAsync or runAsync handed over, and its woven writes to state it was handed reach
            // it (#2186).
            DetectorType.DEADLINE_OUTLIVED_MUTATION,
            // A woven executor hand-off carries its submitter's MDC and inheritable thread-locals on
            // the task, and the woven MDC.get and InheritableThreadLocal.get inside it reach it (#2187).
            DetectorType.ASYNC_CONTEXT_PROPAGATION_LOSS,
            DetectorType.COROUTINE_CANCELLATION_SWALLOWING,
            DetectorType.UNSTRUCTURED_COROUTINE_LEAK,
            DetectorType.KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY,
            DetectorType.VIRTUAL_THREAD_NATIVE_CARRIER_HOLD,
            DetectorType.CONCURRENT_CLOSE_RACE,
            DetectorType.POOLED_OBJECT_USE_AFTER_RETURN);

    /**
     * Fed by the JVM and the harness with no recording call.
     *
     * <p>Five, each with the deciding source: {@code DeadlockDetector.analyze()} samples
     * {@code ThreadMXBean.findDeadlockedThreads()} on its own; {@code ConcurrencyRunner} tells
     * {@code LivelockDetector} which workers are in their bodies, and asks it to classify them when a
     * round times out;
     * {@code StaticInitDeadlockDetector.analyze()} walks the live stacks for threads parked in
     * {@code <clinit>} frames; and {@code ConcurrencyRunner} opens a {@link JfrPinningStream} that
     * hands {@code VirtualThreadPinningDetector} the JVM's {@code jdk.VirtualThreadPinned} events
     * for the run's virtual workers; and for the duration of a run {@code ConcurrencyRunner} makes
     * {@code BodyThreadFailures} the JVM's default uncaught handler, which hands
     * {@code UncaughtExceptionHandlerDetector} a thread the body started that died of an uncaught
     * exception other than an {@code AssertionError} (#1253). Nothing else in the harness feeds a
     * detector by itself: the sweep behind #300 checked every {@code record*}/{@code register*}
     * call site in main code.
     */
    private static final Set<DetectorType> ZERO_CONFIG_FED = EnumSet.of(
            DetectorType.DEADLOCKS,
            DetectorType.LIVELOCKS,
            DetectorType.STATIC_INIT_DEADLOCK,
            DetectorType.VIRTUAL_THREAD_PINNING,
            DetectorType.UNCAUGHT_EXCEPTION_HANDLER);

    private static final Map<DetectorType, DetectorFeed> FEEDS = buildTable();

    private DetectorFeeds() {
    }

    private static Map<DetectorType, DetectorFeed> buildTable() {
        Map<DetectorType, DetectorFeed> feeds = new EnumMap<>(DetectorType.class);
        for (DetectorType type : DetectorType.values()) {
            feeds.put(type, DetectorFeed.RECORDING);
        }
        for (DetectorType type : ZERO_CONFIG_FED) {
            feeds.put(type, DetectorFeed.ZERO_CONFIG);
        }
        for (DetectorType type : AGENT_FED) {
            feeds.put(type, DetectorFeed.AGENT);
        }
        return feeds;
    }

    /**
     * {@return what feeds {@code type}}
     *
     * @param type the detector
     */
    public static DetectorFeed feedOf(DetectorType type) {
        // The table is total by construction; the default restates it for the null checker.
        return FEEDS.getOrDefault(type, DetectorFeed.RECORDING);
    }

    /** {@return the detectors fed by the given feed, in declaration order} */
    public static Set<DetectorType> fedBy(DetectorFeed feed) {
        Set<DetectorType> matching = EnumSet.noneOf(DetectorType.class);
        for (Map.Entry<DetectorType, DetectorFeed> entry : FEEDS.entrySet()) {
            if (entry.getValue() == feed) {
                matching.add(entry.getKey());
            }
        }
        return matching;
    }
}
