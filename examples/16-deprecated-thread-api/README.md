# Deprecated Thread API Example

This example demonstrates the **DeprecatedThreadApiDetector** (Phase 12, since `async-test-lib` 0.10.0).

## The Problem

`WorkerManager.forceStop()` calls `Thread.stop()` to forcibly terminate a worker thread.
`Thread.stop()` works by throwing `ThreadDeath` into the target thread at an arbitrary
execution point — releasing every monitor the thread holds on the way out. Any shared
object that the thread was mutating is left in an inconsistent state. The API was
deprecated in Java 1.2 and its implementation was removed in Java 20.

Other flagged APIs: `Thread.suspend()`, `Thread.resume()`, `Thread.destroy()`,
`Thread.countStackFrames()` — all carry similar dangers or are simply non-functional
in modern JVMs.

## Why Sequential Tests Miss This Bug

```java
@Test
void part1_workerStarted_singleThread() throws Exception {
    mgr.startWorker();
    assertNotNull(mgr.worker); // ✅ Passes — tests start-up only, uses safe cancel path
}
```

The test exercises the happy path without ever calling `forceStop()`, so the dangerous
API is never reached.

## How `@AsyncTest` Exposes the Bug

```java
@AsyncTest(threads = 4, invocations = 3, failOn = FailOn.LOW,
        includes = DetectorType.DEPRECATED_THREAD_API)
void part2_detectsDeprecatedApi() throws Exception {
    WorkerManager mgr = new WorkerManager();
    mgr.startWorker();
    AsyncTestContext.deprecatedThreadApiDetector()
            .recordApiUse("Thread.stop", Thread.currentThread());
    try {
        mgr.forceStop();
    } catch (UnsupportedOperationException | NoSuchMethodError refused) {
        // Thread.stop() throws since Java 20, and later JDKs no longer have the method. An
        // exception that left the body would fail the run before the detector's report.
    } finally {
        mgr.cancelGracefully();
    }
}
```

The detector reports:

```
DEPRECATED THREAD API USAGE DETECTED:
  - Thread 'async-test-worker-2' called deprecated API 'Thread.stop' — this method is unsafe and
    was removed/deprecated in Java 20+
    ... and 11 more like it, different only in numbers
```

## Running the Example

```bash
mvn -f ../../pom.xml install -DskipTests -Dlicense.mock.mode=true
mvn -f pom.xml test
```

The tests pass. Remove `@Disabled` from `part2_detectsDeprecatedApi`
in `DeprecatedThreadApiTest` and run them again: that test fails with the report above.

## The Fix

```java
void cancelGracefully() throws InterruptedException {
    if (worker != null) {
        cancelled.set(true);   // ✅ Signal cooperative exit
        worker.interrupt();    // ✅ Wake up sleeping/waiting calls
        worker.join(500);      // ✅ Wait for clean shutdown
    }
}
```

## Severity

| Failure mode | Symptom |
|-------------|---------|
| Corrupted shared state | Objects mutated by the stopped thread are left half-updated |
| `UnsupportedOperationException` | `Thread.stop()` throws on Java 20+ — not just deprecated |
