package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.report.Violation;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.concurrent.CancellationException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The detector reads the coroutine's own {@code Job.isCancelled()} reflectively and has no
 * kotlinx dependency, so these jobs stand in for kotlinx's: {@link FakeJob} is public like
 * {@code JobSupport}, and {@link HiddenCoroutine} is a non-public subclass the way
 * {@code StandaloneCoroutine} is.
 */
class CoroutineCancellationSwallowingDetectorTest {

    /** Public, with a public isCancelled(), like kotlinx's JobSupport. */
    public static class FakeJob {
        volatile boolean cancelled;

        public boolean isCancelled() {
            return cancelled;
        }

        FakeJob cancel() {
            cancelled = true;
            return this;
        }
    }

    /** Not public; its isCancelled() is the public superclass's. */
    static final class HiddenCoroutine extends FakeJob {
    }

    /** kotlinx's JobCancellationException is a CancellationException subclass. */
    static final class JobCancellationException extends CancellationException {
        private static final long serialVersionUID = 1L;

        JobCancellationException() {
            super("Job was cancelled");
        }
    }

    /** No isCancelled() at all: not a Job the detector can read. */
    static final class NotAJob {
    }

    /** One whose isCancelled() throws. */
    public static final class BrokenJob {
        public boolean isCancelled() {
            throw new IllegalStateException("broken");
        }
    }

    private static Violation only(CoroutineCancellationSwallowingDetector d) {
        var report = d.analyze();
        assertEquals(1, report.structuredViolations.size(), report::toString);
        return report.structuredViolations.get(0);
    }

    @Test
    @DisplayName("a cancelled coroutine that catches its cancellation and goes on is HIGH")
    void swallowedOwnCancellationThenContinuedFires() {
        var d = new CoroutineCancellationSwallowingDetector();
        FakeJob job = new FakeJob().cancel();

        d.recordCaught(job, new CancellationException("cancelled"));
        d.recordContinued(job, "poll: delay");

        Violation v = only(d);
        assertEquals(IssueSeverity.HIGH, v.severity());
        assertEquals("swallowedCancellation", v.attributes().get("issue"));
        assertEquals("poll: delay", v.attributes().get("step"));
        assertEquals(1, v.attributes().get("count"));
        assertEquals(1, v.attributes().get("coroutines"));
        assertTrue(v.message().contains("poll: delay"), v.message());
    }

    @Test
    @DisplayName("a subclass of CancellationException, as kotlinx throws, counts")
    void subclassOfCancellationExceptionCounts() {
        var d = new CoroutineCancellationSwallowingDetector();
        FakeJob job = new FakeJob().cancel();

        d.recordCaught(job, new JobCancellationException());
        d.recordContinued(job, "step");

        assertTrue(d.analyze().hasIssues());
    }

    @Test
    @DisplayName("a non-public coroutine class is read through its public superclass's isCancelled()")
    void nonPublicCoroutineIsReadThroughPublicSuperclass() {
        var d = new CoroutineCancellationSwallowingDetector();
        FakeJob job = new HiddenCoroutine().cancel();

        d.recordCaught(job, new CancellationException());
        d.recordContinued(job, "step");

        assertTrue(d.analyze().hasIssues());
    }

    @Test
    @DisplayName("rethrowing the cancellation is silent")
    void rethrownIsSilent() {
        var d = new CoroutineCancellationSwallowingDetector();
        FakeJob job = new FakeJob().cancel();

        d.recordCaught(job, new CancellationException());
        d.recordRethrown(job);
        d.recordContinued(job, "step"); // a finally block's cleanup after the rethrow was decided

        assertFalse(d.analyze().hasIssues(), d.analyze()::toString);
    }

    @Test
    @DisplayName("a CancellationException from an awaited Deferred while the caller's own Job is active is silent")
    void externalCancellationWithActiveOwnJobIsSilent() {
        var d = new CoroutineCancellationSwallowingDetector();
        FakeJob own = new FakeJob();

        d.recordCaught(own, new CancellationException("the Deferred we awaited was cancelled"));
        d.recordContinued(own, "fallback");

        assertFalse(d.analyze().hasIssues(), d.analyze()::toString);
    }

