# MDC Context Leak Example

This example demonstrates the **MdcContextLeakDetector** (Phase 12, since `async-test-lib` 0.10.0).

## The Problem

`RequestHandler.handle()` sets MDC keys (`requestId`, `userId`) for structured logging but
never clears them. When the thread is returned to a pool and picks up the next request, the
stale entries are still present. Request B's log lines show request A's `requestId` — a
**silent data leak** that is almost impossible to diagnose from log output alone.

## Why Sequential Tests Miss This Bug

```java
@Test
void part1_requestHandled_singleThread() {
    RequestHandler handler = new RequestHandler();
    assertEquals("processed:req-001", handler.handle("req-001", "user-42"));
    // ✅ Passes — only checks the return value, not the MDC state left behind
}
```

The test verifies the result but ignores what the thread's MDC looks like afterward.

## How `@AsyncTest` Exposes the Bug

```java
@AsyncTest(threads = 4, invocations = 3, failOn = FailOn.LOW,
        includes = DetectorType.MDC_CONTEXT_LEAK)
void part2_detectsMdcLeak() {
    Thread worker = Thread.currentThread();
    var detector = AsyncTestContext.mdcContextLeakDetector();
    detector.recordTaskStart(worker, MDC_STORE.get());
    new RequestHandler().handle("req-001", "user-42");
    detector.recordTaskEnd(worker, MDC_STORE.get());
}
```

The detector reports:

```
MDC CONTEXT LEAK DETECTED:
  - Thread 'async-test-worker-12' left 2 MDC key(s) behind after task completion: [requestId,
    userId] — these will contaminate the next task run on this thread
    ... and 11 more like it, different only in numbers
```

## Running the Example

```bash
mvn -f ../../pom.xml install -DskipTests -Dlicense.mock.mode=true
mvn -f pom.xml test
```

The tests pass. Remove `@Disabled` from `part2_detectsMdcLeak`
in `MdcContextLeakTest` and run them again: that test fails with the report above.
`part3_fixed_mdcClearedAfterRequest_concurrent` is the same run on the fixed code,
and it passes.

## The Fix

```java
String handleFixed(String requestId, String userId) {
    MDC_STORE.get().put("requestId", requestId);
    MDC_STORE.get().put("userId", userId);
    try {
        return "processed:" + requestId;
    } finally {
        MDC_STORE.get().remove("requestId"); // ✅ Clean up
        MDC_STORE.get().remove("userId");    // ✅ Clean up
    }
}
```

## Severity

| Failure mode | Symptom |
|-------------|---------|
| Stale MDC entries | Logs from request B show request A's user/trace IDs — misleading audit trails |
| Security implication | User identifiers from one request visible in another request's log context |
