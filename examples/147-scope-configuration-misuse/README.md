# Example 147: Scope Configuration Misuse

**Detector**: `ScopeConfigurationMisuseDetector` (`DetectorType.SCOPE_CONFIGURATION_MISUSE`), [entry 144 in the catalog](../../docs/detector-catalog/12-futures-scale-structured.md#144-scope-configuration-misuse)

## The bug

```java
cfg -> {
    cfg.withTimeout(DEADLINE);              // returns a new configuration, which is dropped
    return cfg.withName("order-fetcher");
}
```

JEP 525 moved the settings of a `StructuredTaskScope` into a lambda passed to `open()`. The
`Configuration` it receives is immutable, and every `withX` returns a new one. The lambda above
compiles, runs and sets no deadline. A scope waits for all of its subtasks, so one that hangs now
hangs the test, which is what the timeout was there to prevent.

## The fix

```java
cfg -> cfg.withTimeout(DEADLINE).withName("order-fetcher")
```

One chain, returned whole.

## What the detector reports

| Finding | Severity | When | Shown by |
|---|---|---|---|
| `configurationDiscarded` | High | the scope did not end up with what the lambda asked for | `aLambdaThatDropsWhatWithTimeoutReturned_isDetected` |
| `timeoutIsTheNormalPath` | High | every join timed out, over at least two joins | `aDeadlineShorterThanTheWork_isDetected` |
| `threadFactorySharedByOverlappingScopes` | High | one `ThreadFactory` served two scopes that were open together | `oneThreadFactoryAcrossOverlappingScopes_isDetected` |
| `unboundedFanOutWithoutTimeout` | Medium | 16 or more subtasks were forked into a scope with no deadline | `aFanOutWithNoDeadline_isDetected` |
| `nonPositiveTimeout` | Critical | the timeout was zero or negative | not in this example |
| `duplicateScopeName` | Low | two open scopes had the same name | not in this example |

The first finding compares two records: `recordScopeOpened` with the timeout you meant, and
`recordEffectiveConfiguration` with the one the scope got. The agent does not feed this detector.
`ScopeSettings` stands in for `Configuration`, which JDK 21 does not have.

## Run it

From the repository root. The first command builds the library this example tests against, once:

```bash
mvn install -DskipTests -Dlicense.mock.mode=true
mvn -f examples/147-scope-configuration-misuse/pom.xml test
```
