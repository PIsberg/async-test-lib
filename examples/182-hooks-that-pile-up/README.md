# Example 182: Hooks That Pile Up

**Detector**: `ShutdownHookMisuseDetector` (`DetectorType.SHUTDOWN_HOOK_MISUSE`), [entry 179 in the catalog](../../docs/detector-catalog/14-synchronizers-and-executors.md#179-shutdown-hook-misuse)

## The bug

```java
public DiskCache(Hooks hooks) {
    this.hook = new Thread(this::flush);
    hooks.add(hook);            // Runtime.getRuntime()::addShutdownHook
}

public void close() {
    flush();                    // and the hook stays
}
```

The JVM holds every registered hook until it ends. The hook holds the cache, and the cache its entries. So
a program that opens and closes caches never gives one back, and when it ends, the hooks of all of them
start at the same time.

## The fix

```java
public void close() {
    flush();
    hooks.remove(hook);         // Runtime.getRuntime()::removeShutdownHook
}
```

The hook calls `flush` and not `close`: `removeShutdownHook` throws once the JVM is shutting down.

## What the detector reports

One finding for the place, Medium: how many hooks it left behind, from how many rounds and threads. The one
hook of a component that lives as long as the program is not reported. With the agent attached
(`collections=true`) nothing has to be recorded.

`aClosedCacheIsNeverCollected` shows the leak without the detector.

## Watch it fail

`cachesUnderTheRunner` runs the fixed cache under `@AsyncTest` with `failOn = FailOn.MEDIUM`, so a finding
fails the test. In the `done` method of `DiskCacheTest`, change `close` to `closeAndForgetTheHook`
and run it again.

## Run it

From the repository root. The first command builds the library this example tests against, once:

```bash
mvn install -DskipTests -Dlicense.mock.mode=true
mvn -f examples/182-hooks-that-pile-up/pom.xml test
```
