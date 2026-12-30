package com.example.corpus;

import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.diagnostics.DetectorFeed;
import se.deversity.asynctest.diagnostics.DetectorFeeds;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Which agent-fed detectors are measured on a call site inside a library, and why the rest are not.
 *
 * <p>An agent-fed detector hears about a JDK call because the weaver rewrote the instruction that
 * makes it. The agent-pair lane first wrote those calls in its own test file, which measures the
 * detector's model and leaves open the question a user actually has: is the call still seen when it
 * is three frames down, in a jar nobody on this project compiled? A pair whose body calls only a
 * library method answers that, and so does lane one, whose bodies call only the library too.
 *
 * <p>The claim lives here as data for the reason {@link DetectorCoverage} gives for its own: a
 * list in prose is true when written and quietly false a month later.
 * {@code EveryAgentFedDetectorIsReachedThroughALibraryTest} holds it to both directions.
 *
 * <p>Checked by exclusion on every run rather than assumed: the {@code agent-pairs-library-excluded}
 * lane runs the library rows with those libraries on the agent's exclude list, and every library
 * MUST_FIRE row must go silent there, so each of these findings came from the library's bytecode
 * ({@link CorpusGates#checkLibraryExclusionLane}, #544).
 */
final class LibraryReach {

    /** Agent-fed detectors no corpus library reaches, each with what stops it. */
    private static final Map<DetectorType, String> UNREACHED = new EnumMap<>(DetectorType.class);

    static {
        unreached(DetectorType.MISSED_SIGNAL,
                "a firing library row needs a library method that waits behind an if, and no "
                        + "corpus library ships that defect; Object.wait inside a library is "
                        + "woven by the same MONITOR_ENTRIES the jdk: pair goes through");
        unreached(DetectorType.LOCK_UPGRADE_DEADLOCK,
                "agent-fed since #1255 through the woven write acquire, which asks the lock for "
                        + "the caller's read hold; a firing library row needs a library method "
                        + "that tries for a ReentrantReadWriteLock's write lock while holding its "
                        + "read lock, and no corpus library ships that defect, so its pair locks "
                        + "in the test file");
        unreached(DetectorType.CONDITION_VARIABLES,
                "agent-fed since #1255 through the woven Condition.await, signal and loop back-edge; "
                        + "a firing library row needs a library method that awaits behind an if "
                        + "after a lost signal, and no corpus library ships that defect");
        unreached(DetectorType.SPURIOUS_WAKEUP_HAZARD,
                "agent-fed since #1255 through the woven Object.wait and the loop back-edge "
                        + "MISSED_SIGNAL's pair goes through; a firing library row needs a library "
                        + "method that waits behind an if, and no corpus library ships that defect");
        unreached(DetectorType.EXPLICIT_GC,
                "no corpus library calls System.gc, so its pair calls it from the test file");
        unreached(DetectorType.COMPLETABLE_FUTURE_OBTRUDE_ABUSE,
                "agent-fed through the woven obtrudeValue and obtrudeException; a firing library "
                        + "row needs a library that overwrites a published future, which their own "
                        + "javadoc reserves for error recovery, and no corpus library ships that "
                        + "defect, so its pair calls it from the test file");
        unreached(DetectorType.ABA_PROBLEM,
                "agent-fed since #817 through the woven AtomicReference calls; a firing library "
                        + "row needs a library that pushes a popped node back onto a lock-free "
                        + "stack, and no corpus library ships that defect, so its pair calls the "
                        + "JDK type from the test file");
        unreached(DetectorType.SYNCHRONIZED_NON_FINAL,
                "agent-fed since #793 through the woven monitor entry of synchronized "
                        + "(owner.field); a firing library row needs a library that reassigns a "
                        + "field it synchronizes on, and no corpus library ships that defect, so "
                        + "its pair synchronizes in the test file");
        unreached(DetectorType.CONCURRENT_MAP_CHECK_THEN_ACT,
                "agent-fed through the woven Map.get, containsKey, put and remove; a firing "
                        + "library row needs a documented-unsafe library method that checks a "
                        + "concurrent map and then acts on it, and no corpus library ships that "
                        + "defect, so its pair calls the JDK map from the test file");
        unreached(DetectorType.EXECUTOR_SHUTDOWN,
                "agent-fed through the woven Executors factories and submit; a firing library "
                        + "row needs a documented-unsafe library method that creates a pool "
                        + "through Executors and leaves it running, and no corpus library ships "
                        + "that defect, so its pair creates the pool in the test file");
        unreached(DetectorType.FUTURE_IGNORED,
                "agent-fed through the POP after a woven submit; a firing library row needs a "
                        + "library method that drops the future of a task that fails, and no "
                        + "corpus library ships that defect, so its pair submits from the test "
                        + "file");
        unreached(DetectorType.COMPLETABLE_FUTURE_EXCEPTIONS,
                "agent-fed through the POP after a woven supplyAsync or runAsync; a firing "
                        + "library row needs a library method that drops a failing async root, "
                        + "and no corpus library ships that defect");
        unreached(DetectorType.COMPLETABLE_FUTURE_BLOCKING_CALLBACK,
                "agent-fed through the woven stage wrapper; a firing library row needs a "
                        + "library callback that blocks on a pending future, and no corpus library "
                        + "ships that defect");
        unreached(DetectorType.CF_COMMON_POOL_BLOCKING,
                "agent-fed through the woven supplyAsync and the blocking calls inside it; a "
                        + "firing library row needs a library task that blocks on the common "
                        + "pool, and no corpus library ships that defect");
        unreached(DetectorType.INTERRUPT_SWALLOWING,
                "agent-fed through the handler weaver; a firing library row needs a "
                        + "documented-unsafe library method whose InterruptedException handler "
                        + "swallows the interrupt on a path a subject runs, and no corpus library "
                        + "ships that defect");
        unreached(DetectorType.INTERRUPT_MISHANDLING,
                "agent-fed through the same handler weaver, with the same reason");
        unreached(DetectorType.SYNCHRONIZED_COLLECTION_ITERATION,
                "agent-fed through the woven iterator(), stream() and map views; a firing library "
                        + "row needs a documented-unsafe library method that iterates a "
                        + "synchronized wrapper unguarded, and no corpus library ships that defect");
        unreached(DetectorType.SYSTEM_PROPERTY_MUTATION,
                "agent-fed through the woven System.setProperty and the JVM-default setters; a "
                        + "firing library row needs a library method that writes one from several "
                        + "threads unguarded, and no corpus library ships that defect");
        unreached(DetectorType.PROCESS_STREAM_STARVATION,
                "agent-fed through the woven Process.waitFor and pipe getters; a firing library "
                        + "row needs a library method that starts a child and waits before "
                        + "draining it, and no corpus library starts processes");
        unreached(DetectorType.BLOCKING_IO_UNDER_LOCK,
                "agent-fed since #2185 through the woven file, socket, HTTP, DNS and JDBC calls; a "
                        + "firing library row needs a library method that does blocking I/O under "
                        + "a lock it holds, and no corpus library reads a file or a socket there");
        unreached(DetectorType.ASYNC_CONTEXT_PROPAGATION_LOSS,
                "agent-fed since #2187 through the woven executor hand-off, MDC calls and "
                        + "InheritableThreadLocal reads; no corpus library hands a task to an executor "
                        + "and then reads, inside it, an MDC key or inheritable its submitter had");
        unreached(DetectorType.COROUTINE_CANCELLATION_SWALLOWING,
                "agent-fed since #2192 through the woven handlers of suspend functions and the woven "
                        + "coroutine step; no corpus library catches its own coroutine's cancellation in "
                        + "a suspend function and goes on");
        unreached(DetectorType.POOLED_OBJECT_USE_AFTER_RETURN,
                "agent-fed since #2183 through the woven commons-pool2 borrowObject and returnObject "
                        + "and the woven field stream; a firing library row needs a corpus library "
                        + "whose own code touches a pooled object after returning it, and none ships "
                        + "that defect");
        unreached(DetectorType.INTRINSIC_MONITOR_ON_SYNCHRONIZER,
                "agent-fed since #2231 through the woven monitor entry, Object.wait and notify, and the "
                        + "lock calls; a firing library row needs a library method that synchronizes on "
                        + "a JDK Lock or Condition, and no corpus library ships that defect");
        unreached(DetectorType.DISCARDED_TASK_FUTURE,
                "agent-fed since #2232 through the woven submit, supplyAsync and runAsync; a firing "
                        + "library row needs a library that submits to a full pool with a silent "
                        + "rejection policy and waits for the future, and no corpus library does");
        unreached(DetectorType.SHARED_SERVICE_LOADER,
                "agent-fed since #2235 through the woven ServiceLoader calls; a firing library row "
                        + "needs a library that iterates one loader from several threads, and the "
                        + "corpus libraries that cache one load their providers once, under a lock");
        unreached(DetectorType.UNREACHABLE_MAX_POOL_SIZE,
                "agent-fed since #2234 through the woven submit and execute; a firing library row "
                        + "needs a library whose pool has a maximum above its core size and an "
                        + "unbounded queue, and no corpus library builds one");
        unreached(DetectorType.BLOCKING_CLEANER_ACTION,
                "agent-fed since #2233 through the woven Cleaner.register; a firing library row "
                        + "needs a library whose Cleaner action sleeps or waits, and no corpus library "
                        + "has one");
        unreached(DetectorType.FILE_CHECK_THEN_ACT,
                "agent-fed since #2034 through the woven Files calls; a firing library row needs "
                        + "two threads of a library to race on one file path, and the two it was asked "
                        + "for (OpenNLP, Maven Resolver) are not in the corpus");
        unreached(DetectorType.CONCURRENT_MAP_BLOCKING_COMPUTE,
                "agent-fed since #2325 through the woven computeIfAbsent, compute, computeIfPresent and "
                        + "merge; a firing library row needs a library that waits inside such a "
                        + "function, and the caches in the corpus load outside the map");
        unreached(DetectorType.COMPLETABLE_FUTURE_COMPLETE_UNDER_LOCK,
                "agent-fed since #2327 through the woven complete, completeExceptionally, cancel and obtrude "
                        + "calls; a firing library row needs a library that completes a future with a "
                        + "lock held, and none in the corpus was seen to");
        unreached(DetectorType.UNMODIFIABLE_VIEW_BACKING_MUTATION,
                "agent-fed since #2323 through every woven call on a collection; a firing library row "
                        + "needs a library that hands out a view of a collection it goes on changing "
                        + "without a lock, and none in the corpus was seen to");
        unreached(DetectorType.THREAD_CONTEXT_CLASSLOADER_LEAK,
                "agent-fed since #2326 through each task a woven call hands to an executor; a firing "
                        + "library row needs a library that leaves the context class loader of a pool "
                        + "thread changed, and none in the corpus was seen to");
        unreached(DetectorType.CLEANER_SELF_REFERENCE_LEAK,
                "agent-fed since #2324 through every woven Cleaner.register; a firing library row "
                        + "needs a library whose cleaning action holds its own object, and none in the "
                        + "corpus was seen to");
        unreached(DetectorType.SHARED_SSL_ENGINE,
                "agent-fed since #2328 through every woven SSLEngine.wrap and unwrap; the libraries of "
                        + "the corpus are used without a TLS connection, so none of their engines is run");
        unreached(DetectorType.LOCK_SUPPORT_MISUSE,
                "agent-fed since #2331 through every woven LockSupport.park; a firing library row needs "
                        + "a library that parks with a lock held, and none in the corpus was seen to");
        unreached(DetectorType.ATOMIC_REFERENCE_VALUE_IDENTITY_CAS,
                "agent-fed since #2332 through every woven AtomicReference swap; a firing library row "
                        + "needs a library that swaps by value, and none in the corpus was seen to");
        unreached(DetectorType.NON_PARALLEL_CAPABLE_CLASSLOADER,
                "agent-fed since #2329 through every woven loadClass; a firing library row needs a "
                        + "library whose own class loader is not registered and is shared, and none in the corpus was seen to");
        unreached(DetectorType.SHUTDOWN_HOOK_MISUSE,
                "agent-fed since #2330 through every woven addShutdownHook; a firing library row "
                        + "needs a library that registers a hook for each object, and none in the corpus was seen to");
        unreached(DetectorType.CONCURRENT_CLOSE_RACE,
                "agent-fed since #2180 through the woven ZipFile operations and close(), and since #2200 "
                        + "a Deflater's or Inflater's; a firing "
                        + "library row needs a corpus library that shares a ZipFile across threads "
                        + "and closes it under a reader, and none ships that defect. The JDK pair "
                        + "is in the agent lane");
        unreached(DetectorType.VIRTUAL_THREAD_NATIVE_CARRIER_HOLD,
                "agent-fed since #2195 through woven JNI calls and FFM downcall handles; no corpus "
                        + "library makes a native call from its own code, and the JDK's are never woven");
        unreached(DetectorType.KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY,
                "agent-fed since #2194 through the woven emit, send and receive; no corpus library "
                        + "emits into a collector, or sends on a channel, from its own code under a test");
        unreached(DetectorType.UNSTRUCTURED_COROUTINE_LEAK,
                "agent-fed since #2193 through the woven launch and async; no corpus library launches "
                        + "a coroutine from its own code that outlives the test");
        unreached(DetectorType.DEADLINE_OUTLIVED_MUTATION,
                "agent-fed since #2186 through the woven orTimeout, completeOnTimeout and timed get; no "
                        + "corpus library bounds a task it submitted with a deadline and then lets the "
                        + "task write state it was handed after that deadline");
        unreached(DetectorType.ALIEN_CALL_UNDER_LOCK,
                "agent-fed since #2184 through the woven functional-interface dispatches; no corpus "
                        + "library calls a listener from another class under its own lock while that "
                        + "listener takes a lock or blocks");
        unreached(DetectorType.MAPPED_BYTE_BUFFER_LIFECYCLE_RACE,
                "agent-fed since #2191 through the woven map, view, accessor and cleaner calls; no "
                        + "corpus library maps a file and unmaps it while another thread reads it");
        unreached(DetectorType.NIO_ASYNC_CHANNEL_CONCURRENCY,
                "agent-fed since #2190 through the woven asynchronous channel calls; no corpus "
                        + "library submits on an AsynchronousSocketChannel or AsynchronousFileChannel");
        unreached(DetectorType.NIO_SELECTOR_CONCURRENCY,
                "agent-fed since #2189 through the woven Selector, register and interestOps calls; "
                        + "no corpus library runs a selector loop of its own");
        unreached(DetectorType.NIO_FILE_LOCK_CONCURRENCY,
                "agent-fed since #2188 through the woven FileChannel and AsynchronousFileChannel "
                        + "lock calls; no corpus library takes a file lock");
        unreached(DetectorType.JDBC_CONNECTION_SHARED,
                "agent-fed since #992 through calls on a JPA EntityManager or Hibernate Session, "
                        + "matched by name; no corpus library calls one, and the JDBC types it also "
                        + "covers are recording-fed, so its recording-lane pair stands");
        unreached(DetectorType.THREAD_LOCAL_LEAKS,
                "agent-fed since #995 through ThreadLocal calls inside the pooled tasks a woven "
                        + "submit hands over; a firing library row needs a library that leaves "
                        + "per-request state on a pool thread for the next task to read, and no "
                        + "corpus library ships that defect");
        unreached(DetectorType.MDC_CONTEXT_LEAK,
                "agent-fed since #995 through the MDC snapshots around the pooled tasks a woven "
                        + "submit hands over; no corpus library writes to the MDC");
        unreached(DetectorType.BLOCKING_ON_NON_BLOCKING_THREAD,
                "agent-fed since #991 through every woven blocking call; a firing library row "
                        + "needs a library method that blocks on its own event loop, and none of "
                        + "the corpus libraries does, so its pair blocks in the test body on a "
                        + "Netty thread class");
        unreached(DetectorType.THREAD_POOL,
                "agent-fed since #1055 through the rejection a woven submit or execute rethrows; a "
                        + "firing library row needs a library method that submits to a saturated "
                        + "pool and drops the RejectedExecutionException, and no corpus library "
                        + "ships that defect");
        unreached(DetectorType.COMPLETABLE_FUTURE_COMPLETION_LEAKS,
                "agent-fed since #1054 through every woven new CompletableFuture<>(); a firing "
                        + "library row needs a library method that builds a future by hand and "
                        + "leaves it pending on a path, and no corpus library ships that defect");
        unreached(DetectorType.ATOMIC_NON_ATOMIC_UPDATE,
                "agent-fed since #1157 through the woven AtomicInteger, AtomicLong and "
                        + "AtomicReference calls; a firing library row needs a documented-unsafe "
                        + "library method that reads then sets an atomic from several threads, and "
                        + "no corpus library ships that defect, so its pair calls the JDK types "
                        + "from the test file");
        unreached(DetectorType.EXECUTOR_DEADLOCK,
                "agent-fed since #1160 through the woven get and submit; a firing library row needs "
                        + "a library task that waits on its own full pool, and no corpus library "
                        + "ships that defect, so its pair submits from the test file");
        unreached(DetectorType.SHARED_DEFLATER,
                "agent-fed through the woven Deflater and Inflater calls; no corpus library "
                        + "shares a Deflater or Inflater across threads, so its recording-lane "
                        + "pair stands");
        unreached(DetectorType.SHARED_BYTE_BUFFER,
                "agent-fed through the woven relative ByteBuffer calls; no corpus library shares "
                        + "a ByteBuffer for relative access across threads, so its recording-lane "
                        + "pair stands");
        unreached(DetectorType.SHARED_CHECKSUM,
                "agent-fed through the woven Checksum calls; no corpus library shares a Checksum "
                        + "across threads, so its recording-lane pair stands");
        unreached(DetectorType.SHARED_SPLITTABLE_RANDOM,
                "agent-fed through the woven SplittableRandom calls; no corpus library shares a "
                        + "SplittableRandom across threads, so its recording-lane pair stands");
        unreached(DetectorType.SHARED_ITERATOR,
                "agent-fed through the woven StringTokenizer and BreakIterator calls (#1322); no "
                        + "corpus library shares either across threads, so its recording-lane "
                        + "pairs stand");
        unreached(DetectorType.KOTLIN_MUTEX_REENTRANCY,
                "agent-fed since #1007 through the woven kotlinx Mutex lock, tryLock and unlock; "
                        + "kotlinx's own classes are never woven, and no other corpus library "
                        + "calls a Mutex, so its pair locks one from the test body");
    }

    private static void unreached(DetectorType type, String reason) {
        UNREACHED.put(type, reason);
    }

    private LibraryReach() {
    }

    /** {@return the agent-fed detectors measured in both directions on library call sites} */
    static Set<DetectorType> reached() {
        Set<DetectorType> reached = EnumSet.noneOf(DetectorType.class);
        // Lane one: the body calls nothing but the library, and CorpusGates holds these to firing
        // on the documented-unsafe group while the documented-safe group stays clean.
        reached.addAll(CorpusGates.exercisedAgentDetectors());
        for (RecordingSubject loud : Corpus.subjectsFor(CorpusLane.AGENT_PAIRS)) {
            if (loud.expectation() != RecordingSubject.Expectation.MUST_FIRE
                    || !Corpus.wovenCallSiteIsInsideTheLibrary(loud)) {
                continue;
            }
            if (AgentRowPremise.twinOf(loud) != null) {
                reached.add(loud.detector());
            }
        }
        return reached;
    }

    /** {@return the agent-fed detectors no library reaches, with the reason for each} */
    static Map<DetectorType, String> unreached() {
        return Map.copyOf(UNREACHED);
    }

    /** {@return every detector the library classifies as fed by the agent} */
    static Set<DetectorType> agentFed() {
        Set<DetectorType> fed = EnumSet.noneOf(DetectorType.class);
        for (DetectorType type : DetectorType.values()) {
            if (DetectorFeeds.feedOf(type) == DetectorFeed.AGENT) {
                fed.add(type);
            }
        }
        return fed;
    }
}
