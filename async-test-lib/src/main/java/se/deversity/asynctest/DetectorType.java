package se.deversity.asynctest;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;

import se.deversity.vibetags.annotations.AIKeepInSync;
import se.deversity.vibetags.annotations.AILocked;

/**
 * Enumerates all available detectors for type-safe opt-outs.
 * Used with {@link AsyncTest#excludes()}.
 */
@AILocked(reason = "Adding or removing a constant requires synchronized changes in three places: (1) the AsyncTestConfig public flag and its derivation enabled.contains(TYPE), with the Builder setter that calls flag(TYPE, v), (2) the DetectorRegistry field and its factory row create(DetectorType.TYPE, X::new), and (3) the registry's ifIssue analysis call. Adding a value here in isolation compiles and detects nothing. The @AsyncTest attribute and the build() resolution line it once also needed are gone (#917, #920). The lock is on the constant set, not the file: editing javadoc on existing constants cannot break that invariant and needs no ceremony.")
@AIKeepInSync(
    mirrors = {
        "se.deversity.asynctest.AsyncTestConfig",
        "se.deversity.asynctest.DetectorRegistry"
    },
    reason = "A detector is only reachable from the public API when all of these agree. The enum "
           + "constant is the name users type in @AsyncTest(includes=..., excludes=...); the config "
           + "field derives from the enabled set; and the registry's factory row builds it. Adding the "
           + "constant alone compiles and silently detects nothing. The SPI bridge that mirrored every "
           + "constant a second time was deleted in 1.13.0 (#922).",
    enforcedBy = "se.deversity.asynctest.DetectorRegistryFactoryTableTest"
)
@API(status = Status.STABLE)
public enum DetectorType {
    // Phase 1
    /** Enhanced deadlock detector that analyzes thread dumps and identifies circular lock dependencies, thread states, and provides actionable diagnostics. */
    DEADLOCKS,
    /** Monitors field access patterns to detect visibility issues (stale memory). */
    VISIBILITY,
    /** Detects thread starvation and livelocks. */
    LIVELOCKS,

    // Phase 2: Core
    /** Detects False Sharing - when multiple threads access adjacent memory locations that fall within the same CPU cache line (typically 64 bytes). */
    FALSE_SHARING,
    /** Detects spurious wakeups and lost notifications in wait/notify patterns. */
    WAKEUP_ISSUES,
    /** Validates that objects are fully constructed before being shared across threads. */
    CONSTRUCTOR_SAFETY,
    /** Detects the ABA Problem in atomic operations. */
    ABA_PROBLEM,
    /** Detects lock ordering violations that can cause deadlocks. */
    LOCK_ORDER,
    /** Monitors synchronizer behavior (CyclicBarrier, Phaser, CountDownLatch, etc.) Problems detected: - Threads not advancing synchronously through barriers - Phaser . */
    SYNCHRONIZERS,
    /** Monitors thread pool / executor health and issues. */
    THREAD_POOL,
    /** Detects memory ordering violations and compiler reordering issues. */
    MEMORY_ORDERING,
    /** Monitors event flow in async pipelines and detects signal loss. */
    ASYNC_PIPELINE,
    /** Monitors ReadWriteLock fairness and detects writer starvation. */
    READ_WRITE_LOCK_FAIRNESS,

