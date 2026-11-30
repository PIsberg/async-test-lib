# async-test-lib: agent-fed detector state grows without bound on thread-confined churn (OutOfMemoryError); and a correction to "without the agent" in earlier reports

## Finding: the agent's detector state runs the heap out on ordinary code

**Verdict:** async-test-lib defect, reproduced with a 20-line control. A body that only creates short-lived, thread-confined objects (an object with one int field, a `StringBuilder`) exhausts a 512 MB heap under the agent. With `-Dasynctest.agent=off` the same test passes in 2.7 s. Found while probing Apache Commons VFS 2.10.0's in-memory file system. That probe, a correct library under ordinary load, ran out of memory even with `-Xmx3g`.

### How it was found

`probes/vfs/VfsRamProbeTest`: each body creates, writes, reads back and lists one file on VFS's `ram://` provider, `@AsyncTest(threads = 6, invocations = 300, detectAll = true)`.

- With the agent (`includes=com.example;org.apache.commons.vfs2`), the test JVM died during the run: `java.lang.OutOfMemoryError: Java heap space` with the default heap, and again after 6 min 47 s with `-Xmx3g` (`probes/vfs-bigheap/`, heap dump `target/java_pid33468.hprof`).
- With library weaving off (`probes/vfs-noagent/`), it passed in 6 s with every invariant held.

A class histogram of the live test JVM (`jmap -histo`, JDK 27, about 90 s in) showed what the heap held:

```
 num     #instances         #bytes  class name
   1:      19888794     1591103520  se.deversity.asynctest.diagnostics.AtomicityValidator$FieldAccessRecord
   2:      18331119     1547662136  [Ljava.util.concurrent.ConcurrentHashMap$Node;
   3:      18335540     1173474560  java.util.concurrent.ConcurrentHashMap
   4:      44571027      713136432  java.util.concurrent.atomic.AtomicReference
   6:      26316528      421064448  java.util.concurrent.atomic.AtomicInteger
   7:      18185799      290972784  java.util.concurrent.ConcurrentHashMap$KeySetView
   9:       3538688      226476032  se.deversity.asynctest.diagnostics.StringBuilderDetector$BuilderState
  11:       3784806      181670688  se.deversity.asynctest.diagnostics.SelfGuard$Window
  13:       7077376      169857024  se.deversity.asynctest.diagnostics.SelfGuard$RoundThreads
```

That is about 20 million per-field access records, each with its own `ConcurrentHashMap` and atomics, plus 3.5 million `StringBuilder` states. Each is a per-object, per-field record kept for objects that never left their thread and were long dead.

### Minimal control

`probes/controls/E29ManyShortLivedObjectsTest`: per body, 2000 iterations of `new Holder()` (one `int` field written and read) plus a `new StringBuilder().append(i)`. Nothing is shared.

| Run (512 MB heap) | Result |
|---|---|
| `probes/controls-512m/` (`-javaagent` with `includes=com.example`) | `OutOfMemoryError: Java heap space`, 0 tests completed |
| `probes/controls-512m/E29cStringBuilderOnlyTest` (StringBuilder only) | `OutOfMemoryError` |
| `probes/controls-512m-noagent/` (no `-javaagent`, but the runner self-attaches the agent to `com.example`, see below) | `OutOfMemoryError` |
| `probes/controls-512m-off/` (`-Dasynctest.agent=off`) | **passed in 2.7 s** |
| `E30EmptyBodyTest`, `E30bPlainLoopTest` (boxing only), no `-javaagent` | passed in 3 s each |

### Why it matters

CLAUDE.md invariant 15 bounds the agent's allocation per body execution (80,000 bytes, plus 25,000 for the common record paths, `RunnerAllocationBudgetTest`). Here a body that touches many distinct objects allocates far more than that, and the memory is *retained*, not just allocated. Field and `StringBuilder` records are keyed per instance and never pruned, so memory grows with the number of distinct objects touched over the whole run, not with what is shared. Any test that drives real library code over many objects hits this: parsers, file systems, ORMs, serializers. It shows up as a heap exhaustion, or as a run so slow it times out (H2 below). The VFS case also gave a misleading CI result. Once the fork JVM died, Surefire killed it after "Maven did not acknowledge the end of the fork (BYE_ACK) within 30 seconds" and reported `Tests run: 0 ... BUILD SUCCESS`.

**Proposed fix (not implemented):** drop or roll up a record once its object has been seen by only one thread when its round ends. A thread-confined object can never take part in a cross-thread finding, so it needs no per-instance history. Alternatively cap the per-detector record count and report the cap. Pin it with E29 at `-Xmx512m` (must pass), and extend `RunnerAllocationBudgetTest` to measure *retained* heap after N bodies, not only allocation per body.

### Related observation: H2 2.5.252 under the agent

`probes/h2db/H2ConcurrentUpdateProbeTest` (autocommit `UPDATE ... SET v = v + 1` on 4 rows plus unique inserts, 6 threads x 200) failed under the agent after 316 s with `JdbcSQLTimeoutException: Timeout trying to lock table "COUNTERS"` and six "livelock candidates" still running. Without library weaving it passed 3 of 3 in about 3 s. A 20-invocation run with the agent passed, at about 180 ms per body against about 2.5 ms without. So this is not a hang. Lock holders run so slowly under the weave that waiters exceed H2's lock timeout, which is a behaviour change the user would read as a database bug. Same root cost as above, not investigated further.

## Correction to earlier reports: "without the agent"

Several reports say a defect was reproduced "without the agent", using `probes/*-noagent/` copies whose pom drops the `-javaagent` flag. **That wording is inaccurate.** `docs/agent/attaching.md` (lines 50-60, read on `4098f4dd1`) says that with `async-test-agent` on the test classpath and `-Dasynctest.agent` unset, the runner loads the agent itself before the first round, with `includes=<the first three segments of the test class's package>`. For these probes that is `com.example`. The `*-noagent` runs therefore had the agent weaving the probe classes, though **not the library under test**.

What that changes:

- **The library defects stand.** In every `*-noagent` run the library's own classes ran unmodified. The agent only added hooks in the probe's code, which can perturb timing but cannot make a library return a wrong value. That covers Commons JCS (10), Commons Configuration (11), JsonPath (15), Quartz (20) and Dropwizard (22).
- **Some repros were fully agent-free**, because they are plain JUnit tests with no `@AsyncTest`, so the runner never started: Eclipse Collections `ResizeInterruptReproTest` (12), Prometheus `PrometheusClearRacePlainTest` (17), Netty `WheelTimerStartInterruptReproTest` (19), and the HdrHistogram interrupt repro (05).
- **Read "without the agent" in reports 08-22 as "with the library unwoven".** A strictly agent-free rerun needs `-Dasynctest.agent=off` in the pom's `argLine`. A `-DargLine=` on the command line does not override a pom literal, as I found when trying.
