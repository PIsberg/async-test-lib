# Example 177: Self-Holding Cleaner

**Detector**: `CleanerSelfReferenceLeakDetector` (`DetectorType.CLEANER_SELF_REFERENCE_LEAK`), [entry 174 in the catalog](../../docs/detector-catalog/14-synchronizers-and-executors.md#174-cleaner-self-reference-leak)

## The bug

```java
Runnable action() {
    return () -> memory.free(address);   // both are fields: the lambda holds this
}
```

The action is registered with a `Cleaner` to free the buffer's memory once nobody uses the buffer. The
`Cleaner` keeps the action until then. The lambda reads two fields, so it holds the buffer. The buffer is
therefore always in use, by its own cleaning action, and the memory is never freed.

## The fix

```java
private record Freeing(Memory memory, long address) implements Runnable {
    @Override
    public void run() {
        memory.free(address);
    }
}
```

The record holds what it has to free and nothing else.

## What the detector reports

One finding, High: the class of the action, the class of the object, and the path from the one to the
other, here `action.arg$1`, the first thing the lambda captured. The detector follows the fields of the
action when it is registered. It needs no garbage collection to see the leak. With the agent attached
(`collections=true`) every `Cleaner.register` is looked at and nothing has to be recorded.

`theLeakingBufferIsNeverFreed` shows the effect without the detector: after both buffers are dropped,
only the fixed one gives its memory back.

## Watch it fail

`buffersUnderTheRunner` runs the fixed code under `@AsyncTest` with `failOn = FailOn.HIGH`, so a finding
fails the test. In the `action` method of `NativeBufferTest`, change `buffer.action()` to
`buffer.leakingAction()` and run it again.

## Run it

From the repository root. The first command builds the library this example tests against, once:

```bash
mvn install -DskipTests -Dlicense.mock.mode=true
mvn -f examples/177-self-holding-cleaner/pom.xml test
```