    // Phase 2: Monitors
    /** Detects semaphore misuse patterns in concurrent code. */
    SEMAPHORE,
    /** Detects exception handling issues in CompletableFuture chains. */
    COMPLETABLE_FUTURE_EXCEPTIONS,
    /** Detects CompletableFuture instances that are created but never completed. */
    COMPLETABLE_FUTURE_COMPLETION_LEAKS,
    /** Detects virtual thread pinning issues. */
    VIRTUAL_THREAD_PINNING,
    /** Detects thread pool deadlock scenarios. */
    THREAD_POOL_DEADLOCK,
    /** Detects concurrent modification issues in collections during iteration. */
    CONCURRENT_MODIFICATIONS,
    /** Detects lock leak patterns where locks are acquired but never released. */
    LOCK_LEAKS,
    /** Detects concurrent use of non-thread-safe Random instances. */
    SHARED_RANDOM,
    /** Detects BlockingQueue misuse patterns in concurrent code. */
    BLOCKING_QUEUE,
    /** Detects Condition variable misuse patterns in concurrent code. */
    CONDITION_VARIABLES,
    /** Detects concurrent use of non-thread-safe SimpleDateFormat instances. */
    SIMPLE_DATE_FORMAT,
    /** Detects unsafe operations in parallel streams. */
    PARALLEL_STREAMS,
    /** Detects resource leak patterns in concurrent code. */
    RESOURCE_LEAKS,

    // Phase 2: Additional Concurrency
    /** Detects CountDownLatch misuse patterns: - Latch timeout (await with timeout expiring) - Missing countDown (latch never reaches zero) - Extra countDown (more cou. */
    COUNTDOWN_LATCH,
    /** Detects an arrival or await on a CyclicBarrier that is broken at that moment; a recorded timeout or break is context, not a finding. */
    CYCLIC_BARRIER,
    /** Detects ReentrantLock misuse patterns: - Lock starvation (thread waiting excessively long) - Unfair lock acquisition (threads not acquiring in FIFO order) - Loc. */
    REENTRANT_LOCK,
    /** Detects volatile array element visibility issues. */
    VOLATILE_ARRAY,
    /** Detects broken double-checked locking patterns. */
    DOUBLE_CHECKED_LOCKING,
    /** Detects wait/notify patterns without timeout (potential deadlock). */
    WAIT_TIMEOUT,
    /** Detects high lock contention — monitors where many threads compete to acquire the same lock, causing threads to spend significant time in BLOCKED state. */
    LOCK_CONTENTION,
    /** Detects the anti-pattern of synchronizing on a non-final, reassignable object reference. */
    SYNCHRONIZED_NON_FINAL,
    /** Detects missed (lost) signals — situations where notify() or notifyAll() is called on a condition before any thread is waiting on it, causing the signal to be s. */
    MISSED_SIGNAL,
    /** Detects lazy-initialization races — situations where multiple threads simultaneously observe a field as null and each proceeds to initialize it, causing the ini. */
    LAZY_INIT_RACE,

    // Phase 2: Advanced Concurrency Utilities
    /** Detects Phaser misuse patterns: - Missing arrive() calls (phaser never advances) - Phaser timeout (awaitAdvance with timeout expiring) - Phaser termination (pha. */
    PHASER,
    /** Detects StampedLock misuse patterns: - Optimistic read without validation - Lock upgrade issues (optimistic → write) - Stamp not released in finally block - Wro. */
    STAMPED_LOCK,
    /** Detects an orphaned Exchanger rendezvous: an exchange a thread started and never left, typically the odd caller with no partner. */
    EXCHANGER,
    /** Detects ScheduledExecutorService misuse patterns: - Task scheduling without proper shutdown - Fixed delay vs fixed rate confusion - Long-running tasks blocking . */
    SCHEDULED_EXECUTOR,
    /** Detects ForkJoinPool misuse patterns: - Fork without join - RecursiveTask not returning result - Pool starvation (too few threads) - Exception in forked tasks. */
    FORK_JOIN_POOL,
    /** Detects ThreadFactory misuse patterns: - Missing uncaught exception handler - Non-daemon threads in thread pools - Missing thread naming convention - Thread pri. */
    THREAD_FACTORY,

    // Phase 3
    /** Detects potential race conditions by tracking cross-thread field accesses. */
    RACE_CONDITIONS,
    /** Monitors ThreadLocal lifecycle usage to detect leaks and poor cleanup. */
    THREAD_LOCAL_LEAKS,
    /** Detects spin loops that perform excessive work before yielding or blocking. */
    BUSY_WAITING,
    /** Tracks compound operations that should behave atomically. */
    ATOMICITY_VIOLATIONS,
    /** Tracks caught interrupts and whether they were restored or ignored. */
    INTERRUPT_MISHANDLING,

