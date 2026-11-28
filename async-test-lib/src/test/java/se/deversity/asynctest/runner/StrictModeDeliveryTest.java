package se.deversity.asynctest.runner;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.testkit.engine.EngineTestKit;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestListener;
import se.deversity.asynctest.AsyncTestListenerRegistry;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.E2E;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.report.StrictModeListener;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

/**
 * {@link StrictModeListener} fails the test for a finding without hiding anything else (#1579).
 *
 * <p>It throws an {@code AssertionError} from {@code onDetectorReport}, and the runner let that
 * error leave the loop that delivers reports. Listeners registered after it got nothing, the
 * reports after the first were neither delivered nor printed, and on a run that had already
 * failed or timed out the strict error replaced the run's own failure. Delivery now continues;
 * the strict error is thrown once delivery is done, and on a failed or timed-out run it is attached
 * to the run's own failure as suppressed.
 */
@E2E
class StrictModeDeliveryTest {

    static final CountDownLatch RELEASE = new CountDownLatch(1);

    /** Draws two reports: a race on a field, and a thread left running past the run. */
    static void twoFindings(Object owner) {
        AsyncTestContext.get().sharedRaceConditionDetector().recordFieldWrite(owner, "counter");
        Thread parked = new Thread(() -> {
            try {
                RELEASE.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "parked-worker");
        parked.setDaemon(true);
        AsyncTestContext.threadLeakDetector().recordThreadStart(parked, "parked-worker");
        parked.start();
    }

    /** Passes on its own; the two findings are its only problem. */
    public static class TwoReports {
        @AsyncTest(threads = 2, invocations = 2, failOn = FailOn.NONE,
                   includes = {DetectorType.RACE_CONDITIONS, DetectorType.THREAD_LEAKS})
        void body() {
            twoFindings(this);
        }
    }

    /** Fails on its own, after drawing a finding. */
    public static class FailingBody {
        @AsyncTest(threads = 2, invocations = 1, failOn = FailOn.NONE, includes = DetectorType.RACE_CONDITIONS)
        void body() {
            AsyncTestContext.get().sharedRaceConditionDetector().recordFieldWrite(this, "counter");
            throw new IllegalStateException("the real failure");
        }
    }

    /** Times out on its own, after drawing a finding. */
    public static class TimedOutBody {
        @AsyncTest(threads = 2, invocations = 1, failOn = FailOn.NONE, timeoutMs = 500,
                   includes = DetectorType.RACE_CONDITIONS)
        void body() throws InterruptedException {
            AsyncTestContext.get().sharedRaceConditionDetector().recordFieldWrite(this, "counter");
            Thread.sleep(5_000);
        }
    }

    @AfterAll
    static void releaseTheThreads() {
        RELEASE.countDown();
    }

    /** Records the detectors whose reports it is handed. */
    static final class Recorder implements AsyncTestListener {
        final List<String> detectors = new CopyOnWriteArrayList<>();

        @Override
        public void onDetectorReport(String detectorName, String report) {
            detectors.add(detectorName);
        }
    }

    @Test
    @DisplayName("every report reaches every listener, those registered after the strict one included")
    void deliveryIsNotCutShort() {
        Recorder before = new Recorder();
        Recorder after = new Recorder();
        Throwable failure = run(TwoReports.class, before, after);

        List<String> both = List.of("RaceConditionDetector", "ThreadLeakDetector");
        assertTrue(before.detectors.containsAll(both), "listener before strict mode: " + before.detectors);
        assertTrue(after.detectors.containsAll(both), "listener after strict mode: " + after.detectors);
        assertTrue(failure.getMessage().startsWith("[async-test strict mode]"),
                "strict mode still fails the run for its findings: " + failure);
        assertEquals(1, failure.getSuppressed().length,
                "one strict error per report, the first thrown, the second suppressed: " + failure);
    }

    @Test
    @DisplayName("a body's own failure stays the failure, the strict error suppressed on it")
    void aBodyFailureIsKept() {
        Throwable failure = run(FailingBody.class, new Recorder(), new Recorder());

        assertTrue(failure.getMessage().contains("the real failure"),
                "the body threw IllegalStateException; the strict error replaced it: " + failure);
        assertTrue(Arrays.stream(failure.getSuppressed())
                        .anyMatch(s -> String.valueOf(s.getMessage()).startsWith("[async-test strict mode]")),
                "the strict error rides along, suppressed: " + Arrays.toString(failure.getSuppressed()));
    }

    @Test
    @DisplayName("a timeout stays the failure, the strict error suppressed on it")
    void aTimeoutIsKept() {
        Throwable failure = run(TimedOutBody.class, new Recorder(), new Recorder());

        assertTrue(failure instanceof ConcurrencyRunner.RoundTimeoutError,
                "the round timed out; the strict error replaced the timeout: " + failure);
        assertTrue(Arrays.stream(failure.getSuppressed())
                        .anyMatch(s -> String.valueOf(s.getMessage()).startsWith("[async-test strict mode]")),
                "the strict error rides along, suppressed: " + Arrays.toString(failure.getSuppressed()));
    }

    /** Runs {@code fixture} with {@code before}, a strict-mode listener and {@code after}, and {@return its failure} */
    private static Throwable run(Class<?> fixture, Recorder before, Recorder after) {
        try (AsyncTestListenerRegistry.Registration a = AsyncTestListenerRegistry.registerScoped(before);
             AsyncTestListenerRegistry.Registration s = AsyncTestListenerRegistry.registerScoped(new StrictModeListener());
             AsyncTestListenerRegistry.Registration b = AsyncTestListenerRegistry.registerScoped(after)) {
            var failed = EngineTestKit.engine("junit-jupiter").selectors(selectClass(fixture)).execute()
                    .testEvents().failed();
            assertEquals(1, failed.count(), "the fixture must fail exactly once");
            return failed.stream().findFirst()
                    .flatMap(e -> e.getPayload(TestExecutionResult.class))
                    .flatMap(TestExecutionResult::getThrowable).orElseThrow();
        }
    }
}
