# Example 151: Blocking On A Non-Blocking Thread

**Detector**: `BlockingOnNonBlockingThreadDetector` (`DetectorType.BLOCKING_ON_NON_BLOCKING_THREAD`), [entry 148 in the catalog](../../docs/detector-catalog/12-futures-scale-structured.md#148-blocking-on-a-non-blocking-thread)

## The bug

```java
public long quoteOnTheLoop(String symbol) throws Exception {
    return eventLoop.submit(() -> slowLookup(symbol)).get();   // the loop itself blocks
}
```

An event loop runs its tasks one after another on one thread. While that thread waits for a remote
call, every quote queued behind it waits too. With one caller at a time the loop is idle and nobody
notices. Under load the service gets slow, and nothing fails that would say why.

Reactor's non-blocking schedulers, Netty and Vert.x event loops and Kotlin's `Dispatchers.Default`
all work this way.

## The fix

```java
long price = lookups.submit(() -> slowLookup(symbol)).get();   // a pool that may block
return eventLoop.submit(() -> price).get();                    // the loop only formats
```

Reactor has `Schedulers.boundedElastic()` for this, Vert.x has `executeBlocking` and Kotlin has
`Dispatchers.IO`.

## What the detector reports

One finding, High: a blocking call on a thread that must not block, with the call and the thread.

| Test | What it shows |
|---|---|
| `quotingOnTheLoopAnswers` | the bug passes an ordinary test |
| `blockingOnTheEventLoop_isDetected` | the lookup recorded on the event loop is reported |
| `blockingOnTheLookupPool_isClean` | the same lookup on the pool is silent |

The detector knows such a thread by its class. `reactor.core.scheduler.NonBlocking` is Reactor's
marker for it, and the copy in this example only saves a dependency. In a project that uses Reactor,
delete it.

With the agent attached (`collections=true`) blocking calls reach the detector without recording.
Add the framework's own packages to the agent's `includes=` as well, such as
`reactor.core.scheduler`: its threads are started inside the framework, and the agent has to see
that to know they belong to the test.

## Run it

From the repository root. The first command builds the library this example tests against, once:

```bash
mvn install -DskipTests -Dlicense.mock.mode=true
mvn -f examples/151-blocking-on-non-blocking-thread/pom.xml test
```
