# Example 04 — Virtual Thread Context Leak

**Detector**: `VirtualThreadContextLeakDetector` (`DetectorType.VIRTUAL_THREAD_CONTEXT_LEAKS`)

## The Problem

Per-request context in a `ThreadLocal` is everywhere — Spring's `RequestContextHolder`,
SLF4J's `MDC`, security principals, tenant IDs. The pattern rests on an assumption that
platform-thread pools made safe enough to stop thinking about: *the thread will be reused,
so clear the value when you are done*.

Virtual threads do not change that rule, they sharpen it. A missing `remove()` on a pooled
platform thread leaks into the next task on that thread. The failure is the same shape here,
and the consequence is the one that matters: **an audit log recording the wrong user**.

The clear() is almost always there. It is just not in a `finally`, so the one path that
skips it is the error path — the path under test least often, and the one where getting the
user wrong matters most.

## The buggy pattern

```java
void handleRequest(String userId) {
    service.setCurrentUser(userId);
    process();                        // ✗ throws -> the line below never runs
    service.clearCurrentUser();
}
```

## The Fix

```java
void handleRequest(String userId) {
    service.setCurrentUser(userId);
    try {
        process();
    } finally {
        service.clearCurrentUser();   // ✓ runs on every path
    }
}
```

Better still on Java 21+, use `ScopedValue`: the binding is scoped to a lambda and unbinds
when that lambda returns, however it returns. There is no `remove()` to forget, which is a
stronger guarantee than remembering to write `finally`.

```java
ScopedValue.where(CURRENT_USER, userId).run(this::process);   // ✓ cannot leak
```

## Why `@Test` Misses It

One request at a time, and the next `set()` overwrites the stale value before anybody reads
it. Cross-request contamination is not observable, so the test passes.

`processRequest_exceptionPath_leavesTheUserBehind` in
[`RequestScopedServiceTest`](src/test/java/se/deversity/asynctest/example/RequestScopedServiceTest.java)
sends ten failing requests at a time, each on a virtual thread, and records the set and, if there is
one, the remove. Take its `@Disabled` away and it fails with a finding per thread:

```
- Virtual thread (id=81): ThreadLocal 'CURRENT_USER' was set but never removed. A virtual thread is
  never pooled, so here the value dies with the thread; if this code runs on a pooled thread, the
  value leaks into the next task on it. ...
```

`processRequest_happyPath_clearsTheUser` does the same with requests that succeed, and stays silent.

Related: `THREAD_LOCAL_LEAKS` ([example 23](../23-thread-local-leak/)),
`THREAD_LOCAL_CONTAMINATION` ([example 85](../85-thread-local-contamination/)) and
`MDC_CONTEXT_LEAK` ([example 12](../12-mdc-context-leak/)).

## Running

```bash
mvn -f ../../pom.xml install -DskipTests -Dlicense.mock.mode=true
mvn -f pom.xml test
```
