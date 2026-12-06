# Aeron 1.54.3: no defect found under multi-sender IPC and UDP, channel churn and large messages

Build: `io.aeron:aeron-all` 1.54.3 (latest on Maven Central, lastUpdated 2026-11-25), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13 with `--add-exports java.base/jdk.internal.misc=ALL-UNNAMED` and `--add-opens` for `sun.nio.ch` and `java.nio` (Agrona needs them), Windows 11, 16 cores, embedded `MediaDriver`. Probe: [probes/aeron](../probes/aeron). Agent: `includes=com.example;io.aeron`, alone and with `fields=true;collections=true`.

Picked for severity: a messaging library whose concurrent publication takes offers from many threads and rotates term buffers under them; a lost or torn message would be data loss. Agrona, its dependency, was probed in an earlier iteration.

## Result

No finding. Every count below is from this probe; none was reproduced as a defect.

| Probe | Setup | Result |
|---|---|---|
| `Ipc` | 1 sender, 200,000 x 64 B, shared IPC publication | 200,000 of 200,000, no gap, no duplicate, no torn payload |
| `Ipc` | 8 senders x 200,000 x 64 B | 1,600,000 of 1,600,000, per-sender order kept |
| `Ipc` | 8 senders x 200,000 x 1000 B (about 1.7 GB, 25 term rotations) | 1,600,000 of 1,600,000 |
| `Ipc` | 16 senders x 200,000 x 200 B | 3,200,000 of 3,200,000 |
| `Churn` | 6 threads open and close 50-message publications and subscriptions on one UDP channel for 20 s, SHARED and DEDICATED threading | 2,191 and 1,883 cycles; the steady subscription received 427 of 427 and 289 of 289; no exception |
| `Big` | 8 senders x 20,000 x 20,000 B over UDP with `FragmentAssembler` | 160,000 of 160,000 in SHARED and DEDICATED, no gap, duplicate or torn message |

## Probe errors that looked like findings

Two early results were mine, and are listed so nobody repeats them:

- `Ipc` first reported 53 to 93 lost messages with 8 senders and 1000 B. The gaps were evenly spaced near the end of the stream. The reader called `poll` once more with an empty handler after the senders finished, which discarded a message each time. With that removed: 0 lost in 4 runs.
- `IpcTest` first received more messages than were offered (161,377 to 172,996 of 160,000) because eight workers called `Subscription.poll` at once, which the API does not allow. With the poll under a lock: 160,000 of 160,000 in all three agent settings.

## Upstream search

Not done: no defect to compare.

## async-test-lib

`IpcTest`: 8 workers, 20,000 rounds, offer then poll under a lock; `detectAll = true`; no assertion.

| Agent | Received of 160,000 | Reported |
|---|---|---|
| off | 160,000 | nothing |
| default | 160,000 | nothing |
| `fields=true;collections=true` | 160,000 | nothing |

No false positive on a correct, heavily contended lock-free publication. The concurrent-poll mistake above produced no report with the agent off or at default; the one fields run of it printed an atomicity prompt whose fields were not read. That mistake is a single-thread-API misuse, not a library defect, so no issue was filed.

## Running it

```bash
cd async-findings/probes/aeron
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
OPENS="--add-exports java.base/jdk.internal.misc=ALL-UNNAMED --add-opens java.base/jdk.internal.misc=ALL-UNNAMED --add-opens java.base/sun.nio.ch=ALL-UNNAMED --add-opens java.base/java.nio=ALL-UNNAMED"
java $OPENS -cp "$CP" com.example.Ipc
java $OPENS -Dsize=1000 -cp "$CP" com.example.Ipc
java $OPENS -cp "$CP" com.example.Churn
java $OPENS -cp "$CP" com.example.Big
mvn -B test -Dtest=IpcTest                      # add -Dprobe.agent= to run without the agent
```

## Not verified

- Aeron Archive, Cluster, MDC and multicast channels, `tryClaim`, exclusive publications, response channels, other OSes and JDKs.
- Why `Big` took 122.9 s in DEDICATED threading against 33.6 s in SHARED for the same 3.2 GB; not examined.
- async-test-lib main.

