# Example 173: Blocking Map Compute

**Detector**: `ConcurrentMapBlockingComputeDetector` (`DetectorType.CONCURRENT_MAP_BLOCKING_COMPUTE`), [entry 170 in the catalog](../../docs/detector-catalog/14-synchronizers-and-executors.md#170-concurrent-map-blocking-compute)

## The bug

```java
return rates.computeIfAbsent(currency, service::fetch);   // a remote call, with the bin locked
```

`ConcurrentHashMap` calls the function once per key, and to keep that promise it locks the key's bin
until the function returns. A bin holds every key whose hash lands there. While the service answers
for one currency, a caller that adds or updates another one in the same bin waits as well.

## The fix

```java
return pending.computeIfAbsent(currency,
        c -> CompletableFuture.supplyAsync(() -> service.fetch(c), executor)).join();
```

The function only creates a future, which takes no time. There is still one fetch per currency, and
only the callers that want this currency wait for it. A fetch that fails stays in the map as a failed
future, so a real cache removes it.

## What the detector reports

| Finding | Severity | When |
|---|---|---|
| a wait | High | the function sleeps, waits for a thread, a future or a lock, or calls a remote host or a database |
| a file | Medium | the function reads or writes a local file |

The finding names the call, the line it is on and the map's method. A map only one thread computes on
keeps nobody waiting and is not reported. With the agent attached (`collections=true`) nothing needs
recording.

`rateFetchedInTheMap_keepsAnotherKeyWaiting` shows the effect without the detector: `"Aa"` and
`"BB"` have the same hash code, so a caller of `"BB"` is stuck behind the fetch of `"Aa"`.

## Watch it fail

`callersUnderTheRunner` runs the fixed code under `@AsyncTest` with `failOn = FailOn.HIGH`, so a
finding fails the test. In the `rate` method of `RateCacheTest`, change `SHARED.rate(currency, service)`
to `SHARED.rateFetchedInTheMap(currency, service)` and run it again.

## Run it

From the repository root. The first command builds the library this example tests against, once:

```bash
mvn install -DskipTests -Dlicense.mock.mode=true
mvn -f examples/173-blocking-map-compute/pom.xml test
```
