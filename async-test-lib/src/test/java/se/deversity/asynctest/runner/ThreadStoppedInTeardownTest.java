package se.deversity.asynctest.runner;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.platform.testkit.engine.EngineTestKit;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestListener;
import se.deversity.asynctest.AsyncTestListenerRegistry;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.E2E;
import se.deversity.asynctest.FailOn;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

/**
 * A thread the body starts and the test class stops in {@code @AfterEach} is not leaked (#1576).
 *
 * <p>Analysis runs inside the test method, before JUnit calls {@code @AfterEach}, so a worker of a
 * fixture-owned pool that teardown stops read as "started but never terminated (still alive)", a
 * VERDICT at HIGH that failed the test under {@code failOn = HIGH}. The still-alive verdict now waits
 * for the test instance's {@code @AfterEach} methods, as an executor's "never shut down" does
 * (#996), and is reported then if the thread is still alive. The body records its thread as the
 * agent's woven {@code Thread.start} would, so the agent is not needed here.
 *
 * <p>A class that declares {@code @AfterAll} may stop the thread there, as a class-scoped server or
 * client does, so what is alive after {@code @AfterEach} is reported as a prompt and judged, and
 * gated, again once the class has finished (#2080). The fixtures that pin a real leak therefore
 * release their workers from the outer test, after the run, not in an {@code @AfterAll} of their own.
 */
@E2E
class ThreadStoppedInTeardownTest {

    private static final String DETECTOR = "ThreadLeakDetector";
    private static final Map<String, String> REPORTS = new ConcurrentHashMap<>();

