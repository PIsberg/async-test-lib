package com.example.kotlincoroutines

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.produce
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Flows and channels used right and wrong (#2194), compiled by kotlinc so the agent sees the call
 * shapes real code has: emit, send and receive through their interfaces, and a bare close() and
 * cancel() through their \$default bridges.
 */
class FlowsAndChannels {

    /** A hand-written collector whose list is not thread-safe; emit takes a while, as real work does. */
    class Tally : FlowCollector<Int> {
        val items: MutableList<Int> = java.util.Collections.synchronizedList(ArrayList<Int>())

        override suspend fun emit(value: Int) {
            delay(PAUSE_MS)
            items.add(value)
        }
    }

    /**
     * Two coroutines emit into one collector at once: the bug. They take turns on runBlocking's
     * thread, so the second enters emit while the first is suspended inside it.
     */
    fun twoProducersIntoOneCollector(): Int = runBlocking {
        val sink: FlowCollector<Int> = Tally()
        coroutineScope {
            launch { sink.emit(1) }
            launch { sink.emit(2) }
        }
        (sink as Tally).items.size
    }

    /**
     * The producer on Default again, and the consumer closes the channel inside a
     * runBlocking(Dispatchers.Default), whose body only ever steps on Default workers (#2202 review):
     * the close is heard through the run thread the block holds, so the sender is not stuck.
     */
    fun closedInBlockingOnDefault() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        abandoned.add(scope)
        val channel = Channel<Int>()
        scope.launch { channel.send(1) }
        runBlocking(Dispatchers.Default) {
            delay(PAUSE_MS)
            channel.close()
        }
    }

    /** The same collector, the same two values, one emit after the other. */
    fun oneEmitAtATime(): Int = runBlocking {
        val sink: FlowCollector<Int> = Tally()
        sink.emit(1)
        sink.emit(2)
        (sink as Tally).items.size
    }

    /** Two flows merged into the collector: merge serialises them. */
    fun mergedProducers(): Int = runBlocking {
        val sink = Tally()
        merge(flow { emit(1) }, flow { emit(2) }).collect(sink)
        sink.items.size
    }

    /** Two coroutines emit into a MutableSharedFlow, which allows it. */
    fun sharedFlowProducers(): Int = runBlocking {
        val shared = MutableSharedFlow<Int>(extraBufferCapacity = 4)
        val sink: FlowCollector<Int> = shared
        coroutineScope {
            launch { sink.emit(1) }
            launch { sink.emit(2) }
        }
        shared.replayCache.size
    }

    /** Scopes whose producers wait forever, cancelled by the test class once it has judged. */
    val abandoned = ConcurrentLinkedQueue<CoroutineScope>()

    /**
     * A producer suspended in send after its consumer returned, on a channel nobody closes: the bug.
     * Unconfined, so the send is made on the test's own thread before it suspends.
     */
    fun abandonedSender() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        abandoned.add(scope)
        val channel = Channel<Int>()
        runBlocking {
            scope.launch { channel.send(1) }
            delay(PAUSE_MS)
        }
    }

    /** The same producer, and the consumer cancels the channel when it stops. */
    fun cancelledChannel() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        abandoned.add(scope)
        val channel = Channel<Int>()
        runBlocking {
            scope.launch { channel.send(1) }
            delay(PAUSE_MS)
            channel.cancel()
        }
    }

    /**
     * The abandoned producer on kotlinx's shared Default workers (#2202): the send suspends on a thread
     * no run owns, and is heard because the coroutine was launched from the run's thread.
     */
    fun abandonedSenderOnDefault() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        abandoned.add(scope)
        val channel = Channel<Int>()
        runBlocking {
            scope.launch { channel.send(1) }
            delay(PAUSE_MS)
        }
    }

    /** The same producer on Default, and the consumer cancels the channel when it stops. */
    fun cancelledChannelOnDefault() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        abandoned.add(scope)
        val channel = Channel<Int>()
        runBlocking {
            scope.launch { channel.send(1) }
            delay(PAUSE_MS)
            channel.cancel()
        }
    }

    /**
     * Two coroutines emit into one collector at once on Default workers (#2202): the withContext block
     * steps on a thread no run owns, and its launches are heard through the run it was entered from.
     */
    fun twoProducersOnDefault(): Int = runBlocking {
        val sink: FlowCollector<Int> = Tally()
        withContext(Dispatchers.Default) {
            coroutineScope {
                launch { sink.emit(1) }
                launch { sink.emit(2) }
            }
        }
        (sink as Tally).items.size
    }

    /** The same collector on a Default worker, one emit after the other. */
    fun oneEmitAtATimeOnDefault(): Int = runBlocking {
        val sink: FlowCollector<Int> = Tally()
        withContext(Dispatchers.Default) {
            sink.emit(1)
            sink.emit(2)
        }
        (sink as Tally).items.size
    }

    /** The same producer, closed instead: close leaves the sent element to a later receive. */
    fun closedChannel(): Int = runBlocking {
        val channel = Channel<Int>(1)
        launch { channel.send(1) }
        val got = channel.receive()
        channel.close()
        got
    }

    /** produce { } with a consumer that reads everything: each send waits and is received. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun producedAndConsumed(): Int = runBlocking {
        val numbers = produce { repeat(3) { send(it) } }
        var sum = 0
        repeat(3) { sum += numbers.receive() }
        sum
    }

    companion object {
        const val PAUSE_MS = 50L
    }
}
