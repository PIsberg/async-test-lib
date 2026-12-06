# OpenJPA 4.2.0 query cache serves stale results (high); Vibur DBCP 26.0 hands an open transaction to the next borrower (high)

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1, Windows. openjpa and openjpa-maven-plugin 4.2.0, vibur-dbcp 26.0, caffeine 3.3.1, H2 2.5.252, HikariCP 7.1.0 (control), read from Maven Central metadata 2026-12-03. Probes `openjpa/` and `vibur/`, agent `fields=true;collections=true`, `includes=com.example;<library package>`, license mock mode.

Picked for severity: a JPA cache that serves a value older than a committed one, and a pool that leaks one borrower's state to the next.

## OpenJPA: the query cache keeps or returns an old result [high]

Configuration: `openjpa.DataCache` and `openjpa.QueryCache` on, `openjpa.RemoteCommitProvider=sjvm`, entities enhanced at build time.

`OpenJpaProbeTest` (8 threads, 400 bodies): each body commits an increment to a versioned counter, then reads it through a new entity manager. `find` was never old. A JPQL query for the same column returned a value older than the body's own commit:

| Query cache | Runs | Queries older than the caller's own commit, per run |
|---|---|---|
| on | 5 | 11, 11, 9, 6, 11 |
| off | 4 | 0, 0, 0, 0 |

Increments in the database matched the commits in every run, so no write was lost.

`openjpa/plain/StaleQuery.java` (no async-test-lib, no agent) shows the worse half: the old result **stays** after all writing has stopped. One thread commits to a counter while another repeats the query; then both stop, and a new entity manager queries twice against what plain JDBC reads.

| Mode | Trials | Query still old with no writer left |
|---|---|---|
| query cache on | 6100 | **5** (for example row = 20, query = 19) |
| query cache off, data cache on | 2100 | 0 |
| both off | 2100 | 0 |
| query cache on, queries only before and after the commits | 2100 | 0 |

The first 1500 query-cache trials used a variant with one commit per trial, the rest twenty.

Cause: **a window, found later while building the regression test (#1897).** In 4.2.0 `BrokerImpl.endStoreManagerTransaction` tells the query cache which types changed (`QueryCache.onTypesChanged`) before it commits the JDBC connection (`DelegatingStoreManager.commit`), and with the default `sjvm` remote commit provider nothing evicts again after the commit (`SingleJVMRemoteCommitProvider.broadcast` skips its own provider). A query that misses the cache in that gap reads the old row and caches it. Confirmed in the bytecode; `async-findings/regressions/openjpa/` holds a commit in that gap and fails every round. That the 5 in 6100 unarranged failures above came from this window rather than another is inferred, not shown. The controls place it in the query cache, which agrees. Not reported upstream; one web search and one JIRA text search found nothing describing it ([OPENJPA-1967](https://issues.apache.org/jira/browse/OPENJPA-1967) is about the data cache).

## Vibur DBCP: an unfinished transaction reaches the next borrower [high]

`vibur/plain/HalfTransfer.java`: auto-commit off, debit 30, then the application throws before the credit, in try-with-resources. A pool of one; the next borrower commits an unrelated row. Two accounts of 100, same result in 3 of 3 runs:

| Pool | Total after close | Next borrower sees | Total after its commit |
|---|---|---|---|
| Vibur, defaults | 200 | 170, auto-commit off | **170** |
| Vibur, `resetDefaultsAfterUse`, auto-commit true | **170** | 170 | 170 |
| Vibur, `resetDefaultsAfterUse`, auto-commit false | 200 | 170 | **170** |
| HikariCP (control) | 200 | 200, auto-commit on | 200 |
| Vibur, the failure is an `SQLException` | 200 | 200 | 200 |

Cause, read in the sources: closing a connection never rolls back. By default nothing is reset; with `resetDefaultsAfterUse`, `setAutoCommit(true)` commits what is open. An `SQLException` did not leak in this run. The application is at fault for not rolling back, and JDBC leaves close with an open transaction to the implementation, so this is pool behaviour. It is high because an exception between two updates ends in a permanent half transfer made by an unrelated request. Compare [57](57-agroal-atomikos.md). Not reported upstream at the time; searches of vibur/vibur-dbcp issues for it returned nothing. Reported upstream on 2026-12-06 as [vibur/vibur-dbcp#16](https://github.com/vibur/vibur-dbcp/issues/16), see [the upstream reports list](../upstream-reports.md).

`ViburProbeTest` (8 threads, 3 connections, 800 bodies, 3 runs) saw the same: about 790 borrows per run found auto-commit off and another borrower's uncommitted rows. The rest held: no session lent twice, including with one handle closed from two threads, and 10640 queries on connections shared by two threads, through the statement cache, all returned their own value.

## async-test-lib

No new defect. Neither finding came from a detector; the probes' own assertions caught both. On OpenJPA `AtomicityValidator`, `SharedCollectionDetector` and `NonAtomicConcurrentMapUpdateDetector` reported at PROMPT. On Vibur none reported.

## Not verified

- JDK 27 on Windows, H2 only.
- OpenJPA: other cache evict policies, a clustered remote commit provider and a build of main were not run.
- Vibur: JTA and external data sources were not run.
