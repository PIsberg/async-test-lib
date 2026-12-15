package se.deversity.asynctest.runner;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.platform.testkit.engine.EngineTestKit;
import org.junit.platform.testkit.engine.Events;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

/**
 * A coroutine launched in a scope the test class cancels in teardown is not a leak (#2193).
 *
 * <p>Analysis runs inside the test method, before JUnit calls {@code @AfterEach} and
 * {@code @AfterAll}, so a class-scoped {@code CoroutineScope} cancelled there read as "still active
 * when the run ended", a HIGH that failed the test under {@code failOn = HIGH}. The verdict now
 * waits for teardown, as {@code THREAD_LEAKS} does (#1576, #2080). The jobs are stand-ins with a
 * public {@code isActive()}, the only thing the detector reads, so Kotlin is not needed here.
 */
@E2E
class CoroutineCancelledInTeardownTest {

    private static final String DETECTOR = "UnstructuredCoroutineLeakDetector";
    private static final Map<String, String> REPORTS = new ConcurrentHashMap<>();

    /** A launched coroutine's Job: active until cancelled. */
    public static final class FakeJob {
        private final String name;
        private volatile boolean active = true;

        FakeJob(String name) {
            this.name = name;
        }

        public boolean isActive() {
            return active;
        }

        void cancel() {
            active = false;
        }

        @Override
        public String toString() {
            return name + "{Active}";
        }
    }

    /** Launches a coroutine in the body and records it, as the woven launch does. */
    static FakeJob launch(String site) {
        FakeJob job = new FakeJob(site);
        AsyncTestContext.unstructuredCoroutineLeakDetector().recordLaunched(job, site);
        return job;
    }

    /** Launches in the body and cancels the scope in {@code @AfterEach}. */
    public static class CancelledInAfterEach {
        private final List<FakeJob> scope = new CopyOnWriteArrayList<>();

        @AsyncTest(threads = 2, invocations = 3, includes = DetectorType.UNSTRUCTURED_COROUTINE_LEAK,
                failOn = FailOn.HIGH)
        void body() {
            scope.add(launch("scopedRefresh"));
        }

        @AfterEach
        void cancelTheScope() {
            scope.forEach(FakeJob::cancel);
        }
    }

    /** Launches in the body into a class-scoped scope cancelled in {@code @AfterAll}. */
    public static class CancelledInAfterAll {
        static final List<FakeJob> SCOPE = new CopyOnWriteArrayList<>();

        @AsyncTest(threads = 2, invocations = 1, includes = DetectorType.UNSTRUCTURED_COROUTINE_LEAK,
                failOn = FailOn.HIGH)
        void body() {
            SCOPE.add(launch("classScopedRefresh"));
        }

        @AfterAll
        static void cancelTheScope() {
            SCOPE.forEach(FakeJob::cancel);
        }
    }

    /** Launches into GlobalScope and cancels nothing. */
    public static class NeverCancelled {
        static final List<FakeJob> LEFT = new CopyOnWriteArrayList<>();

        @AsyncTest(threads = 1, invocations = 1, includes = DetectorType.UNSTRUCTURED_COROUTINE_LEAK,
                failOn = FailOn.HIGH)
        void body() {
            LEFT.add(launch("globalRefresh"));
        }

        @AfterEach
        void cancelNothing() {
            // A teardown that forgets the coroutine.
        }
    }

    @Test
    @DisplayName("a coroutine whose scope @AfterEach cancels is not reported, and does not fail failOn = HIGH")
    void cancelledInAfterEachIsSilent() {
        Events results = run(CancelledInAfterEach.class);
        assertFalse(REPORTS.containsKey(DETECTOR),
                "the test class cancelled its scope in @AfterEach, which JUnit runs after analysis. Report: "
                        + REPORTS.get(DETECTOR));
        assertEquals(0, results.failed().count(), "a correct teardown failed the test: " + results.list());
    }

    @Test
    @DisplayName("a coroutine whose class-scoped scope @AfterAll cancels is only a prompt, and fails nothing")
    void cancelledInAfterAllIsAPrompt() {
        Events results = run(CancelledInAfterAll.class);
        String report = REPORTS.get(DETECTOR);
        assertTrue(report != null && report.contains(ConcurrencyRunner.AFTER_ALL_MAY_STOP),
                "active after @AfterEach, the coroutine is a prompt that @AfterAll may still cancel; the last"
                        + " report must be that prompt, never a judgement after @AfterAll: " + report);
        assertEquals(0, results.failed().count(), "a correct class teardown failed: " + results.list());
    }

    @Test
    @DisplayName("a coroutine still active after teardown is reported, and fails failOn = HIGH")
    void neverCancelledIsReportedAndGated() {
        Events results;
        try {
            results = run(NeverCancelled.class);
        } finally {
            NeverCancelled.LEFT.forEach(FakeJob::cancel);
        }
        String report = REPORTS.get(DETECTOR);
        assertTrue(report != null && report.contains("globalRefresh") && report.contains("the test's teardown"),
                "nothing cancelled the coroutine, so it outlives the test. Reports: " + REPORTS);
        assertEquals(1, results.failed().count(),
                "the held finding must apply failOn = HIGH once teardown has run: " + results.list());
    }

    private static Events run(Class<?> fixture) {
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
