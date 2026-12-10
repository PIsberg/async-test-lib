package se.deversity.asynctest.report;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;

import se.deversity.asynctest.AsyncTestListener;

/**
 * An {@link AsyncTestListener} that converts any detector report into an immediate test failure.
 *
 * <p>Register this listener in a strict CI pipeline where <em>any</em> concurrency finding
 * should break the build — not just test-body assertion failures.
 *
 * <h2>Usage</h2>
 * <pre>{@code
 * @BeforeAll
 * static void setup() {
 *     AsyncTestListenerRegistry.register(new StrictModeListener());
 * }
 * }</pre>
 *
 * <p>When a detector fires, this listener throws an {@link AssertionError} from the calling
 * thread. JUnit 5 catches it and marks the test as failed, and the full detector report
 * appears in the failure message.
 *
 * <p>During a run the runner holds that error until every report has reached every listener, so
 * a {@link JUnitXmlReportListener} registered beside it, before or after, still gets every finding,
 * and then throws the first, with the rest suppressed on it. On a run that has already failed or
 * timed out, the run's own failure stays the failure and the strict error is attached to it as
 * suppressed (#1579). A direct call of {@code AsyncTestListenerRegistry.fireDetectorReport}
 * outside a run still throws it at once.
 *
 * <p>A thread or pool alive after {@code @AfterEach} in a class that declares {@code @AfterAll} is
 * reported first as a prompt, which this listener does not fail on, and judged again after
 * {@code @AfterAll}; it fails the class then if still alive, even when the class unregistered this
 * listener in that {@code @AfterAll} (#2080). When a {@code @Nested} class and an enclosing class
 * both declare {@code @AfterAll}, it fails only on the judgement after the outermost one (#2086).
 *
 * @see JUnitXmlReportListener
 */
@API(status = Status.STABLE)
public final class StrictModeListener implements AsyncTestListener {

    @Override
    public void onDetectorReport(String detectorName, String report) {
        // IDE and CI annotation views show an assertion message without rendering colour (#1586).
        throw new AssertionError(
            "[async-test strict mode] Concurrency issue detected by " + detectorName
            + ":\n" + JUnitXmlReportListener.withoutColour(report));
    }
}
