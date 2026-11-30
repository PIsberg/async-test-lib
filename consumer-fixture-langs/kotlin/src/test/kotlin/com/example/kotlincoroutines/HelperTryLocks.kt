package com.example.kotlincoroutines

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A coroutine `Mutex` taken with `tryLock` inside an ordinary, non-suspend helper (#1236). The
 * helper has no continuation of its own to name the coroutine by, so the agent falls back on the
 * continuation of the coroutine step running on the thread, which it marks with `fields=true`.
 */
class HelperTryLocks {

    /** Not `suspend`: the `tryLock` here has no continuation in scope. */
    fun takeIfFree(mutex: Mutex): Boolean = mutex.tryLock()

    /** The misuse: the helper's `tryLock` holds the mutex, and a `coroutineScope` locks it again. */
    fun reenterAfterHelperTryLock(): Boolean = runBlocking {
        val mutex = Mutex()
        check(takeIfFree(mutex)) { "a fresh mutex refused tryLock" }
        try {
            withTimeoutOrNull(TIMEOUT_MS) {
                coroutineScope {
                    mutex.lock()
                    mutex.unlock()
                    true
                }
            } ?: false
        } finally {
            mutex.unlock()
        }
    }

    /** The twin: the helper's `tryLock` is released before the `supervisorScope` locks it. */
    fun lockAfterReleasingAHelperTryLock(): Boolean = runBlocking {
        val mutex = Mutex()
        check(takeIfFree(mutex)) { "a fresh mutex refused tryLock" }
        mutex.unlock()
        withTimeoutOrNull(TIMEOUT_MS) {
            supervisorScope { mutex.withLock { true } }
        } ?: false
    }

    private companion object {
        const val TIMEOUT_MS = 300L
    }
}
