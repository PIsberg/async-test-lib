# Example 169: Shared Service Loader

**Detector**: `SharedServiceLoaderDetector` (`DetectorType.SHARED_SERVICE_LOADER`), [entry 166 in the catalog](../../docs/detector-catalog/14-synchronizers-and-executors.md#166-shared-service-loader)

## The bug

```java
private final ServiceLoader<Codec> loader = ServiceLoader.load(Codec.class);

public Optional<Codec> findInTheLoader(String name) {
    for (Codec codec : loader) { ... }          // every request thread
}
```

A `ServiceLoader` looks its providers up while it is iterated and adds them to a plain list as it
goes. Its javadoc says that instances are not safe for use by multiple concurrent threads. Two
requests at once can miss a codec, create one twice, or fail with a `NoSuchElementException` from
inside the loader. A loop looks like a read, which is why this is easy to miss.

## The fix

```java
this.codecs = List.copyOf(
        ServiceLoader.load(Codec.class).stream().map(ServiceLoader.Provider::get).toList());
```

Load once, in the constructor, and share the list. It never changes.

## What the detector reports

One finding, High: several threads used one loader with no lock in common.

| Test | What it shows |
|---|---|
| `bothLookupsFindTheCodecSequentially` | one thread at a time, the bug works |
| `findInTheLoader_sharesTheLoader` | two threads on one loader are reported |

The finding does not depend on the race going wrong in that run. A loader per call, or one whose
every use holds the same lock, is not reported.

With the agent attached (`collections=true`) the loader's calls are seen without recording, also the
`iterator()` behind a for-each loop.

## Watch it fail

`lookupsUnderTheRunner` runs the fixed code under `@AsyncTest` with `failOn = FailOn.HIGH`. In the
`lookup` method of `CodecsTest`, change `SHARED.find(NAME)` to `SHARED.findInTheLoader(NAME)` and
run it again.

The loader usually breaks before the finding gets to fail the test: a thread gets a
`NoSuchElementException` out of `ServiceLoader`, or does not find the codec. The detector's report
is printed above that failure and names the shared loader.

## Run it

From the repository root. The first command builds the library this example tests against, once:

```bash
mvn install -DskipTests -Dlicense.mock.mode=true
mvn -f examples/169-shared-service-loader/pom.xml test
```
