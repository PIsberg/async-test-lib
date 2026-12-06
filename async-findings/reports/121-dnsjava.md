# dnsjava 3.7.1: no defect; answers matched their questions under concurrency

Build: `dnsjava:dnsjava` 3.7.1 (latest on Maven Central, lastUpdated 2026-11-01), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores. Probe: [probes/dnsjava](../probes/dnsjava). Agent: `includes=com.example;org.xbill`, alone and with `fields=true;collections=true`.

Picked for severity: a mismatched DNS answer (wrong address for a name) is a redirection, so id matching in the shared UDP client matters.

## Result

No defect. A loopback UDP server answers `hN.example.` with an address derived from N after a random 0 to 3 ms delay; every answer matched its question.

| Probe | Setup | Result |
|---|---|---|
| `Resolve` | 1 thread x 200 | 200 of 200 |
| `Resolve` | 16 threads x 1,500, blocking `send` | 24,000 of 24,000, 0 mismatched |
| `Resolve` | 16 x 1,500, `sendAsync` | 24,000 of 24,000 |
| `Resolve` | 64 x 800, no server delay | 51,200 of 51,200 |
| `Resolve` with `-Dtcp=true` | 16 x 300 | all failed: my server has no TCP listener (probe limit, not a finding) |

`Cache` is `synchronized` on every method (read in the 3.7.1 sources); I did not stress it separately.

## Upstream search

Not done: no defect to compare.

## async-test-lib

`ResolveTest`: 8 workers, 1,500 rounds, one shared `SimpleResolver`; `detectAll = true`.

| Agent | Answers correct | Test time | Reported |
|---|---|---|---|
| off | 12,000 of 12,000 | 30.7 s | nothing |
| default | 12,000 of 12,000 | 25.0 s | `AtomicityValidator` PROMPT on `Header.opcode` of per-query messages |
| `fields=true;collections=true` | 12,000 of 12,000 | 33.9 s | `ThreadLeakDetector` VERDICT: the NIO selector thread dnsjava starts lazily and keeps by design |

Both reports are on correct code: the first is the per-call-object shape of #1871 and the second the lazy static daemon of #1963; a data point was added to each. Main was not run.

## Running it

```bash
cd async-findings/probes/dnsjava
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -Dthreads=16 -Dper=1500 -cp "$CP" com.example.Resolve
mvn -B test -Dtest=ResolveTest                  # add -Dprobe.agent= to run without the agent
```

## Not verified

- TCP and DoH resolvers, `LookupSession` and `Cache` under load, `ExtendedResolver` failover, Linux, async-test-lib main.

