# Future Ignored Example

This example demonstrates the **FutureIgnoredDetector** (Phase 12, since `async-test-lib` 0.10.0).

## The Problem

`EventBus.publish()` calls `executor.submit(handler)` but discards the returned `Future`.
When the handler throws an exception, the exception is captured inside the `Future` but
never retrieved via `get()`. The calling code has no way to detect that the task failed —
the bus appears to be publishing events normally while silently swallowing every failure.

## Why Sequential Tests Miss This Bug

```java
@Test
void part1_eventPublished_singleThread() throws Exception {
    AtomicBoolean handled = new AtomicBoolean(false);
    bus.publish(() -> handled.set(true));
    executor.shutdown();
    executor.awaitTermination(1, TimeUnit.SECONDS);
    assertTrue(handled.get()); // ✅ Passes — the task happened to succeed
}
```

With one thread and a successful handler the ignored Future causes no visible symptom.
The test never submits a failing handler, so the bug is invisible.

## How `@AsyncTest` Exposes the Bug

```java
@AsyncTest(threads = 4, invocations = 3, failOn = FailOn.LOW,
        includes = DetectorType.FUTURE_IGNORED)
void part2_detectsIgnoredFuture() {
    Future<?> ignored = executor.submit(() -> {
        throw new IllegalStateException("handler failed");
    });
    AsyncTestContext.futureIgnoredDetector()
            .recordSubmit(ignored, "EventBus.publish", Thread.currentThread());
}
```

The detector reports:

```
IGNORED FUTURE DETECTED:
  - Future for task 'EventBus.publish' submitted by thread 'async-test-worker-2 (id=48)' was never
    inspected — exceptions thrown by the task are silently swallowed
    ... and 11 more like it, different only in numbers
```

## Running the Example

```bash
mvn -f ../../pom.xml install -DskipTests -Dlicense.mock.mode=true
mvn -f pom.xml test
```

The tests pass. Remove `@Disabled` from `part2_detectsIgnoredFuture`
in `FutureIgnoredTest` and run them again: that test fails with the report above.
`part3_fixed_futureInspected_concurrent` is the same run on the fixed code,
and it passes.

## The Fix

```java
Future<?> publishTracked(Runnable handler) {
    return executor.submit(handler); // ✅ Caller receives the Future
}

// At call site:
Future<?> f = bus.publishTracked(handler);
try {
    f.get(5, TimeUnit.SECONDS); // ✅ Propagates exceptions
} catch (ExecutionException e) {
    log.error("Handler failed", e.getCause());
}
```

## Severity

| Failure mode | Symptom |
|-------------|---------|
| Silent exception swallowing | Background tasks fail; the application state diverges invisibly |
| Lost error signals | Monitoring shows healthy submission rate while all tasks fail silently |