    // Phase 4: Infrastructure & Resource Management
    /** Detects thread leaks in concurrent code. */
    THREAD_LEAKS,
    /** Detects Thread.sleep() calls while holding a lock. */
    SLEEP_IN_LOCK,
    /** Detects unbounded queue usage in concurrent code. */
    UNBOUNDED_QUEUE,
    /** Detects thread starvation in thread pools. */
    THREAD_STARVATION,

    // Phase 5: Thread-Safety of Common Types
    /** Detects concurrent use of non-thread-safe java.util.Calendar instances. */
    CALENDAR,
    /** Detects non-thread-safe collections shared across multiple threads without synchronization. */
    SHARED_COLLECTIONS,
    /** Detects misuse of java.util.Timer in concurrent code. */
    TIMER,
    /** Detects CopyOnWriteArrayList and CopyOnWriteArraySet used in write-heavy concurrent scenarios where the copy-on-write overhead becomes a significant performance. */
    COPY_ON_WRITE_COLLECTIONS,
    /** Detects StringBuilder instances shared across multiple threads without synchronization. */
    STRING_BUILDER,

    // Phase 6: Virtual Thread Concurrency (Java 21+)
    /** Detects misuse of Java 21+ Structured Concurrency (StructuredTaskScope). */
    STRUCTURED_CONCURRENCY,
    /** Detects ThreadLocal context leaks in virtual threads. */
    VIRTUAL_THREAD_CONTEXT_LEAKS,
    /** Detects misuse of Java 21+ ScopedValue. */
    SCOPED_VALUE,
    /** Detects CPU-bound tasks running on virtual threads. */
    VIRTUAL_THREAD_CPU_BOUND,
    /** Detects potential carrier thread exhaustion caused by concurrent blocking of virtual threads. */
    VIRTUAL_THREAD_CARRIER_EXHAUSTION,

    // Phase 7: High-Level Concurrency Patterns
    /** Detects HTTP client concurrency issues, particularly with Java 11+ HttpClient. */
    HTTP_CLIENT,
    /** Detects I/O stream (InputStream, OutputStream, Reader, Writer) not being properly closed in concurrent code. */
    STREAM_CLOSING,
    /** Detects concurrent access to non-thread-safe cache implementations. */
    CACHE_CONCURRENCY,
    /** Detects improper CompletableFuture chain usage in concurrent code. */
    COMPLETABLEFUTURE_CHAIN,

    // Phase 8: Lifecycle & Structural Correctness
    /** Detects ExecutorService instances that are created and used but never properly shut down, or shut down without a subsequent awaitTermination() call. */
    EXECUTOR_SHUTDOWN,
    /** Detects mutable objects used as java.util.HashMap / java.util.HashSet keys that are mutated after insertion. */
    MUTABLE_MAP_KEY,
    /** Detects the nested monitor lockout anti-pattern: performing a blocking operation (e.g. */
    NESTED_MONITOR_LOCKOUT,
    /** Detects incorrect java.util.concurrent.locks.ReentrantReadWriteLock downgrade and upgrade patterns. */
    LOCK_DOWNGRADE,
    /** Detects misuse of InheritableThreadLocal in thread-pool environments. */
    INHERITABLE_THREAD_LOCAL,

    // Phase 9 (Repository & Environment State) held UNCOMMITTED_CHANGES until it was
    // removed after 1.7.2: a git-status environment check, not a concurrency property.

