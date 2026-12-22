# MyBatis 3.6.0: second-level cache serves a stale row indefinitely [high impact, opt-in]; Apache Santuario 4.0.4: clean

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1. MyBatis 3.6.0, H2 2.5.252 and xmlsec 4.0.4 are the release versions in Maven Central metadata (read 2026-12-02). Probes `mybatis/` and `xmlsec/`, agent `fields=true;collections=true`, `includes=com.example;<library package>`, 6 threads, license mock mode.

Both were picked for severity: on these paths a concurrency defect would mean one caller getting another's rows, wrong data served from a cache, or a forged XML signature accepted.

## MyBatis: stale second-level cache

`MyBatisCacheProbeTest` (6 x 100 = 600 bodies): readers and writers on 4 rows of a mapper with `@CacheNamespace`, each body its own session, committed. Invariant: after every session has closed, a fresh session reads the version the database holds. It failed in 1 of 3 runs (`id 0 cached 49 database 50`).

`mybatis/plain/StaleCache.java` reproduces it with MyBatis and H2 only, one thread, 5 of 5 runs:

1. Session A reads the balance (100). The result waits in A's transactional buffer.
2. Session B sets the balance to 0 and commits. The commit clears the second-level cache.
3. Session A commits. Its buffered 100 is put into the cache, after B's clear.
4. Three new sessions read 100. The database holds 0.

From the 3.6.0 sources: `TransactionalCache.commit` puts every buffered entry into the shared cache without asking whether the namespace was cleared since the value was read. Nothing removes the entry afterwards until another write or flush in that namespace; a default `@CacheNamespace` sets no flush interval. `@CacheNamespace(blocking = true)` gave the same stale result (1 run).

**Impact: high where the value matters** (a balance, a permission, a disabled flag): every caller of the application gets the old value, for as long as the namespace is not written again. **Preconditions:** the second-level cache is off by default per mapper, and the window is a read that overlaps a write. The MyBatis reference calls the cache transactional and, in the passage read, does not warn about this order. I searched mybatis-3 issues for "cache stale", "second level cache concurrent" and "TransactionalCache" and saw no issue title describing it; I did not read the bodies, so it may well be known. Not reported upstream at the time. Reported upstream on 2026-12-06 as [mybatis/mybatis-3#3960](https://github.com/mybatis/mybatis-3/issues/3960), see [the upstream reports list](../upstream-reports.md).

**What found it:** the probe's invariant. No detector reported the stale entry; the order is legal at every shared access.

Since #1945 one does. On 2026-12-22 `StaleCacheProbeTest` with `detectAll = true` and 1.17.0-SNAPSHOT gave a `NonAtomicConcurrentMapUpdateDetector` prompt, "Stale write-back", first at `PerpetualCache.putObject(PerpetualCache.java:49)`: 129 and 155 times in two runs of 100 rounds, 36 and 45 of which ended with an old balance cached. A second one named the key list of `LruCache`, which is cleared and filled with it. The default preset does not run this detector.

## MyBatis detector output

`MyBatisReadProbeTest` (600 bodies, shared factory, cold dynamic SQL) got every row right.

| Detector | Subject | Reading |
|---|---|---|
| NonAtomicConcurrentMapUpdateDetector, VERDICT, HIGH | get-then-put on a `ConcurrentHashMap` for keys `even` and `ids` | The keys are the two OGNL expressions of the probe's dynamic SQL, and `OgnlCache.parseExpression` is a get, parse, put. Both threads store an equivalent parse, so nothing is lost. The same memoizing-cache overstatement recorded for JEXL, Joda-Time, XStream and fastjson2 (see also #1693). The map was not named in the report; the attribution is from the keys and the source. |
| AtomicityValidator, PROMPT | `CacheKey.count`, `checksum`, `hashcode` | Not investigated. |
| SharedCollectionDetector, PROMPT | many `ArrayList`s and a `HashMap`, each written by one thread and read by several | Not investigated. |

## Santuario: clean

`XmlSecProbeTest` (6 x 60 = 360 bodies): `Init.init()`, signing and verification from every thread, each on its own document with a shared RSA key pair. Every signed document verified, 0 altered documents verified, nothing threw, no detector report. The `Verification failed` warnings in the output are the altered documents being refused. One run.

## Not verified

- JDK 27 only, 1.15.0 only, H2 only (read committed). Another database or isolation level was not tried; the buffer-then-put order does not depend on it, but that is read, not run.
- MyBatis-Spring, a custom `Cache` implementation and `flushInterval` were not tried.
- Not probed in Santuario: encryption, StAX streaming signatures, and signatures with key resolvers.

## Upstream

On 2026-12-07 `StaleCacheProbeTest` was run against the contributor fix [mybatis-3#3961](https://github.com/mybatis/mybatis-3/pull/3961#issuecomment-7487579532): 36 and 43 of 100 rounds stale on 3.6.0, 0 with the PR; see [the upstream reports list](../upstream-reports.md).
