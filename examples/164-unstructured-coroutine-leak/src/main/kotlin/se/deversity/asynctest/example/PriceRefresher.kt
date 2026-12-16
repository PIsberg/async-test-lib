package se.deversity.asynctest.example

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Keeps a price fresh by polling in the background.
 *
 * [startGlobal] is the shipped version: it launches on `GlobalScope`, so nothing the refresher
 * owns can stop the loop, and [close] does nothing to it. [start] launches in the refresher's own
 * scope, which [close] cancels. [refreshOnce] is structured: its child finishes before it returns.
 */
class PriceRefresher(
    private val load: suspend () -> Int,
    private val launched: (Job, String) -> Unit = { _, _ -> },
) : AutoCloseable {

    @Volatile
    var latest = 0
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** The shipped refresher: a GlobalScope loop nobody can stop. */
    @OptIn(DelicateCoroutinesApi::class)
    fun startGlobal(): Job = GlobalScope.launch {
        while (isActive) {
            latest = load()
            delay(10)
        }
    }.also { launched(it, "PriceRefresher.startGlobal") }

    /** The fix: the loop runs in this refresher's scope, which [close] cancels. */
    fun start(): Job = scope.launch {
        while (isActive) {
            latest = load()
            delay(10)
        }
    }.also { launched(it, "PriceRefresher.start") }

    /** One refresh, structured: the child has finished when this returns. */
    suspend fun refreshOnce(): Int = coroutineScope {
        launch { latest = load() }.also { launched(it, "PriceRefresher.refreshOnce") }
        latest
    }.let { latest }

    override fun close() = scope.cancel()
}
