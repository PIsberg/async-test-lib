# Example 179: Parked with a Lock

**Detector**: `LockSupportMisuseDetector` (`DetectorType.LOCK_SUPPORT_MISUSE`), [entry 176 in the catalog](../../docs/detector-catalog/14-synchronizers-and-executors.md#176-locksupport-misuse)

## The bugs

```java
public synchronized boolean awaitInsideTheLock(long millis) {
    while (!open && timeIsLeft()) {
        LockSupport.parkNanos(this, left());   // open() is synchronized too
    }
    return open;
}
```

`LockSupport.park` looks like `wait()`. It does not release the lock. The thread that wants to open the
gate waits for the lock until the visitor gives up.

The second one looks right and spins:

```java
while (!open && timeIsLeft()) {
    LockSupport.parkNanos(this, left());
}
```

`park` does not throw when the thread is interrupted. It returns at once and leaves the interrupt set, so
from then on every call returns at once and the loop takes a whole core.

## The fix

```java
boolean interrupted = false;
while (!open && timeIsLeft()) {              // open is volatile, and no lock is held
    LockSupport.parkNanos(this, left());
    interrupted |= Thread.interrupted();     // clears it, so the next park waits
}
if (interrupted) {
    Thread.currentThread().interrupt();      // the caller may want to know
}
```

## What the detector reports

For the first bug one finding, Medium: the lock, the call and the longest wait. It is High when the thread
has not come back by the end of the run. For the second bug one finding, High, once three calls in a row
returned because of the interrupt. With the agent attached (`collections=true`) nothing has to be
recorded.

`aVisitorInsideTheLockKeepsTheOpenerOut` and `aDeafVisitorSpins` show both effects without the detector.

## Watch it fail

`visitorsUnderTheRunner` runs the fixed code under `@AsyncTest` with `failOn = FailOn.MEDIUM`, so a
finding fails the test. In the `visit` method of `GateTest`, change `gate.await` to
`gate.awaitInsideTheLock` and run it again.

## Run it

From the repository root. The first command builds the library this example tests against, once:

```bash
mvn install -DskipTests -Dlicense.mock.mode=true
mvn -f examples/179-parked-with-a-lock/pom.xml test
```
