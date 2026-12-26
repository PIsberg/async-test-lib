# Example 159: NIO File Lock Concurrency

**Detector**: `NioFileLockConcurrencyDetector` (`DetectorType.NIO_FILE_LOCK_CONCURRENCY`), [entry 156 in the catalog](../../docs/detector-catalog/13-lifecycle-and-io.md#156-nio-file-lock-concurrency)

## The bug

```java
try (FileChannel ch = FileChannel.open(file, WRITE, APPEND)) {
    FileLock lock = ch.lock();       // held by the JVM, not by this thread
    ch.write(entry);
    lock.release();
}
```

A `FileLock` keeps other processes out. Two threads of one JVM do not wait for each other on it,
even through two channels: the second one gets an `OverlappingFileLockException`. In a quiet test
the two rarely meet, so the code passes and fails under load.

## The fix

```java
jvmLock.lock();                      // for the threads of this JVM
try {
    // open, ch.lock(), write, release, as before: for other processes
} finally {
    jvmLock.unlock();
}
```

One `ReentrantLock` per file, held from before `lock()` until after `release()`.

## What the detector reports

| Finding | Severity | When | Shown by |
|---|---|---|---|
| `unserializedFileLock` | High | two threads locked overlapping ranges of one file with no JVM lock in common | `processLockOnly_isUnserializedEvenWithoutACollision` |
| `leakedFileLock` | Medium | a lock was still valid at the end of the round | `leakedLock_isMedium` |

The first is reported whether or not the locks collided. In that test the two threads run one after
the other, no exception is thrown, and the finding is there.

With the agent attached (`collections=true`) the lock calls and the JVM locks are seen without
recording. Without it, declare the JVM lock with `AsyncTestContext.holdingLock`, or the detector
does not know about it.

## Watch it fail

`appendsUnderTheRunner` runs the fixed code under `@AsyncTest` with `failOn = FailOn.HIGH`, so a
finding fails the test. In the `shared()` method of `JournalTest`, change `Journal.withJvmLock` to
`Journal.processLockOnly` and run it again.

## Run it

From the repository root. The first command builds the library this example tests against, once:

```bash
mvn install -DskipTests -Dlicense.mock.mode=true
mvn -f examples/159-nio-file-lock-concurrency/pom.xml test
```
