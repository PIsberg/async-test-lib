# Example 146: Scope Joiner Misuse

**Detector**: `ScopeJoinerMisuseDetector` (`DetectorType.SCOPE_JOINER_MISUSE`), [entry 143 in the catalog](../../docs/detector-catalog/12-futures-scale-structured.md#143-scope-joiner-misuse)

## The bug

```java
private final List<String> done = new ArrayList<>();

public void onComplete(String result) { done.add(result); }     // on each subtask's thread
public List<String> onTimeout() { return List.copyOf(done); }   // on the owner, maybe mid-write
```

A `StructuredTaskScope.Joiner` is called from two sides. `onComplete` runs on the thread that
finished the subtask, so two subtasks that finish together are inside it at the same time.
`result()` and `onTimeout()`, which is new in JDK 26, run on the thread that opened the scope. The
scope can be used perfectly and the joiner still races.

Before JDK 26 a timeout threw, and nobody read a half-filled list. JEP 525 lets `onTimeout()` return
a partial result, so the list another thread is still appending to is now what the caller gets.

## The fix

```java
private final Queue<String> done = new ConcurrentLinkedQueue<>();
```

A copy of a concurrent queue is well defined whenever it is taken. Create the joiner in the call to
`open()` too: it holds the results of its run, so a second scope given the same one starts with the
first scope's results.

## What the detector reports

| Finding | Severity | When | Shown by |
|---|---|---|---|
| `racyAccumulation` | High | two threads were inside `onComplete` at once and wrote to the joiner | `anArrayListAccumulatorWrittenFromSubtaskThreads_isDetected` |
| `timeoutReadPartialAccumulation` | High | `onTimeout` began while an `onComplete` was still running | `onTimeoutReadingWhileSubtasksAreStillCompleting_isDetected` |
| `joinerReusedAcrossScopes` | Critical | one joiner was passed to two scopes | `oneJoinerPassedToTwoScopes_isDetected` |
| `joinerMethodOffOwnerThread` | Critical | `result()` or `onTimeout()` ran on another thread than the owner | not in this example |
| `forkAfterShortCircuit` | Medium | the owner forked again after `onComplete` had cancelled the scope | not in this example |

The detector cannot look inside a joiner. `declareThreadSafe(joiner)` tells it that the state is
concurrent, which is what `aConcurrentQueueAccumulator_isClean` does.

The agent does not feed this detector, so a test makes the recording calls itself. `OrderJoiners`
stands in for a real joiner, because `StructuredTaskScope` is not final in JDK 21, which the
examples compile against.

## Run it

From the repository root. The first command builds the library this example tests against, once:

```bash
mvn install -DskipTests -Dlicense.mock.mode=true
mvn -f examples/146-scope-joiner-misuse/pom.xml test
```
