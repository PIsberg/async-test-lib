# Guava 33.8.0-jre: concurrent utilities and cache churn, no defect found

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1. Guava 33.8.0-jre is the latest release in Maven Central metadata (read 2026-12-02). Probe `guava/`, agent `fields=true;collections=true`, `includes=com.example;com.google.common`, 6 threads, license mock mode. Each probe ran once.

Picked because Guava is the most widely used Java library of all, and its concurrent classes (`AtomicLongMap`, `ConcurrentHashMultiset`, `Striped`, the segmented `Cache`, `SettableFuture`, the weak `Interner`) fail by losing a count or running a callback twice. Both are hard-assertion invariants.

## Results: clean

- `GuavaConcurrentProbeTest` (6 x 200 = 1200 bodies): `AtomicLongMap.incrementAndGet`, `ConcurrentHashMultiset.add` and a plain `int` guarded only by a `Striped.lock` stripe all ended at 1200. `Cache.get(key, loader)` ran the loader once. `SettableFuture.set` returned true for one caller. A weak interner returned one instance for equal strings. Passed.
- `GuavaCacheChurnProbeTest` (1200 bodies): `maximumSize(32)` with puts, invalidations and reads from all threads ended at size 32, and `inserted == resident + removalListener count` (1200 = 32 + 1168). 1200 `Futures.transform` plus `addCallback` chains, each completed from a fresh thread, ran 1200 transforms and 1200 callbacks, none missed or doubled. Passed.
- Detector output: none on any Guava class or on the test classes.

## What this says

No library defect, no new async-test-lib false-positive class, and no detector signal to chase. Silence is evidence only for the invariants listed: `RateLimiter`, `Monitor`, `weakKeys` and `expireAfterWrite` with a fake ticker, `refreshAfterWrite` and `AbstractFuture` cancellation were not probed.

## Not verified

- One run of each probe under the agent, JDK 27 only, 1.15.0 only. I did not break any invariant deliberately to confirm the assertions can fail, but report 26 shows the same harness failing on a wrong expectation.
