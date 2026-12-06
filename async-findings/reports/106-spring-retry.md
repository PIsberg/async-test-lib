# Spring Retry 2.0.13: CircuitBreakerRetryPolicy throws NullPointerException under concurrent use (MEDIUM)

Build: `org.springframework.retry:spring-retry` 2.0.13 (latest on Maven Central, lastUpdated 2026-06-08) with `spring-core` 7.1.0 (not pulled in transitively), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores. The project moved to `spring-attic/spring-retry` and is archived (last push 2026-07-27, read via the GitHub API). Probe: [probes/spring-retry](../probes/spring-retry). Agent: `includes=com.example;org.springframework.retry`, alone and with `fields=true;collections=true`.

Picked for severity: `@CircuitBreaker` shares one `CircuitBreakerRetryContext` per method between every calling thread, so a failure on the failure path would hit production on the day the dependency is down.

## Result

| # | Severity | Finding |
|---|---|---|
| 1 | MEDIUM | `CircuitBreakerRetryContext.isOpen` reads the open attribute with `hasAttribute` then `getAttribute` and unboxes the second read. Under concurrent calls on one key the second read returns null and the caller gets a `NullPointerException` from `RetryTemplate.execute`. |

| `Breaker`: 16 threads x 20 calls x 200 rounds on one key, failing service, 3 attempts | 2.0.13 | Candidate patch |
|---|---|---|
| `NullPointerException` thrown to the caller | 52, 36 and 55 threads in three runs (of 3,200 each); one run also 1 `TerminatedRetryException` | 0 in three runs |
| 1 thread, 50 rounds | none | not run |

Not a defect, by my reading: with 16 to 64 threads the callback ran 416 to 642 more times than the 3 attempts allowed (worst round 29 to 216). Threads already past the check run it, and the 100 ms reset timeout reopens attempts during a slow round. Not counted as a finding.

## Cause (read, then confirmed by patch)

`CircuitBreakerRetryPolicy.java:190` (2.0.13): `if (!hasAttribute(CIRCUIT_OPEN) || (Boolean) getAttribute(CIRCUIT_OPEN) == false)`. The context's attributes live in `spring-core`'s `AttributeAccessorSupport`, written by many threads without a lock, so the second read can miss an entry the first one saw. [patch/retry.py](../probes/spring-retry/patch/retry.py) reads the attribute once into a local `Boolean` and tests it for null. The patch removes the exception; it does not make the context thread-safe, and the lost attribute writes remain.

## Upstream search

`spring-attic/spring-retry` issue #205 ("NPE when circuit tries to open @CircuitBreaker", 2020, closed 2022 by PR #206) reports the same exception at `isOpen`. #206 added the `hasAttribute` test that is still racy. No newer report found. The repository is archived, so nothing can be filed there; nothing was filed elsewhere.

## What held

- One thread: 50 rounds, no exception, no callback beyond the 3 attempts.
- With `fields=true`, the agent named the racy state (below).

## async-test-lib

`BreakerTest`: 8 workers, 5,000 rounds on one `DefaultRetryState("service")` key against a failing callback; `detectAll = true`; no assertion. This run did not reproduce the `NullPointerException`; it counted another exception instead.

| Agent | Unexpected exceptions out of 40,000 calls | Reported |
|---|---|---|
| off | 1,618 `TerminatedRetryException` | nothing |
| default | 918 `TerminatedRetryException` | nothing |
| `fields=true;collections=true` | 0 | atomicity prompts on `RetryContextSupport.count` (5 threads), `lastException`, `CircuitBreakerRetryContext.start` (8 threads); `NonAtomicConcurrentMapUpdateDetector` PROMPT |

The fields run points at the unsynchronized state behind the defect, at prompt level. The default agent reports nothing, which is the documented split between modes, so no issue was filed. The cause of `TerminatedRetryException` was not examined. Main was not run.

## Running it

```bash
cd async-findings/probes/spring-retry
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -cp "$CP" com.example.Breaker
mvn -B test -Dtest=BreakerTest                  # add -Dprobe.agent= to run without the agent
```

## Not verified

- `@CircuitBreaker` through Spring AOP, `RetryContextCache` implementations, `StatefulRetryOperationsInterceptor`, the spring-core 6.x line.
- Whether the patch is enough for the `TerminatedRetryException` seen in two runs.
- Linux, other JDKs; async-test-lib main.