    /** Starts a worker that waits for {@code stop}, and records it as the agent would. */
    static Thread startWorker(CountDownLatch stop, String name) {
        Thread worker = new Thread(() -> {
            try {
                stop.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, name);
        worker.setDaemon(true);
        AsyncTestContext.threadLeakDetector().recordThreadStart(worker, name);
        worker.start();
        return worker;
    }

    /** Starts a worker in the body and stops it in {@code @AfterEach}. */
    public static class StoppedInAfterEach {
        private final CountDownLatch stop = new CountDownLatch(1);
        private final List<Thread> workers = new CopyOnWriteArrayList<>();

        @AsyncTest(threads = 2, invocations = 3, includes = DetectorType.THREAD_LEAKS, failOn = FailOn.HIGH)
        void body() {
            workers.add(startWorker(stop, "fixture-worker"));
        }

        @AfterEach
        void stopTheWorkers() throws InterruptedException {
            stop.countDown();
            for (Thread worker : workers) {
                worker.join(2_000);
            }
        }
    }

    /** Starts a worker in the body that its {@code @AfterEach} leaves running. */
    public static class NeverStopped {
        static final CountDownLatch STOP = new CountDownLatch(1);

        @AsyncTest(threads = 1, invocations = 1, includes = DetectorType.THREAD_LEAKS)
        void body() {
            startWorker(STOP, "forgotten-worker");
        }

        @AfterEach
        void stopNothing() {
            // A teardown that forgets the worker.
        }
    }

    /** {@link NeverStopped} with a gate the finding's HIGH severity reaches. */
    public static class NeverStoppedUnderAGate {
        static final CountDownLatch STOP = new CountDownLatch(1);

        @AsyncTest(threads = 1, invocations = 1, includes = DetectorType.THREAD_LEAKS, failOn = FailOn.HIGH)
        void body() {
            startWorker(STOP, "forgotten-worker");
        }

        @AfterEach
        void stopNothing() {
            // A teardown that forgets the worker, so the gate applies after it.
        }
    }

    /** Starts a worker in the body of a class-scoped fixture that {@code @AfterAll} stops (#2080). */
    public static class StoppedInAfterAll {
        static final CountDownLatch STOP = new CountDownLatch(1);
        static final List<Thread> WORKERS = new CopyOnWriteArrayList<>();

        @AsyncTest(threads = 2, invocations = 3, includes = DetectorType.THREAD_LEAKS, failOn = FailOn.HIGH)
        void body() {
            WORKERS.add(startWorker(STOP, "class-fixture-worker"));
        }

        @AfterAll
        static void stopTheWorkers() throws InterruptedException {
            STOP.countDown();
            for (Thread worker : WORKERS) {
                worker.join(2_000);
            }
        }
    }

    /** Has an {@code @AfterAll}, but it leaves the body's worker running (#2080). */
    public static class NeverStoppedDespiteAnAfterAll {
        static final CountDownLatch STOP = new CountDownLatch(1);

        @AsyncTest(threads = 1, invocations = 1, includes = DetectorType.THREAD_LEAKS, failOn = FailOn.HIGH)
        void body() {
            startWorker(STOP, "forgotten-class-worker");
        }

        @AfterAll
        static void closeSomethingElse() {
            // A class teardown that forgets the worker.
        }
    }

    @Test
    @DisplayName("a thread stopped in @AfterEach is not reported, and does not fail failOn = HIGH")
    void stoppedInAfterEachIsSilent() {
        var results = run(StoppedInAfterEach.class);
        assertFalse(REPORTS.containsKey(DETECTOR),
                "the test class stopped its workers in @AfterEach, which JUnit runs after the test "
                        + "method and so after analysis. Report: " + REPORTS.get(DETECTOR));
        assertEquals(0, results.failed().count(), "a correct teardown failed the test: " + results.list());
    }

    @Test
    @DisplayName("a thread still alive after @AfterEach is reported")
    void neverStoppedIsReported() {
        try {
            run(NeverStopped.class);
        } finally {
            NeverStopped.STOP.countDown();
        }
        String report = REPORTS.get(DETECTOR);
        assertTrue(report != null && report.contains("forgotten-worker"),
                "nothing stopped the worker, so it outlives the test. Reports: " + REPORTS);
    }

    @Test
    @DisplayName("a held leak still fails the test at failOn once teardown has not stopped the thread")
    void theHeldLeakIsGated() {
        org.junit.platform.testkit.engine.Events results;
        try {
            results = run(NeverStoppedUnderAGate.class);
        } finally {
            NeverStoppedUnderAGate.STOP.countDown();
        }
        assertEquals(1, results.failed().count(),
                "the run passed its own gate before teardown, so the leak held past @AfterEach must "
                        + "apply failOn = HIGH itself: " + results.list());
        Throwable failure = results.failed().stream().findFirst()
                .flatMap(e -> e.getPayload(org.junit.platform.engine.TestExecutionResult.class))
                .flatMap(org.junit.platform.engine.TestExecutionResult::getThrowable).orElseThrow();
        assertTrue(failure.getMessage().contains("at or above failOn")
                && failure.getMessage().contains(DETECTOR), failure.getMessage());
    }

    @Test
    @DisplayName("a thread a class-scoped fixture stops in @AfterAll is not reported, and fails nothing (#2080)")
    void stoppedInAfterAllIsSilent() {
        var results = runAll(StoppedInAfterAll.class);
        String report = REPORTS.get(DETECTOR);
        assertTrue(report == null || report.contains(ConcurrencyRunner.AFTER_ALL_MAY_STOP),
                "the class stopped its workers in @AfterAll, so the only report may be the prompt"
                        + " made before it ran, never a verdict after it. Report: " + report);
        assertEquals(0, results.failed().count(), "a correct class teardown failed: " + results.list());
    }

    @Test
    @DisplayName("a thread still alive after @AfterAll is reported, and fails the class at failOn (#2080)")
    void neverStoppedDespiteAnAfterAllIsReportedAndGated() {
        org.junit.platform.testkit.engine.Events results;
        try {
            results = runAll(NeverStoppedDespiteAnAfterAll.class);
        } finally {
            NeverStoppedDespiteAnAfterAll.STOP.countDown();
        }
        String report = REPORTS.get(DETECTOR);
        assertTrue(report != null && report.contains("forgotten-class-worker")
                        && !report.contains(ConcurrencyRunner.AFTER_ALL_MAY_STOP),
                "nothing stopped the worker, so it is judged again after the class. Reports: " + REPORTS);
        assertEquals(1, results.failed().count(), "the leak must apply failOn = HIGH once the class has"
                + " finished: " + results.list());
        Throwable failure = results.failed().stream().findFirst()
                .flatMap(e -> e.getPayload(org.junit.platform.engine.TestExecutionResult.class))
                .flatMap(org.junit.platform.engine.TestExecutionResult::getThrowable).orElseThrow();
        assertTrue(failure.getMessage().contains("at or above failOn")
                && failure.getMessage().contains(DETECTOR), failure.getMessage());
    }

    private static org.junit.platform.testkit.engine.Events run(Class<?> fixture) {
        return capture(fixture).testEvents();
    }

    /** Test and container events: a verdict held until the class finishes fails the class. */
    private static org.junit.platform.testkit.engine.Events runAll(Class<?> fixture) {
        return capture(fixture).allEvents();
    }

    private static org.junit.platform.testkit.engine.EngineExecutionResults capture(Class<?> fixture) {
        REPORTS.clear();
        AsyncTestListener capture = new AsyncTestListener() {
            @Override
            public void onDetectorReport(String detectorName, String report) {
                REPORTS.put(detectorName, report);
            }
        };
        try (AsyncTestListenerRegistry.Registration r = AsyncTestListenerRegistry.registerScoped(capture)) {
            return EngineTestKit.engine("junit-jupiter").selectors(selectClass(fixture)).execute();
        }
    }
}
