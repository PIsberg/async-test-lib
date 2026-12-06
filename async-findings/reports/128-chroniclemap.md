# Chronicle Map 2026.2: no defect under concurrency; two async-test-lib findings (a false lock leak, an out-of-memory)

Build: `net.openhft:chronicle-map` 2026.2 (latest on Maven Central, lastUpdated 2026-10-30), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13 (java on PATH is 27, so `JAVA_HOME` was set per run), Windows 11, 16 cores, 32 GB. Probe: [probes/chroniclemap](../probes/chroniclemap). Agent: `includes=com.example;net.openhft.chronicle`, alone and with `fields=true;collections=true`. The `--add-opens` and `--add-exports` flags are the ones of the chronicle-queue probe; Chronicle Map started on JDK 21 with them.

Picked for severity: an off-heap map shared by threads and, through a persisted file, by processes; a lost update or a torn value would be silent data corruption.

## Result

No defect. Every count below was checked after the run.

| Probe | Setup | Result |
|---|---|---|
| `compute` counter | 8 threads x 3,000 on 64 keys | sum 24,000 of 24,000 |
| `merge` counter | same | 24,000 of 24,000 |
| `replace(k, old, new)` CAS loop | same | 24,000 of 24,000 |
| `putIfAbsent` | 24,000 draws from 100,000 keys | winners equal `size()` in all three agent modes (9,065 of 24,000 at 4,096 entries aborted on my sizing, rerun with 400,000 entries) |
| variable-size values | `put` and `compute` of 1 to 300 chars, read back | 0 of 24,000 torn |
| entry lock | `queryContext(k)`, `writeLock()`, `replaceValue` | 24,000 of 24,000 |
| iteration under writes | 4 writers resizing and removing, 4 readers; 1,000 stable keys | 1,600 full iterations, 0 missed, 0 duplicated, 0 torn |
| two instances, one persisted file | 8 threads x 3,000 `compute` split over two `ChronicleMap` objects, then close and reopen | 24,000 through either view and after reopen |
| conditional remove | 320,000 `putIfAbsent` then `remove(k, v)` | insert winners 319,744, remove winners 319,744; `size()` 498 equals 498 iterated |
| `close()` under load | 8 threads of get, put, compute, close after 150 ms, 20 rounds | 1 to 8 `ChronicleHashClosedException` per round, 0 wrong values, 0 crashes |

Read, not a defect: in 8 of the 20 `close()` rounds Chronicle logs `There are N open contexts with write-locks held and so, this VanillaChronicleMap cannot be closed properly meaning memory remains allocated`. The message states the behaviour, so I treat it as documented. I did not measure the memory kept.

## Upstream search

`gh search issues --repo OpenHFT/Chronicle-Map` for "close open contexts write-locks" found nothing; the open issues on concurrency are #533 (fragile estimated sizes), #556 (lock contention) and #502 (a flaky Windows startup test). Nothing matches a lost update or a torn read.

## async-test-lib

`@AsyncTest(detectAll = true)` on every test, 8 threads, 400 to 3,000 invocations.

| Agent | Result | Reported |
|---|---|---|
| off (-Dprobe.agent=, the library self-attaches) | all counts right; `IterTest` 11.9 s | `LockLeakDetector` FACT, HIGH: `CompiledMapQueryContext$WriteLock` acquired 3,000 times, released 0 (`f_entryLock`), plus "lock is currently held" |
| default | all counts right; `IterTest` 89.3 s (7.5 times) | `AtomicityValidator` PROMPT on `CompiledMapQueryContext` and `CompiledMapIterationContext` fields (`hashLookupPos`, `localLockState`, `searchState`) "written by 8 threads with no lock"; also the lock-leak finding above |
| `fields=true;collections=true` | all counts right except `IterTest`: 26 of 400 rounds in 243 s, run failed on its 250 s budget (a 3-run parallel batch, so a lower bound); `e_variableSize` 220 s against 22 s | lock leak, `LivelockDetector`, `SharedCollectionDetector`; `OpsTest.a_conditionalRemove` ran out of heap, at 8 GB and again at 3 GB |

Three library findings, none a Chronicle defect:

- The lock-leak report is wrong: `ctx.writeLock().lock()` inside try-with-resources is released by `ctx.close()`, and the lock is not held afterwards. Draft: `chroniclemap-issue-1`.
- With `fields=true`, 36,238,690 `AtomicityValidator$FieldAccessRecord` objects (2.9 GB of a 3 GB heap) were live at the second histogram of one `OpsTest` method (`jcmd GC.class_histogram`). Draft: `chroniclemap-issue-2`, noting #1629 and #1857 were closed.
- The 7.5 times default-agent slowdown and the `fields=true` timeout add data to #1973. The `AtomicityValidator` lines on pooled per-thread contexts look like the shape of #1871; I did not check instance identity. Drafts: `chroniclemap-comment-on-1973`, `chroniclemap-comment-on-1871`.

## Running it

```bash
cd async-findings/probes/chroniclemap
JAVA_HOME=/path/to/jdk-21 mvn -B -q test                      # default agent
JAVA_HOME=/path/to/jdk-21 mvn -B -q test -Dprobe.agent=       # agent off
# fields=true;collections=true: append ";fields=true;collections=true" to includes= in the probe.agent property
```

## Not verified

- Linux and macOS, remote replication, the `getUsing` and `DataAccess` paths, a second process on the persisted file, async-test-lib main.
- The `fields=true` run of `OpsTest` finished only to the out-of-memory; its counts are unknown. The default-agent and agent-off runs of `OpsTest` were right.
- Which fields make up the 36 million records.
