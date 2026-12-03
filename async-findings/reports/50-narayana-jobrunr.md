# Narayana 7.3.4 and JobRunr 9.1.0: no high or critical defect

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1. narayana-jta 7.3.4.Final (with jboss-logging 3.6.3.Final), jobrunr 9.1.0, H2 2.5.252, read from Maven Central metadata 2026-12-03. Probes `narayana/` and `jobrunr/`, agent `fields=true;collections=true`, `includes=com.example;<library package>`, license mock mode.

Both were picked for severity: a transaction that half commits, or a job that runs twice.

## Narayana: commit against the timeout reaper held

`NarayanaTimeoutProbeTest` (8 x 60 = 480 bodies per run, two runs). Each body begins a transaction with a 1 s timeout, enlists one XA resource, sleeps 970 to 1030 ms, enlists a second and commits, so the reaper and the commit meet.

| Run | committed | rolled back | mixed outcomes | outcome contradicts commit() | unresolved branches | unexpected exceptions |
|---|---|---|---|---|---|---|
| 1 | 223 | 257 | 0 | 0 | 0 | 0 |
| 2 | 233 | 247 | 0 | 0 | 0 | 0 |

Detector lines, none of them a defect in this run:

- `ThreadLeakDetector` (VERDICT): `Transaction Reaper`, its worker and `Listener:<port>`, started on first use and kept for the JVM. By design, read from the names; the shutdown path was not probed.
- `InterruptMonitor` / `InterruptSwallowingDetector` (PROMPT): `TransactionReaper.waitForWork` ignores an interrupt on the reaper's own thread.
- `SynchronizedCollectionIterationDetector` (FACT): 514 entries in run 1 (494 in run 2) named `SynchronizedSet@n` or `SynchronizedCollection@n`, with no location, so they could not be traced to a line (compare #1722 and #1727). Nothing threw and no outcome was wrong.

## JobRunr: one job, once

`JobRunrProbeTest` (6 x 40 = 240 bodies), SQL storage on H2, one background server with 8 workers: three callers enqueue each job id at the same moment. 80 ids, 80 ran, 0 ran twice, no enqueue threw. One counted run. An earlier run executed nothing because the probe class was package-private; that was the probe's fault.

## What this says

No high or critical finding, and no new async-test-lib issue.

## Not verified

- JDK 27 only. In-memory XA resources that never fail: Narayana recovery, heuristic outcomes and a slow or throwing resource manager were not probed.
- JobRunr with one server only: not probed with several servers, retries, recurring jobs, delete against processing, or a real database.
