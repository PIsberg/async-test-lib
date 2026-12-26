# Shared Non-Thread-Safe JDK Types Example

This example demonstrates **three silent concurrency bugs** that appear in one production
service: sharing a `Matcher`, a `DecimalFormat`, and a `MessageDigest` across threads.

## The Problem

`DataProcessingService` processes payment records with three operations:

| Operation | Shared object | Thread-safe? |
|-----------|--------------|-------------|
| Validate transaction ID format | `Matcher` | ❌ — holds mutable per-match state |
| Format monetary amount | `DecimalFormat` | ❌ — mutates internal digit buffer |
| Compute SHA-256 fingerprint | `MessageDigest` | ❌ — mutates running hash buffer |

All three are classic mistakes: the **read-only** companion (`Pattern`, `NumberFormat`
subclass interface, hash algorithm name) is fine to share, but the **stateful worker
object** must not be.

## Why Sequential Tests Miss These Bugs

```java
@Test
void testValidateAndFormat_Sequential() {
    // One thread, one at a time — shared state is never contested
    assertTrue(service.validateTransactionId("TX-123456-USD"));
    assertEquals("1,234.56", service.formatAmount(1234.56));
    assertEquals(64, service.fingerprint("TX-123456-USD").length());
    // ✅ Passes — but gives FALSE CONFIDENCE
}
```

Each call serialises naturally: `reset()` finishes before the next `reset()` starts,
`format()` finishes before the next, and so on. There are no races to observe.

## How `@AsyncTest` Exposes the Bugs

One demonstration per detector. This is the one for the `Matcher`:

```java
@AsyncTest(threads = 8, invocations = 10, failOn = FailOn.LOW,
        includes = DetectorType.SHARED_MATCHER)
void testSharedMatcher_concurrent() {
    AsyncTestContext.sharedMatcherDetector()
            .recordAccess(service.getBuggyMatcher(), "txIdMatcher", Thread.currentThread());
    ignoringTornState(() -> service.validateTransactionId("TX-123456-USD"));
}
```

`ignoringTornState` swallows the exception a corrupted object may throw, so that the run fails on the
finding and not on whatever broke first. The three detectors report (shortened):

```
SHARED REGEX MATCHER DETECTED:
  - 'txIdMatcher' accessed from 8 threads (async-test-worker-567, async-test-worker-566, ...)
    — Matcher is not thread-safe; Pattern is safe but each Matcher holds mutable match state ...

SHARED DECIMAL FORMAT / NUMBER FORMAT DETECTED:
  - 'amountFormat' accessed from 8 threads (async-test-worker-6, async-test-worker-5, ...)
    — DecimalFormat/NumberFormat is not thread-safe ...

SHARED MESSAGE DIGEST / CRYPTOGRAPHY DETECTED:
  - 'sha256' accessed from 8 threads (async-test-worker-85, async-test-worker-86, ...)
    — MessageDigest is not thread-safe; unsynchronized concurrent update()/digest() calls
    corrupt the hash state ...
```

## Running the Example

```bash
mvn -f ../../pom.xml install -DskipTests -Dlicense.mock.mode=true
mvn -f pom.xml test
```

The tests pass. Remove `@Disabled` from `testSharedMatcher_concurrent`,
`testSharedDecimalFormat_concurrent` or `testSharedMessageDigest_concurrent` in
`SharedNonThreadSafeTypesTest` and run them again: that test fails with its report above.
`testFixed_concurrent` runs the fixed methods under the same load, and every worker gets the right
answer.

## The Fixes

| Bug | Fix |
|-----|-----|
| Shared `Matcher` | `Pattern.matcher(input)` inside each call — `Pattern` itself is safe to share |
| Shared `DecimalFormat` | `ThreadLocal<DecimalFormat>` or `new DecimalFormat(...)` per call |
| Shared `MessageDigest` | `MessageDigest.getInstance("SHA-256")` per call or `ThreadLocal<MessageDigest>` |

The fixed methods (`validateTransactionIdFixed`, `formatAmountFixed`, `fingerprintFixed`)
are included in `DataProcessingService` for direct comparison.

## Severity

| Detector | Failure mode | Symptom |
|----------|-------------|---------|
| `SharedMatcherDetector` | Wrong validation results | Valid IDs rejected; invalid IDs accepted — **silent data loss** |
| `SharedDecimalFormatDetector` | Garbled output / exception | Currency totals wrong on invoices — **financial bug** |
| `SharedMessageDigestDetector` | Wrong hash values | Audit fingerprints differ across runs — **integrity violation**, extremely hard to diagnose |
