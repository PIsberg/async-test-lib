# Apache Jira texts

Ready-to-file texts for the 20 findings in Apache projects whose issues live only in Jira. Each file starts with the project, issue type, affected version and summary, then the description in Jira wiki markup. Every one leads with an `@AsyncTest` that fails on the release and passes with the candidate fix in `probes/<name>/patch/` (Cayenne: passes on 5.0-RC1, which has the fix), two runs each, without the async-test-lib agent.

| File | Project | Post as | Summary | Release vs fix |
|---|---|---|---|---|
| [artemis.txt](artemis.txt) | ARTEMIS | new issue | Concurrent non-transactional sends with the same duplicate ID are all accepted: contains() and addToCache() are not atomic | 57, 59 delivered for 50 ids vs 50 |
| [calcite.txt](calcite.txt) | CALCITE | new issue | Statements created concurrently on one embedded connection get the same id: AssertionError in addStatement, NoSuchStatementException | 37, 33 of 2,400 fail vs 0, 0 |
| [camel.txt](camel.txt) | CAMEL | new issue | FilterProcessor.filtered and ChoiceProcessor.notFiltered are plain long counters incremented by every routing thread, so the statistics lose counts | counts short by 345 to 490 of 160,000 vs exact |
| [cayenne.txt](cayenne.txt) | CAY | new issue | 4.2: the shared snapshot cache keeps an old row after a read overlaps a commit (fixed in 5.0 by CAY-3047), please consider a 4.2 fix | 4 accounts stale on 4.2.3 vs 0 on 5.0-RC1 |
| [configuration.txt](configuration.txt) | CONFIGURATION | new issue | getList throws ConcurrentModificationException under a ReadWriteSynchronizer while another thread adds a value | 53, 41 vs 0, 0 |
| [cxf.txt](cxf.txt) | CXF | new issue | HttpClientHTTPConduit.HttpClientBodyPublisher.contentLength() reads stream twice without the lock close() and subscribe() hold: NullPointerException | 27, 31 of 300,000 NPE vs 0, 0 |
| [geode.txt](geode.txt) | GEODE | new issue | Region.remove(key, value) returns true to every caller that races on an entry another thread is removing | 2,394, 2,105 extra successes vs 0 |
| [ignite3.txt](ignite3.txt) | IGNITE-24233 | comment | Reproducer and candidate fix | 32 acknowledged, 0 stored vs 32 refused |
| [jcs.txt](jcs.txt) | JCS | new issue | CacheAccess.putSafe lets two concurrent callers both succeed for the same key | 54, 82 of 300 vs 0, 0 |
| [mina.txt](mina.txt) | DIRMINA | new issue | TextLineEncoder shares one CharsetEncoder per session between writer threads; concurrent IoSession.write silently loses lines | 3, 4 of 300,000 lines vs 0, 0 |
| [openjpa.txt](openjpa.txt) | OPENJPA | new issue | Query cache keeps a result older than a committed transaction: endStoreManagerTransaction evicts before the JDBC commit and never after | stale in round 1, both runs vs 5 of 5 rounds right |
| [qpid.txt](qpid.txt) | QPID | new issue | Broker-J: a message rejected inside a local transaction (sent unsettled) does not fail the discharge, so commit() succeeds without it | 350 credits lost vs commit throws |
| [solr.txt](solr.txt) | SOLR | new issue | commit(waitSearcher=true) swallows the interrupt: an interrupted commit returns normally, with the flag cleared, before its searcher is registered | 10 of 10 interrupts lost vs 0, core healthy |
| [thriftAsync.txt](thriftAsync.txt) | THRIFT | new issue | Java TAsyncClientManager.stop() drops pending and in-flight calls without calling onComplete or onError | 100 of 100 callbacks lost vs 0 |
| [thriftPool.txt](thriftPool.txt) | THRIFT | new issue | Java TThreadPoolServer: preServe() resets stopped_, so a stop() before serve() is forgotten and serve() spins in accept() forever | serve() never returns vs returns |
| [thriftSelector.txt](thriftSelector.txt) | THRIFT | new issue | Java TThreadedSelectorServer: interrupting the thread in serve() returns but leaves the accept and selector threads running | 20 of 20 servers leak threads vs 0 |
| [tinkerEdge.txt](tinkerEdge.txt) | TINKERPOP | new issue | TinkerTransactionGraph: addEdge to a vertex another transaction removed commits an edge without that vertex | 136, 155 dangling edges vs 0, 0 |
| [tinkerIndex.txt](tinkerIndex.txt) | TINKERPOP | new issue | TinkerTransactionGraph: concurrent commits of different vertices drop a vertex from the index, or throw NullPointerException after committing half the transaction | 4, 6 wrong rounds vs 0, 0 |
| [tinkerSave.txt](tinkerSave.txt) | TINKERPOP | new issue | TinkerGraph saveGraph deletes the saved file before writing the new one, so a failed close() loses the whole graph | 0 of 100 vertices survive vs 100 |
| [velocity.txt](velocity.txt) | VELOCITY | new issue | DuckType$Types.cache is a plain HashMap written by every rendering thread without a lock | 191, 187 of 200 rounds vs 0, 0 |

Not filed yet: posting needs an ASF Jira account (https://selfserve.apache.org/jira-account.html).
