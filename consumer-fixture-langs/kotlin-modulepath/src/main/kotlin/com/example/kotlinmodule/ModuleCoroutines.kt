package com.example.kotlinmodule

import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield

/**
 * The lost update of the `kotlin` module's `CoroutineSteps` (#1007) and its guarded twin, here in a
 * named module. Both run on `runBlocking`'s own event loop, one thread, so only a rule that knows
 * which coroutine makes an access can tell two owners apart.
 */
class ModuleCoroutines {

    /** Read, suspend, write back: two coroutines interleave and updates are lost. */
    class LostBox {
        var n = 0
    }

    /** The same update with a Mutex held across the suspension. */
    class GuardedBox {
        var n = 0
    }

    /** Returns the final count, which is below the 2 x [STEPS] updates made. */
    fun loseAnUpdate(): Int {
        val box = LostBox()
        runBlocking {
            repeat(2) {
                launch {
                    repeat(STEPS) {
                        val seen = box.n
                        yield()
                        box.n = seen + 1
                    }
                }
            }
        }
        return box.n
    }

    /** Returns the final count: nothing is lost. */
    fun holdAMutex(): Int {
        val box = GuardedBox()
        val mutex = Mutex()
        runBlocking {
            repeat(2) {
                launch {
                    repeat(STEPS) {
                        mutex.withLock {
                            val seen = box.n
                            yield()
                            box.n = seen + 1
                        }
                    }
                }
            }
        }
        return box.n
    }

    companion object {
        const val STEPS = 20
    }
}
