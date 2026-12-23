package se.deversity.asynctest.runner;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.platform.testkit.engine.EngineTestKit;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestListener;
import se.deversity.asynctest.AsyncTestListenerRegistry;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestRunner;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.E2E;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.diagnostics.ExecutorShutdownDetector;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

/**
 * An executor the run created and the test class shuts down in {@code @AfterEach} is not leaked
 * (#996, item 3).
 *
 * <p>Analysis runs inside the test method, before JUnit calls {@code @AfterEach}, so a pool closed in
 * teardown used to read as never shut down. The "never shut down" verdict now waits until the test
 * instance's {@code @AfterEach} methods have run, and is reported then if the pool is still open.
 */
@E2E
class ExecutorClosedInTeardownTest {

    private static final String DETECTOR = "ExecutorShutdownDetector";
    private static final Map<String, String> REPORTS = new ConcurrentHashMap<>();

    /** Creates and declares a pool, submits one task, and leaves the pool open. */
    static ExecutorService openAPool() {
        ExecutorService pool = Executors.newFixedThreadPool(1);
        ExecutorShutdownDetector detector = AsyncTestContext.executorShutdownDetector();
        detector.recordExecutorCreated(pool, "teardown-pool");
        pool.submit(() -> { });
        detector.recordTaskSubmitted(pool);
        return pool;
    }

    /** Opens a pool in the body and shuts it down in {@code @AfterEach}. */
    public static class ClosedInAfterEach {
        static volatile ExecutorService pool;

        @AsyncTest(threads = 1, invocations = 1, includes = DetectorType.EXECUTOR_SHUTDOWN)
        void body() {
            pool = openAPool();
        }