    // Phase 10: API Traps & Subtle Concurrency Bugs
    /** Detects ThreadLocal values that bleed from one task into the next task executing on the same pooled thread — cross-task state contamination. */
    THREAD_LOCAL_CONTAMINATION,
    /** Detects non-atomic compound updates on AtomicInteger, AtomicLong, AtomicReference, and similar: using get() then set() instead of compareAndSet(), silently losi. */
    ATOMIC_NON_ATOMIC_UPDATE,
    /** Detects iteration over Collections#synchronizedList, Collections#synchronizedMap, or Collections#synchronizedSet wrappers without holding the wrapper's intrinsi. */
    SYNCHRONIZED_COLLECTION_ITERATION,
    /** Detects java.util.Formatter, java.io.PrintWriter, and java.io.PrintStream instances shared across multiple threads without external synchronization. */
    SHARED_FORMATTER,
    /** Detects recursive calls to ConcurrentHashMap#computeIfAbsent (or compute / computeIfPresent / merge) on the same map and key from the same thread — a well-known. */
    CONCURRENT_MAP_COMPUTE_RECURSION,
    /** Detects synchronized blocks that lock on interned String literals or JVM-cached boxed primitives (Integer / Long in the range [-128, 127]). */
    SYNCHRONIZED_ON_LITERAL,
    /** Detects classes that use synchronized(this) (or synchronized instance methods) while this is publicly accessible — exposing the internal lock to external caller. */
    PUBLIC_LOCK_EXPOSURE,
    /** Detects blocking calls (Thread#sleep, Object#wait, Future.get(), blocking I/O) made from within a java.util.concurrent.ForkJoinTask body. */
    FORK_JOIN_TASK_BLOCKING,
    /** Detects incorrect usage of java.util.concurrent.locks.StampedLock optimistic reads: reading data after tryOptimisticRead() without calling validate(stamp), or c. */
    OPTIMISTIC_READ_VALIDATION,
    /** Detects blocking operations (Thread#sleep, Object#wait, blocking I/O, Future.get()) running inside CompletableFuture stages that were submitted to the common Fo. */
    CF_COMMON_POOL_BLOCKING,

    // Phase 11: Thread-Safety of Additional Types & Patterns
    /** Detects java.util.regex.Matcher instances shared across multiple threads. */
    SHARED_MATCHER,
    /** Detects java.text.DecimalFormat and java.text.NumberFormat instances shared across multiple threads without external synchronization. */
    SHARED_DECIMAL_FORMAT,
    /** Detects race conditions around java.lang.ref.WeakReference and java.lang.ref.SoftReference get() calls. */
    WEAK_REFERENCE_RACE,
    /** Detects lambda / Runnable / java.util.concurrent.Callable instances whose captured mutable state is mutated concurrently from multiple threads. */
    STATEFUL_LAMBDA,
    /** Detects java.security.MessageDigest instances shared across multiple threads. */
    SHARED_MESSAGE_DIGEST,

    // Phase 12: Operational & Hygiene Concurrency Issues
    /** Detects InterruptedException catches where the interrupt flag is silently swallowed. */
    INTERRUPT_SWALLOWING,
    /** Detects SLF4J MDC (Mapped Diagnostic Context) entries that are not cleared at task end, causing leakage to the next task run on the same pooled thread. */
    MDC_CONTEXT_LEAK,
    /** Detects concurrent mutations to JVM system properties via System#setProperty or System#clearProperty during an async test run. */
    SYSTEM_PROPERTY_MUTATION,
    /** Detects java.util.concurrent.Future instances returned from java.util.concurrent.ExecutorService#submit (or similar) that are never inspected. */
    FUTURE_IGNORED,
    /** Detects explicit garbage-collection invocations (System#gc() or Runtime#gc()) during a concurrent test run. */
    EXPLICIT_GC,
    /** Detects use of deprecated and unsafe Thread API methods: Thread.stop(), Thread.suspend(), Thread.resume(), Thread.destroy(), and Thread.countStackFrames(). */
    DEPRECATED_THREAD_API,
    /** Detects XML parser instances shared across multiple threads. */
    SHARED_XML_PARSER,
    /** Detects synchronized blocks that lock on cached boxed primitives or on JEP 390 value-based classes. */
    BOXED_PRIMITIVE_LOCK,
    /** Detects java.util.TimeZone instances whose mutable state is modified while being accessed from multiple threads. */
    SHARED_TIMEZONE,
    /** Detects threads that are started without a custom Thread.UncaughtExceptionHandler and that subsequently throw an uncaught exception. */
    UNCAUGHT_EXCEPTION_HANDLER,

