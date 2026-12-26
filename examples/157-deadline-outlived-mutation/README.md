# Example 157: Deadline Outlived Mutation

**Detector**: `DeadlineOutlivedMutationDetector` (`DetectorType.DEADLINE_OUTLIVED_MUTATION`), [entry 154 in the catalog](../../docs/detector-catalog/13-lifecycle-and-io.md#154-deadline-outlived-mutation)

## The bug

```java
CompletableFuture.supplyAsync(() -> {
    Receipt r = gateway.charge(order);      // slow
    ledger.add(r);                          // still runs after the timeout
    return r;
}).orTimeout(2, SECONDS);
```

`orTimeout` ends the caller's wait. It does not end the attempt. The caller gives up and retries,
the retry writes the ledger, and then the first attempt comes back and writes it too. The order is
charged twice.

A timed `Future.get` and `completeOnTimeout` do the same.

## The fix

```java
if (!bounded.isDone()) {        // is anybody still waiting for this attempt?
    ledger.add(r);
}
```

This is what `PaymentService.cooperativeAttempts` does. The deadline can still pass between the
check and the write, so for something like money, key the write by order id as well and let the
store refuse the second one.

## What the detector reports

One finding per written target, `mutationAfterDeadline`, High: a write by an attempt whose deadline
had passed.

| Test | What it shows |
|---|---|
| `timedOutAttempt_chargesBesideTheRetry` | two ledger entries for one order, and the finding |
| `cooperativeAttempt_isSilent` | the fix writes once |
| `attemptInTime_isSilent` | an attempt that beats its deadline may write what it likes |

`watch` links the bounded future to the attempt, and `recordMutation` goes where the attempt writes.
With the agent attached (`collections=true`, and `fields=true` for writes to fields) both happen
without recording for a task given to `supplyAsync` or `runAsync`.

## Watch it fail

`chargesUnderTheRunner` runs the fixed code under `@AsyncTest` with `failOn = FailOn.HIGH`, so a
finding fails the test. In that test, change `PaymentService.cooperativeAttempts` to
`PaymentService.zombieAttempts` and run it again.

## Run it

From the repository root. The first command builds the library this example tests against, once:

```bash
mvn install -DskipTests -Dlicense.mock.mode=true
mvn -f examples/157-deadline-outlived-mutation/pom.xml test
```
