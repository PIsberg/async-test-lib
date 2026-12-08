# Wisp 2.5.0: a cancel promise never completes across a shutdown, and remove() can lose a job that then runs beside its replacement (HIGH)

Build: `com.coreoz:wisp` 2.5.0 (latest on Maven Central), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores. Probe: [probes/wisp](../probes/wisp). Agent: `includes=com.example;com.coreoz.wisp`, alone and with `fields=true;collections=true`.

Picked for severity: a job scheduler, where a lost or doubled job and a shutdown that never reports back are the expensive failures.

## Result

| # | Severity | Finding |
|---|---|---|
| 1 | HIGH | `cancel()` of a running job returns a promise that is never completed if the scheduler shuts down before the job returns. The job reads `DONE` while it is still running. |
| 2 | HIGH | `remove(name)` of a finished job, concurrent with `schedule(name, ...)`, can remove the new job. It keeps running, `cancel(name)` does not know it, and a second job is accepted under the name. |
| 3 | MEDIUM | `cancel(name)` while `schedule(name, ...)` is still running throws `IllegalStateException` ("Cannot find the job ... Please open an issue"). |

| Run | 2.5.0 | Patched |
|---|---|---|
| `Shutdown`: cancel, then shutdown | promise not completed after 10 s | completed |
| `Shutdown`: cancel only (control) | completed | completed |
| `Orphan`, 20,000 trials | 66 jobs lost (21 of 3,000 in an earlier run) | 0 |
| `Orphan -Dserial=true` (control, 3,000) | 0 lost | not run |
| `Orphan`, first lost job | cancel by name fails, a second job accepted, both seen running at once | none lost |
| `CancelNew`, 20,000 trials | 4,503 exceptions | 0 |

## Cause (read, then confirmed by patch)

1. `runJob` returns early when `shuttingDown`, before `scheduleNextExecution`, the only place a pending cancel handle is completed.
2. `remove` reads the status and then calls `indexedJobsByName.remove(jobName)` without the lock `prepareJob` takes.
3. `schedule` publishes the job in the name index before it adds it to the execution list, and `cancel` expects a `SCHEDULED` job to be in the list.

[patch/scheduler.py](../probes/wisp/patch/scheduler.py) fixes all three. `Scheduler.java` on `master` differs from 2.5.0 only by implementing `AutoCloseable`.

## Upstream search

Searched Coreoz/Wisp issues for each; none found. Nothing was filed upstream.

Reported upstream on 2026-12-07 as [Coreoz/Wisp#37](https://github.com/Coreoz/Wisp/issues/37), see [the upstream reports list](../upstream-reports.md).

Also reported upstream on 2026-12-07 as [Coreoz/Wisp#38](https://github.com/Coreoz/Wisp/issues/38) (finding 3), with an asserting `@AsyncTest` and a candidate diff, see [the upstream reports list](../upstream-reports.md).

Reported upstream on 2026-12-07 as [Coreoz/Wisp#39](https://github.com/Coreoz/Wisp/issues/39) (finding 1), with an asserting `@AsyncTest` and a candidate diff, see [the upstream reports list](../upstream-reports.md).

## What held

Two jobs sharing one worker that expires after 1 ms or 10 ms (`Stall`, 60 s each) never stopped running.

## async-test-lib

All with `detectAll = true`. This is the first iteration since the detection-issue rule where both high findings are detected, so no issue was filed.

| Test | Agent off | Default | `fields=true;collections=true` | Same fields run, patched |
|---|---|---|---|---|
| `ShutdownTest` (finding 1, no assertion) | passes, silent | passes, silent | `CompletableFutureCompletionLeakDetector`, `VERDICT`, created at `Scheduler.cancel` | no future finding (one atomicity prompt remains) |
| `OrphanTest` (finding 2, no assertion) | passes, silent, 1 job lost in 2,000 rounds | passes, silent, 2 lost | `VERDICT` non-atomic `get-then-remove` and `get-then-put` on the name map, 30 lost | 0 such lines, 0 lost |
| `CancelNewTest` (finding 3, exception counted) | passes, 22 exceptions | passes, 87 | passes, 753; atomicity prompt on `Job.schedule` | not run |
| `CancelThrowsTest` (finding 3, exception let out) | fails in round 2 with the exception | not run | not run | not run |

With the agent off or at default, findings 1 and 2 go unreported. async-test-lib main was not run.

## Running it

```bash
cd async-findings/probes/wisp
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -cp "$CP" com.example.Shutdown
java -cp "$CP" com.example.Orphan
java -cp "$CP" com.example.CancelNew
mvn -B test -Dtest=OrphanTest "-Dprobe.agent=-javaagent:<agent jar>=includes=com.example;com.coreoz.wisp;fields=true;collections=true"
```

## Not verified

- Linux, other JDKs, Wisp's own tests with the patches.
- Cron schedules, the long running job monitor and virtual threads.