    // Phase 13: Additional concurrency-bug categories (1.0.0+)
    /** Detects Thread instances created by user code without Thread#setDaemon(boolean) setDaemon(true) that remain alive at detector tear-down. */
    DAEMON_THREAD_HYGIENE,
    /** Detects attempted Object#notify() / Object#notifyAll() calls where the calling thread does not hold the target monitor. */
    NOTIFY_WITHOUT_MONITOR,
    /** Detects SecureRandom instances accessed from multiple threads. */
    SHARED_SECURE_RANDOM,
    /** Detects WeakHashMap or IdentityHashMap instances accessed from more than one thread. */
    WEAK_HASH_MAP_SHARED,
    /** Detects Connection, Statement, PreparedStatement, or ResultSet instances accessed from more than one thread. */
    JDBC_CONNECTION_SHARED,

    // Phase 14: Additional thread-unsafe primitives & publication hazards (1.7.0+)
    /** Detects stateful JCA cryptographic primitives — Cipher, Mac, and Signature — shared across multiple threads. */
    SHARED_STATEFUL_CRYPTO,
    /** Detects non-atomic check-then-act compound operations on a ConcurrentMap. */
    CONCURRENT_MAP_CHECK_THEN_ACT,
    /** Detects Deflater / Inflater instances shared across threads. */
    SHARED_DEFLATER,
    /** Detects this-escape: a constructor publishing a reference to the object being built before construction finishes. */
    THIS_ESCAPE,
    /** Detects misuse of ThreadLocalRandom: caching the reference returned by ThreadLocalRandom#current() and using it from a different thread. */
    THREAD_LOCAL_RANDOM_MISUSE,

    // Phase 15: Asynchronous flow & lock-usage hazards (1.8.0+)
    /** Detects CompletableFuture.obtrudeValue() or obtrudeException() calls which bypass normal completion pipelines and trigger race conditions or state inconsistency. */
    COMPLETABLE_FUTURE_OBTRUDE_ABUSE,
    /** Detects wait() or Condition.await() calls invoked outside of a while loop condition check, exposing the thread to spurious wakeups. */
    SPURIOUS_WAKEUP_HAZARD,
    /** Detects attempts to upgrade a ReentrantReadWriteLock from a read lock to a write lock on the same thread, which inevitably deadlocks. */
    LOCK_UPGRADE_DEADLOCK,
    /** Detects misuse of Lock.tryLock(), such as calling unlock() unconditionally when tryLock() returned false. */
    TRY_LOCK_MISUSE,
    /** Detects blocking calls (like get(), join(), sleep()) inside CompletableFuture callback pipelines, which can cause pool thread starvation or deadlocks. */
    COMPLETABLE_FUTURE_BLOCKING_CALLBACK,

    // Phase 16: JDK 25/26 preview-era concurrency detectors
    /** Detects misuse of Java 25+ StableValue (JEP 502 — Stable Values, Preview in JDK 25, continuing in JDK 26). */
    STABLE_VALUE_MISUSE,
    /** Detects misuse of the StructuredTaskScope API (JEP 505/525 — Structured Concurrency; fifth preview in JDK 25, sixth preview in JDK 26). */
    STRUCTURED_TASK_SCOPE_MISUSE,
    /** Detects unsafe use of Stream.gather(Gatherer) (JEP 485 — Stream Gatherers, finalized in JDK 24 and the standard intermediate-operation extension point in JDK 25. */
    GATHERER_CONCURRENCY_MISUSE,

