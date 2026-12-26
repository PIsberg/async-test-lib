# Example 170: Unreachable Max Pool Size

**Detector**: `UnreachableMaxPoolSizeDetector` (`DetectorType.UNREACHABLE_MAX_POOL_SIZE`), [entry 167 in the catalog](../../docs/detector-catalog/14-synchronizers-and-executors.md#167-unreachable-max-pool-size)

## The bug

```java
new ThreadPoolExecutor(1, 4, 30, SECONDS, new LinkedBlockingQueue<>());
```

This looks like a pool that grows from one thread to four. It never has more than one. A
`ThreadPoolExecutor` starts a thread beyond its core size only when its queue refuses a task, and a
queue without a bound refuses none. The orders wait in line, and the `4` does nothing.

## The fix

```java
new ThreadPoolExecutor(1, 4, 30, SECONDS, new ArrayBlockingQueue<>(2),
        new ThreadPoolExecutor.CallerRunsPolicy());
```

With a bounded queue you also have to decide what happens when the queue is full and all four
threads are busy. Here the caller runs the order. If a fixed number of threads is what you want, set
both sizes to it and keep the queue.

## What the detector reports

One finding, Medium, with the longest backlog it saw: a task was waiting, every thread was busy, and
the pool stood at its core size. The configuration alone is not reported.

| Test | Five orders that all wait | Threads |
|---|---|---|
| `unbounded_staysAtOneThread` | one runs, four are queued | 1, and the finding |
| `bounded_grows` | one runs, two are queued, two start threads | 3 |

With the agent attached (`collections=true`) every `execute` and `submit` is followed without
recording.

## Watch it fail

`loadUnderTheRunner` runs the fixed code under `@AsyncTest` with `failOn = FailOn.MEDIUM`, so a
finding fails the test. In the `orders` method of `OrderPoolTest`, change `OrderPool.bounded(probe)`
to `OrderPool.unbounded(probe)` and run it again.

## Run it

From the repository root. The first command builds the library this example tests against, once:

```bash
mvn install -DskipTests -Dlicense.mock.mode=true
mvn -f examples/170-unreachable-max-pool-size/pom.xml test
```
