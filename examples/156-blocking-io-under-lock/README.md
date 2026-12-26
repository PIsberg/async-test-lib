# Example 156: Blocking I/O Under Lock

**Detector**: `BlockingIoUnderLockDetector` (`DetectorType.BLOCKING_IO_UNDER_LOCK`), [entry 153 in the catalog](../../docs/detector-catalog/13-lifecycle-and-io.md#153-blocking-io-under-lock)

## The bug

```java
public synchronized String get(String key) {
    return entries.computeIfAbsent(key, this::read);    // reads a file inside the monitor
}
```

One thread misses the cache and goes to disk with the monitor held. Every other lookup waits for it,
also those whose value is already cached. With a network call in place of the file, they wait for as
long as its timeout allows. Nothing fails: the service serves one caller at a time.

## The fix

```java
synchronized (this) {
    String hit = entries.get(key);
    if (hit != null) return hit;
}
String loaded = read(key);                              // no lock held
synchronized (this) {
    String raced = entries.putIfAbsent(key, loaded);
    return raced == null ? loaded : raced;
}
```

The price is that two threads that miss the same key both read the file. `putIfAbsent` makes them
agree on one value.

## What the detector reports

| Finding | Severity | When | Shown by |
|---|---|---|---|
| `ioUnderSharedLock` | High | two threads did I/O under the lock, or one did while another was queued for it | `readUnderTheLock_isAConvoy` |
| `ioUnderLock` | Medium | one thread did, and nobody was seen waiting | `oneThreadUnderTheLock_isMedium` |

`recordBlockingIo` names the call, and `AsyncTestContext.holdingLock` declares the lock. The
detector then asks the lock whether the thread really holds it, so the calls can stay where they are
when the code is fixed.

With the agent attached (`collections=true`) neither is needed: `Files` reads and writes, sockets,
`HttpClient.send` and JDBC calls are seen, and so are the locks.

## Watch it fail

`lookupsUnderTheRunner` runs the fixed code under `@AsyncTest` with `failOn = FailOn.HIGH`, so a
finding fails the test. In the `shared()` method of `SettingsCacheTest`, change
`SettingsCache.readingOutsideTheLock` to `SettingsCache.readingUnderTheLock` and run it again.

## Run it

From the repository root. The first command builds the library this example tests against, once:

```bash
mvn install -DskipTests -Dlicense.mock.mode=true
mvn -f examples/156-blocking-io-under-lock/pom.xml test
```