    // Phase 17: Shared stateful JDK objects, I/O position races & contention advisories
    /** Detects java.nio.Buffer / java.nio.ByteBuffer instances shared across threads without coordination. */
    SHARED_BYTE_BUFFER,
    /** Detects CharsetEncoder / CharsetDecoder instances shared across threads. */
    SHARED_CHARSET_CODER,
    /** Detects Checksum implementations (e.g. */
    SHARED_CHECKSUM,
    /** Detects a FileChannel / SeekableByteChannel seek and the read or write relying on it, with another thread's implicit-position call able to land between them. */
    FILE_CHANNEL_POSITION_RACE,
    /** Detects a single Iterator, ListIterator, or Spliterator instance being driven from more than one thread. */
    SHARED_ITERATOR,
    /** Advisory detector for hot compare-and-swap loops on shared AtomicLong/AtomicInteger/AtomicReference instances that would perform better as LongAdder/LongAccumul. */
    HIGH_CONTENTION_ATOMIC,
    /** Detects serializer/mapper instances (Jackson ObjectMapper, a Gson built via GsonBuilder, or similar) that are reconfigured while another thread uses them in the same round. */
    SHARED_JSON_MAPPER_RECONFIG,

    // Phase 18: JDK 25/26 GA-era concurrency detectors (1.8.0+)
    /** Detects misuse of Java 26+ LazyConstant (Lazy Constants, second preview in JDK 26 — the renamed and radically simplified successor of the JDK 25 StableValue pre. */
    LAZY_CONSTANT_MISUSE,
    /** Detects reflective mutation of final fields (Field.setAccessible(true) + Field.set(...)), which JDK 26 warns about and future JDK releases will deny by default . */
    FINAL_FIELD_MUTATION,
    /** Detects javax.crypto.KDF (Key Derivation Function, JEP 510 — final in JDK 25) instances shared across threads. */
    SHARED_KDF,

    // Executor / future / latch detectors that shipped implemented and tested but unwired
    /** Detects CountDownLatch-style misuse such as missing or extra countdowns. */
    LATCH_MISUSE,
    /** Detects self-deadlock patterns in single-thread or bounded executors. */
    EXECUTOR_DEADLOCK,
    /** Detects blocking waits on sibling futures inside bounded executors. */
    FUTURE_BLOCKING,

    // Phase 19: reactive-streams (java.util.concurrent.Flow) detectors
    /** Detects reactive-streams contract violations on Flow subscribers: overlapping onNext delivery, signals after a terminal signal, and deliveries exceeding recorded demand. */
    FLOW_PUBLISHER_CONCURRENCY,

    // Phase 20: FFM, VarHandle, record and class-initialization hazards (1.8.0+)
    /** Detects memory segments from a confined Arena (FFM, JDK 22+) escaping to a non-owner thread, and access to segments whose arena has been closed. */
    CONFINED_ARENA_THREAD_ESCAPE,
    /** Detects unsynchronized concurrent access to overlapping byte ranges of a shared MemorySegment, and use of a segment after its arena closed. */
    SHARED_MEMORY_SEGMENT_RACE,
    /** Detects non-atomic get-then-set read-modify-write sequences through a VarHandle, and plain-mode access to a location several threads share. */
    VAR_HANDLE_NON_ATOMIC_UPDATE,
    /** Detects records shared across threads whose components hold mutable state, and record components observed to change contents while shared. */
    RECORD_MUTABLE_COMPONENT_LEAK,
    /** Detects deadlocks between class initializers, which ThreadMXBean.findDeadlockedThreads() cannot see because a class init lock is not a monitor. */
    STATIC_INIT_DEADLOCK,

    // Phase 21: Virtual-thread-era executor hazards & shared generators (1.8.0+)
    /** Detects virtual threads being pooled or reused across tasks — JEP 444's central anti-pattern: a virtual thread is per-task and must never be pooled. */
    VIRTUAL_THREAD_POOLING,
    /** Detects thread-per-task execution on platform threads — unbounded OS-thread creation where virtual threads (or a bounded pool) belong. */
    PLATFORM_THREAD_PER_TASK,
    /** Detects SplittableRandom and JEP 356 RandomGenerator instances shared across threads — not thread-safe; concurrent use silently corrupts the sequence. */
    SHARED_SPLITTABLE_RANDOM,

