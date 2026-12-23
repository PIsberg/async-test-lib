package com.example.kotlincoroutines

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope

/**
 * Poll loops that are cancelled while they wait (#2192). Each loop catches around its `delay`;
 * whether it then goes on, rethrows, or only recovers from someone else's cancellation is what the
 * agent's woven handlers and coroutine steps tell apart.
 */
class CancellationLoops {

    /** The misuse: `catch (e: Exception)` around `delay` swallows the loop's own cancellation. */
    fun swallowingPoller(): Int = poll { polls ->
        try {
            delay(LONG_MS)
        } catch (e: Exception) {
            // logged and retried, the way a transient failure would be
        }
        polls + 1
    }

    /** The same misuse through `runCatching`, which is inline, so its handler is this lambda's. */
    fun runCatchingPoller(): Int = poll { polls ->
        runCatching { delay(LONG_MS) }
        polls + 1
    }

    /** The twin: the same catch hands a cancellation back. */
    fun rethrowingPoller(): Int = poll { polls ->
        try {
            delay(LONG_MS)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
        }
        polls + 1
    }

    /**
     * The other twin: the caller catches the cancellation of a child it cancelled, while its own
     * coroutine is active. That is recovery, not a swallow.
     */
    fun recoveringFromACancelledChild(): Int = runBlocking {
        supervisorScope {
            val child = async(start = CoroutineStart.UNDISPATCHED) { delay(LONG_MS); 1 }
            child.cancel()
            try {
                child.await()
            } catch (e: CancellationException) {
                -1
            }
        }
    }

    /**
     * Starts a loop of [TURNS] turns that waits in each, cancels it while it waits, and joins it;
     * returns how many turns ran.
     */
    private fun poll(turn: suspend (Int) -> Int): Int = runBlocking {
        var polls = 0
        val loop = launch(start = CoroutineStart.UNDISPATCHED) {
            repeat(TURNS) { polls = turn(polls) }
        }
        loop.cancelAndJoin()
        polls
    }

    companion object {
        /** Turns a loop runs before it stops by itself. */
        const val TURNS = 3
        private const val LONG_MS = 10_000L
    }
}
