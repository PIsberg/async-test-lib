package se.deversity.asynctest.example

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicInteger

/**
 * Polls a source on a coroutine until it is cancelled.
 *
 * [pollLoop] is the shipped version: its `catch (e: Exception)` is meant for fetch errors, but
 * `CancellationException` is an `Exception` too, so after `cancel()` every `delay` throws at once,
 * the handler counts it as an error and the loop goes round again. [pollLoopFixed] rethrows the
 * cancellation before handling anything else. [latestOr] catches the cancellation of a
 * `Deferred` it awaited while its own Job is active, which is recovery and not a bug.
 */
class Poller(private val fetch: suspend () -> Unit, private val probe: Probe = Probe.NONE) {

    /** Told at each catch, rethrow and turn, so a test can watch. */
    interface Probe {
        fun caught(job: Job?, e: Throwable) {}
        fun rethrown(job: Job?) {}
        fun continued(job: Job?, step: String) {}

        companion object {
            val NONE: Probe = object : Probe {}
        }
    }

    /** Fetch errors the handler counted; after a swallowed cancel, these are the cancellations. */
    val errors = AtomicInteger()

    /** The shipped loop: catches Exception, cancellation included. */
    suspend fun pollLoop(maxTurns: Int) {
        val job = currentCoroutineContext()[Job]
        repeat(maxTurns) {
            try {
                delay(5)
                fetch()
            } catch (e: Exception) {
                probe.caught(job, e)
                errors.incrementAndGet()
            }
            probe.continued(job, "poll loop")
        }
    }

    /** The fix: the cancellation is rethrown before any other handler sees it. */
    suspend fun pollLoopFixed(maxTurns: Int) {
        val job = currentCoroutineContext()[Job]
        repeat(maxTurns) {
            try {
                delay(5)
                fetch()
            } catch (e: CancellationException) {
                probe.caught(job, e)
                probe.rethrown(job)
                throw e
            } catch (e: Exception) {
                probe.caught(job, e)
                errors.incrementAndGet()
            }
            probe.continued(job, "poll loop")
        }
    }

    /** The awaited source's value, or [fallback] when that source was cancelled. */
    suspend fun latestOr(fallback: Int, source: Deferred<Int>): Int {
        val job = currentCoroutineContext()[Job]
        val value = try {
            source.await()
        } catch (e: CancellationException) {
            probe.caught(job, e)
            fallback
        }
        probe.continued(job, "fallback")
        return value
    }
}
