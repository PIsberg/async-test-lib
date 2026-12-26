# Example 172: File Check Then Act

**Detector**: `FileCheckThenActDetector` (`DetectorType.FILE_CHECK_THEN_ACT`), [entry 169 in the catalog](../../docs/detector-catalog/14-synchronizers-and-executors.md#169-file-check-then-act)

## The bug

```java
if (!Files.exists(model)) {
    byte[] bytes = source.download();
    Files.write(model, bytes);          // by now it may exist
}
```

Two requests for the same model both find it missing, both download it and both write it under its
final name. A third request that arrives while one of them is writing finds the file and reads half
of it.

## The fix

```java
public synchronized Path fetch(String name) {
    if (!Files.exists(model)) {
        Path part = Files.write(Files.createTempFile(dir, name, ".part"), source.download());
        Files.move(part, model, ATOMIC_MOVE);
    }
    return model;
}
```

The lock makes the check and the write one step for the threads of this JVM. The move makes the file
appear whole, for readers that do not take the lock.

## What the detector reports

Both findings are Medium and name the file:

| Finding | When | Shown by |
|---|---|---|
| `staleAbsence` | a thread found no file and wrote one, and another had written it in between | `fetchInPlace_writesTwice` |
| `lostUpdate` | a thread read the file and wrote it back, over another thread's write in between | not in this example |

The detector goes by the order of the calls and needs to know no lock: whatever guards the check and
the write together keeps the other write out. It also means that a race whose bad order did not
happen in the run is not reported.

With the agent attached (`collections=true`) the `Files` calls are seen without recording.

## Watch it fail

`requestsUnderTheRunner` runs the fixed code under `@AsyncTest` with `failOn = FailOn.MEDIUM`, so a
finding fails the test. In the `fetch` method of `ModelCacheTest`, change `shared.fetch(name)` to
`shared.fetchInPlace(name)` and run it again.

## Run it

From the repository root. The first command builds the library this example tests against, once:

```bash
mvn install -DskipTests -Dlicense.mock.mode=true
mvn -f examples/172-file-check-then-act/pom.xml test
```
