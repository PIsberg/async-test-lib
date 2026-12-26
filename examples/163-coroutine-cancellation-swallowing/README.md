# Example 163: Coroutine Cancellation Swallowing

**Detector**: `CoroutineCancellationSwallowingDetector` (`DetectorType.COROUTINE_CANCELLATION_SWALLOWING`), [entry 160 in the catalog](../../docs/detector-catalog/13-lifecycle-and-io.md#160-coroutine-cancellation-swallowing)

## The bug

```kotlin
repeat(maxTurns) {
    try {
        delay(5)
        fetch()
    } catch (e: Exception) {        // meant for fetch errors
        errors.incrementAndGet()
    }
}
```

Cancelling a coroutine makes its next suspending call throw a `CancellationException`, and that is
an `Exception`. The handler counts it as a failed fetch and the loop goes round. Now every `delay`
throws at once, so the loop spins, and `cancelAndJoin()` waits until it runs out of turns. A `while
(true)` never does. `runCatching` around a suspending call has the same effect.

## The fix

```kotlin
} catch (e: CancellationException) {
    throw e                         // before any other handler
} catch (e: Exception) {
    errors.incrementAndGet()
}
```

## What the detector reports

One finding per step, `swallowedCancellation`, High: a coroutine caught its own cancellation and
went on.

| Test | What it shows |
|---|---|
| `catchingException_swallowsTheCancellation` | the loop turns after `cancel()`, and the finding |
| `rethrowingTheCancellation_stopsTheLoop` | the fix ends at once |
| `awaitedSourceCancelled_fallbackIsSilent` | catching somebody else's cancellation is fine |

The last one matters. `await()` on a cancelled `Deferred` throws a `CancellationException` as well,
and falling back to a default is a reasonable answer to that. The detector asks the coroutine's own
`Job` whether it is cancelled, and here it is not.

With the agent attached (`fields=true`) the handlers of suspend functions are followed without
recording.

## Watch it fail

`pollsAndCancelsUnderTheRunner` runs the fixed code under `@AsyncTest` with `failOn = FailOn.HIGH`,
so a finding fails the test. In the `loopFor` function of `PollerTest`, change
`poller.pollLoopFixed(200)` to `poller.pollLoop(200)` and run it again.

## Run it

From the repository root. The first command builds the library this example tests against, once:

```bash
mvn install -DskipTests -Dlicense.mock.mode=true
mvn -f examples/163-coroutine-cancellation-swallowing/pom.xml test
```
