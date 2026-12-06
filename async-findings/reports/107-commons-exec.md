# Apache Commons Exec 1.6.0: no defect under concurrent asynchronous processes and watchdogs

Build: `org.apache.commons:commons-exec` 1.6.0 (latest on Maven Central, lastUpdated 2025-12-02), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11 (children: `ping`, `cmd /c type`), 16 cores. Probe: [probes/commons-exec](../probes/commons-exec). Agent: `includes=com.example;org.apache.commons.exec`, alone and with `fields=true;collections=true`.

Picked for severity: process supervision with a watchdog thread, pump threads and an asynchronous result handler; a lost callback, a double callback or a leaked child would be a hang or a leak in a build tool or service.

## Result

No finding.

| Probe | Setup | Result |
|---|---|---|
| `Watchdogs` | 16 children (about 1 s), watchdog 10 s, 16 at a time | 16 `onProcessComplete` with exit 0 |
| `Watchdogs` | 200 children, 16 at a time, watchdog 1,000 ms (the child needs about 1 s) | 2 complete, 198 failed with `killedProcess()` true; no process with two callbacks, none without one in 30 s, none complete while `killedProcess()` true |
| `Watchdogs` | 200 children, watchdog 1,030 ms, so the kill races the exit | 69 complete, 131 failed and killed; same zero violations |
| `Watchdogs` | 100 children killed by the watchdog; `ping.exe` count before and 4 s after | 0 and 0 (no leaked child) |
| `Pump` | `cmd /c type` of a 4,194,375-byte file, 100 children, 16 at a time, stdout captured | 100 of 100 captured exactly 4,194,375 bytes |
| `Pump` | 65,550-byte file, 400 children, 32 at a time | 400 of 400 exact |

## Upstream search

Not done: no defect to compare.

## async-test-lib

`WatchdogTest`: 8 workers, 20 rounds, a one second child with a watchdog at 1.03 s and a result handler; `detectAll = true`; no assertion.

| Agent | Outcomes (160 processes) | Reported |
|---|---|---|
| off | 55 complete, 105 failed; every handler called exactly once | nothing |
| default | 68 complete, 92 failed; once each | atomicity prompt: `DefaultExecutor.watchdog` written by 8 threads with no lock |
| `fields=true;collections=true` | 62 complete, 98 failed; once each | `InterruptSwallowingDetector` and `InterruptMonitor` PROMPT at `DefaultExecutor.executeInternal:377` |

Reading the two prompts against the source: `DefaultExecutor.watchdog` is an instance field and each worker used its own executor, so the "written by 8 threads" line aggregates different objects; whether the detector tells instances apart was not examined, and no issue was filed. The interrupt report is accurate: `executeInternal` destroys the process on `InterruptedException` and clears the flag on purpose (EXEC-46, per its own comment). Main was not run.

## Running it

```bash
cd async-findings/probes/commons-exec
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows; the children are Windows commands
java -Dtimeout=1030 -cp "$CP" com.example.Watchdogs
java -cp "$CP" com.example.Pump
mvn -B test -Dtest=WatchdogTest                 # add -Dprobe.agent= to run without the agent
```

## Not verified

- Linux and macOS children, a shared `DefaultExecutor` used by several threads (its `exceptionCaught` field is reset at each start), `ExecuteWatchdog.destroyProcess` before start, stdin pumping, `ShutdownHookProcessDestroyer`.
- Whether the `watchdog` atomicity prompt tells instances apart; async-test-lib main.

