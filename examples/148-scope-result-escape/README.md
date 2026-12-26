# Example 148: Scope Result Escape

**Detector**: `ScopeResultEscapeDetector` (`DetectorType.SCOPE_RESULT_ESCAPE`), [entry 145 in the catalog](../../docs/detector-catalog/12-futures-scale-structured.md#145-scope-result-escape)

## The bug

```java
List<Subtask<Order>> results;
try (var scope = StructuredTaskScope.open(Joiner.<Order>allSuccessfulOrThrow())) {
    scope.fork(this::fetchA);
    results = scope.join();
}
return results.get(0).get();    // the scope is closed
```

A subtask must not outlive its scope, and its handle should not either. In JDK 25 the built-in
joiners returned a `Stream`, which is lazy and can be used once, so keeping one past `close()`
tended to fail early. JDK 26 returns a `List`. A list is easy to keep in a field or hand to another
thread, and nothing complains when you do.

The other way out is a second thread. `join()` makes the subtasks' writes visible to the thread that
called it, and to no other.

## The fix

```java
try (var scope = ...) {
    scope.fork(this::fetchA);
    return scope.join().stream().map(Subtask::get).toList();    // values, not handles
}
```

## What the detector reports

| Finding | Severity | When | Shown by |
|---|---|---|---|
| `resultReadAfterScopeClose` | Critical | a result was read after its scope closed | `resultsReadAfterTheScopeClosed_isDetected` |
| `resultReadOffOwnerThread` | High | a thread that did not open the scope read a result | `resultsReadOnAnotherThread_isDetected` |
| `resultPublishedBeforeJoin` | High | the handles were stored where others can reach them before `join()` | not in this example |
| `resultListMutated` | Medium | somebody tried to change the returned list, which is unmodifiable | `mutatingTheReturnedList_isDetected` |

Reading a result too early, before `join()`, is a different detector: [example
115](../115-structured-task-scope-misuse/).

The agent does not feed this detector. `OrderFetcher` stands in for the scope and its subtasks, so
the example compiles on JDK 21.

## Run it

From the repository root. The first command builds the library this example tests against, once:

```bash
mvn install -DskipTests -Dlicense.mock.mode=true
mvn -f examples/148-scope-result-escape/pom.xml test
```
