# Example 161: NIO Async Channel Concurrency

**Detector**: `NioAsyncChannelConcurrencyDetector` (`DetectorType.NIO_ASYNC_CHANNEL_CONCURRENCY`), [entry 158 in the catalog](../../docs/detector-catalog/13-lifecycle-and-io.md#158-nio-async-channel-concurrency)

## The bug

```java
try {
    write = channel.write(buf);
} catch (WritePendingException busy) {
    Thread.onSpinWait();        // another thread's write is pending: try again
    continue;
}
```

An `AsynchronousSocketChannel` allows one write at a time. A second one, started before the first
has completed, throws `WritePendingException`. The retry above makes the exception go away and keeps
the cause: several threads write to one channel with nothing deciding whose turn it is. All bytes
arrive, every waiting thread spins, and a message that needs two writes can have another one in its
middle.

The buffer has a rule of its own. Between `write(buf)` and its completion the buffer belongs to the
channel, and clearing or refilling it changes what goes out.

## The fix

```java
sendLock.lock();                // from the message's first write to its last completion
```

A queue of outgoing messages, where each completion starts the next write, works too and blocks
nobody.

## What the detector reports

| Finding | Severity | When | Shown by |
|---|---|---|---|
| `pendingOverlap` | High | a write started while one was pending on the channel, or a read while a read was | `retryingSenders_overlapAndAreReported` |
| `bufferInFlight` | Critical | a buffer was used before its operation completed | `bufferRefilledInFlight_isCritical` |
| `unshutdownGroup` | Medium | a channel group created in the round was not shut down | not in this example |
| `unorderedSubmission` | High | two threads wrote with nothing that orders them, even if the writes did not meet | only with the agent |

In the first test the peer does not read at first, so the socket buffers fill and a write stays
pending long enough to be met.

With the agent attached (`collections=true`) the channel and buffer calls are seen without
recording.

## Watch it fail

`sendsUnderTheRunner` runs the fixed code under `@AsyncTest` with `failOn = FailOn.HIGH`, so a
finding fails the test. In the `shared()` method of `ConnectionTest`, change `Connection.serialized`
to `Connection.retrying` and run it again.

## Run it

From the repository root. The first command builds the library this example tests against, once:

```bash
mvn install -DskipTests -Dlicense.mock.mode=true
mvn -f examples/161-nio-async-channel-concurrency/pom.xml test
```
