# Example 154: Pooled Object Use After Return

**Detector**: `PooledObjectUseAfterReturnDetector` (`DetectorType.POOLED_OBJECT_USE_AFTER_RETURN`), [entry 151 in the catalog](../../docs/detector-catalog/13-lifecycle-and-io.md#151-pooled-object-use-after-return)

## The bug

```java
ConnectionPool.Connection c = pool.borrow();
try {
    send(c);
} catch (IOException e) {
    pool.release(c);      // returned on the error path
} finally {
    pool.release(c);      // and again here
}
```

A pool lends each connection to one borrower at a time, and that is the only reason a borrower can
use it without a lock. After the double release this pool has the connection on its idle stack
twice. The next two borrowers both get it, and their requests mix on one socket. Nothing throws.

## The fix

Release once, in the `finally`. The pool can protect itself as well, by ignoring a release of
something it has not lent:

```java
if (!lent.remove(c)) return;
```

## What the detector reports

| Finding | Severity | When | Shown by |
|---|---|---|---|
| `doubleReturn` | Critical | an object came back while it was already in the pool | `releasedTwice_isLentToTwoBorrowers` |
| `dualActiveLease` | Critical | an object was lent while somebody still had it | `releasedTwice_isLentToTwoBorrowers` |
| `useAfterReturn` | High | an object was used after it went back | `readAfterRelease_isDetected` |

The detector judges the records in the order they are made. Record a return before the next borrower
can take the object, and a borrow after it was taken, as `ConnectionPool` does. Otherwise a correct
pool can look wrong.

With the agent attached, the pools of commons-pool2 need no recording. A hand-written pool like this
one does.

## Watch it fail

`borrowUseReleaseUnderTheRunner` runs the fixed code under `@AsyncTest` with `failOn = FailOn.HIGH`,
so a finding fails the test. In `ConnectionPoolTest`, move the `recordUse` call after
`SHARED.release(c)` and run it again.

## Run it

From the repository root. The first command builds the library this example tests against, once:

```bash
mvn install -DskipTests -Dlicense.mock.mode=true
mvn -f examples/154-pooled-object-use-after-return/pom.xml test
```
