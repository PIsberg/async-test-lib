# Shared TimeZone Example

This example demonstrates the **SharedTimeZoneDetector** (Phase 12, since `async-test-lib` 0.10.0).

## The Problem

`SchedulingService.getOffsetHours()` calls `setRawOffset()` on a shared `TimeZone` instance.
`TimeZone` is a mutable class — `setRawOffset()` modifies the object in place and is not
thread-safe. When multiple threads call `getOffsetHours()` concurrently:

1. Thread A writes offset +5h
2. Thread B writes offset −3h
3. Thread A reads back −3h (B's value)

The resulting offset arithmetic is silently wrong, with no exception thrown.

## Why Sequential Tests Miss This Bug

```java
@Test
void part1_getOffset_singleThread() {
    SchedulingService svc = new SchedulingService();
    assertEquals(5, svc.getOffsetHours(5 * 3_600_000)); // ✅ Passes
}
```

Sequential execution means the write and read are adjacent — no other write can interleave.

## How `@AsyncTest` Exposes the Bug

```java
@AsyncTest(threads = 4, invocations = 3, failOn = FailOn.LOW,
        includes = DetectorType.SHARED_TIMEZONE)
void part2_detectsSharedTimeZone() {
    AsyncTestContext.sharedTimeZoneDetector()
            .recordMutation(sharedService.sharedTz, "setRawOffset", Thread.currentThread());
    sharedService.getOffsetHours(5 * 3_600_000);
}
```

The detector reports (shortened):

```
SHARED TIMEZONE MUTATION DETECTED:
  - TimeZone instance mutated from 4 threads (async-test-worker-203, async-test-worker-200, ...)
    via 'setRawOffset' — unsynchronized concurrent mutations corrupt date/time arithmetic ...
```

## Running the Example

```bash
mvn -f ../../pom.xml install -DskipTests -Dlicense.mock.mode=true
mvn -f pom.xml test
```

The tests pass. Remove `@Disabled` from `part2_detectsSharedTimeZone`
in `SharedTimeZoneTest` and run them again: that test fails with the report above. `part3_fixed_copyPerCall_concurrent`
puts the fixed code under the same load, and every worker gets its own offset back.

## The Fix

Option 1 — new instance per call:
```java
int getOffsetHoursFixed(int offsetMillis) {
    TimeZone tz = TimeZone.getTimeZone("UTC"); // ✅ Fresh instance
    tz.setRawOffset(offsetMillis);
    return tz.getRawOffset() / 3_600_000;
}
```

Option 2 — use the immutable `java.time` API:
```java
ZoneOffset offset = ZoneOffset.ofTotalSeconds(offsetMillis / 1000); // ✅ Immutable
```

## Severity

| Failure mode | Symptom |
|-------------|---------|
| Wrong offset reads | Scheduled jobs fire at wrong times — silent correctness bug |
| Non-reproducible test failures | Results depend on thread interleaving order — flaky CI |
