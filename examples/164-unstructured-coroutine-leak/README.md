# Example 164: Unstructured Coroutine Leak

**Detector**: `UnstructuredCoroutineLeakDetector` (`DetectorType.UNSTRUCTURED_COROUTINE_LEAK`), [entry 161 in the catalog](../../docs/detector-catalog/13-lifecycle-and-io.md#161-unstructured-coroutine-leak)

## The bug

```kotlin
fun startGlobal(): Job = GlobalScope.launch {
    while (isActive) { latest = load(); delay(10) }
}

override fun close() = scope.cancel()       // cancels another scope than the loop's
```

`GlobalScope` belongs to nobody, so closing the refresher does not stop its loop. It goes on polling
after the test has passed, and through the tests that run after it. It has no thread of its own
either: it borrows kotlinx's shared workers, so a detector that looks for leaked threads or
executors finds none.

## The fix

```kotlin
private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

fun start(): Job = scope.launch { ... }     // close() cancels this one
```

Where the work has an end, `coroutineScope { launch { ... } }` is better still: it does not return
before its children have finished (`refreshOnce`).

## What the detector reports

One finding per launch site, `coroutineOutlivedRun`, High: a coroutine launched during the run was
still active when it ended.

| Test | What it shows |
|---|---|
| `globalScopeLoop_outlivesClose` | the loop is active after `close()`, and the finding |
| `ownScopeLoop_endsWithClose` | the fix ends with its owner |
| `structuredRefresh_isSilent` | structured work is over when it returns |

Coroutines that are still active get 200 ms in all to finish first. In a JUnit run the detector also
waits for `@AfterEach` and `@AfterAll`, so cancelling a scope there is fine.

With the agent attached (`collections=true`) every `launch` and `async` is followed without
recording.

## Watch it fail

`startsAndClosesUnderTheRunner` runs the fixed code under `@AsyncTest` with `failOn = FailOn.HIGH`,
so a finding fails the test. In the `startFor` function of `PriceRefresherTest`, change
`refresher.start()` to `refresher.startGlobal()` and run it again.

## Run it

From the repository root. The first command builds the library this example tests against, once:

```bash
mvn install -DskipTests -Dlicense.mock.mode=true
mvn -f examples/164-unstructured-coroutine-leak/pom.xml test
```
