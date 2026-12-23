package se.deversity.asynctest.example

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

/**
 * Fans audit events from several sources into one counter, and asks a reply channel for one
 * answer.
 *
 * [fanInDirect] collects each source in its own coroutine and emits into the one sink from all of
 * them at once; [EventCounter] is a plain FlowCollector, as most are, and loses counts. [fanIn]
 * merges the sources first, so one coroutine emits. [firstReply] takes one reply and returns,
 * leaving the producer suspended in its next `send`; [firstReplyThenCancel] cancels the channel,
 * which ends that send.
 */
class AuditPipeline(private val probe: Probe = Probe.NONE) {

    /** Told around each emit, send and receive, and at each cancel, so a test can watch. */
    interface Probe {
        fun emitStart(collector: Any, job: Job?) {}
        fun emitEnd(collector: Any, job: Job?) {}
        fun waitStart(channel: Any, op: String) {}
        fun waitEnd(channel: Any, op: String) {}
        fun closed(channel: Any) {}

        companion object {
            val NONE: Probe = object : Probe {}
        }
    }

    /** Counts events; not thread-safe, like most collectors. */
    class EventCounter : FlowCollector<String> {
        @Volatile
        var count = 0
            private set

        override suspend fun emit(value: String) {
            val seen = count
            delay(1)
            count = seen + 1
        }
    }

    private suspend fun emitInto(sink: FlowCollector<String>, value: String) {
        val job = currentCoroutineContext()[Job]
        probe.emitStart(sink, job)
        try {
            sink.emit(value)
        } finally {
            probe.emitEnd(sink, job)
        }
    }

    /** The shipped fan-in: every source's coroutine emits into the sink. */
    suspend fun fanInDirect(sources: List<Flow<String>>, sink: FlowCollector<String>) = coroutineScope {
        sources.forEach { source -> launch(Dispatchers.Default) { source.collect { emitInto(sink, it) } } }
    }

    /** The fix: merge the sources, and emit from the one collecting coroutine. */
    suspend fun fanIn(sources: List<Flow<String>>, sink: FlowCollector<String>) {
        merge(*sources.toTypedArray()).collect { emitInto(sink, it) }
    }

    /** Starts a producer in [scope] that sends [n] replies. */
    fun produceReplies(scope: CoroutineScope, replies: Channel<String>, n: Int): Job = scope.launch {
        for (i in 1..n) {
            probe.waitStart(replies, "send")
            try {
                replies.send("reply-$i")
            } finally {
                probe.waitEnd(replies, "send")
            }
        }
    }

    /** The shipped consumer: one reply, then it walks away. */
    suspend fun firstReply(replies: Channel<String>): String {
        probe.waitStart(replies, "receive")
        try {
            return replies.receive()
        } finally {
            probe.waitEnd(replies, "receive")
        }
    }

    /** The fix: cancel the channel once the reply is in, which ends the producer's send. */
    suspend fun firstReplyThenCancel(replies: Channel<String>): String =
        firstReply(replies).also {
            replies.cancel()
            probe.closed(replies)
        }
}
