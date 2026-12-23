# async-findings

The famous-OSS probe hunt of 2026-11-28: `@AsyncTest` run against 104 probe builds over widely used
Java libraries, to find concurrency defects in them and false positives in async-test-lib's own
detectors. The issues it filed (#1576 onwards) cite these reports.

- [reports/00-index.md](reports/00-index.md): the results table, one row per library, and the
  numbered reports behind each signal.
- [upstream-reports.md](upstream-reports.md): the findings reported to the projects they were found in,
  with a link to each upstream issue and its state.
- `probes/<name>/`: one standalone Maven build per probe, with its own `pom.xml` and
  `src/test/java/com/example/` sources. A `-noagent` probe runs the same test without the agent
  attached to the library under test, and a `-fix` probe the same test against a candidate fix.

Every confirmed defect in these reports that is public has a GitHub issue with label
`async-finding` (the reports never name findings held for private disclosure). The light
in-process ones are pinned by a `*LibraryDefectTest` in `corpus-eval`, which CI runs on every PR;
see [the table](../docs/analysis/corpus-eval.md#async-findings-pinned-one-test-each).

The heavier ones, which pin a JDK or bring a dependency set corpus-eval cannot take, get an isolated
build under `regressions/<library>/` instead, run by `.github/workflows/findings-regressions.yml`
nightly, on demand, and, for the builds it touches, on a pull request
(`.github/scripts/findings_legs.py`; a leg's JDK is the `maven.compiler.release` its pom declares). Each build inherits `versions/pom.xml`,
where its library is pinned on purpose to the version the report found the defect on; no directory
Dependabot watches uses those properties, so nothing bumps them. Helpers shared with other builds
(H2, HikariCP, SLF4J, JUnit) use the reactor's own properties and move with them. A fixed upstream release turns its
test red, which is the signal to check the report and move the pin.

Every pinned test, here or in corpus-eval, says how it catches its defect in a `// caught-by #N: KIND`
line after its `package` line (`DETECTOR <name>`, `SPEC <name>`, `INVARIANT`, `EXCEPTION` or `MISS`).
`AsyncFindingsAttributionTest` fails a test without one and keeps
[the attribution scorecard](../docs/analysis/async-findings-attribution.md) in step with the lines.

`usefulness-compare.sh [RUNS]` runs every corpus-eval defect test and its twin under five runners (one
thread, a plain threaded test written without the library, `@AsyncTest` defaults with and without the
agent, and the test's own settings), RUNS times each in a fresh JVM, and regenerates
[the usefulness comparison](../docs/analysis/async-findings-usefulness.md) (#1936). It takes about 4
minutes per run on 16 cores; install the branch's library first, since corpus-eval resolves it from the
Maven repository. It ends with `replay-compare.sh [REPLAYS]`, which runs each defect once more under
`controlledSchedule = true` and, when a round failed, REPLAYS more times with every round on the seed the
runner printed and REPLAYS times on other seeds, then renders the page with its replay section (#1943). Run
it alone to remeasure the replays from the rows the last comparison left in `corpus-eval/target/usefulness`.
`RUN_SEED=1 FINDINGS="1896 1876" async-findings/replay-compare.sh [REPLAYS]` replays whole runs from the run
seed they printed instead, and prints how many failed in the same round again (#2216); it needs no such rows.

The regression builds are measured on CI, since several start a database, a broker or a node and need
hours for every run: dispatch `findings-regressions.yml` with `usefulness-runs` (for example
`gh workflow run findings-regressions.yml --ref <branch> -f usefulness-runs=3`), and each leg runs
`usefulness-regressions.sh BUILD RUNS` under four runners (no defaults-with-agent run: the builds do not
carry the agent) and uploads its rows as `usefulness-<build>`; `usefulness-builds` (comma-separated) runs only
the named legs, for the ones a run lost. To merge such a rerun, delete the lost
leg's `usefulness-<build>` directory from the first download before adding the rerun's: the page
refuses two directories for one build rather than sum a lost leg's runs with its rerun. Rows a full
disk cut short, tests whose class failed before they ran (`ERROR`) and skipped tests are listed
under the tables and not counted. Download them into one directory
(`gh run download <run> -p 'usefulness-*' -D <dir>`), then pass it as `REGRESSION_ROWS=<dir>` to
`usefulness-compare.sh`, or render without rerunning corpus-eval with
`UsefulnessComparison report <corpus rows> <page> <corpus sources> <dir> async-findings/regressions`.
The script can run one build locally too, which is how a test a leg's OS skips gets measured: rdf4j's
#1922 runs on Windows only, so its rows come from
`MAVEN_ARGS='-Dtest=LmdbCommitHangTest#commitAfterRemovalsOnTwoThreadsNeverReturns' usefulness-regressions.sh rdf4j 3 <out>`
on Windows (the class's twin hangs in defaults mode there), copied into the download as
`<dir>/rdf4j@windows` (#2119). A `<build>@<label>` directory counts only for a finding or twin the build's
own directory skipped or wrote no row for, never one its leg ran or could not start, and the first such
directory in name order wins; the page names each one's host and lists the rows it did not count. Each build runs its bodies through `Usefulness.run` and
meets its peers through `Usefulness.meet()` (`usefulness-support/`, compiled into every build as a test
source by `build-helper-maven-plugin`), the same `-Dasyncfindings.mode` switch as corpus-eval's
`LibraryDefectRuns`; with the mode unset they are `AsyncTestRunner.run` and
`AsyncTestContext.rendezvous()`. `UsefulnessRecorder`, a JUnit extension that loads only with
`-Djunit.jupiter.extensions.autodetection.enabled=true` and writes only with `-Dasyncfindings.out`,
records each test's outcome and bodies in corpus-eval's row format: a test disabled or aborted where it
runs is a skip, not a miss, and a class whose `@BeforeAll` failed gets a failed row for each test it never
ran. A mode that crashed or recorded nothing is reported and the script goes on, so the page shows that
cell as `not run`. A new regression build adds the same
plugin block (a test source and a test resource root) to its `pom.xml`, and one that attaches the agent
names its own package in `includes=` (as `lmdbjava` does): the default include, the test class's first
three package segments (`com.example.regressions`), would also weave `Usefulness`. Each method that pins
a defect carries `@Tag("async-finding-N")` on the line after its `@Test`, so a runner can tell it from
its twin (one that pins a `MISS`, a defect nothing reports, carries `@Tag("recorded-miss")` instead, and
the comparison leaves it out); a build may tag several variants of one defect, and `AsyncFindingsUsefulnessTableTest` fails a
caught-by line with no tagged method, a tag with no caught-by line or off a `@Test`, or a test class with
no untagged twin.

| build | JDK | issues | what each test asserts |
|---|---|---|---|
| `regressions/tupl/` | 25 (Tupl needs 22+) | #1933, #1934 | a rolled back delete over a 57-byte value leaves a 35,315-byte record holding 121 bytes (twin: 58 bytes); a checkpoint during rollbacks leaves a database `open` never returns from (twin: no rollbacks) |
| `regressions/tinkerpop/` | 21 | #1930, #1931, #1932 | an edge to a vertex another transaction removed commits without it (twin: an unrelated vertex removed); closing that graph empties its saved GraphSON file (twin: nothing removed); concurrent commits of different vertices break the index (twin: commits under one lock) |
| `regressions/spring-statemachine/` | 21 | #1907 | of `PAY` and `CANCEL` sent at once to one machine, both callers are told `ACCEPTED` while one transition runs (twin: each send and its completion under the machine's lock) |
| `regressions/orientdb/` | 21 | #1915 | an update of a record another transaction deleted commits and is discarded while the rest of its transaction stays; an edge to a vertex deleted by another transaction commits (twins: the first transaction updates instead, and the conflicting commit is refused) |
| `regressions/axon/` | 21 | #1893 | `InMemoryEventStorageEngine` keeps calling back a stream after `close()` (twin: streams still open are all called back) |
| `regressions/moquette/` | 21 | #1911 | on 0.17, a publish after the subscriber reconnects reuses the packet id of an unacknowledged message and replaces it (twin: the publisher waits for the redelivery) |
| `regressions/milo/` | 21 | #1948 | on Eclipse Milo 1.1.8, the first event after a 300 ms cut of the client's connection arrives about 10 s late (the report measured 20 s), because the server answers it on a Publish request queued by the dropped connection; caught by `AsyncAssert.assertDeliveryRecovers` (twin: a new session after the cut) |
| `regressions/rsocket/` | 21 | #1953 | on RSocket-Java 1.1.5, a request sent after the client lost its connection and the server did not gets no answer within 20 s, because the resume waits for the server's dead connection; caught by `AsyncAssert.assertDeliveryRecovers` over `LoopbackLink.cutClientSide()` (twin: a cut both sides see) |
| `regressions/hivemq-client/` | 21 | #1951 | on the HiveMQ MQTT client 1.4.2, one cut while the application holds a full Receive Maximum of messages makes the client disconnect itself on every redelivery, about once a second; caught by `AsyncAssert.assertSettles` over `LoopbackLink.connections()` (twin: messages acknowledged as they come) |
| `regressions/janusgraph/` | 21 | #1926, #1927 | one interrupted reader leaves the BerkeleyJE environment refusing every later transaction; a multi-threaded transaction with automatic schema throws `SchemaViolationException`, and its commit holds more vertices than calls returned (twins: no interrupt; the schema created first) |
| `regressions/rdf4j/` | 25 | #1921..#1924 | two `SERIALIZABLE` transactions on `MemoryStore` both claim one name; a `NativeStore` `SNAPSHOT` read sees the old and the new value at once; an `LmdbStore` with the default configuration refuses to reopen (`triple-indexes missing in store.properties`); on Windows, a commit after removals on a second thread never returns (twins: claims under a lock; `SERIALIZABLE` reads; explicit triple indexes; both removals on one thread, every OS) |
| `regressions/rdf4j-milestone/` | 25 | #1925 | on 6.2.0-M4, `SERIALIZABLE` read-then-write increments are lost on `NativeStore` and `LmdbStore` (twin: increments under a lock) |
| `regressions/artemis/` | 21 | #1894 | eight transacted sessions committing one duplicate id all return and the queue delivers it more than once; concurrent auto-commit sends of one id deliver it more than once (twins, sends under one lock: transacted, 1 commit returns and 7 throw `ActiveMQDuplicateIdException`; auto-commit, all 8 sends return and 1 message is delivered) |
| `regressions/qpid-broker/` | 21 | #1929 | transacted sends to a full queue with `REJECT` commit while the broker drops the rejected half (twin: `jms.forceSyncSend=true`, the send throws and the application rolls back) |
| `regressions/openjpa/` | 21 | #1897 | a JPQL query in the window between the query cache's invalidation and the JDBC commit caches the old row for good (twin: query cache off) |
| `regressions/ebean/` | 21 | #1903 | a `@Cache` bean loaded during a concurrent commit is cached stale, so `find` returns the old balance and saving it throws `OptimisticLockException` (twin: no `@Cache`) |
| `regressions/spring-integration-jdbc/` | 21 | #1900, #1901 | a `JdbcLockRegistry` lock kept across `expireUnusedOlderThan` is held by two threads and taken by another node; an interrupted `tryLock(timeout)` throws `CannotAcquireLockException` with the flag cleared (twins: lock fetched right before locking; `lockInterruptibly`) |
| `regressions/spring-modulith/` | 21 | #1902 | two instances resubmitting failed event publications handle some twice (twin: one resubmission at a time) |
| `regressions/spring-batch/` | 21 | #1899 | two concurrent restarts of a failed job on PostgreSQL are both accepted, and usually both run it to completion (twin: restarts under a lock, the second refused) |
| `regressions/datanucleus/` | 21 | #1906 | with the level 2 cache and evictions, committed `@Version` increments go missing on PostgreSQL (twin: level 2 cache off) |
| `regressions/jberet/` | 21 | #1904 | two concurrent restarts of one failed execution are both accepted and the job completes twice (twin: under a lock, one refused with `JobExecutionNotMostRecentException`) |
| `regressions/cayenne/` | 21 | #1905 | a lookup by primary key racing optimistic increments caches a stale snapshot, so the lookup disagrees with the row and later increments all fail (twin: shared cache off) |
| `regressions/paimon/` | 21 | #1919 | batch jobs whose `commit()` threw "File deletion conflicts detected" and are rerun leave the table holding the rows of the commit that threw (twin: a `write-only` table, as Paimon documents for several writers) |
| `regressions/ignite3/` | 21 | #1917 | `commit()` of a transaction past its timeout returns normally and its write is not stored (twin: a timeout longer than the work) |
| `regressions/sofa-jraft/` | 21 | #1916 | on RocksDB storage, several of 8 concurrent `compareAndPut`, `putIfAbsent` or `getAndPut` callers win one key (twins: the same on memory storage, one winner) |
| `regressions/hudi/` | 21, Linux only | #1920 | a post-commit clean racing a pending one makes `commit()` throw after its rows committed, so the rerun inserts them twice (twin: `hoodie.write.can.ignore.post.commit.failures=true`) |
| `regressions/delta-kernel/` | 21, Linux only | #1909 | appends racing for one log version are reported committed but missing from the table, or leave the log unreadable (twin: commits under one lock) |
| `regressions/rocketmq/` | 21, Linux only | #1918 | compaction of a topic under writes loses the newest acknowledged value of keys; the swap window is widened to 20 ms, as in the report's own experiment (twin: the swap under the compaction log's put lock) |
| `regressions/thrift/` | 21 | #2037, #2038, #2039 | `TThreadPoolServer.stop()` before serving leaves `serve()` running; `TAsyncClientManager.stop()` never calls back an accepted call; an interrupted `TThreadedSelectorServer.serve()` returns with its IO threads still running (twins: stop once serving; stop after the callback; serve then stop) |
| `regressions/shardingsphere/` | 21 | #2005, #2006, #2007 | concurrent DDL through one data source corrupts its metadata; inserts during DDL get duplicate Snowflake keys; an interrupted multi-shard `SELECT` returns part of its rows without an error (twins: DDL under one lock; the same inserts without DDL, since a rebuild reissues keys even with no statement overlapping it; the flag cleared around the query) |
| `regressions/helidon/` | 27 (Helidon 27 is Java 27 bytecode) | #2002, #2003, #2004 | concurrent `Config.onChange` registrations are lost; a context supplier that registers into its own context hangs, and blocks another thread's `register`; `whenComplete()` of a request that failed before a response never completes (twins: registrations under a lock; values built outside the lock; the span ended around `proceed`) |
| `regressions/micronaut/` | 25 (the 5.3 annotation processor needs it) | #2000, #2001 | a concurrent `registerSingleton` corrupts the per-type bean index; racing first calls to a `@Refreshable` bean build one target each (twins: registrations under a lock; first calls one at a time) |
| `regressions/quarkus-arc/` | 21 | #2011 | an `@ApplicationScoped` or `@Singleton` bean still in `@PostConstruct` when `Arc.shutdown()` runs never gets `@PreDestroy` (twin: shutdown after the lookup returns) |
| `regressions/smallrye-fault-tolerance/` | 21 | #2018, #2019 | a call finishing at its timeout gets a late interrupt; circuit breaker observers are told transitions in an order the breaker cannot take (twins: a timeout far past the call; a delay longer than the calls) |
| `regressions/openfeign/` | 21 | #2025, #2026 | `cancel()` during an async retry sleep still sends the next request; racing first callers through one `Http2Client` build one `HttpClient` each (twins: a retryer that stops once cancelled; one warm-up call first) |
| `regressions/r2dbc-pool/` | 21 | #2016, #2017 | cancelling `close()` during its rollback strands the pool slot; a synchronous throw while the validation query is built strands it too (twins: `close()` awaited; the failure reported through the publisher; the rollback is delayed 200 ms and cancelled at 20 ms, wider than the report's 50 and 10) |
| `regressions/dubbo/` | 21 | #2012 | `ActiveLimitFilter` swallows an interrupt while waiting for a slot and runs the call anyway; `injectInterrupts` interrupts and judges (twin: an application semaphore) |
| `regressions/angus-mail/` | 21 | #2027 | `IdleManager.stop()` before the executor starts the select task is lost and the select thread runs on (twin: stop once the thread is selecting) |
| `regressions/jersey/` | 21 | #2029 | `SseBroadcaster` under concurrent broadcasts closes a healthy client's sink and drops its events (twin: sends to the sink awaited under a lock) |
| `regressions/geode/` | 21 | #2030 | `Region.remove(key, value)` on a LOCAL region returns true to every racing thread (twin: removes under a lock) |
| `regressions/opennlp/` | 21 | #2031 | a second caller loading the model while the first downloads it fails, from a loopback server (twin: loads under a lock) |
| `regressions/arrow/` | 21 | #2035 | a refused allocation makes other threads' fitting allocations fail with `OutOfMemoryException` (twin: allocations under a lock) |
| `regressions/jedis/` | 21 | #1988 | concurrent `subscribe` calls on one `JedisPubSub` lose channels, so only part of 400 confirmations arrive, against an in-JVM `jedis-mock` server on loopback (twin: subscribes under the subscription's monitor) |
| `regressions/neo4j/` | 21 | #1990 | an interrupted `beginTx()` waiting for an unavailable database times out with the interrupt flag cleared (twin: the application's own availability wait, which restores the flag) |
| `regressions/datasketches/` | 25 | #1884 | a recorded miss: on DataSketches 9.1.0 `compact()` on the shared concurrent theta sketch throws `ArrayIndexOutOfBoundsException` while writers propagate into it, and with the library woven no detector reports it; the corpus pins the same on 7.0.1 (twin: the same readers with no writer left) |
| `regressions/lmdbjava/` | 21 | #1991 | two racing `Env.close()` calls reach the native `mdb_env_close` twice, counted by a proxy that drops the second call; the agent's controlled schedule makes `Env.closed` a scheduling point (twin: closes under the Env's monitor) |
| `regressions/coherence/` | 21 | #1994 | concurrent `invokeAll(Filter, EntryProcessor)` on a service with worker threads loses increments (twin: the same calls on a service-thread-only cache) |
| `regressions/cxf/` | 21 | #1995 | `HttpClientBodyPublisher.contentLength()` racing `close()` throws `NullPointerException`; driven directly by reflection as the report's `PublisherRace` was, no HTTP request, and only that method is kept from the JIT, which otherwise merges its two reads (twin: the method under the publisher's monitor) |
| `regressions/calcite/` | 21 | #2020 | statements created on one shared connection collide on their ids (twin: a connection per worker at a time) |
| `regressions/solr/` | 21 | #1996 | an interrupted `commit(waitSearcher=true)` returns normally with the flag cleared; a searcher listener holds the warm-up so `injectInterrupts` interrupts the wait (twin: the commit on an executor, the caller interruptible in `Future.get`) |
| `regressions/ignite/` | 21 | #2014 | an interrupted ATOMIC `put` of an unregistered `Externalizable` is reported to the failure handler as a corrupted B+Tree (`CRITICAL_ERROR`); a recording handler stands in for the default, which halts the JVM (twin: the class registered by one uninterrupted put first) |
| `regressions/dropwizard-metrics/` | 21 | #1875 | `ExponentiallyDecayingReservoir` holds more samples than its bound; bound 1 with 4 spin-aligned workers, since a bound of n needs n + 1 workers in the window at once and a starved 4-core runner rarely gives 5, or even 3 (twin: updates under one lock) |

"Linux only" builds need Hadoop's or RocketMQ's local file handling, which fails on Windows before the
defect can show; their tests carry `@EnabledOnOs(LINUX)` and the CI legs run on Linux. Run one with
a JDK of the table's version: `mvn -f async-findings/regressions/tupl/pom.xml test`,
after `mvn -DskipTests install` at the root so it tests the working tree.

## Running a probe

Each probe depends on the published async-test-lib and async-test-agent at the version its
`pom.xml` names (1.14.4 for most, 1.15.0 for `druid`, `datasketches`, `datasketches-plain`, `grpc` and `controls-1150`; `datasketches-plain` is plain JUnit with no agent and no `@AsyncTest`; also 1.15.0: `lang3`, `caffeine`, `guava`, `hikaricp`, `jackson`, `hibernate-validator`, `thymeleaf`, `httpclient5`, `jsoup`, `groovy`, `avro`, `mockito`, `protobuf`, `camel`, `jooq`, `httpclient4`, `jgroups`, `mina`, `commons-pool1`, `bouncycastle`, `icu4j`, `commons-text`, `snakeyaml`, `commons-codec`, `commons-math3`, `commons-io`, `commons-compress`, `commons-csv`, `sqlite`, `derby`, `commons-collections4`, `commons-rng`, `nimbus-jose-jwt`, `jjwt`, `mybatis`, `xmlsec`, `unboundid`, `sshd`, `spring-security`, `tink`, `shedlock`, `db-scheduler`, `hibernate-orm`, `jdbi`, `narayana`, `jobrunr`, `fory`, `flyway`, `liquibase`, `axon`, `java-websocket`, `xodus`, `nitrite`, `eclipsestore`, `artemis`, `zookeeper`, `agroal`, `atomikos`, `eclipselink`, `activemq`, `weld`, `undertow`, `openjpa`, `vibur`, `spring-batch`, `spring-integration-jdbc`, `spring-modulith`, `ebean`, `arcadedb`, `jberet`, `jena`, `cayenne`, `datanucleus`, `ratis`, `spring-statemachine`, `iceberg`, `redisson`, `rocksdb`, `lettuce`, `kafka-clients`, `jgit`, `questdb`, `delta-kernel` (Linux only; `delta-kernel/run-wsl.sh`), `moquette` (run `moquette/fetch.sh` first), `orientdb` (JDK 21; it does not start on 25 or 27), `rheakv`, `ignite3`, `rocketmq`, `paimon`, `hudi`, `rdf4j`, `janusgraph`, `hollow`, `qpid-broker`, `tinkergraph`, `tupl`, `quickfixj`, `milo`, `hivemq-client`, `rsocket`, `netty-socketio`, `jeromq`, `sentinel`, `wisp`, `mbassador`, `californium`, `snmp4j`, `sshj`, `ahc`, `aeron`, `pekko`, `classgraph`, `spring-retry`, `commons-exec`, `modelmapper`, `langchain4j`, `tika`, `maven-resolver`, `greenmail`, `ivy`, `tinylog`, `jboss-logmanager`, `logstash-logback`, `zipkin-reporter`, `handlebars`, `ftpserver`, `chronicle-queue`, `dnsjava`, `tomcat-embed`, `brave`, `saxon`, `okio`, `jsch`, `armeria`, `chroniclemap`, `jedis`, `neo4j`, `kafkastreams`, `lmdbjava`, `coherence`, `cxf`, `solr`, `shardingsphere`, `micronaut`, `helidon`, `dubbo`, `arc`, `ignite2`, `r2dbcpool`, `smallryeft`, `calcite`, `feign`, `jakartamail`, `commons-net`, `jersey`, `geode`, `opennlp`, `thrift` and `arrow` (JDK 21; `micronaut` needs JDK 25 and `helidon` JDK 27, `classgraph` needs JDK 25; `rocketmq` and `hudi` on Linux, see reports 81 and 83; `rdf4j` and `tupl` on JDK 25) (agent-free repros in `jgroups/plain/`, `mina/plain/`, `nimbus-jose-jwt/plain/`, `mybatis/plain/`, `sshd/plain/`, `spring-security/plain/`, `shedlock/plain/`, `flyway/plain/`, `liquibase/plain/`, `axon/plain/`, `xodus/plain/`, `artemis/plain/`, `agroal/plain/`, `openjpa/plain/`, `vibur/plain/`, `spring-batch/plain/`, `spring-batch/plain5/` `spring-integration-jdbc/plain/` `spring-modulith/src/main/java/`, `ebean/src/main/java/`, `arcadedb/plain/`, `jberet/src/main/java/`, `cayenne/src/main/java/`, `cayenne/plain5/`, `datanucleus/src/main/java/`, `ratis/src/main/java/`, `spring-statemachine/src/main/java/`, `iceberg/src/main/java/`, `redisson/src/main/java/`, `rocksdb/src/main/java/`, `lettuce/src/main/java/`, `kafka-clients/src/main/java/`, `jgit/src/main/java/`, `questdb/src/main/java/`, `delta-kernel/src/main/java/`, `moquette/src/main/java/`, `orientdb/src/main/java/`, `rheakv/src/main/java/`, `ignite3/src/main/java/`, `rocketmq/src/main/java/`, `paimon/src/main/java/`, `hudi/src/main/java/`, `rdf4j/src/main/java/`, `oak/src/main/java/`, `janusgraph/src/main/java/`, `hollow/src/main/java/`, `qpid-broker/src/main/java/`, `tinkergraph/src/main/java/`, `tupl/src/main/java/`, `quickfixj/src/main/java/`, `milo/src/main/java/`, `hivemq-client/src/main/java/`, `rsocket/src/main/java/`, `netty-socketio/src/main/java/`, `jeromq/src/main/java/`, `sentinel/src/main/java/`, `wisp/src/main/java/`, `mbassador/src/main/java/`, `californium/src/main/java/`, `snmp4j/src/main/java/`, `sshj/src/main/java/`, `ahc/src/main/java/`, `aeron/src/main/java/`, `pekko/src/main/java/`, `classgraph/src/main/java/`, `spring-retry/src/main/java/`, `commons-exec/src/main/java/`, `modelmapper/src/main/java/`, `langchain4j/src/main/java/`, `tika/src/main/java/`, `maven-resolver/src/main/java/`, `greenmail/src/main/java/`, `ivy/src/main/java/`, `tinylog/src/main/java/`, `jboss-logmanager/src/main/java/`, `logstash-logback/src/main/java/`, `zipkin-reporter/src/main/java/`, `handlebars/src/main/java/`, `ftpserver/src/main/java/`, `chronicle-queue/src/main/java/`, `dnsjava/src/main/java/`, `tomcat-embed/src/main/java/`, `brave/src/main/java/`, `saxon/src/main/java/`, `okio/src/main/java/`, `jsch/src/main/java/`, `armeria/src/main/java/`, `jedis/src/main/java/`, `neo4j/src/main/java/`, `coherence/src/main/java/`, `dubbo/src/main/java/`, `r2dbcpool/src/main/java/`, `smallryeft/src/main/java/`, `calcite/src/main/java/`, `feign/src/main/java/`, `jakartamail/src/main/java/`, `commons-net/src/main/java/`, `jersey/src/main/java/`, `geode/src/main/java/`, `opennlp/src/main/java/`, `thrift/src/main/java/` and `arrow/src/main/java/`); `controls-1150` also holds E32 to E44), attaches the agent with `-javaagent`, and runs in license mock
mode:

```bash
mvn -f async-findings/probes/clhm/pom.xml test
```

These builds are outside the reactor and pin their own versions on purpose: each reproduces a
finding against the exact library version a report names. They are not part of CI.

## What is not committed

`.gitignore` keeps these on disk only: build output, the run logs the reports quote from, the
downloaded sources under `src-cache/`, a repackaged eclipse-collections jar, and the patched
copies of third-party classes (Apache Commons, eclipse-collections, Dropwizard Metrics, Netty,
Prometheus, Quartz, HdrHistogram, json-path) that the `-fix` probes compile over the library's own.
So a `-fix` probe does not build from a fresh clone; its report describes the patch.
