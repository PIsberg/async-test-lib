# Example 158: Async Context Propagation Loss

**Detector**: `AsyncContextPropagationLossDetector` (`DetectorType.ASYNC_CONTEXT_PROPAGATION_LOSS`), [entry 155 in the catalog](../../docs/detector-catalog/13-lifecycle-and-io.md#155-async-context-propagation-loss)

## The bug

```java
TENANT.set("acme");                                       // on the request thread
pool.submit(() -> lines.add(TENANT.get() + ":login"));    // on a pool thread: "null:login"
```

A `ThreadLocal` belongs to the thread that set it, and handing a task to a pool does not take it
along. The pool thread reads `null`, and the audit line goes out with no tenant. SLF4J's `MDC` and a
`ScopedValue` are lost the same way. An `InheritableThreadLocal` is worse: the pool thread has the
value of whoever created that thread, perhaps many requests ago.

## The fix

```java
String captured = TENANT.get();          // on the request thread
pool.submit(() -> {
    TENANT.set(captured);
    try {
        task.run();
    } finally {
        TENANT.remove();                 // the next task must not inherit it
    }
});
```

An executor wrapper can do this for every task. Passing the tenant as an argument is simpler where
you can.

## What the detector reports

Both findings are High, one per key:

| Finding | When | Shown by |
|---|---|---|
| `contextLost` | the submitter had a value and the task saw none | `plainHandOff_losesTheTenant` |
| `contextStale` | the task saw another value than the submitter's | not in this example |

A key the submitter did not have is not reported (`noTenantBound_isSilent`). The report names keys
and threads and never prints a value, since those are user and tenant ids.

With the agent attached (`collections=true`) `MDC`, `InheritableThreadLocal` and `ScopedValue` need
no recording. A plain `ThreadLocal` like this one does, because many are per-thread caches that
should differ.

## Watch it fail

`auditsUnderTheRunner` runs the fixed code under `@AsyncTest` with `failOn = FailOn.HIGH`, so a
finding fails the test. In `AuditServiceTest`, for `SHARED`, change `AuditService.propagating` to
`AuditService.plain` and run it again.

## Run it

From the repository root. The first command builds the library this example tests against, once:

```bash
mvn install -DskipTests -Dlicense.mock.mode=true
mvn -f examples/158-async-context-propagation-loss/pom.xml test
```
