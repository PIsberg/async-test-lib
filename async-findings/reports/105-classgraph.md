# ClassGraph 6.0.3: no defect under concurrent scans; fields=true makes the agent 30 times slower on it

Build: `io.github.classgraph:classgraph` 6.0.3 (latest on Maven Central, lastUpdated 2026-12-04; class files need JDK 25 or newer, so JDK 21 cannot compile against it), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 25.0.5, Windows 11, 16 cores. Probe: [probes/classgraph](../probes/classgraph). Agent: `includes=com.example;io.github.classgraph;nonapi.io.github.classgraph`, alone and with `fields=true`, `collections=true` and both.

Picked for severity: a scanner that runs its own worker pool and builds shared graph objects; a race would give a wrong class list.

## Result

No defect in ClassGraph.

| Probe | Setup | Result |
|---|---|---|
| `Scans` | 12 threads x 60 scans, 4 scan workers, results read and closed by the scanning thread | 720 of 720 scans saw the same 135 classes; no exception |
| `Scans` | 24 threads x 40 scans, 1 scan worker | 960 of 960 saw 135 |
| `Scans` | 16 threads x 40 scans, 16 scan workers | 640 of 640 saw 135 |

## Probe errors that looked like findings

- Version 6 scans nothing until `enableClasspath()` is called: every scan saw 0 classes (all classes: 0, classpath entries: 0). A control run (`Probe0`) found 3,904 classes and 19 entries once enabled.
- `scanAsync` no longer exists in 6.0.3 (`scan(ExecutorService, int)` does); and `getDeclaredFieldInfo` throws unless `enableFieldInfo()` was called (120 and 240 `IllegalStateException` in one early run).

## Upstream search

Not done: no defect to compare.

## async-test-lib

`ScanTest`: 8 workers, 25 rounds, each scans the classpath with `scan(2)`; `detectAll = true`; no assertion.

| Agent | Result | Reported | Issue |
|---|---|---|---|
| off | 200 scans, all 135 classes, 8.6 s | nothing | |
| default | 200 scans, 8.0 s | atomicity prompts: `ScanResultObject.scanResult`, `PackageInfo.scanResult`, `ClassInfo` fields "written by 6 to 8 threads with no lock" (not examined; ClassGraph's scan workers fill per-scan objects that are published to the caller afterwards) | |
| `collections=true` | 200 scans, 11.8 s | atomicity and shared collection prompts | |
| `fields=true` | 8 scans in 100 s, then `RoundTimeoutError`, test failed | atomicity prompts, `LivelockDetector` PROMPT | [#1973](https://github.com/PIsberg/async-test-lib/issues/1973) |
| `fields=true;collections=true` | 18 scans in 250 s, `RoundTimeoutError`, test failed | atomicity, livelock and shared collection prompts | [#1973](https://github.com/PIsberg/async-test-lib/issues/1973) |

The slowdown is on async-test-lib's side: the library under test returned correct results whenever it finished. The cost was not profiled. Main was not run.

## Running it

```bash
cd async-findings/probes/classgraph
# JDK 25 or newer
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -Dthreads=12 -Drounds=60 -cp "$CP" com.example.Scans
mvn -B test -Dtest=ScanTest                     # add -Dprobe.agent= to run without the agent
```

## Not verified

- `scanAsync`-style callers on 5.x, nested jars, module scanning, `enableSystemJars`, reading a `ScanResult` from several threads, closing while another thread reads.
- Linux, other JDKs; async-test-lib main; the cause of the `fields=true` slowdown.

