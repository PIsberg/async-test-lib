package se.deversity.asynctest.fixture;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.TestInstance;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.report.Violation;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A thread a class-scoped fixture stops in {@code @AfterAll} is not leaked, and one it leaves
 * running still is, on every Jupiter version in the compatibility matrix (#2080).
 *
 * <p>A thread alive after the method's teardown is reported then as a prompt, so an {@code @AfterAll}
 * that asserts on findings still sees it, and judged again once the class's {@code @AfterAll} methods
 * have run, which the library learns from JUnit closing the class's extension store. Jupiter before
 * 5.13 closes only an {@code ExtensionContext.Store.CloseableResource}, later versions an
 * {@code AutoCloseable} as well; if neither close reached the library, the leak below would never be
 * judged again and {@link #onlyTheLeftoverIsReported} would fail. The outer class's {@code @AfterAll}
 * runs after the nested class has finished, store close included, so it sees the judgement made
 * then: at the detector's tier, ungated, because this outer {@code @AfterAll} may still stop what it
 * reports (and does stop class-leftover); the gate waits for after it (#2086).
 * The body records its threads as the agent's woven {@code Thread.start} would.
 */
class ConsumerClassTeardownTest {

    /** The note on a report made before the class's {@code @AfterAll} ran. */
    private static final String PROMPT = "which may still stop it";

    private static AsyncFindings findings;
    static final CountDownLatch STOP_FIXTURE = new CountDownLatch(1);
    static final CountDownLatch STOP_LEFTOVER = new CountDownLatch(1);

    @BeforeAll
    static void collectFindings() {
        findings = AsyncFindings.collect();
    }

    @AfterAll
    static void onlyTheLeftoverIsReported() {
        try {
            List<Violation> leaks = findings.violationsFrom("ThreadLeakDetector");
            List<String> beforeAfterAll = leaks.stream().map(String::valueOf).filter(v -> v.contains(PROMPT)).toList();
            List<String> afterAfterAll = leaks.stream().map(String::valueOf).filter(v -> !v.contains(PROMPT)).toList();
            assertTrue(beforeAfterAll.stream().anyMatch(v -> v.contains("class-fixture")),
                    "before the nested class's @AfterAll both threads are alive, and an @AfterAll that"
                            + " asserts on findings must see them: " + leaks);
            assertTrue(afterAfterAll.stream().anyMatch(v -> v.contains("class-leftover")),
                    "nothing stopped class-leftover, so it is judged again after the class: " + leaks);
            assertFalse(afterAfterAll.stream().anyMatch(v -> v.contains("class-fixture")),
                    "the nested class stopped class-fixture in its @AfterAll: " + leaks);
        } finally {
            STOP_LEFTOVER.countDown();
            findings.close();
        }
    }

    static Thread startRecorded(CountDownLatch stop, String name) {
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

    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    class ClassScopedWorkers {
        private volatile Thread fixture;

        @AsyncTest(threads = 1, invocations = 1, includes = DetectorType.THREAD_LEAKS, failOn = FailOn.NONE)
        void startsAFixtureThreadAndForgetsAnother() {
            fixture = startRecorded(STOP_FIXTURE, "class-fixture");
            startRecorded(STOP_LEFTOVER, "class-leftover");
        }

        @AfterAll
        void stopTheFixture() throws InterruptedException {
            STOP_FIXTURE.countDown();
            if (fixture != null) {
                fixture.join(2_000);
            }
        }
    }
}
