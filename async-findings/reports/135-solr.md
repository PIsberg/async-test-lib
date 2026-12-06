# Solr 10.1.0 embedded: no lost update or duplicate; interrupted commit(waitSearcher=true) returns normally with the new searcher not registered

Build: `org.apache.solr:solr-core` and `solr-solrj` 10.1.0 (latest on Maven Central, lastUpdated 2026-10-27), embedded `EmbeddedSolrServer` on one core with a hand-written minimal config set (classic schema, `_version_`, update log, real-time get), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores. Probe: [probes/solr](../probes/solr). Agent: `includes=com.example;org.apache.solr`, alone and with `fields=true;collections=true`.

Picked for severity: a search index shared by every request thread; a lost atomic update, a doubled create or a vanished acknowledged add corrupts data silently.

## Result

Data path: no defect. Interrupt path: one defect, low to medium severity.

| Probe | Setup | Result |
|---|---|---|
| `Stress.atomicInc` | 8 threads x 100 `{inc:1}` on one doc | 800 of 800 |
| `Stress.optimistic` | 8 x 100 read, add with `_version_`, retry on 409 | 800 successes, final value 800 |
| `Stress.createOnce` | 8 threads create 100 ids with `_version_=-1` | exactly 100 wins |
| `Stress.addDeleteCommit` | 8 x 100 add, delete every third, hard commit every 7th | 528 of 528 live |
| `Stress2.reloadWhileAdding` | 8 x 200 adds while another thread reloads the core in a loop | 1,600 acked, 1,600 present, 0 errors |
| `Stress2.incWithReload` | 8 x 100 atomic inc during reloads | 800 of 800 |
| `Stress2.rtgMonotonic` | 4 readers of one doc written 5,000 times, soft and hard commits looping | 0 backwards, 0 missing |
| `Stress2.dbqRace` | 8 x 50 add then delete-by-query then commit | 0 survivors |
| `Stress2.closeDuringWrites` | close with 8 writers running | close 229 ms, 0 hung writers |
| `Stress3` | 8 writers set different fields of 300 docs | 0 docs with a lost field |

### Defect: interrupt swallowed while a commit waits for its searcher

`DirectUpdateHandler2.commit` line 945 (10.1.0):

```java
try { waitSearcher[0].get(); }
catch (InterruptedException | ExecutionException e) { log.error("Exception waiting for searcher", e); }
```

An interrupt during `commit(waitSearcher=true)` is logged and dropped: the call returns normally, the flag is cleared, and the new searcher is not registered yet. `SolrCore.getSearcher` lines 2532 and 2563 (`searcherLock.wait()`) and `DefaultSolrCoreState.lock` line 172 (`tryLock`, logged as "Dangerous interrupt") also catch and neither rethrow nor restore.

Reproduction (`InterruptCommit`, a `newSearcher` listener sleeping 1,500 ms, main thread interrupts the committing thread 400 ms in, 10 rounds, each adds one doc then commits):

| Rounds | Commit returned | Flag after | Doc searchable on return |
|---|---|---|---|
| odd (5): interrupt lands in `DirectUpdateHandler2.commit:945` | after about 410 ms, normally | cleared 5 of 5 | no, 5 of 5 (query saw 0 of 1, 2 of 3, ...) |
| even (5): interrupt lands in `SolrCore.getSearcher` wait | after 2.7 to 2.9 s, the whole commit | cleared 5 of 5 | yes |

Patched control (a copy of `DirectUpdateHandler2` with `Thread.currentThread().interrupt()` in the catch, put ahead of the jar on the classpath): odd rounds keep the flag 5 of 5; even rounds still lose it, 5 of 5, since they pass through the unpatched `SolrCore.getSearcher` catch. So the loss has at least two sites, and the patch fixes the one it touches. The stale read itself remains after the patch (the commit still returns before the searcher is up); the flag is what lets the caller see it.

Severity: a caller that cancels a worker (shutdown, request timeout) gets a commit it believes complete, followed by a search that misses its own writes, and the cancel never reaches the caller's loop. Not data loss.

## Upstream search

`gh search issues --repo apache/solr` returned nothing for any query, including "commit", so it is not evidence. Public JIRA: SOLR-7022 "ERROR UpdateHandler java.lang.InterruptedException" (open) is about the logged error from the same catch, not about the lost flag or the early return. Not known upstream as this defect. Nothing filed upstream.

## async-test-lib

`SolrTest`: 8 workers, 100 rounds, each does an atomic inc, a version-conditional read-modify-write with retry, an add, a delete for every third, a hard commit for every tenth; `detectAll = true`.

| Agent | Result check | Test time | Reported |
|---|---|---|---|
| off | ctr 800/800, opt 800/800, live 533 = expected | 55.8 s | nothing |
| default | same | 55.6 s | `AtomicityValidator` PROMPT only: 13 compound, 13 TOCTOU, 9 unordered-write lines, all on per-request objects (`SolrQueryResponse.exception`, `SolrDocumentList.numFound`, `SolrInputField.value`, `SolrRequestInfo.requestInfo`, ...) |
| `fields=true;collections=true` | same | 91.9 s wall for the Maven run | `InterruptMonitor` and `InterruptSwallowingDetector`, both FACT, naming `DefaultSolrCoreState.lock:172`, `DirectUpdateHandler2.commit:945`, `SolrCore.getSearcher:2532` and `:2563`: all four catches above; plus `AtomicityValidator`, `SharedCollectionDetector` (PROMPT) |

The library found the interrupt swallow under `fields=true;collections=true`; the default agent did not report it (documented preset, no issue). No gap issue for this defect. The default-agent atomicity lines are objects created per request, the shape of #1871; a comment is drafted. The first two runs both take 55 s because the embedded server start dominates; no agent slowdown was seen at default.

## Running it

```bash
cd async-findings/probes/solr
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -Dthreads=8 -Dper=100 -cp "$CP" com.example.Stress
java -Dthreads=8 -Dper=200 -cp "$CP" com.example.Stress2
java -Drounds=10 -cp "$CP" com.example.InterruptCommit
java -cp "$CP" com.example.Stress3
mvn -B test -Dtest=SolrTest                     # add -Dprobe.agent= to run without the agent
```

## Not verified

- SolrCloud, HTTP and Jetty paths, replication, the update log replay after a crash, multiple cores, nested documents, a different directory factory, Linux, async-test-lib main.
- Which of lines 2532 and 2563 the even rounds hit (inferred from the 2.7 s duration and the unpatched flag loss, not traced).
- Whether `DefaultSolrCoreState.lock:172` loses an interrupt in practice (read, and reported by the library, not provoked).
- The `MDCLoggingContext.node/core/coreName` lines reported at default were not checked for being thread-local.
