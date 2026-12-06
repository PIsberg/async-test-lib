# Okio 3.18.2: no defect in Pipe and AsyncTimeout

Build: `com.squareup.okio:okio-jvm` 3.18.2 (latest on Maven Central, lastUpdated 2026-09-04), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores. Probe: [probes/okio](../probes/okio). Agent: `includes=com.example;okio`, alone and with `fields=true;collections=true`.

Picked for severity: the I/O layer under OkHttp, Retrofit and Moshi; `Pipe` and the `AsyncTimeout` watchdog are its concurrent parts, and a timeout that fires on the wrong operation breaks a request that was healthy.

## Result

No defect.

| Probe | Setup | Result |
|---|---|---|
| `Pipes` | 20 pipes, 1 timeout thread x 60 | 20 of 20 intact; 60 of 60 timeout results right |
| `Pipes` | 200 pipes (one writer thread, one reader, buffer 1 to 4,096 bytes, 200 KB, random write sizes); 16 threads x 400 `AsyncTimeout` steps (30 ms timeout; step 0 or 80 ms) | 200 of 200 intact; 6,400 of 6,400 right, 0 fired on a fast step, 0 missed on a slow one |
| `Pipes` | 64 threads x 300 | 19,200 of 19,200 right |

The timeout test is not borderline (0 ms or 80 ms against 30 ms); a step that takes about 30 ms was not tried.

## Upstream search

Not done: no defect to compare.

## async-test-lib

`TimeoutTest`: 8 workers, 300 rounds, a thread-local `AsyncTimeout` each, 30 ms timeout; `detectAll = true`.

| Agent | exit() right | Test time | Reported |
|---|---|---|---|
| off | 2,400 of 2,400 | 40.1 s | nothing |
| default | 2,400 of 2,400 | 32.1 s | `AtomicityValidator` PROMPT on `AsyncTimeout.timeoutAt` and `AsyncTimeout$Companion.idleSentinel` ("mixed read/write compound access across 8 threads") |
| `fields=true;collections=true` | 2,400 of 2,400 | 31.5 s | `ThreadLeakDetector` VERDICT (okio's lazily started watchdog daemon), `ConditionVariableDetector` PROMPT |

Read in the 3.18.2 sources: `timeoutAt` is written in `scheduleTimeout`, called inside `lock.withLock` (line 62), and `idleSentinel` is written under the same `Companion.lock`, a `ReentrantLock`. So the default-agent prompt names fields that look lock-guarded. I tried to reproduce that on a plain control (`GuardedTest`: instance fields and a static sentinel touched only under one static `ReentrantLock` in another class, 8 workers) and the library stayed silent in all three agent settings, so the shape in okio is not captured by my control; not minimised, no issue filed. The thread-leak report is the lazy static daemon of #1963 (data point added there). Main was not run.

## Running it

```bash
cd async-findings/probes/okio
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -Dthreads=64 -Dper=300 -cp "$CP" com.example.Pipes
mvn -B test -Dtest=TimeoutTest                  # add -Dprobe.agent= to run without the agent
```

## Not verified

- A step near the timeout, `Pipe.fold`, cancel under load, `Buffer` shared across threads (not thread safe by design), Linux, async-test-lib main.

