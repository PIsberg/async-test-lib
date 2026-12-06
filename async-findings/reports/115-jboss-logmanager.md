# jboss-logmanager 3.2.2.Final: AsyncHandler.close() drops the queued records (MEDIUM)

Build: `org.jboss.logmanager:jboss-logmanager` 3.2.2.Final (latest on Maven Central, lastUpdated 2026-03-17), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores. Probe: [probes/jboss-logmanager](../probes/jboss-logmanager). Agent: `includes=com.example;org.jboss.logmanager`, alone and with `fields=true;collections=true`.

Picked for severity: the logging backend of WildFly and Quarkus; the last lines before a shutdown are the ones read after an incident.

## Result

| Probe | Setup | Result |
|---|---|---|
| `Single` | 1 thread, `SizeRotatingFileHandler`, 2,000, 20,000 and 48,000 records, 1,000 backups | 0 missing (55 files at 48,000) |
| `Rotate` size | 16 threads x 3,000, 64 KB files, two runs; 48 threads x 1,500; no autoflush | 54, 54, 81 and 43 files, 0 missing, 0 duplicated, 0 torn |
| `Rotate` async | 16 threads x 3,000, `close()` straight after the last `publish` | 47,078 of 48,000 missing, 2 files |
| `Rotate` async | 1 thread x 3,000 | 2,087 and 2,178 missing |
| `Rotate` async | 48 threads x 1,500 | 71,079 of 72,000 missing |
| `Rotate` async, 20 s sleep before `close()` | 16 x 3,000 | 0 missing, 54 files |
| `Rotate` async, patched `close()` | 16 x 3,000; 1 x 3,000; 48 x 1,500 | 0 missing in all, 54, 4 and 81 files |

## Cause (read, then confirmed by patch)

`AsyncHandler.close()` does `thread.interrupt(); super.close();`. The drain loop does continue after the interrupt (state 2 polls until the queue is empty), but `super.close()` closes the nested handlers at once, so everything the drain thread publishes afterwards goes to a closed handler. Patch: join the drain thread (when the caller is not that thread) between the interrupt and `super.close()` (`patch/AsyncHandler.java`, recompiled against the 3.2.2.Final jars and put first on the classpath). This is a shutdown ordering defect, not a race between concurrent publishers; it needs only a queue that is not empty when `close()` runs.

## Upstream search

Issue search on jboss-logging/jboss-logmanager for AsyncHandler close, lost records and drain found nothing. Nothing filed from here.

## Probe errors on the way

- First `Rotate` runs reported about half the records missing even with one thread: `maxBackupIndex` 100,000 makes every rotation rename every backup, so the run exceeded the 120 s wait and the probe stopped counting early. With 1,000 backups the synchronous runs are clean (and a limit of 10 backups deletes old files by design, which `Single -Dbackups=10` shows as 10,781 missing).

## async-test-lib

`AsyncCloseTest`: 8 workers, 2,000 rounds, one `AsyncHandler` with a counting nested handler, `close()` in `@AfterAll`; `detectAll = true`.

| Agent | Delivered / published | Test time | Reported |
|---|---|---|---|
| off | 16,000 / 16,000 | 63.5 s | nothing |
| default | 16,000 / 16,000 | 12.5 s | atomicity prompts on per-record `ExtLogRecord.source*` fields (shape of #1871; comment added there) |
| `fields=true;collections=true` | 16,000 / 16,000 | 18.5 s | `ThreadLeakDetector` VERDICT (not examined) |

The nested handler only counts, so the queue never backs up and the loss is not exercised; the plain results above are the evidence. A shutdown-ordering rule is a new detector class: issue [#1978](https://github.com/PIsberg/async-test-lib/issues/1978) [P4]. Main was not run.

## Running it

```bash
cd async-findings/probes/jboss-logmanager
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -Dmode=async -Dthreads=16 -Dper=3000 -cp "$CP" com.example.Rotate
java -Dmode=async -Dwait=20000 -cp "$CP" com.example.Rotate    # control: wait before close
mvn -B test -Dtest=AsyncCloseTest              # add -Dprobe.agent= to run without the agent
```

## Not verified

- Periodic and size-periodic handlers, the socket and syslog handlers, `OverflowAction.DISCARD`, a slow nested handler inside async-test-lib, Linux, async-test-lib main.

