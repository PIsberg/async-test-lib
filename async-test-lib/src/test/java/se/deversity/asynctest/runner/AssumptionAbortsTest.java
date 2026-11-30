package se.deversity.asynctest.runner;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.platform.testkit.engine.EngineTestKit;
import org.junit.platform.testkit.engine.EventStatistics;
import org.opentest4j.TestAbortedException;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestRunner;
import se.deversity.asynctest.BeforeEachInvocation;
import se.deversity.asynctest.E2E;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

/**
 * A failed assumption in an {@code @AsyncTest} aborts the test, as it does in a {@code @Test}
 * (#1578). Each worker's {@code TestAbortedException} was collected like any failure and wrapped
 * in an {@code AssertionError}, so a test guarded by {@code assumeTrue(isLinux())} went red on
 * the machines the assumption was written for.
 */
@E2E
class AssumptionAbortsTest {

    /** Every worker's assumption fails. */
    public static class AssumedAway {
        @AsyncTest(threads = 2, invocations = 2)
        void body() {
            Assumptions.assumeTrue(false, "not on this platform");
        }
    }

    /** One worker's assumption fails and another's assertion does: a real failure. */
    public static class AbortAndFailure {
        private final AtomicInteger arrivals = new AtomicInteger();

        @AsyncTest(threads = 2, invocations = 1)
        void body() {
            if (arrivals.getAndIncrement() == 0) {
                Assumptions.assumeTrue(false, "not here");
            }
            throw new AssertionError("a real failure");
        }
    }

    /** The assumption sits in the per-invocation setup hook. */
    public static class AssumedAwayInAHook {
        @BeforeEachInvocation
        void onlyOnLinux() {
            Assumptions.assumeTrue(false, "not on this platform");
        }

        @AsyncTest(threads = 2, invocations = 2)
        void body() {
            // Never reached.
        }
    }

    /** The assumption sits in the per-invocation teardown hook, after a passing round. */
    public static class AssumedAwayInAnAfterHook {
        @se.deversity.asynctest.AfterEachInvocation
        void onlyOnLinux() {
            Assumptions.assumeTrue(false, "not on this platform");
        }

        @AsyncTest(threads = 2, invocations = 2)
        void body() {
            // Passes.
        }
    }

    @Test
    @DisplayName("a failed assumption in @AfterEachInvocation after a passing round aborts the test")
    void anAfterHookAssumptionAborts() {
        statsOf(AssumedAwayInAnAfterHook.class, stats -> stats.started(1).aborted(1).failed(0));
    }

    @Test
    @DisplayName("a failed assumption in the body aborts the test instead of failing it")
    void aBodyAssumptionAborts() {
        statsOf(AssumedAway.class, stats -> stats.started(1).aborted(1).failed(0).succeeded(0));
    }

    @Test
    @DisplayName("an aborted run tells no listener that it failed")
    void anAbortIsNoFailureEvent() {
        java.util.List<Throwable> failures = new java.util.concurrent.CopyOnWriteArrayList<>();
        se.deversity.asynctest.AsyncTestListener capture = new se.deversity.asynctest.AsyncTestListener() {
            @Override
            public void onTestFailed(Throwable cause) {
                failures.add(cause);
            }
        };
        try (se.deversity.asynctest.AsyncTestListenerRegistry.Registration r =
                     se.deversity.asynctest.AsyncTestListenerRegistry.registerScoped(capture)) {
            statsOf(AssumedAway.class, stats -> stats.aborted(1));
        }
        org.junit.jupiter.api.Assertions.assertTrue(failures.isEmpty(),
                "a failed assumption is not a failure, so onTestFailed must not fire: " + failures);
    }

    @Test
    @DisplayName("an abort beside a real failure still fails the test")
    void anAbortBesideAFailureFails() {
        statsOf(AbortAndFailure.class, stats -> stats.started(1).failed(1).aborted(0));
    }

    @Test
    @DisplayName("a failed assumption in @BeforeEachInvocation aborts the test")
    void aHookAssumptionAborts() {
        statsOf(AssumedAwayInAHook.class, stats -> stats.started(1).aborted(1).failed(0));
    }

    @Test
    @DisplayName("AsyncTestRunner.run throws the abort itself, as the annotated path does")
    void theProgrammaticRunnerAbortsToo() {
        assertThrows(TestAbortedException.class, () -> AsyncTestRunner.run(
                se.deversity.asynctest.AsyncTestConfig.builder().threads(2).invocations(2).licenseMockMode(true).build(),
                () -> Assumptions.assumeTrue(false, "not on this platform")));
    }

    private static void statsOf(Class<?> fixture, Consumer<EventStatistics> expectations) {
        EngineTestKit.engine("junit-jupiter").selectors(selectClass(fixture)).execute()
                .testEvents().assertStatistics(expectations);
    }
}