    @Test
    @DisplayName("another exception caught by a cancelled coroutine is not a swallowed cancellation")
    void otherExceptionIsSilent() {
        var d = new CoroutineCancellationSwallowingDetector();
        FakeJob job = new FakeJob().cancel();

        d.recordCaught(job, new IOException("network"));
        d.recordContinued(job, "step");

        assertFalse(d.analyze().hasIssues(), d.analyze()::toString);
    }

    @Test
    @DisplayName("continuing with no catch recorded is silent")
    void continuedWithoutCatchIsSilent() {
        var d = new CoroutineCancellationSwallowingDetector();
        FakeJob job = new FakeJob().cancel();

        d.recordContinued(job, "step");

        assertFalse(d.analyze().hasIssues());
    }

    @Test
    @DisplayName("an object with no isCancelled(), or one that throws, records nothing")
    void unreadableJobsAreSilent() {
        var d = new CoroutineCancellationSwallowingDetector();
        Object notAJob = new NotAJob();
        Object broken = new BrokenJob();

        d.recordCaught(notAJob, new CancellationException());
        d.recordContinued(notAJob, "step");
        d.recordCaught(broken, new CancellationException());
        d.recordContinued(broken, "step");

        assertFalse(d.analyze().hasIssues(), d.analyze()::toString);
    }

    @Test
    @DisplayName("null job, throwable or step are ignored or read as defaults")
    void nullsAreTolerated() {
        var d = new CoroutineCancellationSwallowingDetector();
        d.recordCaught(null, new CancellationException());
        d.recordCaught(new FakeJob().cancel(), null);
        d.recordRethrown(null);
        d.recordContinued(null, "step");
        assertFalse(d.analyze().hasIssues());

        FakeJob job = new FakeJob().cancel();
        d.recordCaught(job, new CancellationException());
        d.recordContinued(job, null);
        assertEquals("the next step", only(d).attributes().get("step"));
    }

    @Test
    @DisplayName("a zombie loop swallowing at every turn is one finding counting each swallow")
    void zombieLoopCountsEverySwallow() {
        var d = new CoroutineCancellationSwallowingDetector();
        FakeJob job = new FakeJob().cancel();

        for (int i = 0; i < 3; i++) {
            d.recordCaught(job, new CancellationException());
            d.recordContinued(job, "poll");
        }
        d.recordContinued(job, "poll"); // no new catch: not counted again

        Violation v = only(d);
        assertEquals(3, v.attributes().get("count"));
        assertEquals(1, v.attributes().get("coroutines"));
    }

    @Test
    @DisplayName("two coroutines swallowing at one step are counted apart")
    void twoCoroutinesAtOneStep() {
        var d = new CoroutineCancellationSwallowingDetector();
        FakeJob a = new FakeJob().cancel();
        FakeJob b = new FakeJob().cancel();

        d.recordCaught(a, new CancellationException());
        d.recordContinued(a, "poll");
        d.recordCaught(b, new CancellationException());
        d.recordContinued(b, "poll");

        Violation v = only(d);
        assertEquals(2, v.attributes().get("count"));
        assertEquals(2, v.attributes().get("coroutines"));
    }

    @Test
    @DisplayName("reset clears every finding")
    void resetClears() {
        var d = new CoroutineCancellationSwallowingDetector();
        FakeJob job = new FakeJob().cancel();
        d.recordCaught(job, new CancellationException());
        d.recordContinued(job, "poll");

        d.reset();

        assertFalse(d.analyze().hasIssues());
        assertTrue(d.analyze().toString().contains("clean"));
    }

    @Test
    @DisplayName("a job is not kept alive by the detector")
    void jobIsWeaklyHeld() throws InterruptedException {
        var d = new CoroutineCancellationSwallowingDetector();
        FakeJob job = new FakeJob().cancel();
        d.recordCaught(job, new CancellationException());
        WeakReference<Object> ref = new WeakReference<>(job);
        job = null;
        IdentityKey.forgetLookup();

        for (int i = 0; i < 50 && ref.get() != null; i++) {
            System.gc();
            Thread.sleep(20);
        }
        assertNull(ref.get(), "the detector kept the job reachable");
    }
}
