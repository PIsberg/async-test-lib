package se.deversity.asynctest.example

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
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
import se.deversity.asynctest.diagnostics.KotlinFlowAndChannelConcurrencyDetector

/**
 * Test for AuditPipeline.
 *
 * ========================================================================
 * DETECTOR: KotlinFlowAndChannelConcurrencyDetector
 *           (DetectorType.KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY)
 * ========================================================================
 *
 * A FlowCollector assumes one emit at a time. Two coroutines emitting into
 * one collector interleave inside it; the flow { } builder would throw, a
 * hand-written collector does not. A producer suspended in send on a
 * rendezvous channel whose consumer walked away waits as a continuation,
 * not a blocked thread, so no deadlock detector sees it.
 *
 * THE BUGS:
 *   - AuditPipeline.fanInDirect: one sink, an emitting coroutine per source
 *   - AuditPipeline.firstReply: takes one reply, leaves the producer in send
 *
 * THE FIXES:
 *   - merge the sources (AuditPipeline.fanIn)
 *   - cancel the channel once the reply is in (firstReplyThenCancel)
 */
class AuditPipelineTest {

    private fun recording(d: KotlinFlowAndChannelConcurrencyDetector) = object : AuditPipeline.Probe {
        override fun emitStart(collector: Any, job: Job?) = d.recordEmitStart(collector, job)
        override fun emitEnd(collector: Any, job: Job?) = d.recordEmitEnd(collector, job)
        override fun waitStart(channel: Any, op: String) = d.recordChannelWaitStart(channel, op)
        override fun waitEnd(channel: Any, op: String) = d.recordChannelWaitEnd(channel, op)
        override fun closed(channel: Any) = d.recordChannelClosed(channel)
    }

    private fun source(tag: String) = flow { repeat(20) { emit("$tag-$it") } }

    // -----------------------------------------------------------------------
    // Part 1: the fan-in bug. Two coroutines emit into one counter at once.
    // -----------------------------------------------------------------------

    @Test
    fun fanInDirect_emitsConcurrently() {
        val detector = KotlinFlowAndChannelConcurrencyDetector()
        val counter = AuditPipeline.EventCounter()

        runBlocking { AuditPipeline(recording(detector)).fanInDirect(listOf(source("a"), source("b")), counter) }

        val v = detector.analyze().structuredViolations.single()
        assertEquals("concurrentEmit", v.attributes()["issue"])
        assertEquals(IssueSeverity.HIGH, v.severity())
        assertTrue(counter.count <= 40, "counted ${counter.count} of 40")
    }

    // -----------------------------------------------------------------------
    // Part 2: the fan-in fix. merge emits from one coroutine; nothing is lost.
    // -----------------------------------------------------------------------

    @Test
    fun fanIn_emitsOneAtATime() {
        val detector = KotlinFlowAndChannelConcurrencyDetector()
        val counter = AuditPipeline.EventCounter()

        runBlocking { AuditPipeline(recording(detector)).fanIn(listOf(source("a"), source("b")), counter) }

        assertEquals(40, counter.count)
        assertFalse(detector.analyze().hasIssues()) { detector.analyze().toString() }
    }

    // -----------------------------------------------------------------------
    // Part 3: the channel. The consumer that walks away leaves the producer
    // suspended in send; the one that cancels ends it.
    // -----------------------------------------------------------------------

    @Test
    fun firstReply_leavesTheProducerInSend() {
        val detector = KotlinFlowAndChannelConcurrencyDetector()
        val pipeline = AuditPipeline(recording(detector))
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            val replies = Channel<String>()
            val producer = pipeline.produceReplies(scope, replies, 3)
            assertEquals("reply-1", runBlocking { pipeline.firstReply(replies) })
            runBlocking { delay(20) }

            assertTrue(producer.isActive, "the producer is suspended in its second send")
            val v = detector.analyze().structuredViolations.single()
            assertEquals("stuckChannelWaiter", v.attributes()["issue"])
            assertEquals(1, v.attributes()["senders"])
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun firstReplyThenCancel_endsTheProducer() {
        val detector = KotlinFlowAndChannelConcurrencyDetector()
        val pipeline = AuditPipeline(recording(detector))
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            val replies = Channel<String>()
            val producer = pipeline.produceReplies(scope, replies, 3)
            assertEquals("reply-1", runBlocking { pipeline.firstReplyThenCancel(replies) })
            runBlocking { producer.join() }

            assertFalse(detector.analyze().hasIssues()) { detector.analyze().toString() }
        } finally {
            scope.cancel()
        }
    }

    // -----------------------------------------------------------------------
    // Part 4: under the runner. Every worker fans in and asks for a reply;
    // failOn = HIGH fails the test on a finding, so switching fanInFor() to
    // fanInDirect turns it red.
    // -----------------------------------------------------------------------

    private suspend fun fanInFor(pipeline: AuditPipeline, counter: AuditPipeline.EventCounter) =
        pipeline.fanIn(listOf(source("a"), source("b")), counter)

    @AsyncTest(threads = 4, invocations = 10, timeoutMs = 60_000,
               includes = [DetectorType.KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY], failOn = FailOn.HIGH)
    fun fansInAndRepliesUnderTheRunner() {
        val pipeline = AuditPipeline(recording(AsyncTestContext.kotlinFlowAndChannelConcurrencyDetector()))
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            runBlocking {
                fanInFor(pipeline, AuditPipeline.EventCounter())
                val replies = Channel<String>()
                val producer = pipeline.produceReplies(scope, replies, 3)
                pipeline.firstReplyThenCancel(replies)
                producer.join()
            }
        } finally {
            scope.cancel()
        }
    }
}
