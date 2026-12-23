package se.deversity.asynctest.example

import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import se.deversity.asynctest.AsyncTest
import se.deversity.asynctest.AsyncTestContext
import se.deversity.asynctest.DetectorType
import se.deversity.asynctest.FailOn
import se.deversity.asynctest.diagnostics.IssueSeverity
import se.deversity.asynctest.diagnostics.UnstructuredCoroutineLeakDetector
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Test for PriceRefresher.
 *
 * ========================================================================
 * DETECTOR: UnstructuredCoroutineLeakDetector
 *           (DetectorType.UNSTRUCTURED_COROUTINE_LEAK)
 * ========================================================================
 *
 * A GlobalScope.launch starts no thread of the test's own: it runs on
 * kotlinx's shared dispatcher, so no thread or executor leak detector sees
 * it, and it keeps polling after the test has passed.
 *
 * THE BUG:
 *   - PriceRefresher.startGlobal launches on GlobalScope; close() cannot stop it
 *
 * THE FIX:
 *   - launch in the refresher's own scope and cancel it in close()
 *     (PriceRefresher.start)
 *
 * The coroutines are real; each launch is recorded with its Job, and the
 * detector reads Job.isActive() when the run ends.
 */
class PriceRefresherTest {

    private fun recording(d: UnstructuredCoroutineLeakDetector): (Job, String) -> Unit =
        { job, site -> d.recordLaunched(job, site) }

    // -----------------------------------------------------------------------
    // Part 1: the bug. close() returns and the GlobalScope loop goes on.
    // -----------------------------------------------------------------------

    @Test
    fun globalScopeLoop_outlivesClose() {
        val detector = UnstructuredCoroutineLeakDetector()
        val refresher = PriceRefresher({ 42 }, recording(detector))
        val job = refresher.startGlobal()
        Thread.sleep(30)
        refresher.close()

        try {
            assertTrue(job.isActive, "close() did not stop the loop")
            val v = detector.analyze().structuredViolations.single()
            assertEquals("coroutineOutlivedRun", v.attributes()["issue"])
            assertEquals("PriceRefresher.startGlobal", v.attributes()["site"])
            assertEquals(IssueSeverity.HIGH, v.severity())
        } finally {
            runBlocking { job.cancelAndJoin() }
        }
    }

    // -----------------------------------------------------------------------
    // Part 2: the fix. close() cancels the scope, and the loop with it.
    // -----------------------------------------------------------------------

    @Test
    fun ownScopeLoop_endsWithClose() {
        val detector = UnstructuredCoroutineLeakDetector()
        val loads = CountDownLatch(2) // the second load starts after the first price was stored
        val refresher = PriceRefresher({ loads.countDown(); 42 }, recording(detector))
        val job = refresher.start()
        assertTrue(loads.await(10, TimeUnit.SECONDS), "the loop did not load twice")
        refresher.close()

        assertFalse(job.isActive)
        assertEquals(42, refresher.latest)
        assertFalse(detector.analyze().hasIssues()) { detector.analyze().toString() }
    }

    // -----------------------------------------------------------------------
    // Part 3: structured work is finished when its scope returns.
    // -----------------------------------------------------------------------

    @Test
    fun structuredRefresh_isSilent() {
        val detector = UnstructuredCoroutineLeakDetector()
        val refresher = PriceRefresher({ 7 }, recording(detector))

        assertEquals(7, runBlocking { refresher.refreshOnce() })
        assertFalse(detector.analyze().hasIssues()) { detector.analyze().toString() }
        refresher.close()
    }

    // -----------------------------------------------------------------------
    // Part 4: under the runner. Every worker starts a refresher and closes
    // it; failOn = HIGH fails the test on a finding, so switching startFor()
    // to startGlobal() turns it red.
    // -----------------------------------------------------------------------

    private fun startFor(refresher: PriceRefresher): Job = refresher.start()

    @AsyncTest(threads = 4, invocations = 10, timeoutMs = 60_000,
               includes = [DetectorType.UNSTRUCTURED_COROUTINE_LEAK], failOn = FailOn.HIGH)
    fun startsAndClosesUnderTheRunner() {
        PriceRefresher({ 1 }, recording(AsyncTestContext.unstructuredCoroutineLeakDetector())).use {
            startFor(it)
            Thread.sleep(5)
        }
    }
}