        @AfterEach
        void closeThePool() throws InterruptedException {
            pool.shutdown();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    /**
     * Opens a pool in the body and never shuts it down, until the class is done. Its
     * {@code @AfterEach} closes nothing, so the verdict waits for teardown and is reported then.
     */
    public static class NeverClosed {
        static volatile ExecutorService pool;

        @AsyncTest(threads = 1, invocations = 1, includes = DetectorType.EXECUTOR_SHUTDOWN)
        void body() {
            pool = openAPool();
        }

        @AfterEach
        void closeNothing() {
            // A teardown that forgets the pool.
        }
    }

    /** {@link NeverClosed} with a gate the finding's MEDIUM severity reaches. */
    public static class NeverClosedUnderAGate {
        static volatile ExecutorService pool;

        @AsyncTest(threads = 1, invocations = 1, includes = DetectorType.EXECUTOR_SHUTDOWN,
                   failOn = FailOn.MEDIUM)
        void body() {
            pool = openAPool();
        }

        @AfterEach
        void closeNothing() {
            // A teardown that forgets the pool, so the gate applies after it.
        }
    }

    /** The enclosing class shuts the pool down in its {@code @AfterEach}, which runs for a {@code @Nested} test too. */
    public static class OuterClosesInAfterEach {
        static volatile ExecutorService pool;

        @AfterEach
        void closeThePool() throws InterruptedException {
            pool.shutdown();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }

        @Nested
        class Inner {
            @AsyncTest(threads = 1, invocations = 1, includes = DetectorType.EXECUTOR_SHUTDOWN,
                       failOn = FailOn.MEDIUM)
            void body() {
                pool = openAPool();
            }
        }
    }

    /** Has an {@code @AfterAll}, but it leaves the body's pool open (#2080). */
    public static class NeverClosedDespiteAnAfterAll {
        static volatile ExecutorService pool;

        @AsyncTest(threads = 1, invocations = 1, includes = DetectorType.EXECUTOR_SHUTDOWN,
                   failOn = FailOn.MEDIUM)
        void body() {
            pool = openAPool();
        }

        @AfterAll
        static void closeSomethingElse() {
            // A class teardown that forgets the pool.
        }
    }

    /**
     * {@link NeverClosedUnderAGate} under a timeout that runs the test on a thread of its own (#2087).
     * The run, and the verdict it holds for teardown, happen on that thread; {@code @AfterEach} and
     * the extension's judgement run on the test's own.
     */
    public static class NeverClosedOnATimeoutThread {
        static volatile ExecutorService pool;
        static volatile Thread ranOn;
        static volatile Thread tornDownOn;

        @BeforeEach
        void callerThread() {
            // The interceptor runs on the timeout's thread and its workers on their own, so the
            // thread that runs @BeforeEach and @AfterEach is the one to compare with.
            tornDownOn = Thread.currentThread();
        }

        @AsyncTest(threads = 1, invocations = 1, includes = DetectorType.EXECUTOR_SHUTDOWN,
                   failOn = FailOn.MEDIUM)
        @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
        void body() {
            pool = openAPool();
        }

        @AfterEach
        void closeNothing() {
            // A teardown that forgets the pool.
        }
    }

    /**
     * Opens a pool and then fails, while a run nested on the test's own thread starts and ends, as the
     * linearizability shrink's probe runs do. The nested run must not take the place of this run's
     * held verdict (#2087 review).
     */
    public static class NeverClosedPastANestedRun {
        static volatile ExecutorService pool;

        @AsyncTest(threads = 1, invocations = 1, includes = DetectorType.EXECUTOR_SHUTDOWN)
        void body() {
            pool = openAPool();
            throw new IllegalStateException("the body fails once its pool is open");
        }

        @AfterEach
        void closeNothing() {
            // A teardown that forgets the pool.
        }
    }

    /**
     * {@link NeverClosedOnATimeoutThread} whose timeout fires: the run outlives it, so JUnit moves on to
     * {@code @AfterEach} while the run still holds its verdict on the abandoned thread (#2089).
     */
    public static class NeverClosedPastAFiredTimeout {
        static volatile ExecutorService pool;

        static volatile boolean tornDown;

        @AsyncTest(threads = 1, invocations = 1, includes = DetectorType.EXECUTOR_SHUTDOWN)
        @Timeout(value = 2, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
        void body() {
            pool = openAPool();
            // Until @AfterEach has run, so the timeout has fired and JUnit moved on without this
            // thread, then a little longer, whether or not the timeout interrupts; capped.
            long cap = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (!tornDown && System.nanoTime() < cap) {
                Thread.onSpinWait();
            }
            long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(300);
            while (System.nanoTime() < until) {
                Thread.onSpinWait();
            }
        }

        @AfterEach
        void closeNothing() {
            tornDown = true; // a teardown that forgets the pool
        }
    }

    /** {@link ClosedInAfterEach} under a timeout that runs the test on a thread of its own (#2087). */
    public static class ClosedInAfterEachOnATimeoutThread {
        static volatile ExecutorService pool;

        @AsyncTest(threads = 1, invocations = 1, includes = DetectorType.EXECUTOR_SHUTDOWN,
                   failOn = FailOn.MEDIUM)
        @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
        void body() {
            pool = openAPool();
        }

        @AfterEach
        void closeThePool() throws InterruptedException {
            pool.shutdown();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    /** Opens a class-scoped pool in the body and shuts it down in {@code @AfterAll} (#2080). */
    public static class ClosedInAfterAll {
        static volatile ExecutorService pool;

        @AsyncTest(threads = 1, invocations = 1, includes = DetectorType.EXECUTOR_SHUTDOWN,
                   failOn = FailOn.MEDIUM)
        void body() {
            pool = openAPool();
        }

        @AfterAll
        static void closeThePool() {
            pool.shutdown();
        }
    }

    @Test
    @DisplayName("a held verdict still fails the test at failOn once teardown has not closed the pool")
    void theHeldVerdictIsGated() {
        REPORTS.clear();
        org.junit.platform.testkit.engine.Events results;
        try {
            results = EngineTestKit.engine("junit-jupiter").selectors(selectClass(NeverClosedUnderAGate.class))
                    .execute().testEvents();
        } finally {
            NeverClosedUnderAGate.pool.shutdownNow(); // not in an @AfterAll of its own: that would be a class-scoped close (#2080)
        }
        assertTrue(results.failed().count() == 1,
                "the run passed its own gate before teardown, so the verdict held past @AfterEach "
                        + "must apply failOn = MEDIUM itself: " + results.list());
        Throwable failure = results.failed().stream().findFirst()
                .flatMap(e -> e.getPayload(org.junit.platform.engine.TestExecutionResult.class))
                .flatMap(org.junit.platform.engine.TestExecutionResult::getThrowable).orElseThrow();
        assertTrue(failure.getMessage().contains("at or above failOn")
                        && failure.getMessage().contains(DETECTOR), failure.getMessage());
    }

    @Test
    @DisplayName("a held verdict is judged when a SEPARATE_THREAD timeout ran the test on another thread (#2087)")
    void theHeldVerdictSurvivesASeparateTimeoutThread() {
        REPORTS.clear();
        org.junit.platform.testkit.engine.Events results;
        try {
            results = EngineTestKit.engine("junit-jupiter").selectors(selectClass(NeverClosedOnATimeoutThread.class))
                    .execute().testEvents();
        } finally {
            if (NeverClosedOnATimeoutThread.pool != null) {
                NeverClosedOnATimeoutThread.pool.shutdownNow();
            }
        }
        assertTrue(results.failed().count() == 1,
                "the run held its verdict on the timeout's thread, and teardown is judged on the test's "
                        + "own; the pool is still open, so failOn = MEDIUM must fail the test: " + results.list());
        Throwable failure = results.failed().stream().findFirst()
                .flatMap(e -> e.getPayload(org.junit.platform.engine.TestExecutionResult.class))
                .flatMap(org.junit.platform.engine.TestExecutionResult::getThrowable).orElseThrow();
        assertTrue(failure.getMessage().contains("at or above failOn")
                        && failure.getMessage().contains(DETECTOR), failure.getMessage());
    }

    @Test
    @DisplayName("a held verdict is still reported when a SEPARATE_THREAD timeout fires before the run ends (#2089)")
    void theHeldVerdictSurvivesAFiredTimeout() {
        REPORTS.clear();
        AsyncTestListener capture = new AsyncTestListener() {
            @Override
            public void onDetectorReport(String detectorName, String report) {
                REPORTS.put(detectorName, report);
            }
        };
        NeverClosedPastAFiredTimeout.tornDown = false;
        org.junit.platform.testkit.engine.Events results;
        try (AsyncTestListenerRegistry.Registration r = AsyncTestListenerRegistry.registerScoped(capture)) {
            results = EngineTestKit.engine("junit-jupiter").selectors(selectClass(NeverClosedPastAFiredTimeout.class))
                    .execute().testEvents();
        } finally {
            if (NeverClosedPastAFiredTimeout.pool != null) {
                NeverClosedPastAFiredTimeout.pool.shutdownNow();
            }
        }
        assertTrue(results.failed().count() == 1, "the 2 s timeout fails the test: " + results.list());
        String report = REPORTS.get(DETECTOR);
        assertTrue(report != null && report.contains("teardown-pool"),
                "afterEach ran while the run was still in its body; it must wait for the run's judgement"
                        + " rather than find none and drop the never-shut-down verdict: " + REPORTS);
    }

    @Test
    @DisplayName("a SEPARATE_THREAD timeout runs the interceptor on another thread than teardown (#2087)")
    void theTimeoutFixtureRunsOnAThreadOfItsOwn() {
        NeverClosedOnATimeoutThread.ranOn = null;
        AsyncTestListener seeRun = new AsyncTestListener() {
            @Override
            public void onInvocationStarted(int round, int threads) {
                NeverClosedOnATimeoutThread.ranOn = Thread.currentThread();
            }
        };
        try (AsyncTestListenerRegistry.Registration r = AsyncTestListenerRegistry.registerScoped(seeRun)) {
            EngineTestKit.engine("junit-jupiter").selectors(selectClass(NeverClosedOnATimeoutThread.class)).execute();
        } finally {
            if (NeverClosedOnATimeoutThread.pool != null) {
                NeverClosedOnATimeoutThread.pool.shutdownNow();
            }
        }
        assertTrue(NeverClosedOnATimeoutThread.ranOn != null && NeverClosedOnATimeoutThread.tornDownOn != null
                        && NeverClosedOnATimeoutThread.ranOn != NeverClosedOnATimeoutThread.tornDownOn,
                "the case above covers the hand-off only while the run and teardown are on different threads: ran on "
                        + NeverClosedOnATimeoutThread.ranOn + ", torn down on " + NeverClosedOnATimeoutThread.tornDownOn);
    }

    @Test
    @DisplayName("a run nested on the test's thread does not take the place of its held verdict (#2087 review)")
    void aNestedRunDoesNotTakeTheHeldVerdict() {
        AtomicBoolean nested = new AtomicBoolean();
        AtomicReference<Throwable> nestedFailure = new AtomicReference<>();
        AsyncTestListener nestOnce = new AsyncTestListener() {
            @Override
            public void onInvocationStarted(int round, int threads) {
                if (!nested.getAndSet(true)) {
                    try {
                        AsyncTestRunner.run(AsyncTestConfig.builder().threads(1).invocations(1)
                                .includes(new DetectorType[] {DetectorType.EXECUTOR_SHUTDOWN})
                                .licenseMockMode(true).build(), () -> { });
                    } catch (Throwable t) { // NOPMD - checked below
                        nestedFailure.set(t);
                    }
                }
            }
        };
        try (AsyncTestListenerRegistry.Registration r = AsyncTestListenerRegistry.registerScoped(nestOnce)) {
            run(NeverClosedPastANestedRun.class);
        } finally {
            if (NeverClosedPastANestedRun.pool != null) {
                NeverClosedPastANestedRun.pool.shutdownNow();
            }
        }
        assertTrue(nested.get() && nestedFailure.get() == null, "the nested run must have run cleanly: " + nestedFailure.get());
        String report = REPORTS.get(DETECTOR);
        assertTrue(report != null && report.contains("teardown-pool"),
                "the body failed with its pool open, so the pool is judged after @AfterEach. Reports: " + REPORTS);
    }

    @Test
    @DisplayName("a pool @AfterEach shuts down fails nothing when a SEPARATE_THREAD timeout ran the test (#2087)")
    void closedInAfterEachOnATimeoutThreadIsSilent() {
        org.junit.platform.testkit.engine.Events results = EngineTestKit.engine("junit-jupiter")
                .selectors(selectClass(ClosedInAfterEachOnATimeoutThread.class)).execute().allEvents();
        assertTrue(results.failed().count() == 0, "@AfterEach shut the pool down: " + results.list());
    }

    @Test
    @DisplayName("a pool shut down in @AfterEach is not reported as leaked")
    void closedInAfterEachIsSilent() {
        run(ClosedInAfterEach.class);
        assertFalse(REPORTS.containsKey(DETECTOR),
                "the test class shut the pool down in @AfterEach, which JUnit runs after the test "
                        + "method and so after analysis. Report: " + REPORTS.get(DETECTOR));
    }

    @Test
    @DisplayName("a pool the enclosing class's @AfterEach shuts down is not reported for a @Nested test (#2080)")
    void closedInTheEnclosingAfterEachIsSilent() {
        REPORTS.clear();
        AsyncTestListener capture = new AsyncTestListener() {
            @Override
            public void onDetectorReport(String detectorName, String report) {
                REPORTS.put(detectorName, report);
            }
        };
        org.junit.platform.testkit.engine.Events events;
        try (AsyncTestListenerRegistry.Registration r = AsyncTestListenerRegistry.registerScoped(capture)) {
            events = EngineTestKit.engine("junit-jupiter").selectors(selectClass(OuterClosesInAfterEach.class))
                    .execute().allEvents();
        }
        assertFalse(REPORTS.containsKey(DETECTOR), "the enclosing @AfterEach shut the pool down: " + REPORTS.get(DETECTOR));
        assertTrue(events.failed().count() == 0, "a correct enclosing teardown failed: " + events.list());
    }

    @Test
    @DisplayName("a pool still open after @AfterEach is reported")
    void neverClosedIsReported() {
        try {
            run(NeverClosed.class);
        } finally {
            NeverClosed.pool.shutdownNow();
        }
        String report = REPORTS.get(DETECTOR);
        assertTrue(report != null && report.contains("teardown-pool"),
                "nothing shut the pool down, so it leaks past the test. Reports: " + REPORTS);
    }

    @Test
    @DisplayName("a class-scoped pool shut down in @AfterAll is not reported, and fails nothing (#2080)")
    void closedInAfterAllIsSilent() {
        REPORTS.clear();
        AsyncTestListener capture = new AsyncTestListener() {
            @Override
            public void onDetectorReport(String detectorName, String report) {
                REPORTS.put(detectorName, report);
            }
        };
        org.junit.platform.testkit.engine.Events events;
        try (AsyncTestListenerRegistry.Registration r = AsyncTestListenerRegistry.registerScoped(capture)) {
            events = EngineTestKit.engine("junit-jupiter").selectors(selectClass(ClosedInAfterAll.class))
                    .execute().allEvents();
        }
        String report = REPORTS.get(DETECTOR);
        assertTrue(report == null || report.contains(ConcurrencyRunner.AFTER_ALL_MAY_STOP),
                "the class shut its pool down in @AfterAll, so only the prompt before it may be reported: "
                        + report);
        assertTrue(events.failed().count() == 0, "a correct class teardown failed: " + events.list());
    }

    @Test
    @DisplayName("a pool still open after @AfterAll is reported, and fails the class at failOn (#2080)")
    void neverClosedDespiteAnAfterAllIsReportedAndGated() {
        REPORTS.clear();
        AsyncTestListener capture = new AsyncTestListener() {
            @Override
            public void onDetectorReport(String detectorName, String report) {
                REPORTS.put(detectorName, report);
            }
        };
        org.junit.platform.testkit.engine.Events events;
        try (AsyncTestListenerRegistry.Registration r = AsyncTestListenerRegistry.registerScoped(capture)) {
            events = EngineTestKit.engine("junit-jupiter").selectors(selectClass(NeverClosedDespiteAnAfterAll.class))
                    .execute().allEvents();
        } finally {
            NeverClosedDespiteAnAfterAll.pool.shutdownNow();
        }
        String report = REPORTS.get(DETECTOR);
        assertTrue(report != null && report.contains("teardown-pool")
                        && !report.contains(ConcurrencyRunner.AFTER_ALL_MAY_STOP),
                "nothing closed the pool, so it is judged again after the class: " + REPORTS);
        assertTrue(events.failed().count() == 1 && events.failed().stream().allMatch(e -> e.getTestDescriptor().isContainer()),
                "the leak must fail the class at failOn = MEDIUM: " + events.list());
    }

    private static void run(Class<?> fixture) {
        REPORTS.clear();
        AsyncTestListener capture = new AsyncTestListener() {
            @Override
            public void onDetectorReport(String detectorName, String report) {
                REPORTS.put(detectorName, report);
            }
        };
        try (AsyncTestListenerRegistry.Registration r = AsyncTestListenerRegistry.registerScoped(capture)) {
            EngineTestKit.engine("junit-jupiter").selectors(selectClass(fixture)).execute();
        }
    }
}
