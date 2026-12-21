package se.deversity.asynctest;

import se.deversity.asynctest.diagnostics.*;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies that Phase 2 @AsyncTest flags are no longer dead code:
 * - Detectors are initialised when their flag is set
 * - AsyncTestContext.get() / static accessors work inside @AsyncTest methods
 * - Attempting to access a disabled detector throws a clear error
 * - AsyncTestConfig.from() mirrors the annotation correctly
 */
@ConcurrencyTestFor({AsyncTestContext.class, DetectorRegistry.class})
class AsyncTestContextTest {

    // ---- AsyncTestConfig.from() mirrors annotation ----

    @AsyncTest(threads = 3,
        invocations = 2,
        useVirtualThreads = false,
        timeoutMs = 5_000,
        detectAll = true)
    void phase2ContextIsActiveInsideTest() {
        // All Phase 2 detectors must be accessible without throwing
        assertNotNull(AsyncTestContext.get(), "context must be non-null inside @AsyncTest");

        assertNotNull(AsyncTestContext.falseSharingDetector());
        assertNotNull(AsyncTestContext.wakeupDetector());
        assertNotNull(AsyncTestContext.constructorSafetyValidator());
        assertNotNull(AsyncTestContext.abaProblemDetector());
        assertNotNull(AsyncTestContext.lockOrderValidator());
        assertNotNull(AsyncTestContext.synchronizerMonitor());
        assertNotNull(AsyncTestContext.threadPoolMonitor());
        assertNotNull(AsyncTestContext.memoryOrderingMonitor());
        assertNotNull(AsyncTestContext.pipelineMonitor());
        assertNotNull(AsyncTestContext.readWriteLockMonitor());
    }

    @Test
    void contextIsNullOutsideTest() {
        assertNull(AsyncTestContext.get(),
            "AsyncTestContext must be null outside @AsyncTest execution");
    }

