# Example 155: Alien Call Under Lock

**Detector**: `AlienCallUnderLockDetector` (`DetectorType.ALIEN_CALL_UNDER_LOCK`), [entry 152 in the catalog](../../docs/detector-catalog/13-lifecycle-and-io.md#152-alien-call-under-lock)

## The bug

```java
public synchronized void publish(String event) {
    for (Consumer<String> l : listeners) {
        l.accept(event);        // somebody else's code, inside our monitor
    }
}
```

The bus lends its monitor to every listener. One of them writes to an audit log and takes the log's
lock while the bus's is held. If another thread holds the log's lock and calls `subscribe`, the two
deadlock.

`LOCK_ORDER` needs to see both orders in one run before it can say anything. Here one order is
enough, because calling unknown code under a lock is the mistake.

## The fix

```java
List<Consumer<String>> snapshot;
synchronized (this) {
    snapshot = List.copyOf(listeners);
}
for (Consumer<String> l : snapshot) {
    l.accept(event);            // no lock held
}
```

A listener that unsubscribes during a `publish` can now still get that event.

## What the detector reports

All three findings are High:

| Finding | When the callback, under the caller's lock, | Shown by |
|---|---|---|
| `externalLock` | took another lock | `closedCall_listenerTakesItsLockUnderTheBus` |
| `blockingCall` | blocked | not in this example |
| `reentry` | called back into the lock's owner | not in this example |

A listener that does none of these is silent even under the lock
(`closedCall_pureListenerIsSilent`). The detector asks the lock itself whether the thread holds it,
so the fixed bus keeps the same recording calls and reports nothing.

With the agent attached (`collections=true`) a `Consumer`, `Runnable`, `Supplier` and the like
called under a lock are followed without recording, when the callback's class is in another package
than its caller.

## Watch it fail

`publishUnderTheRunner` runs the fixed code under `@AsyncTest` with `failOn = FailOn.HIGH`, so a
finding fails the test. In `EventBusTest`, for `SHARED`, change `EventBus.openCalls` to
`EventBus.closedCalls` and run it again.

## Run it

From the repository root. The first command builds the library this example tests against, once:

```bash
mvn install -DskipTests -Dlicense.mock.mode=true
mvn -f examples/155-alien-call-under-lock/pom.xml test
```
