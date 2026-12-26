# Example 171: Blocking Cleaner Action

**Detector**: `BlockingCleanerActionDetector` (`DetectorType.BLOCKING_CLEANER_ACTION`), [entry 168 in the catalog](../../docs/detector-catalog/14-synchronizers-and-executors.md#168-blocking-cleaner-action)

## The bug

```java
CLEANER.register(page, () -> {
    flushed.await();        // on the Cleaner's only thread
    free.run();
});
```

A `Cleaner` runs its actions one after another on a single thread. While this one waits for a flush,
the memory of every other dropped page stays taken. If the flush itself needs some of that memory,
it stays taken for good.

## The fix

```java
memory = CLEANER.register(this, free);      // the action frees and returns

public void close() throws InterruptedException {
    flushed.await();                        // the owner does the waiting
    memory.clean();
}
```

## What the detector reports

One finding, Medium, with the blocking call: a Cleaner's action blocked on the Cleaner's own thread.

| Test | What it shows |
|---|---|
| `freedAfterTheFlush_blocksTheCleaner` | a dropped page waits on the Cleaner, and the finding |
| `close_waitsOnTheOwnersThread` | the same action, run by `close()`, blocks only its caller and is silent |

A Cleaner runs an action by itself only after the object has been collected. The tests therefore
drop the page and call `System.gc()` until the action has run. A test that never collects sees
nothing.

With the agent attached (`collections=true`) the actions and the calls they make are followed
without recording. By hand, fetch the detector outside the action, as the test does: the Cleaner's
thread belongs to no test.

## Watch it fail

`droppedPagesUnderTheRunner` runs the fixed code under `@AsyncTest` with `failOn = FailOn.MEDIUM`,
so a finding fails the test. In the `page` method of `PageTest`, return
`Page.freedAfterTheFlush(flushed, free, probe)` and run it again.

## Run it

From the repository root. The first command builds the library this example tests against, once:

```bash
mvn install -DskipTests -Dlicense.mock.mode=true
mvn -f examples/171-blocking-cleaner-action/pom.xml test
```
