# Brave 6.3.1: no defect in span lifecycle under concurrency

Build: `io.zipkin.brave:brave` 6.3.1 (latest on Maven Central), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores. Probe: [probes/brave](../probes/brave). Agent: `includes=com.example;brave`, alone and with `fields=true;collections=true`.

Picked for severity: the tracer inside many Java services; a span reported twice, dropped or given the wrong parent corrupts every trace downstream. Follows the zipkin-reporter probe of iteration 117.

## Result

No defect.

| Probe | Setup | Result |
|---|---|---|
| `Trace` | 1 thread x 500 roots with a child each | 1,000 of 1,000 reported once, 0 wrong parent |
| `Trace` | 16 threads x 3,000; the child is finished by two pool threads at once, then the root | 96,000 of 96,000 reported exactly once (the double finish reported once), 0 wrong parent, 0 exceptions |
| `Trace` | 48 threads x 3,000 | 288,000 of 288,000, 0 wrong parent |
| `Tags` | 16 threads each tag and annotate one span behind a barrier, 3,000 spans | 0 tags lost, annotation count right every time |
| `Tags` | 64 threads, 1,500 spans | 0 lost |

## Upstream search

Not done: no defect to compare.

## async-test-lib

`TraceTest`: 8 workers, 5,000 rounds, a root and a child span per round on one `Tracing`; `detectAll = true`.

| Agent | Reported (started 80,000) | Test time | Reported by the library |
|---|---|---|---|
| off | 80,000 | 52.7 s | nothing |
| default | 80,000 | 40.4 s | nothing |
| `fields=true;collections=true` | 80,000 | 73.3 s (1.4 times agent off) | nothing |

Silence in all three agrees with the plain results. Main was not run.

## Running it

```bash
cd async-findings/probes/brave
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -Dthreads=48 -cp "$CP" com.example.Trace
java -Dk=64 -cp "$CP" com.example.Tags
mvn -B test -Dtest=TraceTest                    # add -Dprobe.agent= to run without the agent
```

## Not verified

- Orphan flushing (`FLUSHED`) under GC, `CurrentTraceContext` across executors, B3 and W3C propagation, sampling changes mid-trace, Linux, async-test-lib main.

