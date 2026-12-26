# Example 162: Mapped Byte Buffer Lifecycle Race

**Detector**: `MappedByteBufferLifecycleRaceDetector` (`DetectorType.MAPPED_BYTE_BUFFER_LIFECYCLE_RACE`), [entry 159 in the catalog](../../docs/detector-catalog/13-lifecycle-and-io.md#159-mapped-byte-buffer-lifecycle-race)

## The bug

```java
if (closed.get()) return -1;
// another thread closes the segment and unmaps it here
return mapping.slice(index, 1).get(0);      // reads an address that is gone
```

A `MappedByteBuffer` has no `close()`, so storage engines unmap with `Unsafe.invokeCleaner`. A read
after that crashes the JVM, or returns whatever has been mapped there since. Neither is an exception
a test could catch. The flag does not help, atomic or not, because the unmap can land between the
check and the read.

## The fix

```java
lock.readLock().lock();         // around the check and the read
lock.writeLock().lock();        // around the unmap, which now waits for the readers
```

## What the detector reports

| Finding | Severity | When | Shown by |
|---|---|---|---|
| `useAfterUnmap` | Critical | a buffer, or a slice of it, was used after the unmap | `flagGuarded_readAfterUnmapIsCritical` |
| `accessPastTruncation` | Critical | a read went past the end of a file that was cut short | not in this example |
| `truncatedUnderMapping` | High | a file was truncated below a mapping that is still live | `truncateUnderALiveMapping_isHigh` |
| `unorderedUnmap` | Critical | nothing orders the unmap after another thread's last read | only with the agent |

This example never unmaps anything. `Probe.unmapping` marks the place where a real segment would, so
the buggy read is reported and cannot take the test run down with it.

With the agent attached (`collections=true`) mapping, slicing, reading, truncating and
`invokeCleaner` are seen without recording.

## Watch it fail

`readsAndClosesUnderTheRunner` runs the fixed code under `@AsyncTest` with `failOn = FailOn.HIGH`,
so a finding fails the test. In the `segmentFor` method of `LogSegmentTest`, change
`LogSegment.lockGuarded` to `LogSegment.flagGuarded` and run it again.

## Run it

From the repository root. The first command builds the library this example tests against, once:

```bash
mvn install -DskipTests -Dlicense.mock.mode=true
mvn -f examples/162-mapped-byte-buffer-lifecycle-race/pom.xml test
```
