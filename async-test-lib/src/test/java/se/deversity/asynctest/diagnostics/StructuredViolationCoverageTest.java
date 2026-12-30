package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.random.RandomGeneratorFactory;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

import javax.crypto.Cipher;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A report with issues carries at least one structured {@link se.deversity.asynctest.report.Violation}.
 *
 * <p><strong>Why this exists.</strong> The {@code failOn} gate reads a finding's severity from the
 * report's public {@code structuredViolations} list first ({@link DetectorDefaultSeverity#structuredIn})
 * and falls back to guessing it from the text only when that list is empty. The preference is only
 * as good as the list: a detector whose report fills it on one path and not on another is judged by
 * its own chosen severity on the first and by a text match on the second, and a report type with no
 * list at all is always judged by text. Nothing checked either. {@code DetectorSeverityMarkerTest}
 * asks whether a detector <em>can</em> state a severity; this asks whether its reports actually do
 * when they fire (#774).
 *
 * <p>Two halves:
 * <ul>
 *   <li><strong>Coverage, over every detector.</strong> A report type either keeps the list or is
 *       named in {@link #TEXT_ONLY}. The list is a ratchet: it fails on a detector that is missing
 *       and not listed, and on a listed detector that has since gained the list, so it can only
 *       shrink.</li>
 *   <li><strong>Paths, driven.</strong> Every detector outside {@link #TEXT_ONLY} has at least one
 *       entry in {@link #PATHS}, and every entry drives that detector until its report has issues
 *       and then requires the structured list to be non-empty. A driver that fails to make its
 *       report fire fails the test rather than passing vacuously.</li>
 * </ul>
 *
 * <p>One entry per detector is a floor, not the coverage. A driver per finding site could not find a
 * site added later, so every detector outside {@link #TEXT_ONLY} returns its report through
 * {@code DetectorFailurePolicy.checkedReport} (pinned here), which under strict mode fails any report
 * with issues and an empty list. Every test that obtains a report is then a driver: the detector's
 * own unit tests that call {@code analyze()}, and the tests that fire it through the registry, where
 * {@code DetectorRegistry.ifIssue} checks again (#802, #829). Entries for a second or third site
 * were retired in #829 where the detector's own tests were measured producing the same finding.
 *
 * <p>The three detectors that gained structured findings in #774 are also held to the severity
 * their text alone resolved to ({@link #TEXT_AGREES}), so the change could not move what an
 * existing {@code failOn} gate fails on.
 */
@DisplayName("Structured violations: a report with issues carries at least one")
class StructuredViolationCoverageTest {

    /**
     * Detectors whose reports still carry their findings as text only.
     *
     * <p>A debt register, pinned in #774 at the measured gap: every built-in detector with no
     * {@code structuredViolations} field on its report. For these the {@code failOn} gate reads
     * severity from a marker in the text or from {@code DetectorDefaultSeverity}, which is correct
     * today but is a guess about the whole report rather than a statement about each finding. To
     * clear an entry, add the list to the report, fill it wherever the text gains a line, at the
     * severity the text already resolves to, add a driver to {@link #PATHS}, and delete the entry
     * here (and the detector's {@code DetectorDefaultSeverity} entry, which
     * {@code DetectorSeverityMarkerTest} will then call redundant).
     *
     * <p>Empty since #801 cleared its last eight entries. It stays as the ratchet: a new detector
     * whose report keeps findings only as text fails here until it is structured or argued in.
     */
    private static final Set<String> TEXT_ONLY = Set.of();

    /**
     * Detectors whose structured severity must equal what their text alone resolves to.
     *
     * <p>These gained structured findings in #774. Their severity was already settled by the text
     * (a marker for the deadlock and race reports, the {@code HIGH} default for atomicity), so the
     * structured list restates it rather than changing it: a {@code failOn} gate that passed or
     * failed on one of them before still does.
     */
    private static final Set<String> TEXT_AGREES = Set.of(
            "DeadlockDetector", "RaceConditionDetector", "AtomicityValidator");

    /** Where the detectors' sources are, relative to the module the suite runs in. */
    private static final java.nio.file.Path DIAGNOSTICS =
            java.nio.file.Path.of("src/main/java/se/deversity/asynctest/diagnostics");

    /** The call a structured detector's report-building method returns through. */
    private static final String CHECKED_RETURN = "DetectorFailurePolicy.checkedReport(this, ";

    /** One way to make a detector report: its name, what the path is, and how to drive it. */
    private record Path(String detector, String path, Drive drive) {
        @Override
        public String toString() {
            return detector + " [" + path + "]";
        }
    }

    /** Drives a detector and returns its report. */
    @FunctionalInterface
    private interface Drive {
        Object report() throws Exception;
    }

    private static final List<Path> PATHS = List.of(
            // ---- fixed in #774 ----
            new Path("DeadlockDetector", "platform threads deadlocked (JMX)",
                    () -> new DeadlockDetector.DeadlockReport(true)),
            new Path("DeadlockDetector", "virtual-thread cycle from the thread dump",
                    () -> new DeadlockDetector.DeadlockReport(false, List.of(
                            "vt-a -> vt-b, each waiting for a monitor the next one holds (java.lang.Object@1, java.lang.Object@2)"))),
            new Path("RaceConditionDetector", "two writers: hotspot and access sequence", () -> {
                RaceConditionDetector d = new RaceConditionDetector();
                Counter shared = new Counter();
                Runnable increment = () -> {
                    d.recordFieldRead(shared, "value");
                    shared.value++;
                    d.recordFieldWrite(shared, "value");
                };
                onTwoThreads(increment, increment);
                return d.analyze();
            }),
            new Path("RaceConditionDetector", "one writer, one reader: access sequence only", () -> {
                RaceConditionDetector d = new RaceConditionDetector();
                Counter shared = new Counter();
                onTwoThreads(() -> d.recordFieldWrite(shared, "value"),
                        () -> d.recordFieldRead(shared, "value"));
                return d.analyze();
            }),
            new Path("AtomicityValidator", "check-then-act", () -> {
                AtomicityValidator v = new AtomicityValidator();
                v.detectCheckThenActViolation("balance", 1, 2, true);
                return v.analyze();
            }),
            new Path("AtomicityValidator", "compound operation read then wrote a different value", () -> {
                AtomicityValidator v = new AtomicityValidator();
                v.recordCompoundOperationStart("transfer");
                v.recordFieldAccess("balance", 1, false);
                v.recordFieldAccess("balance", 2, true);
                v.recordCompoundOperationEnd("transfer");
                return v.analyze();
            }),
            new Path("AtomicityValidator", "mixed read/write across threads", () -> {
                AtomicityValidator v = new AtomicityValidator();
                Counter shared = new Counter();
                Runnable readModifyWrite = () -> {
                    v.recordFieldAccess("balance", shared.value, false);
                    shared.value++;
                    v.recordFieldAccess("balance", shared.value, true);
                };
                onTwoThreads(readModifyWrite, readModifyWrite);
                return v.analyze();
            }),
            new Path("AtomicityValidator", "writes only across threads: TOCTOU window only", () -> {
                AtomicityValidator v = new AtomicityValidator();
                onTwoThreads(() -> v.recordFieldAccess("balance", 1, true),
                        () -> v.recordFieldAccess("balance", 2, true));
                return v.analyze();
            }),

            // ---- already structured before #774 ----
            new Path("CompletableFutureBlockingCallbackDetector", "blocking call inside a callback", () -> {
                var d = new CompletableFutureBlockingCallbackDetector();
                d.recordEnterCallback("thenApply", Thread.currentThread());
                d.recordBlockingCall(Thread.currentThread(), "CompletableFuture.get");
                d.recordExitCallback(Thread.currentThread());
                return d.analyze();
            }),
            new Path("CompletableFutureCancellationPropagationDetector", "work ran on after the cancel", () -> {
                var d = new CompletableFutureCancellationPropagationDetector();
                d.recordWorkStarted("report", "fetch", Thread.currentThread());
                d.cancel(new CompletableFuture<String>(), "report", "view", false);
                d.recordWorkCompleted("report", "fetch", Thread.currentThread());
                return d.analyze();
            }),
            new Path("CompletableFutureCombinatorMisuseDetector", "combinator never awaited", () -> {
                var d = new CompletableFutureCombinatorMisuseDetector();
                var all = new CompletableFuture<Void>();
                d.recordCombinator(all, "writes", "allOf", 3, Thread.currentThread());
                d.recordConstituentCompleted(all, "a", false, Thread.currentThread());
                return d.analyze();
            }),
            new Path("CompletableFutureCompletionRaceDetector", "losing completion attempt", () -> {
                var d = new CompletableFutureCompletionRaceDetector();
                var f = new CompletableFuture<String>();
                d.complete(f, "bridge", "first");
                d.complete(f, "bridge", "second");
                return d.analyze();
            }),
            new Path("CompletableFutureObtrudeDetector", "obtrude", () -> {
                var d = new CompletableFutureObtrudeDetector();
                d.recordObtrude(new CompletableFuture<String>(), "my-future", Thread.currentThread());
                return d.analyze();
            }),
            new Path("ConfinedArenaThreadEscapeDetector", "access after close", () -> {
                var d = new ConfinedArenaThreadEscapeDetector();
                Object arena = new Object();
                Object segment = new Object();
                Thread owner = new Thread(() -> { }, "arena-owner");
                d.recordArena(arena, "parseBuffer", owner);
                d.recordAllocation(segment, arena, "parseBuffer", 64);
                d.recordClose(arena, owner);
                d.recordAccess(segment, "parseBuffer", owner, false);
                return d.analyze();
            }),
            new Path("DaemonThreadHygieneDetector", "non-daemon thread still alive", () -> {
                var d = new DaemonThreadHygieneDetector();
                CountDownLatch release = new CountDownLatch(1);
                Thread t = new Thread(() -> awaitQuietly(release), "leak-thread");
                d.recordThread(t, "leak-thread");
                t.start();
                try {
                    return d.analyze();
                } finally {
                    release.countDown();
                    t.join();
                }
            }),
            new Path("FileChannelPositionRaceDetector", "another thread's call inside a seek-then-read", () -> {
                var d = new FileChannelPositionRaceDetector();
                Object channel = new Object();
                onTwoThreads(() -> {
                            d.recordImplicitPositionAccess(channel, "position");
                            d.recordImplicitPositionAccess(channel, "read");
                        },
                        () -> d.recordImplicitPositionAccess(channel, "write"));
                return d.analyze();
            }),
            new Path("FlowPublisherConcurrencyDetector", "onNext after onComplete", () -> {
                var d = new FlowPublisherConcurrencyDetector();
                Object subscriber = new Object();
                d.recordComplete(subscriber, Thread.currentThread());
                d.recordNextStart(subscriber, Thread.currentThread());
                d.recordNextEnd(subscriber);
                return d.analyze();
            }),
            new Path("HighContentionAtomicDetector", "failed CAS ratio above threshold", () -> {
                var d = new HighContentionAtomicDetector(20L);
                var counter = new AtomicLong();
                for (int i = 0; i < 15; i++) {
                    d.recordCasAttempt(counter, false);
                }
                inAnotherThread(() -> {
                    for (int i = 0; i < 10; i++) {
                        d.recordCasAttempt(counter, false);
                    }
                });
                return d.analyze();
            }),
            new Path("JdbcConnectionSharedDetector", "connection shared across threads", () -> {
                var d = new JdbcConnectionSharedDetector();
                Connection c = proxy(Connection.class);
                onTwoThreads(() -> d.recordAccess(c, "tx-conn", Thread.currentThread()),
                        () -> d.recordAccess(c, "tx-conn", Thread.currentThread()));
                return d.analyze();
            }),
            new Path("LambdaLostUpdateDetector", "two threads read the same pre-value", () -> {
                var d = new LambdaLostUpdateDetector();
                Runnable task = () -> { };
                d.recordReadModifyWrite(task, "counter", 0, 1, Thread.currentThread());
                d.recordReadModifyWrite(task, "counter", 1, 2, Thread.currentThread());
                inAnotherThread(() -> d.recordReadModifyWrite(task, "counter", 1, 2, Thread.currentThread()));
                d.recordReadModifyWrite(task, "counter", 2, 3, Thread.currentThread());
                return d.analyze();
            }),
            new Path("LazyCollectionMisuseDetector", "element computed twice in one round", () -> {
                var d = new LazyCollectionMisuseDetector();
                d.markInvocationStart();
                Thread a = new Thread(() -> { }, "a");
                Thread b = new Thread(() -> { }, "b");
                d.recordComputeStart("BOARDS", 0, a);
                d.recordComputeStart("BOARDS", 0, b);
                d.recordComputeEnd("BOARDS", 0, a, "x");
                d.recordComputeEnd("BOARDS", 0, b, "x");
                return d.analyze();
            }),
            new Path("ProcessStreamStarvationDetector", "waited for a child whose pipes nobody took", () -> {
                var d = new ProcessStreamStarvationDetector();
                Process child = new Process() {
                    @Override public java.io.OutputStream getOutputStream() { return java.io.OutputStream.nullOutputStream(); }
                    @Override public java.io.InputStream getInputStream() { return java.io.InputStream.nullInputStream(); }
                    @Override public java.io.InputStream getErrorStream() { return java.io.InputStream.nullInputStream(); }
                    @Override public int waitFor() { return 0; }
                    @Override public int exitValue() { return 0; }
                    @Override public void destroy() { }
                };
                d.recordWaitFor(child, Thread.currentThread());
                return d.analyze();
            }),
            new Path("BlockingOnNonBlockingThreadDetector", "slept on a Reactor non-blocking thread", () -> {
                var d = new BlockingOnNonBlockingThreadDetector();
                d.recordBlockingCall("Thread.sleep",
                        new BlockingOnNonBlockingThreadDetectorTest.ReactorThread(() -> { }));
                return d.analyze();
            }),
            new Path("KotlinMutexReentrancyDetector", "Mutex locked again by its holder's scope", () -> {
                var d = new KotlinMutexReentrancyDetector();
                Object mutex = new Object();
                Object holder = new Object();
                d.recordAcquired(mutex, holder);
                d.recordReentry(mutex, List.of("DispatchedCoroutine", "BlockingCoroutine"),
                        d.holderAmong(mutex, List.of(new Object(), holder)), Thread.currentThread());
                return d.analyze();
            }),
            new Path("ConcurrentCloseRaceDetector", "a teardown started while another thread's was running", () -> {
                var d = new ConcurrentCloseRaceDetector();
                Object resource = new Object();
                Thread first = new Thread(() -> d.recordCloseStart(resource), "closer-1");
                first.start();
                try {
                    first.join();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                d.recordCloseStart(resource);
                return d.analyze();
            }),
            new Path("PooledObjectUseAfterReturnDetector", "an object borrowed while still lent", () -> {
                var d = new PooledObjectUseAfterReturnDetector();
                Object pooled = new Object();
                d.recordBorrowed(null, pooled);
                d.recordBorrowed(null, pooled);
                return d.analyze();
            }),
            new Path("AlienCallUnderLockDetector", "a listener that blocks under its notifier's monitor", () -> {
                var d = new AlienCallUnderLockDetector();
                Object owner = new Object();
                synchronized (owner) {
                    d.enterCallback(owner, "listener");
                    d.recordBlocking("Future.get");
                    d.exitCallback();
                }
                return d.analyze();
            }),
            new Path("BlockingIoUnderLockDetector", "a blocking read inside a held monitor", () -> {
                var d = new BlockingIoUnderLockDetector();
                Object cache = new Object();
                synchronized (cache) {
                    d.recordBlockingIo(cache, new Object(), "read");
                }
                return d.analyze();
            }),
            new Path("DeadlineOutlivedMutationDetector", "a write recorded after the attempt's deadline", () -> {
                var d = new DeadlineOutlivedMutationDetector();
                Object attempt = new Object();
                d.recordDeadlineExpired(attempt);
                d.recordMutation(attempt, "ledger");
                return d.analyze();
            }),
            new Path("AsyncContextPropagationLossDetector", "a task that finds its submitter's tenant missing", () -> {
                var d = new AsyncContextPropagationLossDetector();
                Object task = new Object();
                d.recordHandOff(task, "tenantId", "acme");
                d.recordRead(task, "tenantId", null);
                return d.analyze();
            }),
            new Path("IntrinsicMonitorOnSynchronizerDetector", "synchronized on a ReentrantLock", () -> {
                var d = new IntrinsicMonitorOnSynchronizerDetector();
                d.recordObservedMonitorEnter(new java.util.concurrent.locks.ReentrantLock());
                return d.analyze();
            }),
            new Path("DiscardedTaskFutureDetector", "a full pool with DiscardPolicy", () -> {
                var d = new DiscardedTaskFutureDetector();
                var gate = new java.util.concurrent.CountDownLatch(1);
                var pool = new java.util.concurrent.ThreadPoolExecutor(1, 1, 1,
                        java.util.concurrent.TimeUnit.SECONDS, new java.util.concurrent.SynchronousQueue<>(),
                        new java.util.concurrent.ThreadPoolExecutor.DiscardPolicy());
                try {
                    pool.execute(() -> {
                        try {
                            gate.await();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    });
                    d.recordSubmitted(pool, pool.submit(() -> "dropped"), "loader");
                    gate.countDown();
                    return d.analyze();
                } finally {
                    pool.shutdownNow();
                }
            }),
            new Path("SharedServiceLoaderDetector", "one loader, two threads", () -> {
                var d = new SharedServiceLoaderDetector();
                var loader = java.util.ServiceLoader.load(java.nio.file.spi.FileSystemProvider.class);
                d.recordAccess(loader, "providers", "iterator");
                Thread other = new Thread(() -> d.recordAccess(loader, "providers", "iterator"));
                other.start();
                try {
                    other.join();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return d.analyze();
            }),
            new Path("BlockingCleanerActionDetector", "an action that blocks its Cleaner's thread", () -> {
                var d = new BlockingCleanerActionDetector();
                var ran = new java.util.concurrent.CountDownLatch(1);
                java.lang.ref.Cleaner.create().register(new Object(), () -> {
                    d.recordBlockingCall("Thread.sleep");
                    ran.countDown();
                });
                try {
                    for (int i = 0; i < 500 && ran.getCount() > 0; i++) {
                        System.gc();
                        ran.await(20, java.util.concurrent.TimeUnit.MILLISECONDS);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return d.analyze();
            }),
            new Path("FileCheckThenActDetector", "a write after another thread's", () -> {
                var d = new FileCheckThenActDetector();
                var model = java.nio.file.Path.of("model.bin");
                d.recordCheckedAbsent(model);
                Thread other = new Thread(() -> d.recordWrite(model));
                other.start();
                try {
                    other.join();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                d.recordWrite(model);
                return d.analyze();
            }),
            new Path("ConcurrentMapBlockingComputeDetector", "a remote call inside a map's function", () -> {
                var d = new ConcurrentMapBlockingComputeDetector();
                var map = new java.util.concurrent.ConcurrentHashMap<String, Integer>();
                Thread other = new Thread(() -> d.recordCompute(map));
                other.start();
                try {
                    other.join();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                map.computeIfAbsent("key", key -> {
                    d.recordBlockingCall(map, "HttpClient.send");
                    return 1;
                });
                return d.analyze();
            }),
            new Path("CompletableFutureCompleteUnderLockDetector", "a dependent that blocks", () -> {
                var d = new CompletableFutureCompleteUnderLockDetector();
                var lock = new Object();
                synchronized (lock) {
                    d.enterComplete(lock);
                    d.enterDependent("mail");
                    d.recordBlocking("HttpClient.send");
                    d.exitDependent();
                    d.exitComplete();
                }
                return d.analyze();
            }),
            new Path("UnmodifiableViewBackingMutationDetector", "a view read while its list changes", () -> {
                var d = new UnmodifiableViewBackingMutationDetector();
                var items = new ArrayList<String>();
                d.recordBackingWrite(items);
                Thread other = new Thread(() -> d.recordViewRead(items.subList(0, 0), items));
                other.start();
                try {
                    other.join();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return d.analyze();
            }),
            new Path("ThreadContextClassLoaderLeakDetector", "a class loader left by a task", () -> {
                var d = new ThreadContextClassLoaderLeakDetector();
                ClassLoader before = Thread.currentThread().getContextClassLoader();
                d.recordTaskStart();
                Thread.currentThread().setContextClassLoader(null);
                d.recordTaskEnd();
                Thread.currentThread().setContextClassLoader(before);
                return d.analyze();
            }),
            new Path("CleanerSelfReferenceLeakDetector", "an action that holds its object", () -> {
                var d = new CleanerSelfReferenceLeakDetector();
                StringBuilder handle = new StringBuilder("open");
                d.recordRegistration(handle, () -> handle.setLength(0));
                return d.analyze();
            }),
            new Path("SharedSslEngineDetector", "two threads that wrap with one engine", () -> {
                var d = new SharedSslEngineDetector();
                var engine = tlsEngine();
                d.recordWrap(engine, "tls", Thread.currentThread());
                Thread other = new Thread(() -> d.recordWrap(engine, "tls", Thread.currentThread()));
                other.start();
                try {
                    other.join();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                return d.analyze();
            }),
            new Path("LockSupportMisuseDetector", "a park inside a monitor", () -> {
                var d = new LockSupportMisuseDetector();
                Object monitor = new Object();
                synchronized (monitor) {
                    d.recordPark(monitor);
                    d.recordParkReturned();
                }
                return d.analyze();
            }),
            new Path("AtomicReferenceValueIdentityCasDetector", "a swap that expects an equal number", () -> {
                var d = new AtomicReferenceValueIdentityCasDetector();
                d.recordRefused("AtomicReference", Long.valueOf(1000), Long.valueOf(1000));
                return d.analyze();
            }),
            new Path("NonParallelCapableClassLoaderDetector", "one that two threads load with", () -> {
                var d = new NonParallelCapableClassLoaderDetector();
                ClassLoader loader = new ClassLoader(null) { };
                for (int i = 0; i < 2; i++) {
                    Thread thread = new Thread(() -> {
                        d.enterLoad(loader);
                        d.exitLoad();
                    });
                    thread.start();
                    try {
                        thread.join();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return d.analyze();
            }),
            new Path("ShutdownHookMisuseDetector", "a hook in each of two rounds", () -> {
                var d = new ShutdownHookMisuseDetector();
                for (int i = 0; i < 2; i++) {
                    d.markInvocationStart();
                    d.recordRegistered(new Thread(() -> { }));
                }
                return d.analyze();
            }),
            new Path("UnreachableMaxPoolSizeDetector", "a backlog on an unbounded queue", () -> {
                var d = new UnreachableMaxPoolSizeDetector();
                var gate = new java.util.concurrent.CountDownLatch(1);
                var running = new java.util.concurrent.CountDownLatch(1);
                var pool = new java.util.concurrent.ThreadPoolExecutor(1, 4, 1,
                        java.util.concurrent.TimeUnit.SECONDS, new java.util.concurrent.LinkedBlockingQueue<>());
                try {
                    pool.execute(() -> {
                        running.countDown();
                        try {
                            gate.await();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    });
                    running.await();
                    pool.execute(() -> { });
                    d.recordTaskSubmitted(pool, "orders");
                    return d.analyze();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return d.analyze();
                } finally {
                    gate.countDown();
                    pool.shutdownNow();
                }
            }),
            new Path("VirtualThreadNativeCarrierHoldDetector", "a virtual thread held in a native call 12 ms", () -> {
                var d = new VirtualThreadNativeCarrierHoldDetector();
                Thread vt = Thread.ofVirtual().start(() -> {
                    d.recordNativeEnter("fsync");
                    try {
                        Thread.sleep(12);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        d.recordNativeExit("fsync");
                    }
                });
                try {
                    vt.join();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return d.analyze();
            }),
            new Path("KotlinFlowAndChannelConcurrencyDetector", "two emitters inside emit on one collector", () -> {
                var d = new KotlinFlowAndChannelConcurrencyDetector();
                Object collector = new Object();
                d.recordEmitStart(collector, "a");
                d.recordEmitStart(collector, "b");
                return d.analyze();
            }),
            new Path("UnstructuredCoroutineLeakDetector", "a launched job still active when the run ends", () -> {
                var d = new UnstructuredCoroutineLeakDetector();
                d.recordLaunched(new ActiveJob(), "GlobalScope.launch");
                return d.analyze();
            }),
            new Path("CoroutineCancellationSwallowingDetector", "a cancelled job that caught its cancellation and went on", () -> {
                var d = new CoroutineCancellationSwallowingDetector();
                java.util.concurrent.CompletableFuture<Void> job = new java.util.concurrent.CompletableFuture<>();
                job.cancel(false);
                d.recordCaught(job, new java.util.concurrent.CancellationException());
                d.recordContinued(job, "poll");
                return d.analyze();
            }),
            new Path("MappedByteBufferLifecycleRaceDetector", "a mapping used after its unmap", () -> {
                var d = new MappedByteBufferLifecycleRaceDetector();
                java.nio.ByteBuffer mapping = java.nio.ByteBuffer.allocateDirect(64);
                d.recordMapped(java.nio.file.Path.of("segment.log"), mapping, 0);
                d.recordUnmap(mapping);
                d.recordAccess(mapping);
                return d.analyze();
            }),
            new Path("NioAsyncChannelConcurrencyDetector", "a second write while one is pending", () -> {
                var d = new NioAsyncChannelConcurrencyDetector();
                Object channel = new Object();
                d.recordWrite(channel, java.nio.ByteBuffer.allocate(8));
                d.recordWrite(channel, java.nio.ByteBuffer.allocate(8));
                return d.analyze();
            }),
            new Path("NioSelectorConcurrencyDetector", "a key set read off the selecting thread", () -> {
                var d = new NioSelectorConcurrencyDetector();
                try (java.nio.channels.Selector selector = java.nio.channels.Selector.open()) {
                    d.recordSelect(selector);
                    Thread other = new Thread(() -> d.recordKeySetAccess(selector));
                    other.start();
                    other.join();
                    return d.analyze();
                } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return d.analyze();
                }
            }),
            new Path("NioFileLockConcurrencyDetector", "two threads locking one file's whole range", () -> {
                var d = new NioFileLockConcurrencyDetector();
                java.nio.file.Path file = java.nio.file.Path.of("journal.bin");
                d.recordLockAttempt(file, 0, Long.MAX_VALUE);
                Thread other = new Thread(() -> d.recordLockAttempt(file, 0, Long.MAX_VALUE));
                other.start();
                try {
                    other.join();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return d.analyze();
            }),
            new Path("LockUpgradeDeadlockDetector", "write lock attempted under the read lock", () -> {
                var d = new LockUpgradeDeadlockDetector();
                var lock = new ReentrantReadWriteLock();
                d.recordReadLockAcquired(lock, "my-lock", Thread.currentThread());
                d.recordWriteLockAcquisitionAttempt(lock, "my-lock", Thread.currentThread());
                return d.analyze();
            }),
            new Path("NonAtomicConcurrentMapUpdateDetector", "check-then-act on one key across threads", () -> {
                var d = new NonAtomicConcurrentMapUpdateDetector();
                var map = new ConcurrentHashMap<String, String>();
                onTwoThreads(() -> d.recordCheckThenAct(map, "user-1", "cache-fill", Thread.currentThread()),
                        () -> d.recordCheckThenAct(map, "user-1", "cache-fill", Thread.currentThread()));
                return d.analyze();
            }),
            new Path("NotifyWithoutMonitorDetector", "notify without the monitor", () -> {
                var d = new NotifyWithoutMonitorDetector();
                d.recordNotifyAttempt(new Object(), "queue");
                return d.analyze();
            }),
            new Path("PlatformThreadPerTaskDetector", "one-task platform thread churn", () -> {
                var d = new PlatformThreadPerTaskDetector();
                d.setChurnThreshold(4);
                for (int i = 0; i < 4; i++) {
                    Thread t = new Thread(() -> { }, "per-task-" + i);
                    d.recordThreadCreated(t);
                    t.start();
                    t.join();
                }
                return d.analyze();
            }),
            new Path("RecordMutableComponentLeakDetector", "component mutated while shared", () -> {
                var d = new RecordMutableComponentLeakDetector();
                List<String> items = new ArrayList<>(List.of("a"));
                Order order = new Order("o-1", items);
                d.recordShared(order, "order", new Thread(() -> { }, "record-a"));
                d.recordShared(order, "order", new Thread(() -> { }, "record-b"));
                items.add("b");
                return d.analyze();
            }),
            new Path("ScopeConfigurationMisuseDetector", "configured timeout discarded", () -> {
                var d = new ScopeConfigurationMisuseDetector();
                d.recordScopeOpened("scope-1", "orders", 3000L, null, Thread.currentThread());
                d.recordEffectiveConfiguration("scope-1", "orders", ScopeConfigurationMisuseDetector.NO_TIMEOUT);
                d.recordScopeClosed("scope-1");
                return d.analyze();
            }),
            new Path("ScopeJoinerMisuseDetector", "joiner passed to two scopes", () -> {
                var d = new ScopeJoinerMisuseDetector();
                Object joiner = new Object();
                d.recordJoinerBound(joiner, "orders", "scope-1", Thread.currentThread());
                d.recordJoinerBound(joiner, "orders", "scope-2", Thread.currentThread());
                return d.analyze();
            }),
            new Path("ScopeResultEscapeDetector", "result read after the scope closed", () -> {
                var d = new ScopeResultEscapeDetector();
                List<String> results = List.of("a");
                d.recordScopeOpened("scope-1", Thread.currentThread());
                d.recordJoinCompleted("scope-1");
                d.recordResultHandle(results, "orders", "scope-1");
                d.recordScopeClosed("scope-1");
                d.recordHandleRead(results, Thread.currentThread());
                return d.analyze();
            }),
            new Path("SharedByteBufferDetector", "positional state shared across threads", () -> {
                var d = new SharedByteBufferDetector();
                var buffer = ByteBuffer.allocate(16);
                onTwoThreads(() -> d.recordPositionalAccess(buffer, "put"),
                        () -> d.recordPositionalAccess(buffer, "flip"));
                return d.analyze();
            }),
            new Path("SharedCharsetCoderDetector", "encoder shared across threads", () -> {
                var d = new SharedCharsetCoderDetector();
                var encoder = StandardCharsets.UTF_8.newEncoder();
                onTwoThreads(() -> d.recordAccess(encoder, "encode", Thread.currentThread()),
                        () -> d.recordAccess(encoder, "encode", Thread.currentThread()));
                return d.analyze();
            }),
            new Path("SharedChecksumDetector", "CRC32 shared across threads", () -> {
                var d = new SharedChecksumDetector();
                var crc = new CRC32();
                onTwoThreads(() -> d.recordAccess(crc, "update", Thread.currentThread()),
                        () -> d.recordAccess(crc, "getValue", Thread.currentThread()));
                return d.analyze();
            }),
            new Path("SharedDeflaterDetector", "Deflater shared across threads", () -> {
                var d = new SharedDeflaterDetector();
                var deflater = new Deflater();
                try {
                    onTwoThreads(() -> d.recordAccess(deflater, "response-gzip", Thread.currentThread()),
                            () -> d.recordAccess(deflater, "response-gzip", Thread.currentThread()));
                    return d.analyze();
                } finally {
                    deflater.end();
                }
            }),
            new Path("SharedIteratorDetector", "iterator shared across threads", () -> {
                var d = new SharedIteratorDetector();
                Iterator<String> it = new ArrayList<>(List.of("a", "b", "c")).iterator();
                Runnable walk = () -> {
                    d.recordAccess(it, "hasNext");
                    d.recordAccess(it, "next");
                };
                onTwoThreads(walk, walk);
                return d.analyze();
            }),
            new Path("SharedJsonMapperReconfigDetector", "reconfigured by another thread after use", () -> {
                var d = new SharedJsonMapperReconfigDetector();
                Object mapper = new Object();
                d.recordUse(mapper);
                inAnotherThread(() -> d.recordConfigMutation(mapper, "registerModule(JavaTimeModule)"));
                return d.analyze();
            }),
            new Path("SharedKdfDetector", "KDF shared across threads", () -> {
                var d = new SharedKdfDetector();
                Object kdf = new Object();
                Runnable derive = () -> d.recordAccess(kdf, "HKDF-SHA256", "deriveKey", Thread.currentThread());
                onTwoThreads(derive, derive);
                return d.analyze();
            }),
            new Path("SharedMemorySegmentRaceDetector", "overlapping unguarded write and read", () -> {
                var d = new SharedMemorySegmentRaceDetector();
                Object segment = new Object();
                d.recordAccess(segment, "ringBuffer", 0, 8, true, new Thread(() -> { }, "seg-1"));
                d.recordAccess(segment, "ringBuffer", 4, 8, false, new Thread(() -> { }, "seg-2"));
                return d.analyze();
            }),
            new Path("SharedMessageDigestDetector", "digest shared across threads", () -> {
                var d = new SharedMessageDigestDetector();
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                onTwoThreads(() -> d.recordAccess(md, "sha256", Thread.currentThread()),
                        () -> d.recordAccess(md, "sha256", Thread.currentThread()));
                return d.analyze();
            }),
            new Path("SharedSecureRandomDetector", "SecureRandom shared across threads", () -> {
                var d = new SharedSecureRandomDetector();
                var rng = new SecureRandom();
                onTwoThreads(() -> d.recordAccess(rng, "shared-rng", Thread.currentThread()),
                        () -> d.recordAccess(rng, "shared-rng", Thread.currentThread()));
                return d.analyze();
            }),
            new Path("SharedSplittableRandomDetector", "JEP 356 generator shared across threads", () -> {
                var d = new SharedSplittableRandomDetector();
                var shared = RandomGeneratorFactory.of("L64X128MixRandom").create(42);
                onTwoThreads(() -> d.recordAccess(shared, "lxm", "nextLong"),
                        () -> d.recordAccess(shared, "lxm", "nextLong"));
                return d.analyze();
            }),
            new Path("SharedStatefulCryptoDetector", "Cipher shared across threads", () -> {
                var d = new SharedStatefulCryptoDetector();
                var cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
                onTwoThreads(() -> d.recordAccess(cipher, "payload-cipher", Thread.currentThread()),
                        () -> d.recordAccess(cipher, "payload-cipher", Thread.currentThread()));
                return d.analyze();
            }),
            new Path("SpuriousWakeupDetector", "wait outside a loop", () -> {
                var d = new SpuriousWakeupDetector();
                d.recordWait(new Object(), "my-lock", false, Thread.currentThread());
                return d.analyze();
            }),
            new Path("StaticInitDeadlockDetector", "two-class initialization cycle", () -> {
                var d = new StaticInitDeadlockDetector();
                Thread a = new Thread(() -> { }, "clinit-a");
                Thread b = new Thread(() -> { }, "clinit-b");
                d.recordInitStart(InitFirst.class, a);
                d.recordInitStart(InitSecond.class, b);
                d.recordInitRequest(InitSecond.class, a);
                d.recordInitRequest(InitFirst.class, b);
                return d.analyze();
            }),
            new Path("ThisEscapeDetector", "this escaped the constructor", () -> {
                var d = new ThisEscapeDetector();
                d.recordConstructorEscape(new Object(), "bus.register(this)", Thread.currentThread());
                return d.analyze();
            }),
            new Path("ThreadLocalCacheDegradationDetector", "one cached value per virtual thread", () -> {
                var d = new ThreadLocalCacheDegradationDetector();
                ThreadLocal<StringBuilder> buffer = ThreadLocal.withInitial(StringBuilder::new);
                List<Thread> threads = new ArrayList<>();
                for (int i = 0; i < 6; i++) {
                    threads.add(Thread.ofVirtual().start(() ->
                            d.recordCachedValue("BUFFER", buffer.get(), Thread.currentThread())));
                }
                for (Thread t : threads) {
                    t.join();
                }
                return d.analyze();
            }),
            new Path("ThreadLocalRandomMisuseDetector", "current() cached and used elsewhere", () -> {
                var d = new ThreadLocalRandomMisuseDetector();
                ThreadLocalRandom shared = ThreadLocalRandom.current();
                d.recordObtain(shared, "cached-rng", Thread.currentThread());
                inAnotherThread(() -> d.recordUse(shared, Thread.currentThread()));
                return d.analyze();
            }),
            new Path("TryLockMisuseDetector", "unlock after a failed tryLock", () -> {
                var d = new TryLockMisuseDetector();
                var lock = new ReentrantLock();
                d.recordTryLockResult(lock, "my-lock", false, Thread.currentThread());
                d.recordUnlock(lock, "my-lock", Thread.currentThread());
                return d.analyze();
            }),
            new Path("VarHandleNonAtomicUpdateDetector", "get then set beside an atomic update", () -> {
                var d = new VarHandleNonAtomicUpdateDetector();
                Holder h = new Holder();
                d.recordGet(Holder.COUNT, h, "count", VarHandleNonAtomicUpdateDetector.Mode.VOLATILE, Thread.currentThread());
                d.recordSet(Holder.COUNT, h, "count", VarHandleNonAtomicUpdateDetector.Mode.VOLATILE, Thread.currentThread());
                d.recordAtomicUpdate(Holder.COUNT, h, "count", new Thread(() -> { }, "vh-other"));
                return d.analyze();
            }),
            new Path("VirtualThreadMonitorSerializationDetector", "virtual threads queued on one monitor", () -> {
                var d = new VirtualThreadMonitorSerializationDetector();
                Object lock = new Object();
                CountDownLatch allQueued = new CountDownLatch(6);
                CountDownLatch release = new CountDownLatch(1);
                List<Thread> threads = new ArrayList<>();
                for (int i = 0; i < 6; i++) {
                    threads.add(Thread.ofVirtual().start(() -> {
                        d.recordMonitorEnter(lock, "sessionCache", Thread.currentThread());
                        allQueued.countDown();
                        awaitQuietly(release);
                        d.recordMonitorAcquired(lock, Thread.currentThread());
                    }));
                }
                assertTrue(allQueued.await(5, TimeUnit.SECONDS), "virtual threads never queued");
                release.countDown();
                for (Thread t : threads) {
                    t.join();
                }
                return d.analyze();
            }),
            new Path("VirtualThreadPoolingDetector", "pool built on a virtual-thread factory", () -> {
                var d = new VirtualThreadPoolingDetector();
                var pool = Executors.newScheduledThreadPool(1, Thread.ofVirtual().factory());
                try {
                    d.registerExecutor(pool, "virtual-scheduled-pool");
                } finally {
                    pool.shutdownNow();
                }
                return d.analyze();
            }),
            new Path("VirtualThreadResourceSaturationDetector", "fan-out beyond a bounded resource", () -> {
                var d = new VirtualThreadResourceSaturationDetector();
                d.registerResource("connections", 2);
                CountDownLatch allWaiting = new CountDownLatch(8);
                CountDownLatch release = new CountDownLatch(1);
                List<Thread> threads = new ArrayList<>();
                for (int i = 0; i < 8; i++) {
                    threads.add(Thread.ofVirtual().start(() -> {
                        d.recordAcquireStart("connections", Thread.currentThread());
                        allWaiting.countDown();
                        awaitQuietly(release);
                        d.recordAcquired("connections", Thread.currentThread());
                    }));
                }
                assertTrue(allWaiting.await(5, TimeUnit.SECONDS), "virtual threads never queued");
                release.countDown();
                for (Thread t : threads) {
                    t.join();
                }
                return d.analyze();
            }),
            new Path("WeakHashMapSharedDetector", "WeakHashMap shared across threads", () -> {
                var d = new WeakHashMapSharedDetector();
                var map = new WeakHashMap<String, String>();
                onTwoThreads(() -> d.recordAccess(map, "weak-cache", Thread.currentThread()),
                        () -> d.recordAccess(map, "weak-cache", Thread.currentThread()));
                return d.analyze();
            }),
            // ---- structured in #801, batch 1 ----
            new Path("SynchronizedOnLiteralDetector", "a String literal used as a monitor", () -> {
                var d = new SynchronizedOnLiteralDetector();
                d.recordMonitorAcquired("LOCK", Thread.currentThread(), "ctx");
                return d.analyze();
            }),
            new Path("BoxedPrimitiveLockDetector", "a cached Integer used as a monitor", () -> {
                var d = new BoxedPrimitiveLockDetector();
                d.recordLockAcquire(Integer.valueOf(1), Thread.currentThread(), "loc");
                return d.analyze();
            }),
            new Path("ExplicitGcDetector", "System.gc() from a worker", () -> {
                var d = new ExplicitGcDetector();
                d.recordGcInvocation(Thread.currentThread(), "loc");
                return d.analyze();
            }),
            new Path("DeprecatedThreadApiDetector", "Thread.stop called", () -> {
                var d = new DeprecatedThreadApiDetector();
                d.recordApiUse("Thread.stop", Thread.currentThread());
                return d.analyze();
            }),
            new Path("SystemPropertyMutationDetector", "one property set from two threads", () -> {
                var d = new SystemPropertyMutationDetector();
                onTwoThreads(() -> d.recordSet("k", "a", Thread.currentThread()),
                        () -> d.recordSet("k", "b", Thread.currentThread()));
                return d.analyze();
            }),
            new Path("PublicLockExposureDetector", "synchronized(this) on a published object", () -> {
                var d = new PublicLockExposureDetector();
                Object exposed = new Object();
                d.recordSynchronizedOnThis(exposed, Thread.currentThread(), "Foo");
                d.recordObjectPublished(exposed, "a static field");
                return d.analyze();
            }),
            new Path("FutureIgnoredDetector", "a future never inspected", () -> {
                var d = new FutureIgnoredDetector();
                d.recordSubmit(new Object(), "task", Thread.currentThread());
                return d.analyze();
            }),
            new Path("SharedTimeZoneDetector", "one TimeZone mutated from two threads", () -> {
                var d = new SharedTimeZoneDetector();
                var tz = java.util.TimeZone.getTimeZone("UTC");
                onTwoThreads(() -> d.recordMutation(tz, "setRawOffset", Thread.currentThread()),
                        () -> d.recordMutation(tz, "setRawOffset", Thread.currentThread()));
                return d.analyze();
            }),
            new Path("UncaughtExceptionHandlerDetector", "a thread died with no handler", () -> {
                var d = new UncaughtExceptionHandlerDetector();
                Thread died = new Thread(() -> { });
                d.recordThreadStart(died);
                d.recordUncaughtException(died, new IllegalStateException("boom"));
                return d.analyze();
            }),
            // ---- structured in #801, batch 2 ----
            new Path("CompletableFutureCommonPoolBlockingDetector", "a join inside a common-pool task", () -> {
                var d = new CompletableFutureCommonPoolBlockingDetector();
                Object future = new Object();
                d.recordCommonPoolSubmission(future, Thread.currentThread(), "task");
                d.recordBlockingCall(future, Thread.currentThread(), "join");
                return d.analyze();
            }),
            new Path("InterruptSwallowingDetector", "an interrupt caught and not restored", () -> {
                var d = new InterruptSwallowingDetector();
                d.recordCatch(Thread.currentThread(), "loc", false);
                return d.analyze();
            }),
            new Path("MdcContextLeakDetector", "an MDC key left behind by a task", () -> {
                var d = new MdcContextLeakDetector();
                d.recordTaskStart(Thread.currentThread(), java.util.Map.of());
                d.recordTaskEnd(Thread.currentThread(), java.util.Map.of("requestId", "42"));
                return d.analyze();
            }),
            new Path("SharedDecimalFormatDetector", "one DecimalFormat used by two threads", () -> {
                var d = new SharedDecimalFormatDetector();
                Object format = new java.text.DecimalFormat("#.##");
                onTwoThreads(() -> d.recordAccess(format, "money", Thread.currentThread()),
                        () -> d.recordAccess(format, "money", Thread.currentThread()));
                return d.analyze();
            }),
            new Path("SharedFormatterDetector", "one Formatter used by two threads", () -> {
                var d = new SharedFormatterDetector();
                Object formatter = new java.util.Formatter(new StringBuilder());
                onTwoThreads(() -> d.recordAccess(formatter, "out", Thread.currentThread()),
                        () -> d.recordAccess(formatter, "out", Thread.currentThread()));
                return d.analyze();
            }),
            new Path("SharedMatcherDetector", "one Matcher used by two threads", () -> {
                var d = new SharedMatcherDetector();
                Object matcher = java.util.regex.Pattern.compile("a").matcher("a");
                onTwoThreads(() -> d.recordAccess(matcher, "m", Thread.currentThread()),
                        () -> d.recordAccess(matcher, "m", Thread.currentThread()));
                return d.analyze();
            }),
            new Path("SharedXmlParserDetector", "one parser used by two threads", () -> {
                var d = new SharedXmlParserDetector();
                Object parser = new Object();
                onTwoThreads(() -> d.recordAccess(parser, "SAXParser", Thread.currentThread()),
                        () -> d.recordAccess(parser, "SAXParser", Thread.currentThread()));
                return d.analyze();
            }),
            new Path("StatefulLambdaDetector", "one lambda mutating its capture on two threads", () -> {
                var d = new StatefulLambdaDetector();
                Runnable lambda = () -> { };
                Runnable run = () -> {
                    d.recordExecution(lambda, "counter-lambda", Thread.currentThread());
                    d.recordCapturedMutation(lambda, "counter", Thread.currentThread());
                };
                onTwoThreads(run, run);
                return d.analyze();
            }),
            // ---- structured in #801, batch 3 ----
            new Path("AtomicNonAtomicUpdateDetector", "a get then set on one atomic", () -> {
                var d = new AtomicNonAtomicUpdateDetector();
                Object atomic = new java.util.concurrent.atomic.AtomicInteger();
                d.recordGet(atomic, "counter", Thread.currentThread());
                d.recordSet(atomic, "counter", Thread.currentThread());
                return d.analyze();
            }),
            new Path("CopyOnWriteCollectionDetector", "a write-only copy-on-write list", () -> {
                var d = new CopyOnWriteCollectionDetector();
                Object list = new java.util.concurrent.CopyOnWriteArrayList<>();
                d.registerCollection(list, "events");
                for (int i = 0; i < 50; i++) {
                    d.recordWrite(list, "events");
                }
                return d.analyze();
            }),
            new Path("ExecutorDeadlockDetector", "the only worker waits on a queued sibling", () -> {
                var d = new ExecutorDeadlockDetector();
                Object pool = new Object();
                d.registerExecutor(pool, "pool", 1);
                d.recordTaskSubmitted(pool);
                d.recordTaskSubmitted(pool);
                d.recordTaskStarted(pool);
                d.recordWaitingOnSibling(pool);
                return d.analyze();
            }),
            new Path("FutureBlockingDetector", "the only worker blocks on a future", () -> {
                var d = new FutureBlockingDetector();
                Object pool = new Object();
                d.registerExecutor(pool, "pool", 1);
                d.recordTaskSubmitted(pool);
                d.recordTaskSubmitted(pool);
                d.recordTaskStarted(pool);
                d.recordBlockingWait(pool);
                return d.analyze();
            }),
            new Path("LockContentionDetector", "every acquire contended", () -> {
                var d = new LockContentionDetector();
                Object lock = new Object();
                for (int i = 0; i < 5; i++) {
                    d.recordAcquireAttempt(lock, "lock");
                    d.recordContention(lock, "lock");
                }
                return d.analyze();
            }),
            new Path("ForkJoinTaskBlockingDetector", "a join inside a ForkJoinTask", () -> {
                var d = new ForkJoinTaskBlockingDetector();
                d.recordForkJoinTaskEntered(Thread.currentThread());
                d.recordBlockingCallAttempted(Thread.currentThread(), "join");
                return d.analyze();
            }),
            new Path("NestedMonitorLockoutDetector", "a sleep while holding a monitor", () -> {
                var d = new NestedMonitorLockoutDetector();
                d.recordMonitorAcquired(new Object());
                d.recordBlockingOperationAttempted("Thread.sleep");
                return d.analyze();
            }),
            new Path("ThreadLocalContaminationDetector", "a value set by the previous task is read", () -> {
                var d = new ThreadLocalContaminationDetector();
                Object tl = new ThreadLocal<>();
                d.recordNewTask(Thread.currentThread(), "first");
                d.recordSet(Thread.currentThread(), tl, "REQUEST_ID");
                d.recordNewTask(Thread.currentThread(), "second");
                d.recordGet(Thread.currentThread(), tl, "REQUEST_ID", true);
                return d.analyze();
            }),
            // ---- structured in #801, batch 4 ----
            new Path("MutableMapKeyDetector", "a key mutated after insertion", () -> {
                var d = new MutableMapKeyDetector();
                Object key = new StringBuilder("before");
                d.recordKeyInserted(new java.util.HashMap<>(), key, "index");
                d.recordKeyMutation(key, "value", "before", "after");
                return d.analyze();
            }),
            new Path("LatchMisuseDetector", "an await on a latch counted down short", () -> {
                var d = new LatchMisuseDetector();
                Object latch = new Object();
                d.registerLatch(latch, "ready", 3);
                d.recordCountDown(latch);
                d.recordAwait(latch);
                return d.analyze();
            }),
            new Path("LockDowngradeDetector", "a write lock attempted under the read lock", () -> {
                var d = new LockDowngradeDetector();
                var lock = new java.util.concurrent.locks.ReentrantReadWriteLock();
                lock.readLock().lock();
                d.recordReadLockAcquired(lock, "rw");
                try {
                    d.recordWriteLockAcquired(lock, "rw");
                } finally {
                    lock.readLock().unlock();
                    d.recordReadLockReleased(lock, "rw");
                }
                return d.analyze();
            }),
            new Path("WakeupDetector", "a wait that never ended", () -> {
                var d = new WakeupDetector();
                Object monitor = new Object();
                d.recordWaitEnter(monitor);
                d.recordWaitExit(monitor, false);
                return d.analyze();
            }),
            new Path("VisibilityMonitor", "two threads saw different values", () -> {
                var d = new VisibilityMonitor();
                d.markInvocationStart();
                onTwoThreads(() -> d.recordFieldAccess("Holder.ref", "initialized"),
                        () -> d.recordFieldAccess("Holder.ref", null));
                return d.analyze();
            }),
            new Path("LockOrderValidator", "two locks taken in both orders", () -> {
                var d = new LockOrderValidator();
                Object a = new Object();
                Object b = new Object();
                onTwoThreads(() -> {
                    d.recordLockAcquisition(a);
                    d.recordLockAcquisition(b);
                    d.recordLockRelease(b);
                    d.recordLockRelease(a);
                }, () -> {
                    d.recordLockAcquisition(b);
                    d.recordLockAcquisition(a);
                    d.recordLockRelease(a);
                    d.recordLockRelease(b);
                });
                return d.validateLockOrder();
            }),
            // ---- structured in #801, batch 5 ----
            new Path("CalendarDetector", "one calendar set and read by two threads", () -> {
                var d = new CalendarDetector();
                var cal = java.util.Calendar.getInstance(java.util.Locale.ROOT);
                d.registerCalendar(cal, "shared-calendar");
                onTwoThreads(() -> d.recordSet(cal, "shared-calendar"), () -> d.recordGet(cal, "shared-calendar"));
                return d.analyze();
            }),
            new Path("StringBuilderDetector", "one builder appended to by two threads", () -> {
                var d = new StringBuilderDetector();
                var sb = new StringBuilder();
                d.registerBuilder(sb, "shared-builder");
                onTwoThreads(() -> d.recordAppend(sb, "shared-builder"), () -> d.recordAppend(sb, "shared-builder"));
                return d.analyze();
            }),
            new Path("SimpleDateFormatDetector", "one formatter used by two threads", () -> {
                var d = new SimpleDateFormatDetector();
                var sdf = new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT);
                d.registerFormatter(sdf, "shared-formatter");
                onTwoThreads(() -> d.recordFormat(sdf, "shared-formatter"),
                        () -> d.recordFormat(sdf, "shared-formatter"));
                return d.analyze();
            }),
            new Path("SharedRandomDetector", "one Random used by two threads", () -> {
                var d = new SharedRandomDetector();
                var random = new java.util.Random(1);
                d.registerRandom(random, "shared-random");
                onTwoThreads(() -> d.recordRandomAccess(random, "shared-random", "nextInt"),
                        () -> d.recordRandomAccess(random, "shared-random", "nextInt"));
                return d.analyze();
            }),
            new Path("ResourceLeakDetector", "a resource opened and never closed", () -> {
                var d = new ResourceLeakDetector();
                Object resource = new Object();
                d.registerResource(resource, "leaky-resource", "Connection");
                d.recordResourceOpened(resource, "leaky-resource");
                return d.analyze();
            }),
            new Path("SemaphoreMisuseDetector", "two acquires, one release", () -> {
                var d = new SemaphoreMisuseDetector();
                var semaphore = new java.util.concurrent.Semaphore(2);
                d.registerSemaphore(semaphore, "leaky-pool", 2);
                d.recordAcquire(semaphore, "leaky-pool");
                d.recordAcquire(semaphore, "leaky-pool");
                d.recordRelease(semaphore, "leaky-pool");
                return d.analyze();
            }),
            new Path("ExecutorShutdownDetector", "an executor never shut down", () -> {
                var d = new ExecutorShutdownDetector();
                // No task ever runs on it, so it starts no thread.
                var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
                d.recordExecutorCreated(executor, "leaking-pool");
                d.recordTaskSubmitted(executor);
                return d.analyze();
            }),
            new Path("TimerDetector", "a timer task that threw", () -> {
                var d = new TimerDetector();
                var timer = new java.util.Timer("probe-timer", true);
                try {
                    d.registerTimer(timer, "probe-timer");
                    d.recordTaskSchedule(timer, "probe-timer", "failing-task");
                    d.recordTaskRun(timer, "probe-timer", "failing-task");
                    d.recordTaskException(timer, "probe-timer", "failing-task", new RuntimeException("boom"));
                    return d.analyze();
                } finally {
                    timer.cancel();
                }
            }),
            // ---- structured in #801, batch 6 ----
            new Path("StreamClosingDetector", "a stream opened and never closed", () -> {
                var d = new StreamClosingDetector();
                d.recordStreamOpened(new java.io.ByteArrayInputStream(new byte[0]), "unclosed-stream");
                return d.analyze();
            }),
            new Path("ThreadPoolMonitor", "a pool rejected a task", () -> {
                var d = new ThreadPoolMonitor();
                Object executor = new Object();
                d.registerPool(executor, "pool", 1, 1, 1);
                d.recordTaskRejected(executor, "overloaded");
                return d.analyze();
            }),
            new Path("ThreadLocalMonitor", "a ThreadLocal set and never removed", () -> {
                var d = new ThreadLocalMonitor();
                d.recordThreadLocalInit(new ThreadLocal<String>(), "leaked-context");
                return d.analyze();
            }),
            new Path("SynchronizerMonitor", "one thread arrived twice", () -> {
                var d = new SynchronizerMonitor();
                Object barrier = new Object();
                d.registerSynchronizer(barrier, 2);
                d.recordBarrierArrival(barrier);
                d.recordBarrierArrival(barrier);
                return d.analyze();
            }),
            new Path("ParallelStreamDetector", "a stateful forEach on a parallel stream", () -> {
                var d = new ParallelStreamDetector();
                d.recordParallelStream("stateful-stream");
                d.recordStatefulOperation("stateful-stream", "forEach");
                return d.analyze();
            }),
            new Path("LazyInitRaceDetector", "two threads initialised one field", () -> {
                var d = new LazyInitRaceDetector();
                Runnable init = () -> {
                    d.recordNullCheck("Singleton.instance", true, false);
                    d.recordInitialization("Singleton.instance");
                };
                onTwoThreads(init, init);
                return d.analyze();
            }),
            new Path("LockLeakDetector", "a lock still held at analysis", () -> {
                var d = new LockLeakDetector();
                var lock = new java.util.concurrent.locks.ReentrantLock();
                d.registerLock(lock, "leaky-lock");
                lock.lock();
                try {
                    d.recordLockAcquired(lock, "leaky-lock");
                    return d.analyze();
                } finally {
                    lock.unlock();
                }
            }),
            new Path("HttpClientConcurrencyDetector", "a request sent and never completed", () -> {
                var d = new HttpClientConcurrencyDetector();
                d.recordClientCreated(new Object(), "test-client");
                d.recordRequestSent(new Object(), "api-call");
                return d.analyze();
            }),
            // ---- structured in #801, batch 7 ----
            new Path("BlockingQueueDetector", "an offer refused by a full queue", () -> {
                var d = new BlockingQueueDetector();
                var queue = new java.util.concurrent.ArrayBlockingQueue<String>(1);
                d.registerQueue(queue, "full-queue", 1);
                d.recordOffer(queue, "full-queue", queue.offer("a"));
                d.recordOffer(queue, "full-queue", queue.offer("b"));
                return d.analyze();
            }),
            new Path("BusyWaitDetector", "a spin loop past the threshold", () -> {
                var d = new BusyWaitDetector();
                d.reportSpinLoop("hot-path-loop", 1_000_000L);
                return d.analyze();
            }),
            new Path("CacheConcurrencyDetector", "a HashMap cache read and written by two threads", () -> {
                var d = new CacheConcurrencyDetector();
                var cache = new java.util.HashMap<String, String>();
                d.registerCache(cache, "unsafe-cache");
                onTwoThreads(() -> d.recordGet(cache, "unsafe-cache", "key1"),
                        () -> d.recordPut(cache, "unsafe-cache", "key2", "value2"));
                return d.analyze();
            }),
            new Path("CompletableFutureChainDetector", "a future never joined", () -> {
                var d = new CompletableFutureChainDetector();
                d.recordFutureCreated(java.util.concurrent.CompletableFuture.completedFuture("test"),
                        "unjoined-future");
                return d.analyze();
            }),
            new Path("CompletableFutureExceptionDetector", "a future completed exceptionally with no handler", () -> {
                var d = new CompletableFutureExceptionDetector();
                var future = new java.util.concurrent.CompletableFuture<String>();
                d.recordFutureCreated(future, "unhandled-task");
                future.completeExceptionally(new RuntimeException("test error"));
                d.recordFutureCompleted(future, "unhandled-task", false);
                return d.analyze();
            }),
            new Path("ConcurrentMapComputeRecursionDetector", "a compute on a key inside its own compute", () -> {
                var d = new ConcurrentMapComputeRecursionDetector();
                var map = new java.util.concurrent.ConcurrentHashMap<String, String>();
                d.recordComputeStart(map, "key", Thread.currentThread(), "cache");
                d.recordComputeStart(map, "key", Thread.currentThread(), "cache");
                return d.analyze();
            }),
            new Path("ConcurrentModificationDetector", "a list modified while iterated", () -> {
                var d = new ConcurrentModificationDetector();
                var list = new java.util.ArrayList<String>();
                d.registerCollection(list, "concurrent-list");
                d.recordIterationStarted(list, "concurrent-list");
                d.recordModificationDuringIteration(list, "concurrent-list", "add");
                return d.analyze();
            }),
            // ---- structured in #801, batch 8 ----
            new Path("InheritableThreadLocalMisuseDetector", "an inheritable value read on a pooled thread", () -> {
                var d = new InheritableThreadLocalMisuseDetector();
                var context = new InheritableThreadLocal<String>();
                Thread pooled = new Thread(() -> {
                    d.registerPoolThread(Thread.currentThread());
                    context.set("leaked-value");
                    d.recordGet(context, "USER_CONTEXT");
                });
                pooled.start();
                try {
                    pooled.join();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                return d.analyze();
            }),
            new Path("InterruptMonitor", "an interrupt caught and swallowed", () -> {
                var d = new InterruptMonitor();
                d.recordInterruptException(new InterruptedException("swallowed"));
                return d.analyze();
            }),
            new Path("SharedCollectionDetector", "an ArrayList written by two threads", () -> {
                var d = new SharedCollectionDetector();
                var list = new java.util.ArrayList<String>();
                d.registerCollection(list, "shared-list", "ArrayList");
                onTwoThreads(() -> d.recordWrite(list, "shared-list", "add"),
                        () -> d.recordWrite(list, "shared-list", "add"));
                return d.analyze();
            }),
            new Path("SynchronizedNonFinalDetector", "one owner synchronizing on two monitors", () -> {
                var d = new SynchronizedNonFinalDetector();
                Object owner = new Object();
                d.recordLockObject(new Object(), "lock", Object.class, owner);
                d.recordLockObject(new Object(), "lock", Object.class, owner);
                return d.analyze();
            }),
            // ---- structured in #801, batch 9 ----
            new Path("OptimisticReadValidationDetector", "data read under a stamp never validated", () -> {
                var d = new OptimisticReadValidationDetector();
                var lock = new java.util.concurrent.locks.StampedLock();
                long stamp = lock.tryOptimisticRead();
                d.recordOptimisticReadStarted(lock, stamp, Thread.currentThread());
                d.recordDataAccessed(lock, stamp, Thread.currentThread(), "sharedY");
                return d.analyze();
            }),
            new Path("SynchronizedCollectionIterationDetector", "a synchronized wrapper with no recorded lock", () -> {
                var d = new SynchronizedCollectionIterationDetector();
                var list = java.util.Collections.synchronizedList(new java.util.ArrayList<String>());
                d.recordWrapperCreated(list, "my-list");
                d.recordIterationStarted(list, Thread.currentThread(), false);
                return d.analyze();
            }),
            new Path("WeakReferenceRaceDetector", "a referent collected between two threads' gets", () -> {
                var d = new WeakReferenceRaceDetector();
                Object referent = new Object();
                var ref = new java.lang.ref.WeakReference<Object>(referent);
                d.recordGet(ref, "ref", referent, Thread.currentThread());
                Thread other = new Thread(() -> d.recordGet(ref, "ref", null, Thread.currentThread()));
                other.start();
                try {
                    other.join();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                return d.analyze();
            }),
            new Path("CountDownLatchDetector", "a latch that timed out short of zero", () -> {
                var d = new CountDownLatchDetector();
                var latch = new java.util.concurrent.CountDownLatch(2);
                d.registerLatch(latch, "workers-done", 2);
                d.recordCountDown(latch);
                d.recordTimeout(latch);
                return d.analyze();
            }),
            // ---- structured in #801, batch 10 ----
            new Path("DoubleCheckedLockingDetector", "a non-volatile double-checked field", () -> {
                var d = new DoubleCheckedLockingDetector();
                d.registerDCL("brokenInstance", false, true, true, true);
                return d.analyze();
            }),
            new Path("FinalFieldMutationDetector", "a final field written reflectively", () -> {
                var d = new FinalFieldMutationDetector();
                d.recordMutation("Config.MAX_RETRIES", Thread.currentThread());
                return d.analyze();
            }),
            new Path("ForkJoinPoolDetector", "a forked task never joined", () -> {
                var d = new ForkJoinPoolDetector();
                var pool = new java.util.concurrent.ForkJoinPool(1);
                try {
                    d.registerPool(pool, "fork-pool", 1);
                    d.recordFork(pool, "fork-pool", "task1");
                    d.recordForkWithoutJoin("fork-pool", "task1");
                    return d.analyze();
                } finally {
                    pool.shutdownNow();
                }
            }),
            new Path("GathererConcurrencyMisuseDetector", "a combiner-less gatherer integrated on two threads", () -> {
                var d = new GathererConcurrencyMisuseDetector();
                d.registerGatherer("g", false, true);
                onTwoThreads(() -> d.recordIntegrate("g", Thread.currentThread()),
                        () -> d.recordIntegrate("g", Thread.currentThread()));
                return d.analyze();
            }),
            new Path("LazyConstantMisuseDetector", "a supplier re-entered on its own thread", () -> {
                var d = new LazyConstantMisuseDetector();
                d.recordComputeStart("CONFIG", Thread.currentThread());
                d.recordComputeStart("CONFIG", Thread.currentThread());
                return d.analyze();
            }),
            new Path("ScopedValueMisuseDetector", "a get with no binding", () -> {
                var d = new ScopedValueMisuseDetector();
                d.recordGetCalled("USER_ID", Thread.currentThread());
                return d.analyze();
            }),
            new Path("StableValueMisuseDetector", "a read before any set", () -> {
                var d = new StableValueMisuseDetector();
                d.recordRead("CONFIG", Thread.currentThread());
                return d.analyze();
            }),
            new Path("StampedLockDetector", "an optimistic read whose validate failed", () -> {
                var d = new StampedLockDetector();
                var lock = new java.util.concurrent.locks.StampedLock();
                d.registerLock(lock, "stamped");
                long stamp = lock.tryOptimisticRead();
                d.recordOptimisticRead(lock, "stamped", stamp);
                long write = lock.writeLock();
                d.recordOptimisticValidation(lock, "stamped", stamp, false);
                lock.unlockWrite(write);
                return d.analyze();
            }),
            // ---- structured in #801, batch 11 ----
            new Path("StructuredConcurrencyMisuseDetector", "a scope joined and never closed", () -> {
                var d = new StructuredConcurrencyMisuseDetector();
                String scope = d.recordScopeOpened("ShutdownOnSuccess");
                d.recordSubtaskForked(scope);
                d.recordJoinCalled(scope);
                return d.analyze();
            }),
            new Path("StructuredTaskScopeMisuseDetector", "a fork after the join", () -> {
                var d = new StructuredTaskScopeMisuseDetector();
                Thread owner = Thread.currentThread();
                d.recordScopeOpened("s", owner);
                d.recordFork("s", "a", owner);
                d.recordJoin("s", owner);
                d.recordFork("s", "b", owner);
                return d.analyze();
            }),
            new Path("ThreadFactoryDetector", "a factory thread with no exception handler", () -> {
                var d = new ThreadFactoryDetector();
                java.util.concurrent.ThreadFactory factory = r -> new Thread(r, "no-handler");
                d.registerFactory(factory, "badFactory");
                d.recordThreadCreated(factory, "badFactory", factory.newThread(() -> { }));
                return d.analyze();
            }),
            new Path("VirtualThreadContextLeakDetector", "a ThreadLocal set on a virtual thread and never removed", () -> {
                var d = new VirtualThreadContextLeakDetector();
                Thread vt = Thread.ofVirtual().start(
                        () -> d.recordThreadLocalSet("REQUEST_ID", Thread.currentThread()));
                try {
                    vt.join();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                return d.analyze();
            }),
            new Path("VirtualThreadCpuBoundTaskDetector", "a virtual-thread task over a zero threshold", () -> {
                var d = new VirtualThreadCpuBoundTaskDetector(0);
                Thread vt = Thread.ofVirtual().start(() -> {
                    String id = d.recordTaskStart("busy-task");
                    long until = System.nanoTime() + 2_000_000L;
                    while (System.nanoTime() < until) {
                        Thread.onSpinWait();
                    }
                    d.recordTaskEnd(id);
                });
                try {
                    vt.join();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                return d.analyze();
            }),
            // ---- structured in #801, batch 12 ----
            new Path("CyclicBarrierDetector", "a party arrived again at a broken barrier", () -> {
                var d = new CyclicBarrierDetector();
                var barrier = new java.util.concurrent.CyclicBarrier(2);
                try {
                    barrier.await(1, java.util.concurrent.TimeUnit.NANOSECONDS);
                } catch (Exception broken) {
                    // The timed-out await breaks the barrier, which is the premise.
                }
                d.registerBarrier(barrier, "reused-after-broken", 2);
                d.recordArrival(barrier);
                d.recordBroken(barrier);
                d.recordAwait(barrier);
                return d.analyze();
            }),
            new Path("PhaserDetector", "a phaser one party short", () -> {
                var d = new PhaserDetector();
                var phaser = new java.util.concurrent.Phaser(2);
                d.registerPhaser(phaser, "short-phaser", 2);
                d.recordArrive(phaser);
                d.recordTimeout(phaser);
                return d.analyze();
            }),
            new Path("WaitTimeoutDetector", "a wait() with no timeout", () -> {
                var d = new WaitTimeoutDetector();
                d.recordInfiniteWait(new Object(), "infiniteLock", "worker-1");
                return d.analyze();
            }),
            new Path("ThreadLeakDetector", "a started thread still alive at analysis", () -> {
                var d = new ThreadLeakDetector();
                var release = new java.util.concurrent.CountDownLatch(1);
                Thread leaked = new Thread(() -> {
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }, "leaked-worker");
                leaked.setDaemon(true);
                leaked.start();
                try {
                    d.recordThreadStart(leaked, "leaked-worker");
                    return d.analyze();
                } finally {
                    release.countDown();
                }
            }),
            // ---- structured in #801, batch 13 ----
            new Path("SleepInLockDetector", "a sleep while holding a monitor", () -> {
                var d = new SleepInLockDetector();
                d.startMonitoring();
                Object monitor = new Object();
                synchronized (monitor) {
                    d.recordSleep(100, monitor);
                }
                return d.analyze();
            }),
            new Path("UnboundedQueueDetector", "a queue created without a bound", () -> {
                var d = new UnboundedQueueDetector();
                d.recordQueueCreation(new java.util.concurrent.LinkedBlockingQueue<String>(), "unbounded-queue", -1);
                return d.analyze();
            }),
            new Path("VolatileArrayDetector", "one array element written by two threads", () -> {
                var d = new VolatileArrayDetector();
                int[] array = new int[2];
                d.registerArray(array, "shared-array", int.class);
                onTwoThreads(() -> d.recordElementWrite(array, 0, "shared-array"),
                        () -> d.recordElementWrite(array, 0, "shared-array"));
                return d.analyze();
            }),
            new Path("PipelineMonitor", "an event published and never processed", () -> {
                var d = new PipelineMonitor();
                d.registerStage("ingest");
                d.recordEventPublished("ingest", "evt-1");
                return d.analyze();
            }),
            // ---- structured in #801, batch 14 ----
            new Path("ThreadStarvationDetector", "a task that waited past the threshold", () -> {
                var d = new ThreadStarvationDetector();
                // No task ever runs on it, so it starts no thread.
                d.registerExecutor(java.util.concurrent.Executors.newSingleThreadExecutor(), "pool", 1);
                d.setStarvationThresholdMs(10);
                d.recordTaskStart("pool", System.nanoTime() - 1_000_000_000L);
                return d.analyze();
            }),
            new Path("VirtualThreadCarrierExhaustionDetector", "as many blocked virtual threads as carriers", () -> {
                var d = new VirtualThreadCarrierExhaustionDetector(1);
                d.recordBlockingStart("lock-1", Thread.ofVirtual().unstarted(() -> { }));
                return d.analyze();
            }),
            new Path("ReadWriteLockMonitor", "twenty reads per write", () -> {
                var d = new ReadWriteLockMonitor();
                Object lock = new Object();
                d.registerLock(lock, "read-heavy");
                for (int i = 0; i < 20; i++) {
                    d.recordReadLockAcquired(lock, 0L);
                    d.recordReadLockReleased(lock);
                }
                d.recordWriteLockAcquired(lock, 0L);
                d.recordWriteLockReleased(lock);
                return d.analyze();
            }),
            new Path("ScheduledExecutorDetector", "an executor never shut down", () -> {
                var d = new ScheduledExecutorDetector();
                var executor = java.util.concurrent.Executors.newScheduledThreadPool(1);
                try {
                    d.registerExecutor(executor, "never-shut-down", 1);
                    d.recordSchedule(executor, "never-shut-down", "task1");
                    return d.analyze();
                } finally {
                    executor.shutdownNow();
                }
            }),
            // ---- structured in #801, batch 15 ----
            new Path("ExchangerDetector", "an exchange started and never ended", () -> {
                var d = new ExchangerDetector();
                var exchanger = new java.util.concurrent.Exchanger<String>();
                d.registerExchanger(exchanger, "orphaned-exchanger");
                d.recordExchangeStart(exchanger, "orphaned-exchanger");
                return d.analyze();
            }),
            new Path("CompletableFutureCompletionLeakDetector", "a future created and never completed", () -> {
                var d = new CompletableFutureCompletionLeakDetector();
                d.recordFutureCreated(new java.util.concurrent.CompletableFuture<String>(), "leaked-future");
                return d.analyze();
            }),
            new Path("MissedSignalDetector", "a wait after a notify nobody heard", () -> {
                var d = new MissedSignalDetector();
                d.recordNotify("dataReady");
                d.recordWait("dataReady");
                d.recordWakeup("dataReady");
                return d.analyze();
            }),
            new Path("MemoryOrderingMonitor", "a read disagreeing with the preceding write", () -> {
                var d = new MemoryOrderingMonitor();
                Thread writer = new Thread(() -> d.recordWrite("flag", true), "writer");
                writer.start();
                writer.join();
                Thread reader = new Thread(() -> d.recordRead("flag", false), "reader");
                reader.start();
                reader.join();
                return d.analyze();
            }),
            // ---- structured in #801, batch 16 ----
            new Path("ABAProblemDetector", "a CAS that succeeded across an A-B-A", () -> {
                var d = new ABAProblemDetector();
                d.recordRead("head", "A");
                Thread toggler = new Thread(() -> {
                    d.recordValueChange("head", "A", "B");
                    d.recordValueChange("head", "B", "A");
                }, "toggler");
                toggler.start();
                toggler.join();
                d.recordCASAttempt("head", "A", "C", true, "A");
                return d.analyze();
            }),
            new Path("ConstructorSafetyValidator", "an object read by another thread mid-construction", () -> {
                var d = new ConstructorSafetyValidator();
                new ConstructorSafetySubject(d, self -> ConstructorSafetySubject.onAnotherThread(
                        () -> d.recordFieldAccess(self, "name", System.nanoTime())), true);
                return d.validateConstructorSafety();
            }),
            new Path("FalseSharingDetector", "two fields in one cache line, experimental flag on", () -> {
                System.setProperty(FalseSharingDetector.EXPERIMENTAL_PROPERTY, "true");
                try {
                    var d = new FalseSharingDetector();
                    var obj = new FalseSharingDetectorTest.TwoCounters();
                    for (String field : new String[] {"a", "a", "b", "b"}) {
                        Thread t = new Thread(() -> d.recordFieldAccess(obj, field, int.class), "on-" + field);
                        t.start();
                        t.join();
                    }
                    return d.analyze();
                } finally {
                    System.clearProperty(FalseSharingDetector.EXPERIMENTAL_PROPERTY);
                }
            }),
            new Path("LivelockDetector", "a worker parked when its round timed out", () -> {
                var d = new LivelockDetector();
                // The state-cycling rule this path used is gone (#1180). A worker still in its body,
                // WAITING in every sample the timed-out round takes, is starvation, at the same
                // severity.
                Thread worker = new Thread(java.util.concurrent.locks.LockSupport::park, "livelock-worker");
                worker.setDaemon(true);
                worker.start();
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
                while (worker.getState() != Thread.State.WAITING) {
                    if (System.nanoTime() > deadline) {
                        throw new AssertionError("the worker never parked");
                    }
                    Thread.onSpinWait();
                }
                d.workerEnteredBody(worker);
                d.roundTimedOut();
                java.util.concurrent.locks.LockSupport.unpark(worker);
                worker.join(10_000);
                return d.analyze();
            }),
            // ---- structured in #801, batch 17 ----
            new Path("ConditionVariableDetector", "a consumer parked while its predicate holds", () -> {
                var d = new ConditionVariableDetector();
                var lock = new java.util.concurrent.locks.ReentrantLock();
                var ready = lock.newCondition();
                // The predicate already holds, and the consumer parks anyway: nothing will signal it.
                d.registerCondition(lock, ready, () -> true, "ready");
                Thread waiter = new Thread(() -> {
                    lock.lock();
                    try {
                        ready.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        lock.unlock();
                    }
                }, "stuck-consumer");
                waiter.setDaemon(true);
                waiter.start();
                try {
                    long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
                    while (true) {
                        lock.lock();
                        try {
                            if (lock.hasWaiters(ready)) {
                                break;
                            }
                        } finally {
                            lock.unlock();
                        }
                        if (System.nanoTime() > deadline) {
                            throw new AssertionError("the consumer never parked");
                        }
                        Thread.onSpinWait();
                    }
                    return d.analyze();
                } finally {
                    waiter.interrupt();
                    waiter.join(10_000);
                }
            }),
            new Path("ReentrantLockDetector", "a hold left by a finished worker", () -> {
                var d = new ReentrantLockDetector();
                var lock = new java.util.concurrent.locks.ReentrantLock();
                d.registerLock(lock, "counter-lock");
                // The recorded pair balances; a second, unrecorded hold is never released.
                Thread worker = new Thread(() -> {
                    lock.lock();
                    d.recordLockAcquired(lock, "worker");
                    try {
                        lock.lock();
                    } finally {
                        d.recordLockReleased(lock, "worker");
                        lock.unlock();
                    }
                }, "leaking-worker");
                worker.start();
                worker.join();
                return d.analyze();
            }),
            new Path("ThreadPoolDeadlockDetector", "a nested submission into a single-thread executor", () -> {
                var d = new ThreadPoolDeadlockDetector();
                var pool = java.util.concurrent.Executors.newSingleThreadExecutor();
                try {
                    d.registerPool(pool, "single");
                    d.recordNestedSubmission(pool, "single");
                    return d.analyze();
                } finally {
                    pool.shutdown();
                }
            }),
            new Path("VirtualThreadPinningDetector", "a virtual thread pinned by a native downcall", () -> {
                var d = new VirtualThreadPinningDetector();
                d.startMonitoring();
                // A native downcall pins on every JDK, unlike synchronized (24+) or class init (26+).
                d.recordPinningEvent(Thread.ofVirtual().name("pinned-vt").unstarted(() -> { }), "native downcall");
                return d.analyze();
            }));

    /**
     * The severity each detector structured in #801 resolved to from its text before, measured with
     * a probe over the drivers above on the commit that added them: the severity marker in the
     * report's text where it carried one, else its {@code DetectorDefaultSeverity} entry, which the
     * migration then deleted. An entry that differs says why.
     */
    private static final java.util.Map<String, IssueSeverity> SEVERITY_KEPT_IN_801 = java.util.Map.ofEntries(
            java.util.Map.entry("SynchronizedOnLiteralDetector", IssueSeverity.HIGH),
            java.util.Map.entry("BoxedPrimitiveLockDetector", IssueSeverity.HIGH),
            java.util.Map.entry("ExplicitGcDetector", IssueSeverity.LOW),
            java.util.Map.entry("DeprecatedThreadApiDetector", IssueSeverity.HIGH),
            java.util.Map.entry("SystemPropertyMutationDetector", IssueSeverity.HIGH),
            java.util.Map.entry("PublicLockExposureDetector", IssueSeverity.HIGH),
            java.util.Map.entry("FutureIgnoredDetector", IssueSeverity.HIGH),
            java.util.Map.entry("SharedTimeZoneDetector", IssueSeverity.HIGH),
            java.util.Map.entry("UncaughtExceptionHandlerDetector", IssueSeverity.HIGH),
            java.util.Map.entry("CompletableFutureCommonPoolBlockingDetector", IssueSeverity.MEDIUM),
            java.util.Map.entry("InterruptSwallowingDetector", IssueSeverity.HIGH),
            java.util.Map.entry("MdcContextLeakDetector", IssueSeverity.HIGH),
            java.util.Map.entry("SharedDecimalFormatDetector", IssueSeverity.HIGH),
            java.util.Map.entry("SharedFormatterDetector", IssueSeverity.HIGH),
            java.util.Map.entry("SharedMatcherDetector", IssueSeverity.HIGH),
            java.util.Map.entry("SharedXmlParserDetector", IssueSeverity.HIGH),
            java.util.Map.entry("StatefulLambdaDetector", IssueSeverity.HIGH),
            java.util.Map.entry("AtomicNonAtomicUpdateDetector", IssueSeverity.HIGH),
            java.util.Map.entry("CopyOnWriteCollectionDetector", IssueSeverity.MEDIUM),
            java.util.Map.entry("ExecutorDeadlockDetector", IssueSeverity.CRITICAL),
            java.util.Map.entry("FutureBlockingDetector", IssueSeverity.CRITICAL),
            java.util.Map.entry("LockContentionDetector", IssueSeverity.MEDIUM),
            java.util.Map.entry("ForkJoinTaskBlockingDetector", IssueSeverity.MEDIUM),
            java.util.Map.entry("NestedMonitorLockoutDetector", IssueSeverity.CRITICAL),
            java.util.Map.entry("ThreadLocalContaminationDetector", IssueSeverity.HIGH),
            java.util.Map.entry("MutableMapKeyDetector", IssueSeverity.HIGH),
            java.util.Map.entry("LatchMisuseDetector", IssueSeverity.CRITICAL),
            java.util.Map.entry("LockDowngradeDetector", IssueSeverity.HIGH),
            java.util.Map.entry("WakeupDetector", IssueSeverity.HIGH),
            java.util.Map.entry("VisibilityMonitor", IssueSeverity.HIGH),
            java.util.Map.entry("LockOrderValidator", IssueSeverity.CRITICAL),
            java.util.Map.entry("CalendarDetector", IssueSeverity.HIGH),
            java.util.Map.entry("StringBuilderDetector", IssueSeverity.HIGH),
            java.util.Map.entry("SimpleDateFormatDetector", IssueSeverity.HIGH),
            java.util.Map.entry("SharedRandomDetector", IssueSeverity.LOW),
            java.util.Map.entry("ResourceLeakDetector", IssueSeverity.MEDIUM),
            java.util.Map.entry("SemaphoreMisuseDetector", IssueSeverity.HIGH),
            java.util.Map.entry("ExecutorShutdownDetector", IssueSeverity.MEDIUM),
            java.util.Map.entry("TimerDetector", IssueSeverity.HIGH),
            java.util.Map.entry("StreamClosingDetector", IssueSeverity.MEDIUM),
            java.util.Map.entry("ThreadPoolMonitor", IssueSeverity.MEDIUM),
            java.util.Map.entry("ThreadLocalMonitor", IssueSeverity.MEDIUM),
            java.util.Map.entry("SynchronizerMonitor", IssueSeverity.CRITICAL),
            java.util.Map.entry("ParallelStreamDetector", IssueSeverity.HIGH),
            java.util.Map.entry("LazyInitRaceDetector", IssueSeverity.HIGH),
            // CRITICAL before #801. Its grades have been judged at HIGH since then, and #1583 made the
            // structured findings say what the gate judges.
            java.util.Map.entry("LockLeakDetector", IssueSeverity.HIGH),
            java.util.Map.entry("HttpClientConcurrencyDetector", IssueSeverity.HIGH),
            // MEDIUM before #801, HIGH at the gate since (#1583).
            java.util.Map.entry("BlockingQueueDetector", IssueSeverity.HIGH),
            java.util.Map.entry("BusyWaitDetector", IssueSeverity.MEDIUM),
            java.util.Map.entry("CacheConcurrencyDetector", IssueSeverity.HIGH),
            java.util.Map.entry("CompletableFutureChainDetector", IssueSeverity.HIGH),
            java.util.Map.entry("CompletableFutureExceptionDetector", IssueSeverity.HIGH),
            java.util.Map.entry("ConcurrentMapComputeRecursionDetector", IssueSeverity.HIGH),
            java.util.Map.entry("ConcurrentModificationDetector", IssueSeverity.HIGH),
            java.util.Map.entry("InheritableThreadLocalMisuseDetector", IssueSeverity.HIGH),
            java.util.Map.entry("InterruptMonitor", IssueSeverity.HIGH),
            java.util.Map.entry("SharedCollectionDetector", IssueSeverity.HIGH),
            java.util.Map.entry("SynchronizedNonFinalDetector", IssueSeverity.HIGH),
            java.util.Map.entry("OptimisticReadValidationDetector", IssueSeverity.HIGH),
            java.util.Map.entry("SynchronizedCollectionIterationDetector", IssueSeverity.HIGH),
            java.util.Map.entry("WeakReferenceRaceDetector", IssueSeverity.HIGH),
            java.util.Map.entry("CountDownLatchDetector", IssueSeverity.CRITICAL),
            java.util.Map.entry("DoubleCheckedLockingDetector", IssueSeverity.HIGH),
            java.util.Map.entry("FinalFieldMutationDetector", IssueSeverity.HIGH),
            java.util.Map.entry("ForkJoinPoolDetector", IssueSeverity.HIGH),
            java.util.Map.entry("GathererConcurrencyMisuseDetector", IssueSeverity.LOW),
            java.util.Map.entry("LazyConstantMisuseDetector", IssueSeverity.CRITICAL),
            java.util.Map.entry("ScopedValueMisuseDetector", IssueSeverity.CRITICAL),
            java.util.Map.entry("StableValueMisuseDetector", IssueSeverity.CRITICAL),
            java.util.Map.entry("StampedLockDetector", IssueSeverity.HIGH),
            java.util.Map.entry("StructuredConcurrencyMisuseDetector", IssueSeverity.HIGH),
            java.util.Map.entry("StructuredTaskScopeMisuseDetector", IssueSeverity.CRITICAL),
            java.util.Map.entry("ThreadFactoryDetector", IssueSeverity.HIGH),
            // HIGH before #801; lowered to MEDIUM on purpose by the owner's decision on #942: on a
            // virtual thread the value dies with the thread, so a failOn = HIGH gate must not fail.
            java.util.Map.entry("VirtualThreadContextLeakDetector", IssueSeverity.MEDIUM),
            java.util.Map.entry("VirtualThreadCpuBoundTaskDetector", IssueSeverity.MEDIUM),
            java.util.Map.entry("CyclicBarrierDetector", IssueSeverity.CRITICAL),
            java.util.Map.entry("PhaserDetector", IssueSeverity.CRITICAL),
            java.util.Map.entry("WaitTimeoutDetector", IssueSeverity.CRITICAL),
            // MEDIUM before #801, HIGH at the gate since (#1583).
            java.util.Map.entry("ThreadLeakDetector", IssueSeverity.HIGH),
            java.util.Map.entry("SleepInLockDetector", IssueSeverity.MEDIUM),
            java.util.Map.entry("UnboundedQueueDetector", IssueSeverity.MEDIUM),
            java.util.Map.entry("VolatileArrayDetector", IssueSeverity.HIGH),
            java.util.Map.entry("PipelineMonitor", IssueSeverity.HIGH),
            java.util.Map.entry("ThreadStarvationDetector", IssueSeverity.MEDIUM),
            java.util.Map.entry("VirtualThreadCarrierExhaustionDetector", IssueSeverity.HIGH),
            java.util.Map.entry("ReadWriteLockMonitor", IssueSeverity.MEDIUM),
            java.util.Map.entry("ScheduledExecutorDetector", IssueSeverity.MEDIUM),
            java.util.Map.entry("ExchangerDetector", IssueSeverity.CRITICAL),
            java.util.Map.entry("CompletableFutureCompletionLeakDetector", IssueSeverity.HIGH),
            java.util.Map.entry("MissedSignalDetector", IssueSeverity.CRITICAL),
            java.util.Map.entry("MemoryOrderingMonitor", IssueSeverity.HIGH),
            java.util.Map.entry("ABAProblemDetector", IssueSeverity.HIGH),
            java.util.Map.entry("ConstructorSafetyValidator", IssueSeverity.HIGH),
            java.util.Map.entry("FalseSharingDetector", IssueSeverity.LOW),
            java.util.Map.entry("LivelockDetector", IssueSeverity.CRITICAL),
            java.util.Map.entry("ConditionVariableDetector", IssueSeverity.HIGH),
            java.util.Map.entry("ReentrantLockDetector", IssueSeverity.HIGH),
            java.util.Map.entry("ThreadPoolDeadlockDetector", IssueSeverity.HIGH),
            java.util.Map.entry("VirtualThreadPinningDetector", IssueSeverity.MEDIUM));

    @Test
    @DisplayName("the detectors structured in #801 keep the severity their text resolved to before")
    void structuredSeverityKeptFrom801() {
        List<String> moved = new ArrayList<>();
        for (Path path : PATHS) {
            IssueSeverity before = SEVERITY_KEPT_IN_801.get(path.detector());
            if (before == null) {
                continue;
            }
            Optional<IssueSeverity> structured = DetectorDefaultSeverity.structuredIn(drive(path));
            if (structured.isEmpty() || structured.get() != before) {
                moved.add(path + ": was " + before + ", structured says "
                        + structured.map(Enum::name).orElse("nothing"));
            }
        }
        assertTrue(moved.isEmpty(), "a #801 migration changed what a failOn gate fails on: " + moved);
    }

    @Test
    @DisplayName("every detector's report keeps structured findings, or is pinned as text-only")
    void everyReportTypeKeepsStructuredFindingsOrIsPinned() {
        List<String> missing = new ArrayList<>();
        List<String> stale = new ArrayList<>();
        Set<String> known = new TreeSet<>();
        for (DetectorTrust.Row row : DetectorTrust.rows()) {
            known.add(row.detectorClass());
            boolean structured = reportTypes(row.detectorClass()).stream()
                    .anyMatch(StructuredViolationCoverageTest::hasStructuredField);
            if (!structured && !TEXT_ONLY.contains(row.detectorClass())) {
                missing.add(row.detectorClass());
            }
            if (structured && TEXT_ONLY.contains(row.detectorClass())) {
                stale.add(row.detectorClass());
            }
        }
        Set<String> unknown = new TreeSet<>(TEXT_ONLY);
        unknown.removeAll(known);

        assertTrue(missing.isEmpty(),
                "These detectors' reports keep no structuredViolations list, so the failOn gate can "
                        + "only guess their severity from the text. Keep the findings as Violations "
                        + "in a public structuredViolations field, or argue the detector into "
                        + "TEXT_ONLY in review: " + missing);
        assertTrue(stale.isEmpty(),
                "These detectors now keep structured findings. Remove them from TEXT_ONLY so the "
                        + "list keeps shrinking, and add a driver to PATHS: " + stale);
        assertTrue(unknown.isEmpty(),
                "TEXT_ONLY names classes DetectorTrust does not know: " + unknown);
    }

    @Test
    @DisplayName("every detector that keeps structured findings is driven here")
    void everyStructuredDetectorHasADrivenPath() {
        Set<String> driven = new TreeSet<>();
        PATHS.forEach(path -> driven.add(path.detector()));
        List<String> undriven = new ArrayList<>();
        for (DetectorTrust.Row row : DetectorTrust.rows()) {
            if (!TEXT_ONLY.contains(row.detectorClass()) && !driven.contains(row.detectorClass())) {
                undriven.add(row.detectorClass());
            }
        }
        assertTrue(undriven.isEmpty(),
                "A detector outside TEXT_ONLY with no driver is claimed to fill its structured "
                        + "list without anything checking it. Add one Path that makes its report "
                        + "fire; its own unit tests cover its other finding sites: " + undriven);
    }

    @Test
    @DisplayName("every detector that keeps structured findings returns its report through the strict check")
    void everyStructuredDetectorReturnsThroughTheStrictCheck() throws IOException {
        List<String> unchecked = new ArrayList<>();
        for (DetectorTrust.Row row : DetectorTrust.rows()) {
            if (TEXT_ONLY.contains(row.detectorClass())) {
                continue;
            }
            java.nio.file.Path source = DIAGNOSTICS.resolve(row.detectorClass() + ".java");
            if (!Files.readString(source, StandardCharsets.UTF_8).contains(CHECKED_RETURN)) {
                unchecked.add(row.detectorClass());
            }
        }
        assertTrue(unchecked.isEmpty(),
                "These detectors keep structured findings but do not return their report through "
                        + CHECKED_RETURN + "...), so a test that calls analyze() directly never "
                        + "learns that a finding path left the list empty; only a test that fires "
                        + "the detector through the registry would (#829): " + unchecked);
    }

    @Test
    @DisplayName("a driven report with issues carries at least one structured violation")
    void aReportWithIssuesCarriesAStructuredViolation() {
        List<String> silentDrivers = new ArrayList<>();
        List<String> textOnly = new ArrayList<>();
        for (Path path : PATHS) {
            Object report = drive(path);
            if (!hasIssues(report)) {
                silentDrivers.add(path.toString());
            } else if (DetectorDefaultSeverity.structuredIn(report).isEmpty()) {
                textOnly.add(path.toString());
            }
        }
        assertTrue(silentDrivers.isEmpty(),
                "These drivers no longer make their detector report, so the check below says "
                        + "nothing about them. Fix the driver, not the assertion: " + silentDrivers);
        assertTrue(textOnly.isEmpty(),
                "These paths produce a report with issues and an empty structuredViolations list, "
                        + "so the failOn gate falls back to reading the text for exactly this "
                        + "finding. Add a Violation beside the text line, at the severity the text "
                        + "resolves to:\n  " + String.join("\n  ", textOnly));
    }

    /**
     * The gate judges a graded report by its grades, a listener gets the most severe structured
     * finding, and the JSON and SARIF output with it. Two values for one finding fail a build at
     * HIGH over something the report calls MEDIUM (#1583).
     */
    @Test
    @DisplayName("a graded report tells listeners the severity the failOn gate judges")
    void gradesAndStructuredFindingsStateOneSeverity() {
        List<String> disagreeing = new ArrayList<>();
        int graded = 0;
        for (Path path : PATHS) {
            Object report = drive(path);
            Optional<IssueSeverity> gate = report instanceof GradedFindings findings
                    ? findings.grades().stream().map(GradedFindings.Grade::severity).min(java.util.Comparator.naturalOrder())
                    : Optional.empty();
            if (gate.isEmpty()) {
                continue;
            }
            graded++;
            Optional<IssueSeverity> structured = DetectorDefaultSeverity.structuredIn(report);
            if (!structured.equals(gate)) {
                disagreeing.add(path + ": the gate judges " + gate.get() + ", listeners read "
                        + structured.map(Enum::name).orElse("nothing"));
            }
        }
        assertTrue(graded > 0, "no driven report is graded, so this test compared nothing");
        assertTrue(disagreeing.isEmpty(),
                "The most severe grade and the most severe structured finding must agree:\n  "
                        + String.join("\n  ", disagreeing));
    }

    @Test
    @DisplayName("the detectors structured in #774 keep the severity their text resolved to")
    void structuredSeverityAgreesWithTheText() {
        List<String> disagreeing = new ArrayList<>();
        for (Path path : PATHS) {
            if (!TEXT_AGREES.contains(path.detector())) {
                continue;
            }
            Object report = drive(path);
            IssueSeverity fromText = DetectorDefaultSeverity.of(path.detector(), report.toString());
            Optional<IssueSeverity> structured = DetectorDefaultSeverity.structuredIn(report);
            if (structured.isEmpty() || structured.get() != fromText) {
                disagreeing.add(path + ": text resolves to " + fromText + ", structured says "
                        + structured.map(Enum::name).orElse("nothing"));
            }
        }
        assertTrue(disagreeing.isEmpty(),
                "Structured findings were added to these detectors to state the severity the text "
                        + "already implied, not to change it. A difference here changes what a "
                        + "failOn gate fails on, which is an owner's decision and a changelog entry:\n  "
                        + String.join("\n  ", disagreeing));
    }

    // ---- reflection over report types, as DetectorSeverityMarkerTest reads them ----

    /** The types the detector's public no-argument methods return that answer {@code hasIssues()}. */
    private static List<Class<?>> reportTypes(String detectorClass) {
        Class<?> detector;
        try {
            detector = Class.forName("se.deversity.asynctest.diagnostics." + detectorClass);
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("DetectorTrust names " + detectorClass
                    + ", which is not a class in the diagnostics package", e);
        }
        List<Class<?>> types = new ArrayList<>();
        for (Method method : detector.getMethods()) {
            if (method.getParameterCount() != 0) continue;
            try {
                method.getReturnType().getMethod("hasIssues");
                types.add(method.getReturnType());
            } catch (NoSuchMethodException notAReport) {
                // any other accessor
            }
        }
        return types;
    }

    private static boolean hasStructuredField(Class<?> reportType) {
        try {
            return List.class.isAssignableFrom(
                    reportType.getField(DetectorDefaultSeverity.STRUCTURED_FIELD).getType());
        } catch (NoSuchFieldException absent) {
            return false;
        }
    }

    private static Object drive(Path path) {
        try {
            return path.drive().report();
        } catch (Exception e) {
            throw new AssertionError("driver " + path + " failed", e);
        }
    }

    private static boolean hasIssues(Object report) {
        try {
            Method method = report.getClass().getMethod("hasIssues");
            method.trySetAccessible();
            return (boolean) method.invoke(report);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(report.getClass().getName() + " has no callable hasIssues()", e);
        }
    }

    // ---- driver helpers ----

    /** Runs the two actions on two live threads that meet on a barrier; a worker failure fails the driver. */
    private static void onTwoThreads(Runnable first, Runnable second) throws InterruptedException {
        CyclicBarrier barrier = new CyclicBarrier(2);
        AtomicReference<Throwable> died = new AtomicReference<>();
        Thread t1 = new Thread(capturing(() -> { awaitQuietly(barrier); first.run(); }, died));
        Thread t2 = new Thread(capturing(() -> { awaitQuietly(barrier); second.run(); }, died));
        t1.start();
        t2.start();
        t1.join();
        t2.join();
        if (died.get() != null) {
            throw new AssertionError("a driver worker failed before finishing its recordings", died.get());
        }
    }

    /** Runs the action on one other live thread and waits for it. */
    private static void inAnotherThread(Runnable action) throws InterruptedException {
        AtomicReference<Throwable> died = new AtomicReference<>();
        Thread t = new Thread(capturing(action, died));
        t.start();
        t.join();
        if (died.get() != null) {
            throw new AssertionError("a driver worker failed before finishing its recordings", died.get());
        }
    }

    private static Runnable capturing(Runnable work, AtomicReference<Throwable> died) {
        return () -> {
            try {
                work.run();
            } catch (Throwable failure) {
                died.compareAndSet(null, failure);
            }
        };
    }

    private static void awaitQuietly(CyclicBarrier barrier) {
        try {
            barrier.await(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("latch not released");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> iface) {
        return (T) Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[] {iface},
                (p, method, args) -> switch (method.getName()) {
                    case "equals" -> p == args[0];
                    case "hashCode" -> System.identityHashCode(p);
                    case "toString" -> iface.getSimpleName() + "Proxy";
                    default -> null;
                });
    }

    /** A plain mutable field for the race and atomicity drivers. */
    private static final class Counter {
        int value;
    }

    /** A record whose component is a mutable list. */
    private record Order(String id, List<String> items) { }

    /** Two distinct classes for the initialization-cycle driver; neither is ever initialized. */
    private static final class InitFirst { }

    private static final class InitSecond { }

    /** A VarHandle target. */
    static final class Holder {
        static final VarHandle COUNT;

        static {
            try {
                COUNT = MethodHandles.lookup().findVarHandle(Holder.class, "count", int.class);
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }

        @SuppressWarnings("unused")
        volatile int count;
    }

    /** A job that stays active, as a kotlinx Job read through its public isActive(). */
    public static final class ActiveJob {
        public boolean isActive() {
            return true;
        }
    }

    private static javax.net.ssl.SSLEngine tlsEngine() {
        try {
            return javax.net.ssl.SSLContext.getDefault().createSSLEngine();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
