# Example 149: Lazy Collection Misuse

**Detector**: `LazyCollectionMisuseDetector` (`DetectorType.LAZY_COLLECTION_MISUSE`), [entry 146 in the catalog](../../docs/detector-catalog/12-futures-scale-structured.md#146-lazy-collection-misuse)

## The bug

```java
static final List<String> GRID =
        List.ofLazy(2, i -> "cell-" + Grid.GRID.get(1 - i));   // 0 needs 1, and 1 needs 0
```

`List.ofLazy` and `Map.ofLazy` (JEP 526, JDK 26) compute each element once, on whichever thread asks
for it first. Two elements can be computing at the same moment on two threads. If each one's mapping
function reads the other, both threads wait for good. On one thread the JDK sees the cycle and
throws `IllegalStateException`. Across two threads it does not.

A mapping function that is not a pure function of its index is the quieter version: the value the
collection keeps depends on which thread came first.

## The fix

```java
int[] weights = {10, 20, 30, 40};       // the shared base, computed up front
var grid = new LazyGrid(i -> "cell-" + weights[(i + 1) % weights.length]);
```

No element reaches into the collection it belongs to.

## What the detector reports

| Finding | Severity | When | Shown by |
|---|---|---|---|
| `circularElementDependency` | Critical | elements read each other in a cycle | `mappingFunctionsThatReadEachOther_isDetected` |
| `selfReentrantElement` | Critical | an element read itself while computing | not in this example |
| `elementComputedMoreThanOnce` | High | one element was computed twice | `anImpureMappingFunction_isDetected` |
| `nonDeterministicMappingFunction` | High | two computations of one element were not equal | `anImpureMappingFunction_isDetected` |
| `nullProducingMappingFunction` | High | an element computed to `null`, which JDK 26 rejects | `aNullProducingMappingFunction_isDetected` |
| `nestedLazyComputation` | Low | an element read another one, with no cycle | `aOneWayElementDependency_isOnlyTheNestedWarning` |
| `computeConvoy` | Low | four or more threads waited for one element | not in this example |

The tests produce the cycle on one thread, one direction at a time, so nothing hangs: the detector
needs to see both dependencies, not the deadlock.

The agent does not feed this detector. `LazyGrid` stands in for `List.ofLazy`, so the example
compiles on JDK 21. One lazy value on its own is [example 117](../117-lazy-constant-misuse/).

## Run it

From the repository root. The first command builds the library this example tests against, once:

```bash
mvn install -DskipTests -Dlicense.mock.mode=true
mvn -f examples/149-lazy-collection-misuse/pom.xml test
```
