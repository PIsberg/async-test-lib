# Example 152: Kotlin Mutex Reentrancy

**Detector**: `KotlinMutexReentrancyDetector` (`DetectorType.KOTLIN_MUTEX_REENTRANCY`), [entry 149 in the catalog](../../docs/detector-catalog/12-futures-scale-structured.md#149-kotlin-mutex-reentrancy)

## The bug

```kotlin
suspend fun refresh(symbol: String) = mutex.withLock {
    val fresh = withContext(Dispatchers.IO) { source(symbol) }
    update(symbol, fresh)                       // takes the same mutex again
}

suspend fun update(symbol: String, price: Int) = mutex.withLock { ... }
```

A kotlinx `Mutex` is not reentrant, unlike `synchronized` or a `ReentrantLock`. The inner `withLock`
waits for the outer one to end, and the outer one waits for the block the inner one is in. Nothing
throws. The refresh never returns, and a `withTimeout` around it reports a timeout that does not
mention the mutex.

It hides best when the second `withLock` sits inside a `withContext` block. That block runs as a
child coroutine, so it does not look like the same caller locking twice.

## The fix

```kotlin
suspend fun refreshFixed(symbol: String) {
    val fresh = withContext(Dispatchers.IO) { source(symbol) }   // nothing locked while loading
    mutex.withLock { updateLocked(symbol, fresh) }               // expects the lock to be held
}
```

It also stops the slow load from holding up everybody else who needs the lock.

## What the detector reports

One finding, High: a mutex locked again by the coroutine that holds it, or by a scope that coroutine
is suspended for.

| Test | What it shows |
|---|---|
| `refreshNeverFinishes` | the bug hangs, and only a timeout ends it |
| `relockingFromTheWithContextBlock_isDetected` | the same calls, recorded, are reported |
| `lockingOnlyToStore_isClean` | the fix finishes and is silent |

With the agent attached (`collections=true`, with your package and `kotlinx.coroutines` in
`includes=`) the locks are seen without recording. The second test records them by hand, with plain
objects in place of the two coroutines' `Job`s.

## Run it

From the repository root. The first command builds the library this example tests against, once:

```bash
mvn install -DskipTests -Dlicense.mock.mode=true
mvn -f examples/152-kotlin-mutex-reentrancy/pom.xml test
```
