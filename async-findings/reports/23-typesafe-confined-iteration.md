# Spectator 1.10.11, Hystrix 1.5.18, Typesafe Config 1.4.10: no defect; SynchronizedCollectionIterationDetector flags iteration of a thread-confined Properties

**Verdict:** no library defect. All three held every invariant. A seventh async-test-lib false-positive class, at **FACT** tier, is reproduced by a minimal control. SynchronizedCollectionIterationDetector reports "unsafe iteration" of a `Collections.synchronizedSet` that only one thread ever sees: `Hashtable.entrySet()` of a private `Properties` copy.

## How @AsyncTest was used

All probes: `@AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)`, agent `fields=true;collections=true;includes=com.example;<library package>`, async-test-lib from main `146fb6060`.

- **Spectator** (`probes/spectator/SpectatorRegistryProbeTest`): a `DefaultRegistry`, `counter("probe.count", "k", "v0..v15").increment()` and `distributionSummary("probe.sizes").record(..)`. `@AfterEach`: counter sum = increments, and summary count = records. Passed, with no detector output.
- **Hystrix** (`probes/hystrix/HystrixSemaphoreProbeTest`): a `HystrixCommand` with semaphore isolation (max 2), the circuit breaker off and no timeout, returning its own call number, with a fallback of -1. `@AfterEach`: at most 2 callers inside `run()` at once, no `execute()` returned another caller's value, and successes + fallbacks = calls. Passed. NonAtomicConcurrentMapUpdateDetector (VERDICT) on a map keyed by the command key: this is `HystrixCommand.commandContainsFallback`, a memoized per-command boolean (get, reflect, put), the same memoization pattern already seen in JEXL, Joda-Time, XStream, fastjson2 and EventBus. The neighbouring get-then-`putIfAbsent` caches (`HystrixPropertiesFactory`) are correct, and control `E28GetThenPutIfAbsentTest` confirms the detector leaves that shape alone.
- **Typesafe Config** (`probes/typesafe-config/ConfigFactoryCacheProbeTest`): `ConfigFactory.load()` racing `ConfigFactory.invalidateCaches()` (one call in 10), with `-Dprobe.key=expected` set. `@AfterEach`: no call threw, and every load saw `probe.key = expected`. Passed.

## Output (Typesafe Config)

```
[AsyncTest] AtomicityValidator trust=PROMPT
  - com.typesafe.config.impl.ConfigImpl$SystemPropertiesHolder.systemProperties: mixed read/write compound access across 6 threads
[AsyncTest] SynchronizedCollectionIterationDetector trust=FACT
SYNCHRONIZED COLLECTION ITERATION WITHOUT LOCK:
  - 'SynchronizedSet@272': 1 unsafe iteration(s) detected
  - 'SynchronizedSet@352': 1 unsafe iteration(s) detected
  ... (12 instances)
```

## Analysis

`ConfigImpl.getSystemProperties()` (1.4.10 sources, lines 300-314) does the right thing. It iterates `System.getProperties().entrySet()` inside `synchronized (systemProperties)`, which is the set's own mutex (`Hashtable.entrySet()` returns `Collections.synchronizedSet(new EntrySet(), this)`), and copies the entries into a fresh `Properties`. `PropertiesParser.fromProperties` then iterates that private copy's `entrySet()` with no lock, because no other thread can reach it. Each `load()` makes a new copy, which fits 12 distinct `SynchronizedSet` instances each "unsafely" iterated once.

Controls in `probes/controls/`:

| Control | Shape | SynchronizedCollectionIterationDetector |
|---|---|---|
| `E25PropertiesSnapshotTest` | iterate a *shared* `Properties`' `entrySet()` inside `synchronized (props)`, while other threads `setProperty` | silent (the lock is credited) |
| `E27ConfinedPropertiesIterationTest` | each body builds its *own* `Properties` and iterates its `entrySet()` with no lock | **"'SynchronizedSet@1032': 1 unsafe iteration(s) detected"**, and three more |

So the detector reports every lock-free iteration of a synchronized wrapper, including one that never left its thread. The risk it describes (a concurrent writer making the iterator fail or skip) needs a second thread. At FACT tier the claim is "observed", and nothing concurrent was observed. Any library that copies `Properties` and then reads its copy, which is common, draws this.

**Proposed fix (not implemented):** report only when the wrapper was also *accessed* by another thread during the run (the detector already keys per instance), or lower the tier for single-thread instances. Pin it with E27 (silent) and E25 (silent). The existing must-fire twin is a shared wrapper iterated lock-free while another thread writes.

## Fix

- **Spectator, Hystrix, Typesafe Config:** nothing needed.
- **async-test-lib:** the cross-thread condition above.
