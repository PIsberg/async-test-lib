# Interrupt Swallowing Example

This example demonstrates the **InterruptSwallowingDetector** (Phase 12, since `async-test-lib` 0.10.0).

## The Problem

`TaskRunner.runWithSleep()` catches `InterruptedException` but silently discards it — neither
rethrowing nor calling `Thread.currentThread().interrupt()` to restore the interrupted state.

The consequence: any code up the call stack that checks `Thread.isInterrupted()` (e.g., an
executor shutdown handler or a cooperative-cancellation loop) will never see the interrupt.
The thread simply continues running as if it was never cancelled.

## Why Sequential Tests Miss This Bug

```java
@Test
void part1_runnerCompletes_singleThread() {
    TaskRunner runner = new TaskRunner();
    assertDoesNotThrow(() -> runner.runWithSleep(1));
    // ✅ Passes — the sleep completes normally; the interrupt path is never exercised
}
```

No thread interrupts the runner in a single-threaded test, so the buggy `catch` block is
never reached. All assertions pass and the problem is invisible.

## How `@AsyncTest` Exposes the Bug

```java
@AsyncTest(threads = 4, invocations = 3, failOn = FailOn.LOW,
        includes = DetectorType.INTERRUPT_SWALLOWING)
void part2_detectsInterruptSwallowing() {
    Thread worker = Thread.currentThread();
    worker.interrupt();
    new TaskRunner().runWithSleep(10);
    AsyncTestContext.interruptSwallowingDetector()
            .recordCatch(worker, "TaskRunner.runWithSleep", worker.isInterrupted());
}
```

The detector reports:

```
INTERRUPT SWALLOWING DETECTED:
  - Thread 'async-test-worker-15' caught InterruptedException at [TaskRunner.runWithSleep] without
    restoring the interrupt flag — call Thread.currentThread().interrupt() or rethrow the
    exception
    ... and 11 more like it, different only in numbers
```

## Running the Example

```bash
mvn -f ../../pom.xml install -DskipTests -Dlicense.mock.mode=true
mvn -f pom.xml test
```

The tests pass. Remove `@Disabled` from `part2_detectsInterruptSwallowing`
in `InterruptSwallowingTest` and run them again: that test fails with the report above.
`part3_fixed_restoresInterruptFlag_concurrent` is the same run on the fixed code,
and it passes.

## The Fix

```java
void runWithSleepFixed(long ms) {
    try {
        Thread.sleep(ms);
    } catch (InterruptedException e) {
        Thread.currentThread().interrupt(); // ✅ Restore the flag
    }
}
```

## Severity

| Failure mode | Symptom |
|-------------|---------|
| Silent cancellation suppression | Executors cannot be shut down cleanly; cooperative-cancel loops spin forever |
| Lost wake-up | Blocking calls that should unblock on interrupt keep sleeping |
