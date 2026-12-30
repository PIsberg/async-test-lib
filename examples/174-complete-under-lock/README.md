# Example 174: Complete Under Lock

**Detector**: `CompletableFutureCompleteUnderLockDetector` (`DetectorType.COMPLETABLE_FUTURE_COMPLETE_UNDER_LOCK`), [entry 171 in the catalog](../../docs/detector-catalog/14-synchronizers-and-executors.md#171-completablefuture-complete-under-lock)

## The bug

```java
synchronized (this) {
    CompletableFuture<String> confirmation = waiting.remove(id);
    confirmation.complete("confirmed");   // runs every thenAccept registered on it, with the lock held
}
```

`complete` does not only store the value. It runs each function registered with `thenApply`, `thenAccept`,
`whenComplete` and the like before it returns, on the same thread. The desk does not know who
registered one. If a listener takes a lock, sends a mail or asks the desk something, it does that
inside the desk's critical section.

## The fix

```java
CompletableFuture<String> confirmation;
synchronized (this) {
    confirmation = waiting.remove(id);
}
confirmation.complete("confirmed");
```

The lock guards the map. Completing the future needs no lock, so it moves behind the block.
`completeAsync(supplier, executor)` is the other way out: the listeners then run on the executor.

## What the detector reports

| Finding | Severity | When |
|---|---|---|
| `externalLock` | High | a listener took another lock: a thread that takes the two in the other order deadlocks with it |
| `blockingCall` | High | a listener waited: everybody who wants the lock waited as long |
| `reentry` | High | a listener took the held lock again, and saw the state it guards half updated |
| `dependentUnderLock` | Medium | a listener of another class ran, and did none of that this time |

The finding names the line that completes, the listener, and what it did where. With the agent
attached (`collections=true`) nothing needs recording.

`confirmInsideTheLock_keepsOtherCallersWaiting` shows the effect without the detector: while a listener
is busy, another thread cannot open an order.

## Watch it fail

`ordersUnderTheRunner` runs the fixed code under `@AsyncTest` with `failOn = FailOn.HIGH`, so a
finding fails the test. In the `confirm` method of `OrderDeskTest`, change `desk.confirm(id)` to
`desk.confirmInsideTheLock(id)` and run it again.

## Run it

From the repository root. The first command builds the library this example tests against, once:

```bash
mvn install -DskipTests -Dlicense.mock.mode=true
mvn -f examples/174-complete-under-lock/pom.xml test
```
