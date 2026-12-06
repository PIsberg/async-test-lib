# Chronicle Queue 2026.9: no defect; a roll every millisecond fails, with one appender too

Build: `net.openhft:chronicle-queue` 2026.9 (latest on Maven Central, lastUpdated 2026-11-27), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13 with the `--add-opens`/`--add-exports` list Chronicle needs, Windows 11, 16 cores. Probe: [probes/chronicle-queue](../probes/chronicle-queue). Agent: `includes=com.example;net.openhft.chronicle.queue`, alone and with `fields=true;collections=true`.

Picked for severity: an append-only journal used for trading and messaging; a lost or duplicated excerpt is silent data loss.

## Result

No defect. Every appended message was read back exactly once, in per-thread order.

| Probe | Setup | Result |
|---|---|---|
| `Append` | 1 appender x 2,000 | 2,000 of 2,000 |
| `Append` | 8 appenders x 20,000, one tailer after | 160,000 of 160,000, 0 missing, 0 duplicate, 0 out of order |
| `Append` | 32 appenders x 5,000 | 160,000 of 160,000 |
| `Roll` (MINUTELY, test clock) | 8 appenders x 10,000, 60 s of clock per 20 ms and per 100 ms | 80,000 of 80,000 |
| `Roll` | the same, 60 s of clock per 1 ms | 1,282 of 80,000 read; `IORuntimeException: Failed to acquireByteStore`, `NullPointerException` in `SingleChronicleQueueStore` |
| `Roll` | 1 appender, 60 s per 1 ms | 1,276 of 10,000 read, the same `IORuntimeException` |

The failing rows are one new cycle file of about 80 MB per millisecond; the single-appender row fails the same way, so it is the file system under that rate, not a race, and I treat it as a probe limit. An earlier run of mine filled the C: drive (100% used) with those cycle files and `Pause timed out` errors from that run are not evidence; I deleted them and reran with cleanup after each run.

## Upstream search

Not done: no defect to compare.

## async-test-lib

`AppendTest`: 8 workers, 5,000 rounds, a thread-local appender each; `detectAll = true`.

| Agent | Read back | Test time | Reported |
|---|---|---|---|
| off | 40,000 of 40,000, 0 duplicate | 51.1 s | nothing |
| default | 40,000 of 40,000 | 50.0 s | `AtomicityValidator` PROMPT on `StoreAppender.wireIfNull` (8 threads, one appender each) |
| `fields=true;collections=true` | 40,000 of 40,000 | 82.2 s (1.6 times agent off) | `AtomicityValidator` PROMPT on `TableStoreWriteLock.lockedByThread` and `RollingResourcesCache$Resource.pathExists` |

Both reports sit on per-thread objects while the data is correct, the shape of #1871; a data point was added there. Main was not run.

## Running it

```bash
cd async-findings/probes/chronicle-queue
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
# java needs the --add-opens/--add-exports list from the pom's argLine
java <flags> -cp "target/classes;$(cat target/cp.txt)" com.example.Append
mvn -B test -Dtest=AppendTest                   # add -Dprobe.agent= to run without the agent
```

Each `Roll` run leaves cycle files under the temp directory; delete them.

## Not verified

- Tailers reading while appenders write, replication, named tailers, `acquireAppender` across threads, Linux, async-test-lib main.

