# Example 153: Concurrent Close Race

**Detector**: `ConcurrentCloseRaceDetector` (`DetectorType.CONCURRENT_CLOSE_RACE`), [entry 150 in the catalog](../../docs/detector-catalog/13-lifecycle-and-io.md#150-concurrent-close-race)

## The bug

```java
public void close() {
    if (closed) return;        // two threads can both read false here
    pool.free(buffer);         // so both give the buffer back
    closed = true;
}
```

A connection returns its buffer to a pool when it is closed. With a plain `boolean` as the guard,
two threads that close it together both free the buffer, and the pool later lends it to two owners.
A reader has the same problem from the other side: it passes the open check, another thread closes,
and it goes on reading a buffer that is no longer its own.

Nothing throws. The damage appears later, in somebody else's bytes.

## The fix

```java
if (!closedGate.compareAndSet(false, true)) return;   // one closer wins
lifecycle.writeLock().lock();                         // and waits for reads in progress
```

Every read holds the read lock of the same `ReadWriteLock`. The `compareAndSet` alone would stop the
double free, but not a close in the middle of a read.

## What the detector reports

All four findings are High:

| Finding | When | Shown by |
|---|---|---|
| `concurrentClose` | two threads were inside the teardown at once | `twoClosersPastAPlainFlag_areDetected` |
| `doubleClose` | a thread ran the teardown after another had finished it | the same test: which of the two it sees is up to the scheduler |
| `useDuringClose` | an operation and a teardown overlapped | `aCloseInsideARead_isDetected` |
| `useAfterClose` | an operation started after the teardown had finished | not in this example |

Where the records go decides whether they are right. Record an operation after its open check, and
the close after its caller has won the gate, as `BufferedConnection.Probe` does. A caller that loses
the gate records nothing.

With the agent attached (`collections=true`) some JDK classes are followed without recording,
`ZipFile`, `Deflater` and `Scanner` among them. A class of your own needs the calls shown here.

## Watch it fail

`guardedConnectionUnderTheRunner` runs the fixed code under `@AsyncTest` with `failOn =
FailOn.HIGH`, so a finding fails the test. In `BufferedConnectionTest`, change
`BufferedConnection.guarded` to `BufferedConnection.unguarded` and run it again.

## Run it

From the repository root. The first command builds the library this example tests against, once:

```bash
mvn install -DskipTests -Dlicense.mock.mode=true
mvn -f examples/153-concurrent-close-race/pom.xml test
```
