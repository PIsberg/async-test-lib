package se.deversity.asynctest.example

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import se.deversity.asynctest.AsyncTest
import se.deversity.asynctest.AsyncTestContext
import se.deversity.asynctest.DetectorType
import se.deversity.asynctest.FailOn
import se.deversity.asynctest.diagnostics.CoroutineCancellationSwallowingDetector
import se.deversity.asynctest.diagnostics.IssueSeverity

/**
 * Test for Poller.
 *
 * ========================================================================
 * DETECTOR: CoroutineCancellationSwallowingDetector
 *           (DetectorType.COROUTINE_CANCELLATION_SWALLOWING)
 * ========================================================================
 *
 * kotlinx's CancellationException is a RuntimeException, so a catch
 * (e: Exception) around a suspending call catches cancellation. A cancelled
 * poll loop whose handler goes on keeps turning: every delay throws at once,
 * and cancelAndJoin() waits for the loop to run out.
 *
 * THE BUG:
 *   - Poller.pollLoop: catch (e: Exception) { errors++ } around delay + fetch
 *
 * THE FIX:
 *   - catch (e: CancellationException) { throw e } first (Poller.pollLoopFixed)
 *
 * The coroutines here are real (launch, delay, cancelAndJoin); the probe
 * records each catch and turn with the coroutine's own Job, which the
 * detector reads through Job.isCancelled().
 */
class PollerTest {

    private fun recording(d: CoroutineCancellationSwallowingDetector) = object : Poller.Probe {
        override fun caught(job: Job?, e: Throwable) = d.recordCaught(job, e)
        override fun rethrown(job: Job?) = d.recordRethrown(job)
        override fun continued(job: Job?, step: String) = d.recordContinued(job, step)
    }

    /** Starts the loop, lets it poll, cancels it and waits for it. */
    private fun cancelAfterAFewPolls(poller: Poller, fixed: Boolean) = runBlocking {
        val loop = launch(Dispatchers.Default) {
            if (fixed) poller.pollLoopFixed(200) else poller.pollLoop(200)
        }
        delay(30)
        loop.cancelAndJoin()
    }

    // -----------------------------------------------------------------------
    // Part 1: the bug. After cancel(), the loop counts each cancellation as
    // a fetch error and goes round again until it runs out of turns.
    // -----------------------------------------------------------------------

    @Test
    fun catchingException_swallowsTheCancellation() {
        val detector = CoroutineCancellationSwallowingDetector()
        val poller = Poller({}, recording(detector))

        cancelAfterAFewPolls(poller, fixed = false)

        assertTrue(poller.errors.get() > 0, "the loop went on after cancel()")
        val v = detector.analyze().structuredViolations.single()
        assertEquals("swallowedCancellation", v.attributes()["issue"])
        assertEquals("poll loop", v.attributes()["step"])
        assertEquals(IssueSeverity.HIGH, v.severity())
    }

    // -----------------------------------------------------------------------
    // Part 2: the fix. The cancellation is rethrown, the loop ends at once.
    // -----------------------------------------------------------------------

    @Test
    fun rethrowingTheCancellation_stopsTheLoop() {
        val detector = CoroutineCancellationSwallowingDetector()
        val poller = Poller({}, recording(detector))

        cancelAfterAFewPolls(poller, fixed = true)

        assertEquals(0, poller.errors.get())
        assertFalse(detector.analyze().hasIssues()) { detector.analyze().toString() }
    }

    // -----------------------------------------------------------------------
    // Part 3: not every caught CancellationException is a bug. Awaiting a
    // Deferred that was cancelled throws one while our own Job is active;
    // falling back is recovery, and the detector stays silent.
    // -----------------------------------------------------------------------

    @Test
    fun awaitedSourceCancelled_fallbackIsSilent() = runBlocking {
        val detector = CoroutineCancellationSwallowingDetector()
        val poller = Poller({}, recording(detector))
        val source = CompletableDeferred<Int>().apply { cancel() }

        assertEquals(-1, poller.latestOr(-1, source))
        assertFalse(detector.analyze().hasIssues()) { detector.analyze().toString() }
    }

    // -----------------------------------------------------------------------
    // Part 4: under the runner. Every worker starts, polls and cancels a
    // loop; failOn = HIGH fails the test on a finding, so switching
    // loopFor() to the shipped pollLoop turns it red.
    // -----------------------------------------------------------------------

    private fun loopFor(poller: Poller): suspend () -> Unit = { poller.pollLoopFixed(200) }

    @AsyncTest(threads = 4, invocations = 10, timeoutMs = 60_000,
               includes = [DetectorType.COROUTINE_CANCELLATION_SWALLOWING], failOn = FailOn.HIGH)
    fun pollsAndCancelsUnderTheRunner() {
        val poller = Poller({}, recording(AsyncTestContext.coroutineCancellationSwallowingDetector()))
        val loop = loopFor(poller)
        runBlocking {
            val job = launch(Dispatchers.Default) { loop() }
            delay(15)
            job.cancelAndJoin()
        }
    }
}
