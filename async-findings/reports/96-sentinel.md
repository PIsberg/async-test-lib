# Alibaba Sentinel 1.8.10: a stale call closes a half-open circuit breaker, and a newly opened breaker can skip its whole recovery window (HIGH)

Build: `com.alibaba.csp:sentinel-core` 1.8.10 (latest stable release; Maven Central also lists 2.0.0-alpha), async-test-lib and async-test-agent 1.15.0, plus main at c6ce35e1e built into a separate local repository, JDK 21.0.13, Windows 11, 16 cores. Probe: [probes/sentinel](../probes/sentinel). Agent: `includes=com.example;com.alibaba.csp.sentinel`, alone and with `fields=true;collections=true`.

Picked for severity: circuit breakers and rate limits that protect production services.

## Result

| # | Severity | Finding |
|---|---|---|
| 1 | HIGH | A call admitted before the breaker opened decides the half-open state when it returns. A success closes the breaker while the probe is in flight, and the probe's failure then changes nothing. |
| 2 | HIGH | A breaker publishes `OPEN` before it writes the retry time, so a concurrent call can move it to half open at once. |

| Run | 1.8.10 | Patched |
|---|---|---|
| `Stale`: state after the earlier call returns | `CLOSED`, a second call admitted | `HALF_OPEN`, none admitted |
| `Stale`: state after the probe fails | `CLOSED` | `OPEN` |
| `Stale -Dslow=false` (control) | `HALF_OPEN`, then `OPEN` | same |
| `Early`, 2 threads, breakers with a 10 s window, half open within 50 ms | 21 of 500, 11 of 1,000 | 0 of 1,000 |
| `Early`, 8 threads | 12 of 500 | 0 of 500 |
| `Early`, 16 threads | 11 of 500 | not run |
| `Early`, 1 thread (control) | 0 of 500 | not run |

## Cause (read, then confirmed by patch)

1. `ExceptionCircuitBreaker.handleStateChangeWhenThresholdExceeded` treats any completion during `HALF_OPEN` as "the detecting request". `ResponseTimeCircuitBreaker` was patched the same way but not exercised by a repro.
2. `AbstractCircuitBreaker.fromCloseToOpen` and `fromHalfOpenToOpen` do `compareAndSet(..., OPEN)` and then `updateNextRetryTimestamp()`. `tryPass` in between sees `OPEN` and an expired time. The repro covers the first opening, where the time is still 0.

[patch/breaker.py](../probes/sentinel/patch/breaker.py) holds both candidate fixes (`probe` and `order`), each confirmed separately. Both methods read the same on `master`.

## Upstream search

No report of either was found. [#1638](https://github.com/alibaba/Sentinel/issues/1638) and [#3643](https://github.com/alibaba/Sentinel/pull/3643) concern a breaker stuck in half open and a stale retry time after a blocked probe, which are different paths. Two other races met while reading already have open upstream fixes and were not run here: first-insertion loss in hot-parameter thread counts ([#3653](https://github.com/alibaba/Sentinel/pull/3653)) and a cluster token cleanup that throws after a rule is removed ([#3663](https://github.com/alibaba/Sentinel/issues/3663)). Nothing was filed upstream.

Reported upstream on 2026-12-07 as [alibaba/Sentinel#3681](https://github.com/alibaba/Sentinel/issues/3681) (finding 2; finding 1 offered there), see [the upstream reports list](../upstream-reports.md).

Also reported upstream on 2026-12-07 as [alibaba/Sentinel#3682](https://github.com/alibaba/Sentinel/issues/3682) (finding 1), with an asserting `@AsyncTest` and a candidate diff, see [the upstream reports list](../upstream-reports.md).

## What held

The single-thread and no-earlier-call controls behaved as documented.

## async-test-lib

All with `detectAll = true`.

| Test | Agent off | Default | `fields=true;collections=true` | Detection issue |
|---|---|---|---|---|
| `StaleTest` (finding 1, no assertion) | passes, breaker closed wrongly | passes, silent | passes; `TimeUtil.currentTimeMillis`, nothing on the transition | [#1962](https://github.com/PIsberg/async-test-lib/issues/1962) |
| `EarlyTest` (finding 2, no assertion) | passes, 12 early moves in 200 rounds | passes, 11; reports `Entry.error` | passes, 2; lists `nextRetryTimestamp` among 16 lines, and also on the patched build with 0 early moves | [#1961](https://github.com/PIsberg/async-test-lib/issues/1961) |
| `DaemonTest` (control for the thread-leak lines) | `VERDICT` leak on a static daemon thread | silent | same `VERDICT` | false report: [#1963](https://github.com/PIsberg/async-test-lib/issues/1963) |

On main: `StaleTest` (agent off) passes the same way, `EarlyTest` (fields) passes with 5 early moves, and `DaemonTest` (agent off) gives the same `VERDICT`.

## Running it

```bash
cd async-findings/probes/sentinel
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -cp "$CP" com.example.Stale
java -Dthreads=2 -Dtrials=1000 -cp "$CP" com.example.Early
mvn -B test -Dtest=EarlyTest                  # add -Dprobe.agent= to run without the agent
```

## Not verified

- The slow-call-ratio breaker and the response-time strategy with a repro; Linux and other JDKs.
- Sentinel's own tests with the patches. The patches are for confirming causes: `order` writes the time even when the compare-and-set then fails.
- Flow rules, system rules and the cluster server beyond reading.