    // Phase 22: CompletableFuture publication and lambda capture hazards (1.9.5+)
    /** Detects threads racing to complete the same CompletableFuture, where the loser's value or exception is discarded unread. */
    COMPLETABLE_FUTURE_COMPLETION_RACE,
    /** Detects stage work that keeps running after the future in front of it was cancelled, and cancel(true) calls on a type that never interrupts. */
    COMPLETABLE_FUTURE_CANCELLATION_PROPAGATION,
    /** Detects allOf/anyOf results dropped or read without waiting, and anyOf failures that reach no handler. */
    COMPLETABLE_FUTURE_COMBINATOR_MISUSE,
    /** Detects proven lost updates to a lambda's captured state: two threads read the same value before writing back. */
    LAMBDA_LOST_UPDATE,

    // Phase 23: virtual-thread scale hazards (1.9.5+)
    /** Detects an unbounded virtual-thread fan-out queueing on a bounded resource - JEP 444's "limit the resource, not the threads". */
    VIRTUAL_THREAD_RESOURCE_SATURATION,
    /** Detects a monitor serialising a large virtual-thread fan-out - the throughput limit JEP 491 left behind when it removed pinning. */
    VIRTUAL_THREAD_MONITOR_SERIALIZATION,
    /** Detects a ThreadLocal that was a bounded cache under a pool and became a per-task allocator under virtual threads. */
    THREAD_LOCAL_CACHE_DEGRADATION,

