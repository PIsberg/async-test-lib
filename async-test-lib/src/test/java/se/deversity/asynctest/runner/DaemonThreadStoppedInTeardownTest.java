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
 * A non-daemon thread the body starts and the test class stops in {@code @AfterEach} is not a
 * hygiene finding (#1601), as it is not a leak (#1576).
 *
 * <p>Analysis runs inside the test method, before JUnit calls {@code @AfterEach}, so a non-daemon
 * worker of a fixture-owned pool or timer that teardown stops (Jetty's {@code QueuedThreadPool},
 * Netty's {@code HashedWheelTimer}) read as "non-daemon and still alive at analysis time", a
 * VERDICT at MEDIUM that failed the test under {@code failOn = MEDIUM}. The verdict now waits for
 * the test instance's {@code @AfterEach} methods and is reported then if the thread is still alive.
 * The body records its thread as {@code recordThread} by hand, so the agent is not needed here.
 */
@E2E
class DaemonThreadStoppedInTeardownTest {

    private static final String DETECTOR = "DaemonThreadHygieneDetector";
    private static final Map<String, String> REPORTS = new ConcurrentHashMap<>();

    /** Starts a non-daemon worker that waits for {@code stop}, and records it. */
    static Thread startWorker(CountDownLatch stop, String name) {
        Thread worker = new Thread(() -> {
            try {
                stop.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, name);
        worker.setDaemon(false); // a JDK pool's thread factory does the same
        AsyncTestContext.daemonThreadHygieneDetector().recordThread(worker, name);
        worker.start();
        return worker;
    }

    /** Starts a worker in the body and stops it in {@code @AfterEach}. */
    public static class StoppedInAfterEach {
        private final CountDownLatch stop = new CountDownLatch(1);
        private final List<Thread> workers = new CopyOnWriteArrayList<>();

        @AsyncTest(threads = 2, invocations = 3, includes = DetectorType.DAEMON_THREAD_HYGIENE,
                failOn = FailOn.MEDIUM)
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

        @AsyncTest(threads = 1, invocations = 1, includes = DetectorType.DAEMON_THREAD_HYGIENE)
        void body() {
            startWorker(STOP, "forgotten-worker");
        }

        @AfterEach
        void stopNothing() {
            // A teardown that forgets the worker.
        }

    }

    /** {@link NeverStopped} with a gate the finding's MEDIUM severity reaches. */
    public static class NeverStoppedUnderAGate {
        static final CountDownLatch STOP = new CountDownLatch(1);

        @AsyncTest(threads = 1, invocations = 1, includes = DetectorType.DAEMON_THREAD_HYGIENE,
                failOn = FailOn.MEDIUM)
        void body() {
            startWorker(STOP, "forgotten-worker");
        }

        @AfterEach
        void stopNothing() {
            // A teardown that forgets the worker, so the gate applies after it.
        }

    }

    /** Starts a class-scoped worker in the body and stops it in {@code @AfterAll} (#2080). */
    public static class StoppedInAfterAll {
        static final CountDownLatch STOP = new CountDownLatch(1);
        static final List<Thread> WORKERS = new CopyOnWriteArrayList<>();

        @AsyncTest(threads = 2, invocations = 1, includes = DetectorType.DAEMON_THREAD_HYGIENE,
                failOn = FailOn.MEDIUM)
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

    @Test
    @DisplayName("a non-daemon thread stopped in @AfterAll is only a prompt, and fails nothing (#2080)")
    void stoppedInAfterAllIsAPrompt() {
        REPORTS.clear();
        AsyncTestListener capture = new AsyncTestListener() {
            @Override
            public void onDetectorReport(String detectorName, String report) {
                REPORTS.put(detectorName, report);
            }
        };
        org.junit.platform.testkit.engine.Events events;
        try (AsyncTestListenerRegistry.Registration r = AsyncTestListenerRegistry.registerScoped(capture)) {
            events = EngineTestKit.engine("junit-jupiter").selectors(selectClass(StoppedInAfterAll.class))
                    .execute().allEvents();
        }
        String report = REPORTS.get(DETECTOR);
        assertTrue(report != null && report.contains(ConcurrencyRunner.AFTER_ALL_MAY_STOP),
                "alive after @AfterEach, the worker is a prompt that @AfterAll may stop; the last report"
                        + " must be that prompt, never a judgement after @AfterAll: " + report);
        assertEquals(0, events.failed().count(), "a correct class teardown failed: " + events.list());
    }

    @Test
    @DisplayName("a non-daemon thread stopped in @AfterEach is not reported, and does not fail failOn = MEDIUM")
    void stoppedInAfterEachIsSilent() {
        var results = run(StoppedInAfterEach.class);
        assertFalse(REPORTS.containsKey(DETECTOR),
                "the test class stopped its workers in @AfterEach, which JUnit runs after the test "
                        + "method and so after analysis. Report: " + REPORTS.get(DETECTOR));
        assertEquals(0, results.failed().count(), "a correct teardown failed the test: " + results.list());
    }

    @Test
    @DisplayName("a non-daemon thread still alive after @AfterEach is reported")
    void neverStoppedIsReported() {
        try {
            run(NeverStopped.class);
        } finally {
            NeverStopped.STOP.countDown(); // not in an @AfterAll of its own: that would be a class-scoped stop (#2080)
        }
        String report = REPORTS.get(DETECTOR);
        assertTrue(report != null && report.contains("forgotten-worker"),
                "nothing stopped the worker, so it outlives the test. Reports: " + REPORTS);
    }

    @Test
    @DisplayName("a held hygiene finding still fails the test at failOn once teardown has not stopped the thread")
    void theHeldFindingIsGated() {
        org.junit.platform.testkit.engine.Events results;
        try {
            results = run(NeverStoppedUnderAGate.class);
        } finally {
            NeverStoppedUnderAGate.STOP.countDown();
        }
        assertEquals(1, results.failed().count(),
                "the run passed its own gate before teardown, so the finding held past @AfterEach must "
                        + "apply failOn = MEDIUM itself: " + results.list());
        Throwable failure = results.failed().stream().findFirst()
                .flatMap(e -> e.getPayload(org.junit.platform.engine.TestExecutionResult.class))
                .flatMap(org.junit.platform.engine.TestExecutionResult::getThrowable).orElseThrow();
        assertTrue(failure.getMessage().contains("at or above failOn")
                && failure.getMessage().contains(DETECTOR), failure.getMessage());
    }

    private static org.junit.platform.testkit.engine.Events run(Class<?> fixture) {
        REPORTS.clear();
        AsyncTestListener capture = new AsyncTestListener() {
            @Override
            public void onDetectorReport(String detectorName, String report) {
                REPORTS.put(detectorName, report);
            }
        };
        try (AsyncTestListenerRegistry.Registration r = AsyncTestListenerRegistry.registerScoped(capture)) {
            return EngineTestKit.engine("junit-jupiter").selectors(selectClass(fixture)).execute().testEvents();
        }
    }
}
