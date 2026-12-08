# tinylog 2.8.1: the buffered rolling file writer loses and duplicates log lines (HIGH)

Build: `org.tinylog:tinylog-api` and `tinylog-impl` 2.8.1 (latest on Maven Central, lastUpdated 2026-10-05), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores. Probe: [probes/tinylog](../probes/tinylog). Agent: `includes=com.example;org.tinylog`, alone and with `fields=true;collections=true`.

Picked for severity: a logging library is called from every thread of an application; silently losing and repeating audit lines is a data integrity defect. HIGH because the damage is silent and needs only the documented `rolling file` and `buffered` settings and ordinary concurrent logging.

## Result

Configuration: `tinylog.writer=rolling file`, `format={message}`, `policies=size:64kb`, `backups=100000`. Every file in the directory is read after shutdown; each message `M|thread|i|payload|E` must appear once, intact. (The writer name is `rolling file`; a plain `file` writer does not roll, which cost a detour, see below.)

| Setup | Result |
|---|---|
| 1 thread x 20,000, buffered, 23 files | 0 missing, 0 duplicated |
| 16 threads x 3,000, not buffered, 54 files | 0 missing, 0 duplicated (4 runs) |
| 16 threads x 3,000, buffered, 54 files | missing 83, 303, 321; duplicated 5,395, 3,570, 4,438; torn lines 0, 2, 1 |
| 16 threads x 3,000, buffered, 1 MB files (4 files) | missing 10, 0 duplicated |
| 16 threads x 3,000, buffered, `writingthread=true` | 0 missing, 0 duplicated |
| 48 threads x 2,000, not buffered, 108 files | 0 missing in 2 runs; 1 missing in one earlier run and 2 missing in a 16 KB run (not reproduced, cause not established) |
| Patched (below), buffered, 16 threads x 3,000, two runs | 0 missing, 0 duplicated, 0 torn |
| Patched, buffered, 48 threads x 3,000 | 0 missing, 0 duplicated, 0 torn |

## Cause (read, then confirmed by patch)

`RollingFileWriter.write` runs `synchronized (writer)` and `internalWrite` replaces the field on rollover: `writer = createByteArrayWriterAndLinkLatest(...)`. A thread that read the old `writer` and one that read the new one hold different monitors and both call `BufferedWriterDecorator.write` on the new buffer, whose position and array are unsynchronized, so entries overwrite each other (missing), a buffer is flushed twice (duplicated) and a line is cut (torn). Unbuffered writes go straight to the file and mostly survive, which is why the loss needs `buffered=true`. Patch: `synchronized (writeLock)` on a `private final Object writeLock` in `RollingFileWriter` (recompiled against the 2.8.1 jars and put first on the classpath, `patch/RollingFileWriter.java`). `writingthread=true` takes the other branch of `write` (no lock, one thread), which is why it is clean.

## Upstream search

Issue search on tinylog-org/tinylog for the rolling writer, buffered loss and duplicates found only #342 (closed, file descriptors). Nothing filed from here.

Reported upstream on 2026-12-07 as [tinylog-org/tinylog#956](https://github.com/tinylog-org/tinylog/issues/956), see [the upstream reports list](../upstream-reports.md).

## What held

Single-file writer (buffered or not), `writingthread=true`, one thread.

## async-test-lib

`RollingTest`: 8 workers, 3,000 rounds, 4 KB files, buffered rolling writer, one `Logger.info` per round; `detectAll = true`; no assertion. Lines found equalled lines logged in all three runs (24,000 of 24,000), so the loss itself did not show in this harness.

| Agent | Test time | Reported |
|---|---|---|
| off | 104.0 s | nothing |
| default | 119.7 s | nothing |
| `fields=true;collections=true` | 135.6 s | `SynchronizedNonFinalDetector` VERDICT: `RollingFileWriter.writer: one instance synchronized on at least 16 different objects, lock reference is NOT FINAL`; atomicity prompt on `RollingFileWriter.writer`; shared-collection prompt |

The right detector fires, in fields mode only. Default settings miss it: issue [#1976](https://github.com/PIsberg/async-test-lib/issues/1976) [P3]. Main was not run.

## Running it

```bash
cd async-findings/probes/tinylog
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
D=$(mktemp -d)
java -Dtinylog.writer="rolling file" -Dtinylog.writer.file=$D/log_{count}.txt -Dtinylog.writer.format={message} \
  -Dtinylog.writer.policies=size:64kb -Dtinylog.writer.backups=100000 -Dtinylog.writer.buffered=true -Ddir=$D -Dper=3000 -cp "$CP" com.example.Log
mvn -B test -Dtest=RollingTest                  # add -Dprobe.agent= to run without the agent
```

## Not verified

- The one-off missing lines without `buffered`, the other policies (daily, monthly), the file converters (gzip), Linux and macOS, the other writers (`file`, `shared file`), async-test-lib main.
- Probe errors on the way: the writer name `file` never rolls (needs `rolling file` and `{count}` in the name); property names are `tinylog.writer.*`, not `tinylog.*`.