    // Phase 24: JDK 26 structured concurrency and lazy constants (1.9.7+)
    /** Detects misuse of the JEP 525 StructuredTaskScope.Joiner contract - racy accumulation in onComplete, a partial read in onTimeout, a joiner reused across scopes. */
    SCOPE_JOINER_MISUSE,
    /** Detects misuse of the JEP 525 StructuredTaskScope Configuration lambda - a discarded configuration, a missing or impossible timeout, a thread factory shared by overlapping scopes. */
    SCOPE_CONFIGURATION_MISUSE,
    /** Detects a StructuredTaskScope result list or subtask read after its scope closed or off the owner thread - the escape JDK 26's List return types made easy. */
    SCOPE_RESULT_ESCAPE,
    /** Detects misuse of the JEP 526 lazy collections List.ofLazy and Map.ofLazy - circular element dependencies, a non-deterministic or null-producing mapping function. */
    LAZY_COLLECTION_MISUSE,
    /** Detects Process.waitFor() on a child whose stdout or stderr is a pipe no other thread drains - the child blocks once the pipe fills, and the wait never returns. */
    PROCESS_STREAM_STARVATION,
    /** Detects a blocking call (a sleep, a join or get of a pending future, a latch await, a take) on a thread that must not block: a Reactor non-blocking scheduler thread, a Netty or Vert.x event loop, or a Kotlin Dispatchers.Default worker. */
    BLOCKING_ON_NON_BLOCKING_THREAD,
    /** Detects a Kotlin coroutine Mutex locked again by the coroutine that holds it, directly or from a withContext, coroutineScope or withTimeout block it waits for - kotlinx Mutex is not reentrant, so the coroutine hangs. */
    KOTLIN_MUTEX_REENTRANCY,
    /** Detects a resource whose close() races its own operations or a second close() on another thread: a teardown run twice, an operation in flight during the close, or one started after it. */
    CONCURRENT_CLOSE_RACE,
    /** Detects a pooled object used after it went back to its pool, returned twice, or lent to two borrowers at once. */
    POOLED_OBJECT_USE_AFTER_RETURN,
    /** Detects an alien callback invoked under the caller's own lock that takes another lock, blocks, or calls back in. */
    ALIEN_CALL_UNDER_LOCK,
    /** Detects blocking network, database, DNS or disk I/O made while the calling thread holds a lock. */
    BLOCKING_IO_UNDER_LOCK,
    /** Detects a task that writes shared state after the deadline its caller waited on has passed. */
    DEADLINE_OUTLIVED_MUTATION,
    /** Detects context a task reads on its worker thread and finds missing or stale after an unstructured hand-off. */
    ASYNC_CONTEXT_PROPAGATION_LOSS,
    /** Detects FileLocks two threads take on overlapping ranges of one file with no JVM lock serializing them, and leaked file locks. */
    NIO_FILE_LOCK_CONCURRENCY,
    /** Detects a Selector's key set used off its event loop, channels registered off the loop with no wakeup, and selectors left open. */
    NIO_SELECTOR_CONCURRENCY,
    /** Detects overlapping reads or writes on an asynchronous socket channel, buffers used while an async operation owns them, and channel groups left running. */
    NIO_ASYNC_CHANNEL_CONCURRENCY,
    /** Detects a mapped buffer or a view of it used after its mapping was unmapped, and a file truncated below a live mapping. */
    MAPPED_BYTE_BUFFER_LIFECYCLE_RACE,
    /** A cancelled coroutine that catches its own CancellationException and goes on (#2164). */
    COROUTINE_CANCELLATION_SWALLOWING,
    /** A launched coroutine still active when the run ends (#2171). */
    UNSTRUCTURED_COROUTINE_LEAK,
    /** Overlapping emit on one kotlinx FlowCollector, or coroutines left in send or receive on an open Channel (#2172). */
    KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY,
    /** Virtual threads holding their carrier inside blocking native calls (#2168). */
    VIRTUAL_THREAD_NATIVE_CARRIER_HOLD,
    /** synchronized, wait or notify on a JDK Lock, Condition or other synchronizer instead of its own API (#2231). */
    INTRINSIC_MONITOR_ON_SYNCHRONIZER,
    /** a future whose task a full ThreadPoolExecutor dropped in silence, so nothing ever completes it (#2232). */
    DISCARDED_TASK_FUTURE,
    /** one ServiceLoader iterated or reloaded by several threads (#2235). */
    SHARED_SERVICE_LOADER,
    /** a ThreadPoolExecutor whose unbounded queue keeps it at its core size while tasks wait (#2234). */
    UNREACHABLE_MAX_POOL_SIZE,
    /** a Cleaner action that blocks the one thread its Cleaner runs every action on (#2233). */
    BLOCKING_CLEANER_ACTION,
    /** a file written on the strength of a check or a read another thread had made stale by writing it (#2034). */
    FILE_CHECK_THEN_ACT,
    /** a blocking call inside the function of ConcurrentHashMap.compute, computeIfAbsent, computeIfPresent or merge (#2325). */
    CONCURRENT_MAP_BLOCKING_COMPUTE,
    /** a CompletableFuture completed under a lock, whose dependents then ran with it held (#2327). */
    COMPLETABLE_FUTURE_COMPLETE_UNDER_LOCK,
    /** a live view of a collection used by one thread while another changes the collection behind it (#2323). */
    UNMODIFIABLE_VIEW_BACKING_MUTATION,
    /** a task that leaves the context class loader of a reused thread changed (#2326). */
    THREAD_CONTEXT_CLASSLOADER_LEAK,
    /** a Cleaner action that holds the object it was registered for, and so never runs (#2324). */
    CLEANER_SELF_REFERENCE_LEAK,
    /** an SSLEngine that two threads wrap with, or unwrap with, at the same time (#2328). */
    SHARED_SSL_ENGINE,
    /** a LockSupport.park with a lock held, or in a loop that spins on an interrupt nobody clears (#2331). */
    LOCK_SUPPORT_MISUSE,
    /** a compare-and-set of an AtomicReference that failed on an equal value which is another object (#2332). */
    ATOMIC_REFERENCE_VALUE_IDENTITY_CAS,
    /** a class loader that threads share and that never registered as parallel capable (#2329). */
    NON_PARALLEL_CAPABLE_CLASSLOADER,
    /** shutdown hooks that one place keeps registering and nobody removes (#2330). */
    SHUTDOWN_HOOK_MISUSE
}
