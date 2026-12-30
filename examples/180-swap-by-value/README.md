# Example 180: Swap by Value

**Detector**: `AtomicReferenceValueIdentityCasDetector` (`DetectorType.ATOMIC_REFERENCE_VALUE_IDENTITY_CAS`), [entry 177 in the catalog](../../docs/detector-catalog/14-synchronizers-and-executors.md#177-atomicreference-compare-and-set-by-value)

## The bug

```java
private final AtomicReference<Integer> sold = new AtomicReference<>(0);

public boolean sell(int seen) {
    return sold.compareAndSet(seen, seen + 1);
}
```

`AtomicReference` compares with `==`, and `seen` is boxed again at the call. `Integer.valueOf` hands out
one object for each number from -128 to 127, so the counter works in every small test. From 128 on each box
is another object: the swap returns `false` with nobody else there, and a loop around it never ends.

## The fix

```java
Integer seen = sold.get();               // keep the object
sold.compareAndSet(seen, seen + 1);
```

For a plain counter, `AtomicInteger` is the better fix: it compares numbers.

## What the detector reports

One finding, High, with the place of the swap, the type and how often it failed. The value is never shown.
It reports a refused swap only when the object it expected was never in a reference. A correct loop also
fails now and then on an equal value, when another thread stored one after it read, and stays silent. With
the agent attached (`fields=true`, which weaves the atomics) nothing has to be recorded.

`theCounterStopsAt128` shows the effect without the detector.

## Watch it fail

`sellersUnderTheRunner` runs the fixed counter under `@AsyncTest` with `failOn = FailOn.HIGH`, so a finding
fails the test. In the `sellOne` method of `TicketCounterTest`, change `sellOnce` to
`sellOnceByValue` and run it again.

## Run it

From the repository root. The first command builds the library this example tests against, once:

```bash
mvn install -DskipTests -Dlicense.mock.mode=true
mvn -f examples/180-swap-by-value/pom.xml test
```
