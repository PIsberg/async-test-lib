package se.deversity.asynctest;

import kotlin.coroutines.jvm.internal.BaseContinuationImpl;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.CoroutineCancellationSwallowingDetector;

import java.util.concurrent.CancellationException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The coroutine step a cancellation was caught in settles it (#2192): a step that returns went on
 * and is reported, one that throws rethrew it, and a second catch in the same step means the first
 * was swallowed. The woven handler's call, {@code coroutineCaught}, reads the {@code Job} from the
 * continuation's context, which the library's Kotlin stand-ins leave empty (CoroutineRunLendingTest
 * gives one a {@code Job}), so these hand the
 * {@code Job} to the step directly, as that call does once it has read it.
 */
class CoroutineCatchSettlingTest {

    /** Public, with a public isCancelled(), like kotlinx's JobSupport. */
    public static final class FakeJob {
        volatile boolean cancelled;

        public boolean isCancelled() {
            return cancelled;
        }
    }

    private final CoroutineCancellationSwallowingDetector detector = new CoroutineCancellationSwallowingDetector();
    private final FakeJob job = new FakeJob();

    /** A step whose handler caught its coroutine's cancellation {@code catches} times, then returned or rethrew. */
    private final class CatchingStep extends BaseContinuationImpl {
        private final int catches;
        private final boolean rethrows;

        CatchingStep(int catches, boolean rethrows) {
            this.catches = catches;
            this.rethrows = rethrows;
        }

        @Override
        protected Object invokeSuspend(Object result) {
            CancellationException caught = new CancellationException("cancelled");
            for (int i = 0; i < catches; i++) {
                AgentCoroutineHooks.caughtIn(detector, this, job, caught, "Poller.invokeSuspend");
            }
            if (rethrows) {
                throw caught;
            }
            return result;
        }
    }

    private int swallows() {
        var report = detector.analyze();
        return report.structuredViolations.stream()
                .mapToInt(v -> ((Number) v.attributes().get("count")).intValue()).sum();
    }

    @Test
    @DisplayName("a step that returns after catching its cancelled coroutine's cancellation is reported")
    void aStepThatReturnsWentOn() throws Throwable {
        job.cancelled = true;
        AgentCoroutineHooks.coroutineStep(new CatchingStep(1, false), "resumed");

        assertTrue(detector.analyze().hasIssues(), "the coroutine caught its own cancellation and went on");
        assertEquals(1, swallows());
        assertTrue(detector.analyze().violations.get(0).contains("the code after the handler in Poller.invokeSuspend"),
                () -> "the report names the handler: " + detector.analyze().violations);
    }

    @Test
    @DisplayName("a step that rethrows is not")
    void aStepThatThrowsRethrew() {
        job.cancelled = true;
        assertThrows(CancellationException.class,
                () -> AgentCoroutineHooks.coroutineStep(new CatchingStep(1, true), "resumed"));

        assertFalse(detector.analyze().hasIssues(), "the cancellation left the step");
    }

    @Test
    @DisplayName("a second catch in the same step counts the first as swallowed")
    void aSecondCatchSettlesTheFirst() throws Throwable {
        job.cancelled = true;
        assertThrows(CancellationException.class,
                () -> AgentCoroutineHooks.coroutineStep(new CatchingStep(2, true), "resumed"));

        assertEquals(1, swallows(), "the loop went round once with its cancellation caught, then rethrew it");
    }

    @Test
    @DisplayName("an active coroutine's catch of a cancellation is recovery, not a swallow")
    void anActiveCoroutineIsNotJudged() throws Throwable {
        AgentCoroutineHooks.coroutineStep(new CatchingStep(1, false), "resumed");

        assertFalse(detector.analyze().hasIssues(), "a cancelled child's await caught under an active parent");
    }

    @Test
    @DisplayName("a caught exception outside a step, or of another type, records nothing")
    void outsideAStepNothingIsRecorded() {
        AgentCoroutineHooks.coroutineCaught(new CancellationException("no step"), "Poller.invokeSuspend");
        AgentCoroutineHooks.coroutineCaught(new IllegalStateException("not a cancellation"), "Poller.invokeSuspend");
        AgentCoroutineHooks.coroutineCaught(null, "Poller.invokeSuspend");

        assertFalse(detector.analyze().hasIssues());
    }
}
