package com.example.kotlinfixture

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Coroutines still active when the run that started them ends (#2193): one is a leak, one its class's own. */
class Launches {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Nobody stops it before the run ends. */
    fun leave() {
        scope.launch { awaitCancellation() }
    }

    /** Ends what [leave] left. */
    fun stop() {
        scope.cancel()
    }

    /** A consumer started by the object's initializer, for the life of the process. */
    private object Singleton {
        init {
            start()
        }

        private fun start() {
            CoroutineScope(SupervisorJob() + Dispatchers.Default).launch { awaitCancellation() }
        }

        fun touch() = Unit
    }

    /**
     * Its coroutine is started by the object's initializer, and launches a long-lived child on the
     * thread that completes [gate]: an unconfined coroutine goes on wherever it is resumed (#2214).
     */
    private object Relay {
        val gate = CompletableDeferred<Unit>()

        init {
            CoroutineScope(SupervisorJob() + Dispatchers.Unconfined).launch {
                gate.await()
                launch(Dispatchers.Default) { awaitCancellation() }
            }
        }
    }

    /** Starts the relay's coroutine on first use, then resumes it on the calling thread. */
    fun wakeRelay() {
        Relay.gate.complete(Unit)
    }

    /** The first use of the singleton, which initializes it on the calling thread. */
    fun useSingleton() {
        Singleton.touch()
    }
}
