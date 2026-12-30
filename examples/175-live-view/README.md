# Example 175: Live View

**Detector**: `UnmodifiableViewBackingMutationDetector` (`DetectorType.UNMODIFIABLE_VIEW_BACKING_MUTATION`), [entry 172 in the catalog](../../docs/detector-catalog/14-synchronizers-and-executors.md#172-unmodifiable-view-backing-mutation)

## The bug

```java
private final List<String> items = new ArrayList<>();

public List<String> liveItems() {
    return Collections.unmodifiableList(items);   // no copy: every later add shows through
}
```

The caller cannot change the list it was given, and that is all "unmodifiable" says. `add` still changes
the `ArrayList` behind it, on another thread, while the caller iterates. The iterator throws
`ConcurrentModificationException`, or the caller reads a size and an array that do not belong together.

## The fix

```java
public synchronized List<String> items() {
    return List.copyOf(items);
}
```

The copy is made under the lock that `add` takes, and nobody changes it afterwards. When the caller
should see later additions, a `CopyOnWriteArrayList` behind the view gives each iterator its own snapshot.

## What the detector reports

One finding, High: the change and the use of the view, the thread and the place of each, and what kind of
view it was (`Collections.unmodifiableList`, `List.subList`, `Map.keySet` and so on). It needs both uses in
one round, by two threads, with no lock in common. With the agent attached (`collections=true`) nothing
needs recording.

`liveItems_throwWhenTheCatalogGrows` shows the effect without a second thread: the list grows while the
view is iterated, and the iterator throws.

## Watch it fail

`catalogUnderTheRunner` runs the fixed code under `@AsyncTest` with `failOn = FailOn.HIGH`, so a finding
fails the test. In the `list` method of `CatalogTest`, take the `synchronized` block away, so that the
view is read with no lock held, and run it again.

## Run it

From the repository root. The first command builds the library this example tests against, once:

```bash
mvn install -DskipTests -Dlicense.mock.mode=true
mvn -f examples/175-live-view/pom.xml test
```
