# Boxed Primitive Lock Example

This example demonstrates the **BoxedPrimitiveLockDetector** (Phase 12, since `async-test-lib` 0.10.0).

## The Problem

`SessionRegistry.registerSession()` retrieves an `Integer` from `AtomicInteger.get()` and
uses it as a `synchronized` lock object. The JVM interns all `Integer` values in the range
−128..127 (via `Integer.valueOf()` caching). This means **every class in the JVM that
synchronises on `Integer.valueOf(N)` for the same N shares the same monitor** — including
completely unrelated code in third-party libraries.

The same hazard applies to:
- `Boolean.TRUE` / `Boolean.FALSE`
- `Long` values in −128..127
- Interned `String` literals

## Why Sequential Tests Miss This Bug

```java
@Test
void part1_registerSession_singleThread() {
    SessionRegistry registry = new SessionRegistry();
    assertEquals(1, registry.registerSession("alice")); // ✅ Passes
    assertEquals(2, registry.registerSession("bob"));   // ✅ Passes
}
```

Single-threaded code never races on the monitor, so the accidental sharing is invisible.
The counter increments correctly and the test passes.

## How `@AsyncTest` Exposes the Bug

```java
@AsyncTest(threads = 4, invocations = 3, failOn = FailOn.LOW,
        includes = DetectorType.BOXED_PRIMITIVE_LOCK)
void part2_detectsBoxedPrimitiveLock() {
    Integer lockObj = sharedRegistry.sessionCount.get(); // what registerSession() locks on
    AsyncTestContext.boxedPrimitiveLockDetector()
            .recordLockAcquire(lockObj, Thread.currentThread(), "SessionRegistry.registerSession");
    sharedRegistry.registerSession("alice");
}
```

The detector reports:

```
BOXED PRIMITIVE LOCK DETECTED:
  - Thread 'async-test-worker-3' synchronized on cached Integer(0) at
    [SessionRegistry.registerSession] — this is a JVM-global shared instance; any code using the
    same value as a lock will accidentally share your monitor
    ... and 11 more like it, different only in numbers
```

## Running the Example

```bash
mvn -f ../../pom.xml install -DskipTests -Dlicense.mock.mode=true
mvn -f pom.xml test
```

The tests pass. Remove `@Disabled` from `part2_detectsBoxedPrimitiveLock`
in `BoxedPrimitiveLockTest` and run them again: that test fails with the report above.
`part3_fixed_dedicatedLock_concurrent` is the same run on the fixed code,
and it passes.

## The Fix

```java
private final Object lock = new Object(); // ✅ Dedicated, private, not shared

int registerSessionFixed(String userId) {
    synchronized (lock) {
        return sessionCount.incrementAndGet();
    }
}
```

## Severity

| Failure mode | Symptom |
|-------------|---------|
| Unexpected contention | Unrelated code blocks on the same monitor — mysterious latency |
| Deadlock risk | Two unrelated classes lock on the same cached Integer in different orders |
