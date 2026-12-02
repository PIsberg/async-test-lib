# Apache Commons Lang3 3.22.0 concurrent package and Caffeine 3.3.1: no defect found

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1. Versions are the latest release in Maven Central metadata (commons-lang3 3.22.0, caffeine 3.3.1, read 2026-12-02). Probes `lang3/` and `caffeine/`, agent `fields=true;collections=true`, `includes=com.example;<library package>`, 6 threads, license mock mode. Each probe ran once under the agent, except `Lang3BreakerProbeTest` (3 passing runs after the fix below).

Picked for invariants whose failure is a thrown exception or a lost count: Lang3's hand-written `concurrent` package (old code, plain `volatile` and CAS) and Caffeine (the most widely used cache, heavy on lock-free queues).

## Commons Lang3: clean

- **Exactly-once initialisation** (`Lang3ConcurrentProbeTest`, 6 x 100): `LazyInitializer` and `AtomicSafeInitializer` each ran `initialize()` once; `Memoizer` computed one key once; `BackgroundInitializer.start()` returned true for one caller and initialised once. Passed.
- **Permit budget**: `TimedSemaphore(1 hour, limit 50)` granted exactly 50 of 600 `tryAcquire()` calls. Passed.
- **Breakers** (`Lang3BreakerProbeTest`): 600 events against a threshold of 599 left both `EventCountCircuitBreaker` and `ThresholdCircuitBreaker` open (`getThreshold` summed 599 as expected for the increments it accepted). The same 600 events against 1,000,000 never reported open. Passed 3 of 3.
- **My probe was wrong first.** The first version asserted that no breaker opens while the *call index* is below 599. That index is the order of the counter in the test, not the order the breaker counted in: a thread that took index 598 can reach the breaker after two others, so opening is legitimate. The run failed with `breaker reported open before the threshold was crossed`. It was a defect in the test, not the library; I replaced it with the far-threshold control above, whose expectation does not depend on interleaving.
- Detector output: none. No detector report on any Lang3 class.

## Caffeine: clean, one unexamined signal

- Loader called once per key (`unbounded.get(1, loader)`, 6 x 200): 1 call. `maximumSize(64)`: after `cleanUp()` the size was 64 and `inserted == resident + removalListener count` (1200 = 64 + 1136). Passed.
- `asMap().merge` and `compute` on one key from 6 threads x 300 bodies: both counters ended at 1800, none lost. A bounded `LoadingCache` with `invalidate` racing `get` over 12 keys never returned a value loaded for another key. Passed.
- Detector output: AtomicNonAtomicUpdateDetector (PROMPT, severity HIGH) on `BaseMpscLinkedArrayQueueConsumerFields.consumerIndex`, "1 get+set sequence(s) from two threads of a round". Caffeine's write buffer is a multi-producer, **single-consumer** queue: the consumer index is written only by the thread holding the eviction lock. I read this as a hand-off between successive lock holders, the same class as reports 21 and 25. **Not verified**: I built no control, so I do not claim it is a false positive.

## What this says

- No new library defect and no new async-test-lib false-positive class this iteration. Since iteration 19 the count is one library defect in Dropwizard and one in DataSketches across seven iterations.
- Clean runs are evidence only for the invariants listed. A cache's eviction policy under a fake ticker, `refreshAfterWrite` and the async cache were not probed.

## Not verified

- One run of each probe under the agent, JDK 27 only, 1.15.0 only.
- The Caffeine signal above was read, not reproduced.
