# Example 167: Intrinsic Monitor On Synchronizer

**Detector**: `IntrinsicMonitorOnSynchronizerDetector` (`DetectorType.INTRINSIC_MONITOR_ON_SYNCHRONIZER`), [entry 164 in the catalog](../../docs/detector-catalog/14-synchronizers-and-executors.md#164-intrinsic-monitor-on-synchronizer)

## The bug

```java
public void reserve(int count) {
    lock.lock();
    try { units -= count; } finally { lock.unlock(); }
}

public void restockOnTheMonitor(int count) {
    synchronized (lock) { units += count; }      // the monitor of the lock object, not the lock
}
```

Every Java object has a monitor, a `ReentrantLock` too, and it has nothing to do with the lock. Both
methods look guarded by `lock`, but they can run at the same time and lose an update.

`condition.wait()` in place of `condition.await()` is the same slip.

## The fix

```java
public void restock(int count) {
    lock.lock();
    try { units += count; } finally { lock.unlock(); }
}
```

## What the detector reports

| Finding | Severity | When | Shown by |
|---|---|---|---|
| `bypassedLock` | High | one lock was used through its monitor and through its own methods | `restockOnTheMonitor_excludesNobody` |
| `unheldMonitorCall` | High | `wait` or `notify` on a synchronizer whose monitor the thread does not hold, which throws | not in this example |
| `monitorOnSynchronizer` | Medium | only the monitor was used, so nothing is proven broken yet | not in this example |

`restockOnTheMonitor_excludesNobody` proves the bug without the detector as well: a second thread
completes a whole `reserve()` while the first is still inside the `synchronized` block.

Only the JDK's own classes count. A lock class you write yourself may well guard its state with
`synchronized (this)`.

With the agent attached (`collections=true`) a `synchronized` block on an instance field like this
one is seen without recording. Blocks on a static field, a local or a parameter need `fields=true`.

## Watch it fail

`restock_usesTheLock` runs the fixed code under `@AsyncTest` with `failOn = FailOn.HIGH`, so a
finding fails the test. In the `put` method of `StockLevelTest`, change `stock.restock(1)` to
`stock.restockOnTheMonitor(1)` and run it again.

## Run it

From the repository root. The first command builds the library this example tests against, once:

```bash
mvn install -DskipTests -Dlicense.mock.mode=true
mvn -f examples/167-intrinsic-monitor-on-synchronizer/pom.xml test
```
