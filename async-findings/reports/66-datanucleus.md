# DataNucleus 6.0.11 loses committed updates, versioned ones too, when the second level cache is evicted during writes (high)

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1, Windows. datanucleus-core and datanucleus-rdbms 6.0.11, datanucleus-api-jakarta 6.0.1, org.datanucleus:jakarta.persistence 3.1.1, datanucleus-maven-plugin 6.0.1 (enhancer, API `Jakarta`), H2 2.5.252, embedded-postgres 2.2.3 with PostgreSQL 19.0.0 binaries, PostgreSQL JDBC 42.7.15, read from Maven Central metadata 2026-12-03. Probe `datanucleus/`, agent `fields=true;collections=true`, `includes=com.example;org.datanucleus`, license mock mode.

Picked for severity: DataNucleus is a JPA and JDO provider with a second level cache switched on by default.

## DataNucleus: eviction concurrent with writes leaves wrong data in the cache [high]

`datanucleus/src/main/java/com/example/StaleCache.java` (no async-test-lib). 200 accounts per run, one at a time: writer threads make 20 attempts each to add one to the balance in a new entity manager, reader threads only `find`, and in the "evicting" setups one more thread calls `factory.getCache().evict(type, id)` while they run. The program first shows that `find` is served from the cache (a row changed over JDBC is not seen).

### Eight writers, `@Version`: successful commits disappear

Every commit adds one to both the balance and the version, so an account must always read as version = balance + 1.

| Setup | Committed increments missing from the rows, per run | Reads with version ≠ balance + 1 |
|---|---|---|
| evicting, H2 (5 runs) | 35, 41, 36, 30, 24 | 1968 to 2742 (3 runs counted) |
| evicting, PostgreSQL (3 runs) | 6, 10, 12 | 353 to 997 |
| cache off, H2 (3 runs) and PostgreSQL (2) | 0 | 0 (1 run counted) |
| cache on, nothing evicted, H2 and PostgreSQL (4 runs) | 0 | not counted in 3, 0 in 1 |

A writer is handed a new version with an older balance, so the optimistic check passes and the commit overwrites another thread's increment.

### One writer, four readers: the account stays old

| Setup, PostgreSQL | Result per run, of 200 accounts and 4000 attempts |
|---|---|
| evicting, no `@Version` (3 runs) | 63 to 77 increments lost although every commit succeeded; 41 to 47 accounts still stale at the end |
| evicting, `@Version` (3 runs) | 35 to 46 accounts still stale at the end, and all of 20 further attempts on each refused with `OptimisticLockException` |
| cache off, or on with nothing evicted | 4000 of 4000, nothing stale |

In the first stale account of a run `find` was still old 5 seconds later. On H2 the same setups lost 3 to 7 increments (no `@Version`, 3 runs) or refused 3 commits (`@Version`, 1 run), with at most one account left stale.

### The `@AsyncTest` probe catches it

`Level2CacheProbeTest` (8 threads, 100 rounds, 4 versioned accounts, H2; increment with retry, evict, find), 5 runs: 5 to 10 committed increments missing in every run and 1899 to 6863 reads with version ≠ balance + 1.

### Cause and setting

Read in the 6.0.11 sources, exact interleaving not established: `StateManagerImpl.updateLevel2CacheForFields`, run when fields are loaded, copies the cached entry, overwrites some of its fields with the values this object read, and puts the copy back with no lock; if there is no entry it caches the object as read. The method is identical on main (2026-12-03). With `datanucleus.cache.level2.updateMode=commit-only` the eight-writer losses and mixed reads were gone (PostgreSQL 2 runs, H2 1: 0 and 0), but the one-writer case still left 30 to 53 accounts stale (PostgreSQL, 4 runs), so it is only a partial workaround. Turning the second level cache off removed both.

Not reported upstream at the time. Two GitHub issue searches over the datanucleus organisation found nothing. Reported upstream on 2026-12-06 as [datanucleus/datanucleus-core#547](https://github.com/datanucleus/datanucleus-core/issues/547), see [the upstream reports list](../upstream-reports.md).

### What triggers eviction

Every failure above needed explicit `evict` calls. The cache holds soft references by default, so memory pressure might do the same, but this was **not shown**: with `-XX:SoftRefLRUPolicyMSPerMB=0` and repeated `System.gc()` nothing went stale, and a row changed behind the cache was still served after a collection, so that run did not evict anything.

## async-test-lib

No new defect. The finding was caught by the probe's own assertions. Reports from the last probe run:

- `SharedDecimalFormatDetector` (VERDICT): `MessageFormat` instances used by several threads. Matches the sources: `org.datanucleus.util.Localiser` caches `MessageFormat` objects in a map and formats with them unsynchronized, which the class's javadoc does not allow. No garbled message was produced or looked for.
- `NonAtomicConcurrentMapUpdateDetector` (PROMPT and VERDICT): several check-then-act sequences on DataNucleus maps; not examined.
- `AtomicityValidator` and `SharedCollectionDetector` (PROMPT): not examined. None of the reports names `updateLevel2CacheForFields`.

## Not verified

- JDO, other cache plugins and clustered caches.
- Eviction caused by memory pressure (see above), and `evictAll`.
- Relationships and collections in the cache.
