# System Property Mutation Example

This example demonstrates the **SystemPropertyMutationDetector** (Phase 12, since `async-test-lib` 0.10.0).

## The Problem

`ConfigService.configure()` calls `System.setProperty("app.mode", mode)` to store a feature flag.
`System.setProperty` is globally shared, inherently mutable JVM state. Under concurrent
load two effects occur:

1. **Race condition** — threads reading `app.mode` between competing writes see arbitrary values.
2. **Test pollution** — the property is not restored after the test, so subsequent test methods
   inherit a mutated JVM state.

## Why Sequential Tests Miss This Bug

```java
@Test
void part1_configureMode_singleThread() {
    svc.configure("production");
    assertEquals("production", svc.getMode()); // ✅ Passes — no other thread racing
}
```

Sequential calls serialise naturally: one write then one read, no interleaving possible.

## How `@AsyncTest` Exposes the Bug

```java
@AsyncTest(threads = 4, invocations = 3, failOn = FailOn.LOW,
        includes = DetectorType.SYSTEM_PROPERTY_MUTATION)
void part2_detectsConcurrentPropertyMutation() {
    AsyncTestContext.systemPropertyMutationDetector()
            .recordSet("app.mode", "production", Thread.currentThread());
    new ConfigService().configure("production");
}
```

The detector reports (shortened):

```
SYSTEM PROPERTY MUTATION DETECTED:
  - Property 'app.mode' mutated from 12 threads (async-test-worker-2, async-test-worker-3, ...) —
    concurrent property mutation causes non-deterministic configuration and test pollution ...
```

## Running the Example

```bash
mvn -f ../../pom.xml install -DskipTests -Dlicense.mock.mode=true
mvn -f pom.xml test
```

The tests pass. Remove `@Disabled` from `part2_detectsConcurrentPropertyMutation`
in `SystemPropertyMutationTest` and run them again: that test fails with the report above.

## The Fix

```java
void configureFixed(String mode, Map<String, String> localConfig) {
    localConfig.put("app.mode", mode); // ✅ Thread-local, no global mutation
}
```

Alternatively: save and restore in `@BeforeEach` / `@AfterEach`, or use
`@SystemProperty` from a test-utility library.

## Severity

| Failure mode | Symptom |
|-------------|---------|
| Concurrent write race | Threads read wrong configuration values non-deterministically |
| Test pollution | Later test methods see the mutated property, producing flaky failures |
