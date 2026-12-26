# Uncaught Exception Handler Example

This example demonstrates the **UncaughtExceptionHandlerDetector** (Phase 12, since `async-test-lib` 0.10.0).

## The Problem

`OrderProcessor.processAsync()` starts a `Thread` but never installs an
`UncaughtExceptionHandler`. When the thread throws (e.g., `IllegalArgumentException` for a
negative order ID) the exception is routed to the default `ThreadGroup` handler, which
**prints to stderr and discards it**. The submitting code has no way to observe the
failure — the thread pool silently replaces the dead thread and work appears to continue
normally.

## Why Sequential Tests Miss This Bug

```java
@Test
void part1_processOrder_singleThread() throws Exception {
    Thread worker = proc.processAsync(42); // valid order — no throw
    worker.join(1000);
    assertFalse(worker.isAlive()); // ✅ Passes — join() returns on normal exit too
}
```

`join()` returns when the thread terminates, whether by normal completion or by throwing.
The test does not verify that the work succeeded, only that the thread is done.

## How `@AsyncTest` Exposes the Bug

```java
@AsyncTest(threads = 4, invocations = 3, failOn = FailOn.LOW,
        includes = DetectorType.UNCAUGHT_EXCEPTION_HANDLER)
void part2_detectsMissingHandler() throws Exception {
    new OrderProcessor().processAsync(-1).join(1000);
}
```

The detector reports:

```
UNCAUGHT EXCEPTION HANDLER MISSING DETECTED:
  - Thread 'Thread-23' threw 'IllegalArgumentException' but had no custom UncaughtExceptionHandler
    — the exception was only printed to stderr and ignored by the submitter
    ... and 11 more like it, different only in numbers
```

## Running the Example

```bash
mvn -f ../../pom.xml install -DskipTests -Dlicense.mock.mode=true
mvn -f pom.xml test
```

The tests pass. Remove `@Disabled` from `part2_detectsMissingHandler`
in `UncaughtExceptionHandlerTest` and run them again: that test fails with the report above.
`part3_fixed_handlerCapturesException_concurrent` is the same run on the fixed code,
and it passes.

## The Fix

```java
Thread processAsyncFixed(int orderId, AtomicReference<Throwable> errorCapture) {
    Thread t = new Thread(() -> {
        if (orderId < 0) throw new IllegalArgumentException("Invalid order: " + orderId);
    });
    t.setUncaughtExceptionHandler((th, ex) -> errorCapture.set(ex)); // ✅
    t.start();
    return t;
}
```

Or wrap in a `CompletableFuture` / `ExecutorService` which surfaces exceptions through
`Future.get()` and `CompletableFuture.exceptionally()`.

## Severity

| Failure mode | Symptom |
|-------------|---------|
| Silent failure | Background tasks fail; the application state is partially updated |
| Stderr-only notification | Failures only appear in logs — no metric, no alert, no retry |
