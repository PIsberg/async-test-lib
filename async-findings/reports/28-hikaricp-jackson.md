# HikariCP 7.1.0 and Jackson databind 2.23.0: no defect found, one accurate-but-intended detector report

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1. HikariCP 7.1.0 and jackson-databind 2.23.0 are the latest releases in Maven Central metadata (read 2026-12-02); H2 2.5.252 as in report 25. Probes `hikaricp/` and `jackson/`, agent `fields=true;collections=true`, `includes=com.example;<library package>`, 6 threads, license mock mode. Each probe ran once.

Picked for hard invariants: a connection pool (a double lease or a leak is a correctness failure) and a shared `ObjectMapper` whose serializer and deserializer caches fill lazily on first use from many threads at once.

## HikariCP 7.1.0 (pool of 4 over H2): clean

`HikariPoolProbeTest`, 6 x 200 = 1200 bodies: borrow, `SELECT n + 1`, return, with `softEvictConnections()` every 25th body. No physical connection leased to two threads at once, at most 4 leased (max seen 4), no borrow or query threw, every answer right, `getActiveConnections()` back to 0 and total connections 1 at the end. Passed.

Detector output: AtomicityValidator (PROMPT) on `PoolEntry.connection`, "mixed read/write compound access across 3 threads". `PoolEntry` is the object `ConcurrentBag` hands from thread to thread, the same hand-off class as `DruidConnectionHolder.useCount` in report 25. Not verified: I built no control.

## Jackson databind 2.23.0 (one shared `ObjectMapper`): clean

`JacksonSharedMapperProbeTest`, 6 x 100 = 600 bodies, each round-tripping a record with a list and a map, a polymorphic `@JsonTypeInfo` interface with two record subtypes, a plain bean, and a `readTree`. Nothing threw and every round trip was equal. Passed.

Detector output, three PROMPT-tier reports, none a defect I could confirm:

- **NonAtomicConcurrentMapUpdateDetector (severity HIGH): "size-then-put" on `InternCache`.** The report is accurate. In jackson-core 2.23.0 `InternCache.intern` checks `size() >= 280`, clears under a `tryLock`, then calls `put` outside the lock. The source says why that is fine: "As of 2.18, the limit is not strictly enforced ... We do not expect to go too much over the limit, and if we do, it's not a huge problem." The put is idempotent (key equals value). So this is a true pattern with a documented intent, not a false positive of the matcher and not a library defect. It is the tenth library where this detector gives a VERDICT on a deliberate soft bound; the detector cannot read the intent, and its hint to "hold one lock across both" is the thing the Jackson authors chose not to do.
- **AtomicityValidator on `SerializedString._quotedChars`**: a lazily filled `char[]` cache, written without a lock or volatile. Read as the usual racy-single-check idiom; not verified, and I did not examine whether the array contents are safely published.
- **SharedCollectionDetector, three `HashMap` reports** ("written by 1 thread, read by 3 (or 6) threads"): not traced to a Jackson class.

## What this says

- No library defect, and no new async-test-lib false-positive class. The one accurate-but-intended report is recorded because it will recur on any code that bounds a cache loosely.
- Silence and signals are evidence only for what was run: `@JsonDeserialize` custom modules, `ObjectMapper` reconfiguration while in use (documented as unsafe), Hikari leak detection and `HikariConfigMXBean` live resizing were not probed.

## Not verified

- One run of each probe under the agent, JDK 27 only, 1.15.0 only.
- The `PoolEntry.connection`, `SerializedString._quotedChars` and `HashMap` reports were read, not reproduced.
- Jackson source read: jackson-core 2.23.0 `InternCache.java`, fetched as the sources jar into the git-ignored `src-cache/`.
