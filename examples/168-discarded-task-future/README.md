# Example 168: Discarded Task Future

**Detector**: `DiscardedTaskFutureDetector` (`DetectorType.DISCARDED_TASK_FUTURE`), [entry 165 in the catalog](../../docs/detector-catalog/14-synchronizers-and-executors.md#165-discarded-task-future)

## The bug

```java
var pool = new ThreadPoolExecutor(1, 1, 1, SECONDS,
        new ArrayBlockingQueue<>(1), new ThreadPoolExecutor.DiscardPolicy());

pool.submit(report).get();      // never returns if the pool was full
```

`DiscardPolicy` drops the task when the pool and its queue are full, and says nothing. `submit`
returns a future all the same. Nobody will complete it or cancel it, so whoever calls `get()` waits
for good. Until the first burst of requests the code works.

`DiscardOldestPolicy` does the same to the task at the head of the queue, whose caller is somebody
else.

## The fix

```java
new ThreadPoolExecutor.CallerRunsPolicy()
```

The thread that asked renders the report itself, which also slows the callers down when the pool
cannot keep up. The default `AbortPolicy` is fine too: it throws, so the caller knows.

## What the detector reports

| Finding | Severity | When | Shown by |
|---|---|---|---|
| `waitOnDiscardedTask` | High | somebody waited for the dropped task | `discarding_leavesTheThirdReportIncomplete` |
| `discardedTask` | Medium | the future was kept, and nobody has waited yet | the change described below |

`discarding_passesWithoutABurst` shows why the bug ships: with room in the queue the discarding pool
is correct.

With the agent attached (`collections=true`) `submit` and the `get` that waits are seen without
recording.

## Watch it fail

`aBurstUnderTheRunner` runs the fixed code under `@AsyncTest` with `failOn = FailOn.MEDIUM`, so a
finding fails the test. In the `renderer` method of `ReportRendererTest`, change
`ReportRenderer.callerRuns` to `ReportRenderer.discarding` and run it again.

## Run it

From the repository root. The first command builds the library this example tests against, once:

```bash
mvn install -DskipTests -Dlicense.mock.mode=true
mvn -f examples/168-discarded-task-future/pom.xml test
```