    @Test
    void accessingDisabledDetectorThrowsIllegalState() {
        // The builder's default selection leaves FALSE_SHARING off.
        AsyncTestConfig cfg = AsyncTestConfig.builder().build();
        AsyncTestContext ctx = new AsyncTestContext(cfg);
        AsyncTestContext.install(ctx);
        try {
            IllegalStateException ex = assertThrows(IllegalStateException.class,
                AsyncTestContext::falseSharingDetector);
            assertTrue(ex.getMessage().contains("DetectorType.FALSE_SHARING"),
                "Error message must name the DetectorType to add to includes: " + ex.getMessage());
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    void workerSlotIsInstalledAndUninstalledWithTheContext() {
        AsyncTestContext ctx = new AsyncTestContext(AsyncTestConfig.builder().build());
        assertEquals(WorkerSlot.NONE, WorkerSlot.current(), "no slot outside a body execution");

        AsyncTestContext.install(ctx, 3);
        try {
            assertEquals(3, WorkerSlot.current());
        } finally {
            AsyncTestContext.uninstall();
        }

        // The symmetry rule: a slot that outlived its body execution would make the next thing to
        // run on this thread look like that worker come back (#693).
        assertEquals(WorkerSlot.NONE, WorkerSlot.current(), "uninstall() must clear the slot");
    }

    @Test
    void accessingContextOutsideTestThrowsIllegalState() {
        IllegalStateException ex = assertThrows(IllegalStateException.class,
            AsyncTestContext::falseSharingDetector);
        assertTrue(ex.getMessage().contains("AsyncTestContext is not active"));
    }

    // ---- Detectors are shared across threads and record events ----

    @AsyncTest(threads = 3,
               invocations = 2,
               useVirtualThreads = false,
               timeoutMs = 5_000,
               detectAll = true)
    void falseSharingDetectorIsSharedAcrossThreads() {
        // All threads use the same detector instance — events accumulate
        FalseSharingDetector detector = AsyncTestContext.falseSharingDetector();
        detector.recordFieldAccess(this, "fieldA", int.class);
        detector.recordFieldAccess(this, "fieldB", int.class);
        // No assertion here — we just verify it doesn't throw
    }

    @AsyncTest(threads = 2,
               invocations = 2,
               useVirtualThreads = false,
               timeoutMs = 5_000,
               detectAll = true)
    void abaDetectorRecordsEvents() {
        ABAProblemDetector detector = AsyncTestContext.abaProblemDetector();
        detector.recordValueChange("x", "A", "B");
        detector.recordValueChange("x", "B", "A");
        // Report will have cycles — just verify detector is wired
    }

    // ---- AsyncTestConfig builder defaults match @AsyncTest defaults ----

    @Test
    void configBuilderDefaultsMatchAnnotationDefaults() {
        AsyncTestConfig defaults = AsyncTestConfig.builder().build();
        assertEquals(10,     defaults.threads);
        assertEquals(100,    defaults.invocations);
        assertTrue(defaults.useVirtualThreads);
        assertEquals(5_000L, defaults.timeoutMs);
        assertEquals("OFF",  defaults.virtualThreadStressMode);
        assertTrue(defaults.detectDeadlocks);
        assertFalse(defaults.detectVisibility);
        assertFalse(defaults.detectFalseSharing);
        assertFalse(defaults.detectWakeupIssues);
        assertFalse(defaults.validateConstructorSafety);
        assertFalse(defaults.detectABAProblem);
        assertFalse(defaults.validateLockOrder);
        assertFalse(defaults.monitorSynchronizers);
        assertFalse(defaults.monitorThreadPool);
        assertFalse(defaults.detectMemoryOrderingViolations);
        assertFalse(defaults.monitorAsyncPipeline);
        assertFalse(defaults.monitorReadWriteLockFairness);
    }

    // ---- Same detector instance is reused across invocation rounds ----

    private final AtomicReference<ABAProblemDetector> capturedDetector = new AtomicReference<>();
    private final AtomicBoolean sameInstanceAcrossRounds = new AtomicBoolean(true);

    @AsyncTest(threads = 2,
               invocations = 3,
               useVirtualThreads = false,
               timeoutMs = 5_000,
               detectAll = true)
    void sameDetectorInstanceAcrossInvocationRounds() {
        ABAProblemDetector current = AsyncTestContext.abaProblemDetector();
        if (!capturedDetector.compareAndSet(null, current)) {
            // Subsequent rounds/threads must see the same instance
            if (capturedDetector.get() != current) {
                sameInstanceAcrossRounds.set(false);
            }
        }
    }

    @org.junit.jupiter.api.AfterEach
    void verifySameInstance() {
        // Only check after the @AsyncTest above runs
        if (capturedDetector.get() != null) {
            assertTrue(sameInstanceAcrossRounds.get(),
                "Phase 2 detectors must be the same instance across all threads and invocation rounds");
        }
    }

    // ---- analyzeAll() returns empty list when no detectors are enabled ----

    @Test
    void analyzeAllReturnsEmptyWhenNoDetectorsEnabled() {
        AsyncTestConfig cfg = AsyncTestConfig.builder().build(); // everything disabled except deadlocks (Phase 1)
        AsyncTestContext ctx = new AsyncTestContext(cfg);
        List<String> reports = ctx.analyzeAll();
        assertNotNull(reports, "analyzeAll must never return null");
        assertTrue(reports.isEmpty(),
            "No Phase 2 detectors enabled => analyzeAll must return empty list");
    }

    // ---- analyzeAll() collects reports from enabled detectors ----

    @Test
    void analyzeAllCollectsReportsFromEnabledDetectors() {
        // Enable LockLeak detector and simulate an unreleased lock so the report has issues.
        // LockLeakDetector.hasIssues() is true when any lock was acquired but never released.
        AsyncTestConfig cfg = AsyncTestConfig.builder().detectLockLeaks(true).build();
        AsyncTestContext ctx = new AsyncTestContext(cfg);

        java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();
        ctx.lockLeakDetector.registerLock(lock, "leaky");
        lock.lock();
        ctx.lockLeakDetector.recordLockAcquired(lock, "leaky");
        // Intentionally NOT releasing — simulates a lock leak

        List<String> reports = ctx.analyzeAll();
        assertFalse(reports.isEmpty(),
            "LockLeak detector with unreleased lock must produce at least one report");
    }

    // ---- install / uninstall isolates context per thread ----

    @Test
    void installAndUninstallIsolateContextPerThread() throws InterruptedException {
        AsyncTestConfig cfg = AsyncTestConfig.builder().build();
        AsyncTestContext ctxA = new AsyncTestContext(cfg);
        AsyncTestContext ctxB = new AsyncTestContext(cfg);

        AtomicReference<AsyncTestContext> seenInThread = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);

        // Main thread installs ctxA
        AsyncTestContext.install(ctxA);
        try {
            // Spawn a thread that installs ctxB and records what it sees
            Thread t = new Thread(() -> {
                AsyncTestContext.install(ctxB);
                seenInThread.set(AsyncTestContext.get());
                AsyncTestContext.uninstall();
                latch.countDown();
            });
            t.start();
            latch.await();

            // Main thread must still see ctxA (ThreadLocal isolation)
            assertSame(ctxA, AsyncTestContext.get(),
                "Main thread context must not be affected by other thread's install");
            assertSame(ctxB, seenInThread.get(),
                "Spawned thread must see its own installed context");
        } finally {
            AsyncTestContext.uninstall();
        }

        assertNull(AsyncTestContext.get(), "After uninstall, context must be null");
    }

    @Test
    void uninstallLeavesNoThreadLocalTrace() throws InterruptedException {
        AsyncTestConfig cfg = AsyncTestConfig.builder().build();
        AsyncTestContext ctx = new AsyncTestContext(cfg);
        AtomicBoolean leakDetected = new AtomicBoolean(false);
        CountDownLatch latch = new CountDownLatch(1);

        Thread t = new Thread(() -> {
            AsyncTestContext.install(ctx);
            AsyncTestContext.uninstall();
            // After uninstall the ThreadLocal must be absent
            if (AsyncTestContext.get() != null) leakDetected.set(true);
            latch.countDown();
        });
        t.start();
        latch.await();

        assertFalse(leakDetected.get(), "ThreadLocal must be cleaned up after uninstall");
    }

    // ---- #2253: a thread no run owns, opted in

    /** {@return what agentContext() answers on a fresh thread that no run owns} */
    private static AsyncTestContext seenFromAStranger() throws InterruptedException {
        AsyncTestContext[] seen = new AsyncTestContext[1];
        Thread stranger = new Thread(() -> seen[0] = AsyncTestContext.agentContext());
        stranger.start();
        stranger.join();
        return seen[0];
    }

    @Test
    void aThreadNoRunOwnsWorksForTheRunThatTookThemOnlyWhileItIsAlone() throws InterruptedException {
        AsyncTestContext ctx = new AsyncTestContext(AsyncTestConfig.builder().build());
        java.util.concurrent.atomic.AtomicBoolean alone = new java.util.concurrent.atomic.AtomicBoolean(true);
        assertNull(seenFromAStranger(), "nothing opted in");
        ctx.attributeUnownedThreads(alone::get, Thread.currentThread().threadId());
        try {
            assertSame(ctx, seenFromAStranger(), "opted in and alone: the stranger is the run's");
            boolean[] worker = {true};
            Thread stranger = new Thread(() -> worker[0] = AsyncTestContext.isWorkerOf(ctx));
            stranger.start();
            stranger.join();
            assertFalse(worker[0], "taken on, never a worker: its pool tasks are not the interrupt injection's (#2077)");
            assertNull(AsyncTestContext.agentContext(), "the runner's own thread is never a stranger");
            alone.set(false);
            assertNull(seenFromAStranger(), "another run overlapped: nothing more is attributed");
            alone.set(true);
        } finally {
            ctx.attributeUnownedThreads(null, Thread.currentThread().threadId());
        }
        assertNull(seenFromAStranger(), "stopped at the run's end");
    }

    @Test
    void aRunThatNoLongerTakesStrangersDoesNotStopTheOneThatDoes() throws InterruptedException {
        AsyncTestContext earlier = new AsyncTestContext(AsyncTestConfig.builder().build());
        AsyncTestContext later = new AsyncTestContext(AsyncTestConfig.builder().build());
        earlier.attributeUnownedThreads(() -> true, -1);
        later.attributeUnownedThreads(() -> true, -1);
        try {
            earlier.attributeUnownedThreads(null, -1);
            assertSame(later, seenFromAStranger(), "the earlier run's end leaves the later run's registration");
        } finally {
            later.attributeUnownedThreads(null, -1);
        }
        assertNull(seenFromAStranger());
    }

    @Test
    void aStrangersDeathIsNeverTheRunsEvenWhileItTakesStrangers() throws InterruptedException {
        AsyncTestContext ctx = new AsyncTestContext(AsyncTestConfig.builder().build());
        ctx.attributeUnownedThreads(() -> true, Thread.currentThread().threadId());
        BodyThreadFailures.install();
        try {
            Thread stranger = new Thread(() -> {
                throw new AssertionError("an assertion of some other test's thread");
            }, "stranger");
            stranger.start();
            stranger.join();
        } finally {
            BodyThreadFailures.uninstall();
            ctx.attributeUnownedThreads(null, Thread.currentThread().threadId());
        }
        assertEquals(List.of(), ctx.takeBodyThreadAssertions(),
                "the run never started that thread, so its death must not fail the run (BodyThreadFailures)");
    }

    @Test
    void theTestAuthorApiStillRefusesAStrangerWhileTheRunTakesStrangers() throws InterruptedException {
        AsyncTestContext ctx = new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build());
        ctx.attributeUnownedThreads(() -> true, Thread.currentThread().threadId());
        Throwable[] thrown = new Throwable[1];
        try {
            Thread stranger = new Thread(() -> {
                try {
                    AsyncTestContext.atomicityValidator();
                } catch (Throwable t) { // NOPMD AvoidCatchingThrowable - what the accessor threw is the result
                    thrown[0] = t;
                }
            });
            stranger.start();
            stranger.join();
        } finally {
            ctx.attributeUnownedThreads(null, Thread.currentThread().threadId());
        }
        assertInstanceOf(IllegalStateException.class, thrown[0], "an accessor outside any run must refuse");
        assertTrue(thrown[0].getMessage().contains("is not active"), thrown[0].getMessage());
    }
}
