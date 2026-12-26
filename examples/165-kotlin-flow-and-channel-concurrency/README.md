# Example 165: Kotlin Flow and Channel Concurrency

**Detector**: `KotlinFlowAndChannelConcurrencyDetector` (`DetectorType.KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY`), [entry 162 in the catalog](../../docs/detector-catalog/13-lifecycle-and-io.md#162-kotlin-flow-and-channel-concurrency)

Two bugs, one with a flow and one with a channel.

## The flow bug

```kotlin
sources.forEach { source ->
    launch(Dispatchers.Default) { source.collect { sink.emit(it) } }   // one coroutine per source
}
```

A `FlowCollector` expects one `emit` at a time. The `flow { }` builder checks this and throws. A
collector you write yourself does not, so `EventCounter` can read its count, suspend, and write back
over the other coroutine's update.

The fix is to merge the sources, so that one coroutine emits:

```kotlin
merge(*sources.toTypedArray()).collect { sink.emit(it) }
```

## The channel bug

```kotlin
suspend fun firstReply(replies: Channel<String>): String = replies.receive()   // and leaves
```

The producer has more to send. Its next `send` on a channel without a buffer suspends until somebody
receives, and nobody will. A suspended coroutine is not a blocked thread, so a deadlock detector has
nothing to look at.

The fix is to tell the producer:

```kotlin
firstReply(replies).also { replies.cancel() }     // ends the pending send
```

## What the detector reports

Both findings are High:

| Finding | When | Shown by |
|---|---|---|
| `concurrentEmit` | an `emit` started while another coroutine was inside one on the same collector | `fanInDirect_emitsConcurrently` |
| `stuckChannelWaiter` | a `send` or `receive` was still suspended at the end, on a channel nobody closed | `firstReply_leavesTheProducerInSend` |

`MutableSharedFlow` and `MutableStateFlow` are safe to emit into from several coroutines and are
never reported.

With the agent attached (`fields=true`) the emits, sends and receives are followed without
recording.

## Watch it fail

`fansInAndRepliesUnderTheRunner` runs the fixed code under `@AsyncTest` with `failOn = FailOn.HIGH`,
so a finding fails the test. In the `fanInFor` function of `AuditPipelineTest`, change
`pipeline.fanIn` to `pipeline.fanInDirect` and run it again.

## Run it

From the repository root. The first command builds the library this example tests against, once:

```bash
mvn install -DskipTests -Dlicense.mock.mode=true
mvn -f examples/165-kotlin-flow-and-channel-concurrency/pom.xml test
```
