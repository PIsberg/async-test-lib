# Findings reported upstream

Each row is an async-findings defect reported to the project it was found in, as a GitHub issue in
that project's own tracker. Order of reporting: highest severity first (critical, then high),
findings not already known upstream first. Security findings are not reported here; they go through
each project's private channel, and these reports never name them.

What every upstream issue contains: the `@AsyncTest` probe test from
[async-test-lib](https://github.com/PIsberg/async-test-lib) that fails on the release and passes with
the candidate patch, a plain program that shows the same without a test framework, the cause with file
and line at the released tag, the patch and what it changed, what was not checked, and an offer to
take the test into the project's own suite as its regression test, with the Maven coordinates. Rows 1
to 5 lead with the plain program and show the test in their last section; from row 6 on the test is the
reproducer and comes first. The before-and-after numbers quoted there were run on the day of reporting, on JDK 21.

State is as last checked; `gh issue view <url> --json state` gives the current one.

| # | reported | project and version | defect | severity | upstream issue | state | async-test-lib | report |
|---|---|---|---|---|---|---|---|---|
| 1 | 2026-12-06 | Apache RocketMQ 5.5.1 | compacting a topic while it is written loses the newest acknowledged values of its keys (`CompactionLog.replaceFiles` swaps the file list without the put lock) | critical | [apache/rocketmq#11675](https://github.com/apache/rocketmq/issues/11675) | open | [#1918](https://github.com/PIsberg/async-test-lib/issues/1918) | [81](reports/81-rocketmq.md) |
| 2 | 2026-12-06 | SOFAJRaft RheaKV 1.4.1 | on RocksDB, `compareAndPut`, `putIfAbsent` and `getAndPut` in one batch are all judged against the pre-batch value; several callers win and replicas diverge | critical | [sofastack/sofa-jraft#1284](https://github.com/sofastack/sofa-jraft/issues/1284) | open; maintainer fix PR [#1285](https://github.com/sofastack/sofa-jraft/pull/1285), green with the test (row 63) | [#1916](https://github.com/PIsberg/async-test-lib/issues/1916) | [79](reports/79-rheakv.md) |
| 3 | 2026-12-06 | Cojen Tupl 1.9.1 | a rolled back transaction can replace a large value with its fragmented-value descriptor (`Node.updateLeafValue`, one-byte header) | critical | [cojen/TuplDB#126](https://github.com/cojen/TuplDB/issues/126) | open, labelled bug; the maintainer committed a fix for this defect ([f14cb10](https://github.com/cojen/TuplDB/commit/f14cb1020c4dc34a079e01bcd93f7a72d2815d51)), 2026-12-07 | [#1933](https://github.com/PIsberg/async-test-lib/issues/1933) | [89](reports/89-tupl.md) |
| 4 | 2026-12-06 | Apache Hudi 1.2.1 | with several writers `commit()` throws after committing (race on a pending clean), so a retried insert duplicates rows; [apache/hudi#16187](https://github.com/apache/hudi/issues/16187) was closed as fixed | critical | [apache/hudi#21119](https://github.com/apache/hudi/issues/21119) | open; a contributor offered to work on it, 2026-12-07 | [#1920](https://github.com/PIsberg/async-test-lib/issues/1920) | [83](reports/83-hudi.md) |
| 5 | 2026-12-06 | Apache Paimon 2.1.1 | `BatchTableCommit.commit()` throws on a COMPACT conflict after its APPEND snapshot is published, so a rerun doubles the rows (partly known: [apache/paimon#11693](https://github.com/apache/paimon/issues/11693)) | critical | [apache/paimon#11719](https://github.com/apache/paimon/issues/11719) | open; a contributor offered a fix, 2026-12-07 | [#1919](https://github.com/PIsberg/async-test-lib/issues/1919) | [82](reports/82-paimon.md) |
| 6 | 2026-12-06 | Agroal 3.3 | a transaction that never reached `commit()` is committed on return (`setAutoCommit(true)` in `ConnectionHandler.resetConnection`) or left open for the next borrower to commit | high | [agroal/agroal#238](https://github.com/agroal/agroal/issues/238) | open; maintainer fix PR [#239](https://github.com/agroal/agroal/pull/239), green with the test (row 65) | [#1895](https://github.com/PIsberg/async-test-lib/issues/1895) | [57](reports/57-agroal-atomikos.md) |
| 7 | 2026-12-06 | Spring Integration JDBC 7.2.0 | after `expireUnusedOlderThan`, a kept `Lock` and a fresh `obtain` of the same key are both held, and another node can take it (`JdbcLock.doLock` checks `containsKey`, not identity) | high | [spring-projects/spring-integration#11878](https://github.com/spring-projects/spring-integration/issues/11878) | open | [#1900](https://github.com/PIsberg/async-test-lib/issues/1900) | [61](reports/61-spring-batch-spring-integration.md) |
| 8 | 2026-12-06 | Eclipse JGit 7.8.1 | on reftable, threads sharing one `Repository` all win the same compare-and-swap (`FileReftableRefUpdate.tryLock` only reads) | high | [eclipse-jgit/jgit#332](https://github.com/eclipse-jgit/jgit/issues/332) | open | [#1908](https://github.com/PIsberg/async-test-lib/issues/1908) | [74](reports/74-jgit.md) |
| 9 | 2026-12-06 | Coherence CE 26.10 | concurrent `invokeAll(Filter, processor)` calls lose updates on one key (`Storage.createQueryResult` reads the value before `lockEntry`) | high | [oracle/coherence#166](https://github.com/oracle/coherence/issues/166) | open | [#1994](https://github.com/PIsberg/async-test-lib/issues/1994) | [133](reports/133-coherence.md) |
| 10 | 2026-12-06 | Eclipse RDF4J 6.2.0-M4 (pre-release) | `SERIALIZABLE` read-then-write increments on `NativeStore` and `LmdbStore` lose commits that returned; 6.1.0 keeps them (cause not established) | high | [eclipse-rdf4j/rdf4j#6568](https://github.com/eclipse-rdf4j/rdf4j/issues/6568) | open | [#1925](https://github.com/PIsberg/async-test-lib/issues/1925) | [84](reports/84-rdf4j.md) |
| 11 | 2026-12-06 | MyBatis 3.6.0 | with `@CacheNamespace`, a session that read a row before another session's committed update puts the old row into the cache at its own commit, after the update's clear, and every later session reads it (`TransactionalCache.commit`) | high | [mybatis/mybatis-3#3960](https://github.com/mybatis/mybatis-3/issues/3960) | open; contributor fix PR [#3961](https://github.com/mybatis/mybatis-3/pull/3961), green with the test (row 64) | [#1888](https://github.com/PIsberg/async-test-lib/issues/1888) | [44](reports/44-mybatis-xmlsec.md) |
| 12 | 2026-12-06 | Vibur DBCP 26.0 | a connection closed with an open transaction is lent on with it, and the next borrower's commit makes it permanent (nothing rolls back in `PoolOperations.restore`); the same shape as row 6 | high | [vibur/vibur-dbcp#16](https://github.com/vibur/vibur-dbcp/issues/16) | open; the maintainer replied that he will look into it | [#1898](https://github.com/PIsberg/async-test-lib/issues/1898) | [60](reports/60-openjpa-vibur.md) |
| 13 | 2026-12-06 | Ebean 19.6.0 | a find-by-id that misses the bean cache and overlaps a commit stores the older row (`beanCachePutDirect` compares no versions), so `find` returns it and updates of it fail with `OptimisticLockException` | high | [ebean-orm/ebean#3910](https://github.com/ebean-orm/ebean/issues/3910) | open | [#1903](https://github.com/PIsberg/async-test-lib/issues/1903) | [63](reports/63-ebean-arcadedb.md) |
| 14 | 2026-12-06 | JBeret 3.2.0.Final | concurrent `JobOperator.restart` calls on one failed execution all start, so the job completes several times (`restartFailedOrStopped` checks, then inserts) | high | [jberet/jsr352#783](https://github.com/jberet/jsr352/issues/783) | open | [#1904](https://github.com/PIsberg/async-test-lib/issues/1904) | [64](reports/64-jberet-jena.md) |
| 15 | 2026-12-06 | DataNucleus 6.0.11 | with `Cache.evict` beside writes, the L2 cache hands out a version from one commit and a balance from an earlier one, and successful commits are lost despite `@Version` (cause not established) | high | [datanucleus/datanucleus-core#547](https://github.com/datanucleus/datanucleus-core/issues/547) | open | [#1906](https://github.com/PIsberg/async-test-lib/issues/1906) | [66](reports/66-datanucleus.md) |
| 16 | 2026-12-07 | OrientDB 3.2.58 | a transaction that updates a record another transaction deleted commits: the update is dropped, the rest is stored, and an edge to a deleted vertex stays (`doUpdateRecord` returns -1 before the version check, `commitEntry` keeps it) | high | [orientechnologies/orientdb#11059](https://github.com/orientechnologies/orientdb/issues/11059) | open | [#1915](https://github.com/PIsberg/async-test-lib/issues/1915) | [78](reports/78-orientdb.md) |
| 17 | 2026-12-07 | QuickFIX/J 3.0.2 | a session reset running while the application sends stores a message under the wrong number, so a resend sends the wrong message and an order is lost (`Session.resetState` resets the store without the sender lock) | high | [quickfix-j/quickfixj#1402](https://github.com/quickfix-j/quickfixj/issues/1402) | open | none | [90](reports/90-quickfixj.md) |
| 18 | 2026-12-07 | JeroMQ 0.6.0 | `ZContext.close()` hangs forever when another thread creates a socket from the context while it closes (`destroy` closes, then clears, then terminates; `createSocket` takes no lock) | high | [zeromq/jeromq#1029](https://github.com/zeromq/jeromq/issues/1029) | open | none | [95](reports/95-jeromq.md) |
| 19 | 2026-12-07 | netty-socketio 2.0.14 | a join that races a leave of the same room is lost: `join` returns, the room set does not hold the client, broadcasts miss it (`leave` drops the set with `remove(room, emptySet())`); probably the cause of [#478](https://github.com/mrniko/netty-socketio/issues/478) | high | [mrniko/netty-socketio#1069](https://github.com/mrniko/netty-socketio/issues/1069) | open | none | [94](reports/94-netty-socketio.md) |
| 20 | 2026-12-07 | Wisp 2.5.0 | `remove(name)` racing `schedule(name, ...)` removes the new job, which keeps running unknown to the scheduler (`remove` checks, then removes unconditionally, outside the `prepareJob` lock) | high | [Coreoz/Wisp#37](https://github.com/Coreoz/Wisp/issues/37) | open | none | [97](reports/97-wisp.md) |
| 21 | 2026-12-07 | tinylog 2.8.1 | the buffered rolling file writer loses, duplicates and tears lines from concurrent threads around each rollover (`write` locks on the `writer` field, which `internalWrite` replaces) | high | [tinylog-org/tinylog#956](https://github.com/tinylog-org/tinylog/issues/956) | open | none | [114](reports/114-tinylog.md) |
| 22 | 2026-12-07 | Apache Arrow Java 20.0.0 | a refused oversize allocation makes concurrent allocations that fit fail with `OutOfMemoryException` (`Accountant.allocate` adds before it checks the limit and subtracts on refusal) | medium | [apache/arrow-java#1568](https://github.com/apache/arrow-java/issues/1568) | open | [#2035](https://github.com/PIsberg/async-test-lib/issues/2035) | [152](reports/152-arrow.md) |
| 23 | 2026-12-07 | Apache Maven Resolver 2.0.26 | concurrent deploys of one artifact lose versions from `maven-metadata.xml` (`DefaultDeployer.deploy` takes a shared sync context, so each read, merge and write-back of the metadata runs beside the others) | medium | [apache/maven-resolver#2386](https://github.com/apache/maven-resolver/issues/2386) | open | none | [111](reports/111-maven-resolver.md) |
| 24 | 2026-12-07 | HiveMQ MQTT client 1.4.2 | publishing stops for good after a reconnect to a broker with a smaller Receive Maximum (`completePending` reschedules only while resends are pending); finding 2, the redelivery loop, offered in the issue | high | [hivemq/hivemq-mqtt-client#887](https://github.com/hivemq/hivemq-mqtt-client/issues/887) | open | none | [92](reports/92-hivemq-client.md) |
| 25 | 2026-12-07 | Eclipse Californium 3.14.0 | an observer that registers while the resource changes can get the old value under the new notification number and stay stale (`ObserveRelation.onResponse` stamps the current number); finding 2 offered in the issue | high | [eclipse-californium/californium#2428](https://github.com/eclipse-californium/californium/issues/2428) | open | none | [99](reports/99-californium.md) |
| 26 | 2026-12-07 | Eclipse Milo 1.1.8 | after a short reconnect the next notification of a subscription arrives about 20 s late (Publish requests queued on the old secure channel stay in front of the new ones until their timeout hint) | high | [eclipse-milo/milo#2401](https://github.com/eclipse-milo/milo/issues/2401) | open | none | [91](reports/91-milo.md) |
| 27 | 2026-12-07 | RSocket-Java 1.1.5 | a resume over a half-open connection stalls the session until the keepalive timeout, 99 s by default, and can then end it (`ServerRSocketSession.resumeWith` waits for the active connection to close) | high | [rsocket/rsocket-java#1136](https://github.com/rsocket/rsocket-java/issues/1136) | open | none | [93](reports/93-rsocket.md) |
| 28 | 2026-12-07 | r2dbc-pool 1.0.2.RELEASE | a `close()` cancelled during the rollback never returns the pool slot (`.then(ref.release())` is dropped by the cancel) | high | [r2dbc/r2dbc-pool#239](https://github.com/r2dbc/r2dbc-pool/issues/239) | open | [#2016](https://github.com/PIsberg/async-test-lib/issues/2016) | [142](reports/142-r2dbcpool.md) |
| 29 | 2026-12-07 | r2dbc-pool 1.0.2.RELEASE | a synchronous throw from the driver during validation leaks the pool slot (the validation is built at assembly, outside `onErrorResume`) | medium | [r2dbc/r2dbc-pool#240](https://github.com/r2dbc/r2dbc-pool/issues/240) | open | [#2017](https://github.com/PIsberg/async-test-lib/issues/2017) | [142](reports/142-r2dbcpool.md) |
| 30 | 2026-12-07 | OpenFeign 13.19 | `AsyncFeign`: `cancel()` while the retryer sleeps still sends one more request; the `Http2Client` duplicate clients are offered in the issue | medium | [OpenFeign/feign#3762](https://github.com/OpenFeign/feign/issues/3762) | open | [#2025](https://github.com/PIsberg/async-test-lib/issues/2025) | [145](reports/145-feign.md) |
| 31 | 2026-12-07 | sshj 0.41.2 | `rekey()` during an SFTP download deadlocks the transfer until the 30 s timeout (`ChannelInputStream.read` sends the window adjust under the lock the transport reader needs) | medium | [hierynomus/sshj#1090](https://github.com/hierynomus/sshj/issues/1090) | open | none | [101](reports/101-sshj.md) |
| 32 | 2026-12-07 | JanusGraph 1.2.0 | a multi-threaded transaction throws `SchemaViolationException` on concurrent first use of a new label or key (`getOrCreate*` check then create) | high | [JanusGraph/janusgraph#5151](https://github.com/JanusGraph/janusgraph/issues/5151) | open | [#1927](https://github.com/PIsberg/async-test-lib/issues/1927) | [85](reports/85-janusgraph.md) |
| 33 | 2026-12-07 | Eclipse Jersey 4.0.3 | `SseBroadcaster` closes a healthy client and drops its buffered events on a burst of more than 256 events (`BEST_EFFORT` strategy) | medium | [eclipse-ee4j/jersey#6159](https://github.com/eclipse-ee4j/jersey/issues/6159) | open | [#2029](https://github.com/PIsberg/async-test-lib/issues/2029) | [148](reports/148-jersey.md) |
| 34 | 2026-12-07 | async-http-client 3.0.15 | `cancel()` on a completed request calls `onThrowable` after `onCompleted` and returns true (sequential; the race with completion is noted) | medium | [AsyncHttpClient/async-http-client#2428](https://github.com/AsyncHttpClient/async-http-client/issues/2428) | open | none | [102](reports/102-async-http-client.md) |
| 35 | 2026-12-07 | Alibaba Sentinel 1.8.10 | a newly opened circuit breaker can move to `HALF_OPEN` at once (state published before the retry time); the stale-call finding is offered in the issue | high | [alibaba/Sentinel#3681](https://github.com/alibaba/Sentinel/issues/3681) | open | none | [96](reports/96-sentinel.md) |
| 36 | 2026-12-07 | Micronaut 5.3.0 | concurrent `registerSingleton` on a running context throws `ConcurrentModificationException` and loses beans (per-type index lists are `ArrayList`) | medium | [micronaut-projects/micronaut-core#14678](https://github.com/micronaut-projects/micronaut-core/issues/14678) | open | [#2000](https://github.com/PIsberg/async-test-lib/issues/2000) | [137](reports/137-micronaut.md) |
| 37 | 2026-12-07 | ShardingSphere JDBC 5.5.3 | the Snowflake generator issues duplicate keys while concurrent DDL rebuilds the rules (a new generator per rebuild) | high | [apache/shardingsphere#40599](https://github.com/apache/shardingsphere/issues/40599) | open | [#2006](https://github.com/PIsberg/async-test-lib/issues/2006) | [136](reports/136-shardingsphere.md) |
| 38 | 2026-12-07 | Angus Mail 2.0.5 | `IdleManager.stop()` before the select task starts is lost (`select()` resets `die`) | medium | [eclipse-ee4j/angus-mail#262](https://github.com/eclipse-ee4j/angus-mail/issues/262) | open | [#2027](https://github.com/PIsberg/async-test-lib/issues/2027) | [146](reports/146-jakartamail.md) |
| 39 | 2026-12-07 | Prometheus client_java 1.10.0 | `inc()` racing `clear()` throws `NullPointerException` or leaves the metric counting into a detached point (#972 fixed only the sequential case) | high | [prometheus/client_java#2751](https://github.com/prometheus/client_java/issues/2751) | open | [#1880](https://github.com/PIsberg/async-test-lib/issues/1880) | [17](reports/17-prometheus-client.md) |
| 40 | 2026-12-07 | Jedis 8.1.0 | concurrent `subscribe()` on one live `JedisPubSub` silently loses channels (`sendAndFlushCommand` locks only with a pending token) | medium | [redis/jedis#4873](https://github.com/redis/jedis/issues/4873) | open | [#1988](https://github.com/PIsberg/async-test-lib/issues/1988) | [129](reports/129-jedis.md) |
| 41 | 2026-12-07 | Quartz 2.5.2 | `deleteJob` throws "Unable to unschedule trigger" when the job's one-shot trigger completes during the call | medium | [quartz-scheduler/quartz#1564](https://github.com/quartz-scheduler/quartz/issues/1564) | open | [#1882](https://github.com/PIsberg/async-test-lib/issues/1882) | [20](reports/20-quartz-vertx.md) |
| 42 | 2026-12-07 | Dropwizard Metrics 4.2.40 | `counter(name)` throws "already used for a different type of metric" while another thread removes the name | low | [dropwizard/metrics#5500](https://github.com/dropwizard/metrics/issues/5500) | open | [#1883](https://github.com/PIsberg/async-test-lib/issues/1883) | [22](reports/22-dropwizard-registry-remove.md) |
| 43 | 2026-12-07 | Netty 4.2.21.Final | `HashedWheelTimer.newTimeout()` clears the caller's interrupt flag while the worker starts | low | [netty/netty#18712](https://github.com/netty/netty/issues/18712) | open | [#1881](https://github.com/PIsberg/async-test-lib/issues/1881) | [19](reports/19-netty-wheel-timer.md) |
| 44 | 2026-12-07 | Apache DataSketches 9.1.0 | `compact()` on a concurrent shared theta sketch throws `ArrayIndexOutOfBoundsException` while local sketches propagate | medium | [apache/datasketches-java#830](https://github.com/apache/datasketches-java/issues/830) | open | [#1884](https://github.com/PIsberg/async-test-lib/issues/1884) | [25](reports/25-datasketches-compact-grpc-druid.md) |
| 45 | 2026-12-07 | Eclipse Collections 13.0.0 | `ConcurrentHashMap.put` clears the caller's interrupt flag when it waits for a resize | low | [eclipse-collections/eclipse-collections#2010](https://github.com/eclipse-collections/eclipse-collections/issues/2010) | open | [#1878](https://github.com/PIsberg/async-test-lib/issues/1878) | [12](reports/12-eclipse-collections.md) |
| 46 | 2026-12-07 | HdrHistogram 2.2.2 | `Recorder.getIntervalHistogram()` clears the caller's interrupt flag (`WriterReaderPhaser.flipPhase` drops `InterruptedException`) | low | [HdrHistogram/HdrHistogram#231](https://github.com/HdrHistogram/HdrHistogram/issues/231) | open | [#1874](https://github.com/PIsberg/async-test-lib/issues/1874) | [05](reports/05-hdrhistogram.md) |
| 47 | 2026-12-07 | JGroups 5.5.8.Final | `NAKACK2.num_messages_sent` undercounts when several threads send | low | [belaban/JGroups#1080](https://github.com/belaban/JGroups/issues/1080) | open | [#1885](https://github.com/PIsberg/async-test-lib/issues/1885) | [34](reports/34-jgroups-httpclient4.md) |
| 48 | 2026-12-07 | Neo4j 2026.10.2 (embedded) | `DatabaseAvailabilityGuard` clears the caller's interrupt flag while waiting for an unavailable database | low | [neo4j/neo4j#14090](https://github.com/neo4j/neo4j/issues/14090) | open | [#1990](https://github.com/PIsberg/async-test-lib/issues/1990) | [130](reports/130-neo4j.md) |
| 49 | 2026-12-07 | Dropwizard Metrics 4.2.40 | `ExponentiallyDecayingReservoir` holds more samples than its size after concurrent first updates | low | [dropwizard/metrics#5501](https://github.com/dropwizard/metrics/issues/5501) | open | [#1875](https://github.com/PIsberg/async-test-lib/issues/1875) | [08](reports/08-dropwizard-metrics.md) |
| 50 | 2026-12-07 | Apache Dubbo 3.3.7 | `ActiveLimitFilter` ignores an interrupt while waiting for an `actives` slot and clears the flag | low | [apache/dubbo#16681](https://github.com/apache/dubbo/issues/16681) | open | [#2012](https://github.com/PIsberg/async-test-lib/issues/2012) | [139](reports/139-dubbo.md) |
| 51 | 2026-12-07 | Wisp 2.5.0 | `cancel(name)` throws `IllegalStateException` for a job that `schedule(name, ...)` is still registering (finding 3, offered in #37) | medium | [Coreoz/Wisp#38](https://github.com/Coreoz/Wisp/issues/38) | open | none | [97](reports/97-wisp.md) |
| 52 | 2026-12-07 | OpenFeign 13.19 | `Http2Client` builds one `HttpClient` per concurrent first caller when the `Options` differ from the wrapped client (offered in #3762) | low | [OpenFeign/feign#3763](https://github.com/OpenFeign/feign/issues/3763) | open | [#2026](https://github.com/PIsberg/async-test-lib/issues/2026) | [145](reports/145-feign.md) |
| 53 | 2026-12-07 | Micronaut 5.3.0 | `@Refreshable`: concurrent first calls construct one target per thread (`RefreshScope.getOrCreate`, offered in #14678) | low to medium | [micronaut-projects/micronaut-core#14680](https://github.com/micronaut-projects/micronaut-core/issues/14680) | open | [#2001](https://github.com/PIsberg/async-test-lib/issues/2001) | [137](reports/137-micronaut.md) |
| 54 | 2026-12-07 | Eclipse Californium 3.14.0 | concurrent block-wise GETs of one resource leave the earlier asynchronous caller with neither `onLoad` nor `onError` (finding 2, offered in #2428) | high | [eclipse-californium/californium#2429](https://github.com/eclipse-californium/californium/issues/2429) | open | [#1967](https://github.com/PIsberg/async-test-lib/issues/1967) (detection) | [99](reports/99-californium.md) |
| 55 | 2026-12-07 | Alibaba Sentinel 1.8.10 | a call admitted before the breaker opened decides the `HALF_OPEN` state when it returns (finding 1, offered in #3681) | high | [alibaba/Sentinel#3682](https://github.com/alibaba/Sentinel/issues/3682) | open | [#1962](https://github.com/PIsberg/async-test-lib/issues/1962) (detection) | [96](reports/96-sentinel.md) |
| 56 | 2026-12-07 | Wisp 2.5.0 | a `cancel()` promise never completes when the scheduler shuts down before the running job returns (finding 1, offered in #37) | medium | [Coreoz/Wisp#39](https://github.com/Coreoz/Wisp/issues/39) | open | none | [97](reports/97-wisp.md) |
| 57 | 2026-12-07 | Helidon 27.0.2 | a `Context` supplier runs under the registry read lock: one that registers into its context hangs, a slow one blocks `register()` | low to medium | [helidon-io/helidon#13275](https://github.com/helidon-io/helidon/issues/13275) | open | [#2003](https://github.com/PIsberg/async-test-lib/issues/2003) | [138](reports/138-helidon.md) |
| 58 | 2026-12-07 | Helidon 27.0.2 | `WebClientServiceRequest.whenComplete()` is never completed when the request fails | low | [helidon-io/helidon#13276](https://github.com/helidon-io/helidon/issues/13276) | open | [#2004](https://github.com/PIsberg/async-test-lib/issues/2004) | [138](reports/138-helidon.md) |
| 59 | 2026-12-07 | Helidon 27.0.2 | 27.x: `Config.onChange` from several threads loses listeners (changed on `main`; backport asked, and the `main` copy still runs outside the lock) | medium | [helidon-io/helidon#13277](https://github.com/helidon-io/helidon/issues/13277) | open | [#2002](https://github.com/PIsberg/async-test-lib/issues/2002) | [138](reports/138-helidon.md) |
| 60 | 2026-12-07 | LangChain4j 1.24.1 | `MessageWindowChatMemory.add()` loses messages under concurrent use (known upstream as #7254): an `@AsyncTest` run of the open fix PR's locking, as a comment | medium | [langchain4j/langchain4j#7311 (comment)](https://github.com/langchain4j/langchain4j/pull/7311#issuecomment-7486729943) | comment | none | [109](reports/109-langchain4j.md) |
| 61 | 2026-12-07 | Spring Modulith 2.2.0 | fix validation: the open fix PR for #1971 (overlapping resubmissions run a listener twice) turns `ResubmitProbeTest` green | high | [spring-projects/spring-modulith#1972 (comment)](https://github.com/spring-projects/spring-modulith/pull/1972#issuecomment-7487572711) | comment | [#1902](https://github.com/PIsberg/async-test-lib/issues/1902) | [62](reports/62-spring-modulith.md) |
| 62 | 2026-12-07 | Netflix Hollow 7.17.0 | fix validation: the draft PR #873 (`HollowSparseIntegerSet` loses a value on every modifying delta) turns `HollowProbeTest` green | high | [Netflix/hollow#873 (comment)](https://github.com/Netflix/hollow/pull/873#issuecomment-7487574999) | comment | [#1928](https://github.com/PIsberg/async-test-lib/issues/1928) | [86](reports/86-hollow.md) |
| 63 | 2026-12-07 | SOFAJRaft RheaKV 1.4.1 | fix validation: the maintainer's PR #1285 for row 2 turns `RheaKvProbeTest` green | critical | [sofastack/sofa-jraft#1285 (comment)](https://github.com/sofastack/sofa-jraft/pull/1285#issuecomment-7487577084) | comment | [#1916](https://github.com/PIsberg/async-test-lib/issues/1916) | [79](reports/79-rheakv.md) |
| 64 | 2026-12-07 | MyBatis 3.6.0 | fix validation: the contributor PR #3961 for row 11 turns `StaleCacheProbeTest` green | high | [mybatis/mybatis-3#3961 (comment)](https://github.com/mybatis/mybatis-3/pull/3961#issuecomment-7487579532) | comment | [#1888](https://github.com/PIsberg/async-test-lib/issues/1888) | [44](reports/44-mybatis-xmlsec.md) |
| 65 | 2026-12-07 | Agroal 3.3 | fix validation: the maintainer's PR #239 for row 6 turns `AbandonedTransactionProbeTest` green, auto-commit on and off | high | [agroal/agroal#239 (comment)](https://github.com/agroal/agroal/pull/239#issuecomment-7487581605) | comment | [#1895](https://github.com/PIsberg/async-test-lib/issues/1895) | [57](reports/57-agroal-atomikos.md) |
| 66 | 2026-12-07 | Moquette 0.18.2 | acknowledged QoS 1 and 2 messages beyond 32 per offline session are dropped, logged at INFO; the cap is a compile-time constant | high | [moquette-io/moquette#1037](https://github.com/moquette-io/moquette/issues/1037) | open | [#1910](https://github.com/PIsberg/async-test-lib/issues/1910) | [77](reports/77-moquette.md) |
| 67 | 2026-12-07 | Moquette 0.18.2 | fix validation: the contributor PR #1014 for #1031 (packet ids reused after a reconnect) turns `PacketIdProbeTest` green | high | [moquette-io/moquette#1014 (comment)](https://github.com/moquette-io/moquette/pull/1014#issuecomment-7490755435) | comment | [#1911](https://github.com/PIsberg/async-test-lib/issues/1911) | [77](reports/77-moquette.md) |
| 68 | 2026-12-07 | Cojen Tupl 1.9.1 | a checkpoint during a rollback leaves a database whose `open()` never returns (defect 2 of report 89) | high | [cojen/TuplDB#127](https://github.com/cojen/TuplDB/issues/127) | open | [#1934](https://github.com/PIsberg/async-test-lib/issues/1934) | [89](reports/89-tupl.md) |
| 69 | 2026-12-07 | Spring Integration JDBC 7.2.0 | an interrupted `JdbcLock.tryLock(time, unit)` throws `CannotAcquireLockException` and clears the interrupt flag | medium | [spring-projects/spring-integration#11881](https://github.com/spring-projects/spring-integration/issues/11881) | open | [#1901](https://github.com/PIsberg/async-test-lib/issues/1901) | [61](reports/61-spring-batch-spring-integration.md) |
| 70 | 2026-12-07 | Flyway 13.13.0 | schema creation and history table creation retries swallow the thread's interrupt | medium | [flyway/flyway#4319](https://github.com/flyway/flyway/issues/4319) | open | [#1891](https://github.com/PIsberg/async-test-lib/issues/1891) | [51](reports/51-fory-flyway.md) |
| 71 | 2026-12-07 | Quarkus ArC 4.0.1 | a bean still in its `@PostConstruct` when `shutdown()` runs is never destroyed (snapshot, destroy, clear) | medium | [quarkusio/quarkus#59141](https://github.com/quarkusio/quarkus/issues/59141) | open | [#2011](https://github.com/PIsberg/async-test-lib/issues/2011) | [140](reports/140-arc.md) |
| 72 | 2026-12-07 | SmallRye Fault Tolerance 7.1.1 | `onStateChange` notifications arrive in orders the breaker never went through | low | [smallrye/smallrye-fault-tolerance#1393](https://github.com/smallrye/smallrye-fault-tolerance/issues/1393) | open | [#2019](https://github.com/PIsberg/async-test-lib/issues/2019) | [143](reports/143-smallryeft.md) |
| 73 | 2026-12-07 | Apache MINA SSHD 2.20.1 | `ClientChannel.waitFor` and `awaitUninterruptibly` clear the caller's interrupt flag | medium | [apache/mina-sshd#963](https://github.com/apache/mina-sshd/issues/963) | open | [#1889](https://github.com/PIsberg/async-test-lib/issues/1889) | [45](reports/45-unboundid-sshd.md) |
| 74 | 2026-12-07 | Apache OpenNLP 3.0.0 | `DownloadUtil.downloadModel` writes the model under its final name before verifying it; a concurrent caller fails | medium | [apache/opennlp#1735](https://github.com/apache/opennlp/issues/1735) | open | [#2031](https://github.com/PIsberg/async-test-lib/issues/2031) | [150](reports/150-opennlp.md) |
| 75 | 2026-12-07 | Axon Framework 5.4.2 | `InMemoryEventStorageEngine` keeps every stream it ever opened | medium | [AxonIQ/AxonFramework#5385](https://github.com/AxonIQ/AxonFramework/issues/5385) | open | [#1893](https://github.com/PIsberg/async-test-lib/issues/1893) | [52](reports/52-liquibase-axon.md) |

## Verification on the day of reporting (2026-12-06), rows 1 to 15

| finding | released version, probe test | with the candidate patch |
|---|---|---|
| RocketMQ | not rerun locally (Linux only, 200 s runs); the pinned regression build `regressions/rocketmq` reproduced it on GitHub Actions the same day | from the report (2026-12-04): two 200 s `@AsyncTest` runs, 0 keys missing |
| RheaKV | `Direct` gives two winners for one `compareAndPut`; `RheaKvProbeTest` fails, 48 of 50 keys with several winners, 25 with differing replicas | `RheaKvProbeTest` passes, 0 and 0 |
| Tupl | `Undone` damages 1 record of 200 for each of 4 sizes; `TuplProbeTest#rolledBackDeleteOfALargeValue` fails, 121 bytes for 35,315 | `Undone` 0 of 200 for all sizes; the test passes |
| Hudi | `HudiProbeTest` on WSL Ubuntu 22.04, agent off: 494 rows for 328 keys, 83 writes threw | 328 rows, 0 threw, patched branch taken 268 times |
| Paimon | `PaimonProbeTest`, agent off: batch sum 1,290 for 800, 49 commits threw | sum 800, 0 threw, 91 conflicting compactions dropped |
| Agroal | `AbandonedTransactionProbeTest` fails, 400 of 400 never-committed rows kept, with auto-commit on and off; `HalfTransfer` totals 170/170 (on) and 200/170 (off), HikariCP 200/200 | passes, 0 in both configurations |
| Spring Integration | `LockCleanupProbeTest` fails, 23 sections with two holders and 39 `ConcurrentModificationException`; `LockNoCleanupControlTest` passes; `EvictedLock` shows two holders, then another node taking the lock | passes, 0 and 0 |
| JGit | `ReftableCasProbeTest` fails, 183 successes for 50 commits; plain `ReftableCas` 393, 391, 396 for 200 (files 115 for 115) | passes (on an unsigned copy of the signed jar) |
| Coherence | `InvokeAllTest`, agent off, fails with one key at 55 of 200; plain `InvokeAllLostUpdate` on the shipped config: key 878 at 50, 3 of 3 | passes, 1,000 keys at 200 |
| RDF4J | `SerializableIncrementProbeTest`, agent off: 387 of 400 on 6.2.0-M4, 400 on 6.1.0 (with the agent it kept 400 on M4, in 161 s); plain `SerializableIncrement` 233, 297, 221 on M4, 400, 400 on 6.1.0 | no patch: cause not established |
| MyBatis | `StaleCacheProbeTest` (new; `MyBatisCacheProbeTest` caught it 1 run in 3) fails, 36 of 100 rounds end with an old balance cached; plain `StaleCache` reads 100 in 3 new sessions while the row holds 0 | passes, 0 of 100 |
| Vibur | `ViburProbeTest` fails, 792 of 800 borrows see another borrower's uncommitted rows; plain `HalfTransfer` 200 after close, 170 after the next borrower's commit (HikariCP 200/200) | passes, 0 |
| Ebean | `StaleBeanCacheProbeTest` (new; `BeanCacheProbeTest` never caught it), agent off, fails, 86 of 2000 rounds stale; plain `StaleCache evicted` 7 and 3 of 2000, `clear` mode 0 | passes, 0 of 2000 |
| JBeret | `RestartProbeTest` fails, 50 of 50 instances completed more than once, 357 of 400 restarts accepted; plain `RestartTwice together` 50 of 50 | passes, 0; 50 accepted, 350 `JobExecutionNotMostRecentException` |
| DataNucleus | `Level2CacheProbeTest` fails twice, 4 of 740 and 6 of 737 commits lost, 1985 and 3926 mixed reads; with `-Dprobe.level2=false` 800 of 800 and 0; plain `StaleCache 8 2 versioned evicting` 33 lost, `uncached` 0 | no patch: cause not established |

Patched classes were compiled from the release's sources jar on Maven Central with the probe's own
`patch/*.py` script (Coherence: `fix/storage-stale-read.patch`) and put first on the test class path; the
JGit jar is signed, so its patched run replaced it with an unsigned copy through a temporary pom.

## Verification on the day of reporting (2026-12-07), rows 16 to 20

All with the agent off (`-Dprobe.agent=`), JDK 21.0.13, Windows 11.

| finding | released version, probe test | with the candidate patch |
|---|---|---|
| OrientDB | `OrientDbProbeTest` fails, 80 of 80 edges point at a deleted vertex; plain `Interleave`: the delete and the later update both commit, the update's log record is stored | passes, 0 edges left; the second commit in `Interleave` is refused |
| QuickFIX/J | `SessionResetTest` fails in round 1 (number 14 holds the order sent as 15); `-Dcount=true` 5 of 400 rounds damaged; plain `Local` 150 of 2,000 | passes; 0 of 400 counted |
| JeroMQ | `TeardownTest` fails, round 2 of 200 never returns, the interrupted worker's stack names `Ctx.terminate` under `ZContext.close`; plain `Teardown` blocked in trial 1 with 9 sockets still listed | passes, 200 of 200 rounds in 9 s |
| netty-socketio | `RoomsTest` fails on a lost join 4 s in; plain `Rooms -Dthreads=2` 169,514 of 36,524,681 joins not in the room | passes, 0 of 160,000 |
| Wisp | `OrphanProbeTest` (new; `OrphanTest` only counted) fails, 8 and 4 of 30,000 rounds lose the new job; plain `Orphan` 73 of 20,000 | passes, 0 of 30,000 with `patch/remove_if_same.py`; also with the lock in `remove` |

The patched Wisp runs took longer than the release runs: 10 to 15 ms per round against 3 to 4 ms (the
release runs themselves varied from 29 s for 10,000 rounds to 130 s for 30,000). The same class recompiled
without the change ran at the release's speed. Thread samples of both put the test's main thread mostly in
async-test-lib's round-start telemetry flush (`TelemetryRegistry.flush` from `markRoundStart`; 6 of 8
samples on the release, 8 of 8 patched); why the patched runs wait there longer was not established. Filed as [#2054](https://github.com/PIsberg/async-test-lib/issues/2054).

## Verification on the day of reporting (2026-12-07), rows 21 to 25

All with the agent off (`-Dprobe.agent=`), JDK 21.0.13, Windows 11. The four tests marked new assert the
invariant; the older tests of those probes only counted and printed.

| finding | released version, probe test | with the candidate patch |
|---|---|---|
| tinylog | `LostLinesProbeTest` (new) fails, 224 missing, 3,701 duplicated, 20 torn of 12,800 lines; a first run of 200 rounds x 15 lines ran out of its 300 s budget at round 159 with 1,973 missing, so the test was cut to 80 x 10; plain `Log` 198 missing, 4,451 duplicated, 5 torn of 48,000 | passes, 0, 0, 0 with `patch/RollingFileWriter.java` |
| Arrow | `AllocatorProbeTest` (new) fails, 7,455 of 750,000 fitting allocations refused; plain `SpuriousOom` 531,206 refused in 5 s | passes, 0 refused with `patch/.../Accountant.java` |
| Maven Resolver | `DeployProbeTest` (new, one local repository per round) fails, 200 of 240 versions missing, 57 deploys threw; plain `Deploy -DsharedLocal=true` 140 of 160 missing | passes, 0 and 0 with `patch/DefaultDeployer.java`. With a local repository per thread the patch does not help: 193 of 240 missing |
| HiveMQ client | `FailoverTest` fails, 5 of 40 publishes complete, `TimeoutException` on 3 threads in round 1 | passes, 40 of 40 with `patch/window.py` |
| Californium | `RegisterProbeTest` (new) fails, 3 of 500 observers stale; a first run of 1,000 rounds ran out of its 200 s budget at round 878 with 12 stale, so it was cut to 500 | passes, 0 of 500 with `patch/coap.py`, from an unsigned copy of `californium-core` (the signed jar refuses a patched class in its package) |

## Verification on the day of reporting (2026-12-07), rows 26 to 30

All with the agent off (`-Dprobe.agent=`), JDK 21.0.13, Windows 11.

| finding | released version, probe test | with the candidate patch |
|---|---|---|
| Milo | `ReconnectProbeTest` (new: three clients, one cut) fails, each client got the event after 21,974 to 21,975 ms; plain `Stall -Dtrials=2` 20,313 and 20,325 ms | passes, 93 ms for each client with `patch/drop_old_channel.py` |
| RSocket | `HalfOpenTest` fails, 0 of 4 requests answered within 15 s; plain `HalfOpen` request-response timed out while the server held the old socket | passes, 4 of 4 with `patch/replace_active.py` |
| r2dbc-pool, cancelled close | `CancelledCloseProbeTest` (new; `CancelledCloseTest` only counted) fails, 20 of 20 slots lost; plain `Stress G` 3 of 3 | passes, 0 of 20 with `patch/cancelled-close.diff` |
| r2dbc-pool, sync throw | `SyncThrowProbeTest` (new) fails, 20 of 20 slots lost; plain `Stress J` acquired=1 for good | passes, 0 of 20 with `patch/sync-throw.diff` |
| OpenFeign | `CancelDuringRetryProbeTest` (new; `FeignTest` did not reach the cancel) fails, 72 of 80 cancels still sent a request; plain `AsyncProbe -Dscenario=cancel` 1 hit at cancel, 2 after | passes, 0 of 80 with `patch/feign/AsynchronousMethodHandler.java` |

The r2dbc-pool diffs have CRLF line endings and the sources jar LF; apply them after `tr -d '\r'`.

## Verification on the day of reporting (2026-12-07), rows 31 to 35

All with the agent off (`-Dprobe.agent=`), JDK 21.0.13, Windows 11. Every test below is new in d26c1e0c4; the earlier tests for these findings only counted.

| finding | released version, probe test | with the candidate patch |
|---|---|---|
| sshj | `RekeyProbeTest` fails, 4 of 8 and then 3 of 8 downloads failed with `Timeout expired: 30000 MILLISECONDS` (340 s and 188 s) | passes, 8 of 8 in 10 s with `patch/sshj.py` |
| JanusGraph | `SchemaRaceProbeTest` fails, 349 of 400 `addVertex` calls refused | passes, 0 with `patch/sync-get-or-create.py` |
| Jersey | `SseBurstProbeTest` fails twice, 1 of 400 events received, 2 connections | passes, 400 on 1 connection with `probes/jersey-fix` (`BLOCKING` strategy) |
| async-http-client | `LateCancelProbeTest` fails, 2,000 of 2,000 handlers told `onThrowable` after `onCompleted` | passes, 0 with `patch/ahc.py` |
| Sentinel | `EarlyHalfOpenProbeTest` fails, 11 of 200 fresh breakers half open inside their 10 s window | passes, 0 with `patch/breaker.py order` |

Not filed this round: Helidon 27.0.2 (report 138) and SmallRye Fault Tolerance 7.1.1 (report 143), see below.

## Verification on the day of reporting (2026-12-07), rows 36 to 40

All with the agent off (`-Dprobe.agent=`), Windows 11; JDK 25.0.5 for Micronaut, 21.0.13 for the rest. Every test below is new in 8b13d1560.

| finding | released version, probe test | with the candidate patch |
|---|---|---|
| Micronaut | `RegisterSingletonProbeTest` fails, 7,562 of 16,000 `registerSingleton` calls threw `ConcurrentModificationException`, the same 7,562 beans missing | passes, 0 and 0 with `src/patched` `DefaultBeanDefinitionService` alone (`RefreshScope.java` moved aside for the run) |
| ShardingSphere | `KeyDupProbeTest` fails, 465 of 24,000 inserts rejected as a duplicate key | passes, 0 with `patch/SnowflakeKeyGenerateAlgorithm.diff` (state in statics, a diagnostic); the separate unsharded-routing errors stay (20 and 12) |
| Angus Mail | `IdleStopProbeTest` fails, 80 of 80 managers still running after `stop()` | passes, 0 with `IdleManager-stop.patch` |
| Prometheus | `ClearRaceProbeTest` fails, 36 `NullPointerException` and 2 of 1,000 counters lost every later `inc()` | passes, 0 and 0 with `patch/StatefulMetric.diff` |
| Jedis | `SubscribeProbeTest` fails, 169 of 400 channels on the server | passes, 400 with `JedisSafeAuthenticator-sendLock.diff` |

Checked and not filed: Quarkus ArC 4.0.1 (report 140). `ShutdownDuringCreationProbeTest` fails on 4.0.1 (39 of 40 rounds leak both beans) but also with the `src/fix` candidate (round 2 in each of 4 runs, a lookup that starts after the contexts are drained and before `running` is cleared), so it waits for a complete candidate.

## Verification on the day of reporting (2026-12-07), rows 41 to 45

All with the agent off (`-Dprobe.agent=`), Windows 11; JDK 25.0.5 for DataSketches (9.1.0 is built for 25), 21.0.13 for the rest. Every test below is new in 29ad277e8, and each candidate is committed as a diff in its probe's `patch/` directory.

| finding | released version, probe test | with the candidate patch |
|---|---|---|
| Quartz | `DeleteJobProbeTest` fails in 3 of 3 runs, 1, 1 and 4 of 1,200 `deleteJob` calls threw | passes in 3 of 3, 0 |
| Dropwizard Metrics | `CounterRemoveProbeTest` fails, 43 of 53,066 `counter(name)` calls threw | passes, 0 of 53,363 |
| Netty | `NewTimeoutInterruptProbeTest` fails, 396 of 400 interrupted callers lost the flag; the plain `netty-noagent` repro 50 of 50 | passes, 0 of 400 |
| DataSketches | `CompactWhileUpdatingProbeTest` fails, 6,242 and 6,114 of 7,200 `compact()` calls threw | passes in 2 of 2, 0 threw and 0 overcounted |
| Eclipse Collections | `ResizeInterruptProbeTest` fails, 18 and 19 of 800 interrupted threads lost the flag | passes in 2 of 2, 0; the jar is signed, so the patched run used an unsigned copy through `maven.test.dependency.excludes` and `maven.test.additionalClasspath` |

Commented, not filed: Jayway JsonPath 3.0.0 (report 15). The `LRUCache` drift is [json-path/JsonPath#470](https://github.com/json-path/JsonPath/issues/470), open since 2018, so the reproducer and candidate went there as [a comment](https://github.com/json-path/JsonPath/issues/470#issuecomment-7484499558): `PathCacheBoundProbeTest` fails with 186 of 300 rounds ending above `LRUCache(8)`'s limit (largest 13) and passes with `patch/LRUCache.diff` (0, largest 8).

## Verification on the day of reporting (2026-12-07), rows 46 to 50

All with the agent off (`-Dprobe.agent=`), JDK 21.0.13, Windows 11. Every test below is new in 86c9e9571, and each candidate is committed as a diff in its probe's `patch/` directory.

| finding | released version, probe test | with the candidate patch |
|---|---|---|
| HdrHistogram | `IntervalHistogramInterruptProbeTest` fails, 5,564 of 10,000 `getIntervalHistogram()` calls by an interrupted thread cleared the flag (report 05 had called the default path unaffected; `Recorder` uses `flipPhase(500000L)`, so it is not) | passes, 0 of 10,000 |
| JGroups | `SentCounterProbeTest` fails, the counter read 39,844 and 39,712 of 40,000 in 2 runs | passes, 40,000 in 1 run |
| Neo4j | `AvailabilityInterruptProbeTest` fails, 160 of 160 interrupted callers lost the flag | passes, 0 of 160 |
| Dropwizard reservoir | `ReservoirOverfillProbeTest` (16 threads, 2,000 rounds) fails, 6 and 1 rounds ended above size 4 (largest 15 and 8); an 8-thread 500-round draft caught 1 | passes in 2 of 2, 0 above and 0 below |
| Dubbo | `ActiveSlotInterruptProbeTest` fails, 26 and 23 of 40 interrupted calls completed with the flag cleared | passes in 3 of 3, all 40 failed with `RpcException`; an earlier draft of the test had a race in its own interrupter and saw 1 in 80 with the change |

## Verification on the day of reporting (2026-12-07), rows 51 to 55

All with the agent off (`-Dprobe.agent=`), JDK 21.0.13 (Micronaut: JDK 25.0.5), Windows 11. Every test below is new in 4198c0efd, and each candidate is committed as a diff in its probe's `patch/` directory. These are the second findings offered in the first issue to each project, now filed on their own.

| finding | released version, probe test | with the candidate patch |
|---|---|---|
| Wisp | `CancelWhileSchedulingProbeTest` fails, 137 and 101 of 2,000 cancels threw | passes in 2 of 2, 0 threw (`schedule` made `synchronized` only) |
| OpenFeign | `FirstCallClientsProbeTest` fails, 731 and 747 extra `HttpClient`s over 50 rounds of 16 first callers | passes in 4 of 4 (2 with the whole lookup locked, 2 with the posted double-checked version), 1 per round |
| Micronaut | `RefreshableFirstTouchProbeTest` fails, 750 extra targets and 750 extra `@PostConstruct` in each of 2 runs | passes in 2 of 2, 0 extra and no round without a target |
| Californium | `ConcurrentLargeGetProbeTest` fails, 15 of 20 async GETs heard nothing within 10 s, in each of 2 runs | passes in 2 of 2: the same 15 now get `onError` (the candidate reports the cancel; it does not stop it) |
| Sentinel | `StaleCallProbeTest` fails, 10 of 10 rounds closed by the earlier call | passes, 0 of 10 (`probe` half of `patch/breaker.py` only) |

## Verification on the day of reporting (2026-12-07), rows 56 to 60

All with the agent off (`-Dprobe.agent=`), JDK 21.0.13 (Helidon: JDK 27.0.1), Windows 11. The tests are new in 1a78fcc38 except `ConfigListenersProbeTest`, which was written on the day the Helidon finding was checked and not filed; each candidate is committed as a diff in its probe's `patch/` directory and was compiled on its own, one per run.

| finding | released version, probe test | with the candidate patch |
|---|---|---|
| Wisp shutdown | `CancelAcrossShutdownProbeTest` fails, 9 and 9 of 10 cancel promises never completed | passes in 2 of 2, 0 |
| Helidon context | `ContextSupplierLockProbeTest` fails twice: 10 and 10 of 10 registers waited 100 ms or more (up to 329 ms), and the self-registering supplier never returned | both pass in 2 of 2, 0 ms |
| Helidon client | `FailedRequestCompletionProbeTest` fails, 40 and 40 of 40 failed requests never completed `whenComplete()` | passes in 2 of 2, all 40 completed exceptionally |
| Helidon config | `ConfigListenersProbeTest` fails, 9,625 and 8,176 of 16,000 listeners never called | passes in 2 of 2, 0 (`CopyOnWriteArrayList`) |
| LangChain4j | `ConcurrentAddProbeTest` fails, 13,194 and 13,420 of 32,000 messages lost | passes in 2 of 2 with the `synchronized (lock)` part of upstream PR #7311 applied to 1.24.1 (the whole PR needs a helper 1.24.1 lacks) |

## Verification on the day of reporting (2026-12-07), rows 61 to 65

Each upstream fix PR was applied to the latest release and run through the probe's existing `@AsyncTest`, agent off (`-Dprobe.agent=`), JDK 21.0.13 (Spring Modulith: JDK 27.0.1), Windows 11. The diffs as run are in 35dc0b18a, one per probe under `patch/` (`pr<N>-on-<version>.diff`); the PR head was rechecked unchanged right before each comment.

| PR | released version, probe test | with the PR, 2 runs |
|---|---|---|
| spring-modulith#1972 (head 2e48e1f, core and JDBC parts) | `ResubmitProbeTest` fails, 16 and 7 of 400 events handled twice | passes, 0 and 0 |
| hollow#873 (head e513bdb) | `HollowProbeTest` fails, 62,815 and 62,775 of 70,000 `get` calls false, 0 of 500 ids held | passes, 0 false, 500 of 500 |
| sofa-jraft#1285 (head 52c19e6) | `RheaKvProbeTest` fails, 48 and 46 keys with several winners, 34 and 32 whose nodes differ | passes, 0 and 0 |
| mybatis-3#3961 (head 3ae852e) | `StaleCacheProbeTest` fails, 36 and 43 of 100 rounds with an old balance cached | passes, 0 and 0 |
| agroal#239 (head e8d46e6; the `ConnectionPool` hunk placed by hand, 3.3 lacks the request-boundaries check) | `AbandonedTransactionProbeTest` fails, 400 of 400 never-committed rows kept, twice with auto-commit on, once off | passes, 0 kept (on: 2 runs, off: 1) |

Also green with its fix and not posted yet: spring-integration#11880 (approved upstream already) on `LockCleanupProbeTest`, 4 and 2 double holders on 7.2.0, 0 with the PR; TuplDB f14cb10 (the maintainer's committed fix for row 3) on `TuplProbeTest`, fails on 1.9.1, passes with `Node.java` from that commit.

## Verification on the day of reporting (2026-12-07), rows 66 to 70

Agent off (`-Dprobe.agent=`), JDK 21.0.13 (Tupl: JDK 25.0.5.1), Windows 11. Tests and candidate diffs in f0b6d1b62 (`patch/` of each probe).

| finding | released version | with the candidate or PR |
|---|---|---|
| Moquette queue cap (`SessionQueueProbeTest`, `session_message_queue_size=1000`) | 720 of 2,000 acknowledged messages lost, twice | 0, twice (candidate: a setting, default 32, WARN on drop) |
| Moquette PR #1014 (`PacketIdProbeTest`) | 15 of 15 and 24 of 24 sessions never got the unacknowledged message | 0 of 24, twice |
| Tupl rollback and checkpoint (`CheckpointDuringRollbackProbeTest`) | `open()` hung in 2 of 40 and 8 of 100 rounds | 0 of 40, 0 of 100 |
| Spring Integration `tryLock` interrupt (`InterruptedTryLockProbeTest`) | 20 of 20 `CannotAcquireLockException`, flag false, twice | 20 of 20 `InterruptedException`, twice |
| Flyway retry interrupt (`InterruptedMigrateProbeTest`) | 5 of 5 ran on 7 to 8 s, flag false, twice | 5 of 5 stopped within 2 s, flag true, twice |

Held back: ShardingSphere 5.5.3 concurrent DDL (#2005). `DdlTest` completes 42 of 200 cycles on the release; the `ConcurrentSkipListMap` candidate for `MemoryRepository` gives 12 of 200 with `ArrayIndexOutOfBoundsException` elsewhere, so there is no candidate worth posting yet.

## Verification on the day of reporting (2026-12-07), rows 71 to 75

Agent off (`-Dprobe.agent=`), JDK 21.0.13, Windows 11. Tests and candidate diffs in 966ffab92 (`patch/` of each probe; ArC's candidate is `src/fix` via `-Pfix`).

| finding | released version | with the candidate |
|---|---|---|
| ArC (`ShutdownDuringCreationProbeTest`, asserts beans whose `@PostConstruct` began before `shutdown()`) | 76 never destroyed, twice | 0, twice; a lookup starting after `shutdown()` still leaks in 1 round per run on both, counted, not asserted |
| SmallRye breaker (`CircuitBreakerObserverTest`) | 2,064 of 23,585 and 1,286 of 24,635 notifications out of order | 0 of 27,982 and 0 of 29,042 |
| SSHD (`InterruptedWaitProbeTest`) | 16 of 16 waits returned with the flag cleared, twice | 16 of 16 kept it, twice |
| OpenNLP (`DownloadTest`) | 4 and 11 of 24 calls failed | 0 of 24, twice (first verified copy wins; an `ATOMIC_MOVE` over the existing file failed with `AccessDeniedException` on Windows) |
| Axon (`ClosedStreamsProbeTest`) | 400 of 400 closed streams reachable after GC, twice | 0 of 400, twice |

Not posted this round: SmallRye's timeout interrupt (#2018), which the asserting test did not reproduce (0 of 12,000 earlier); lmdbjava's double close (#1991), 2 of 90,000, too rare for a test that fails on every run.

## Next candidates

Highest severity first, from [reports/00-index.md](reports/00-index.md). Before posting, check the
upstream tracker again for a duplicate, the latest release for a fix, and rerun the reproducer.

- OpenJPA 4.2.0 (report 60, high): with the query cache on, a query can return and keep a value older than the caller's own commit; the window is confirmed by `regressions/openjpa`. OpenJPA takes issues in Apache Jira only (GitHub issues are off), so it needs an ASF Jira account and was skipped in the third round.
- Apache Cayenne (next by rank): also Jira only, skipped for the same reason.
- Eclipse RDF4J 6.1.0 (report 84): the `LmdbStore` reopen failure and the Windows hang are fixed in the 6.2.0 milestones, so they need no report unless 6.1.x gets a patch release.
- Cojen Tupl (report 89), defects 2 and 3: offered in [cojen/TuplDB#126](https://github.com/cojen/TuplDB/issues/126), file only if the maintainer wants them.
- From the 2026-12 sweep, high and confirmed by a patch, not yet reported: Moquette 0.17 and 0.18.2 (report 77, packet ids reused after a reconnect; sequential, a weaker `@AsyncTest` showcase), JeroMQ 0.6.0 finding 1 (report 95, a refused inproc bind takes the address; sequential), netty-socketio 2.0.14 finding 1 (report 94, the 51st packet of a poll is discarded; sequential), MBassador 1.3.2 (report 98, dormant project). Still offered and not filed on their own: HiveMQ finding 2 (the redelivery loop, in [hivemq-mqtt-client#887](https://github.com/hivemq/hivemq-mqtt-client/issues/887); needs a broker and a cut connection). The other offered findings were filed in round 11 (rows 51 to 55).
- Checked on 2026-12-07 and not filed: Helidon 27.0.2 (report 138, `Config.onChange` loses listeners): `ConfigListenersProbeTest` (JDK 27) fails on 27.0.2 with 6,849 of 16,000 listeners never called and passes with `-Ppatched`, but `ProviderImpl` on `main` (28. Filed after all in round 12 as a 27.x request (row 59), since 27.0.2 is the current release and the `main` copy still runs outside the lock.x) already adds under a lock and fires on `List.copyOf(listeners)`, so it is fixed there and unreleased; a backport request to 27.x is the only thing left to ask. SmallRye Fault Tolerance 7.1.1 (report 143): an asserting copy of `TimeoutRaceTest` saw 0 of 12,000 calls end in `InterruptedException` today, so it was deleted rather than posted; the plain-program counts (12 to 21 of 12,000) were not rerun. Spring Retry (report 106): the repository is archived. jboss-logmanager (report 115): GitHub issues are off.
- Still open from the sweep after round 10: lmdbjava 0.9.3 (report 132, double native close, 2 of 90,000; upstream #279 and PR #293 cover close protection, comment rather than file), Netflix Hollow (report 86, known upstream as PR #873), Spring Statemachine (report 68, archived), MBassador (report 98, dormant), JSch and Dubbo close-path interrupt catches (read, not provoked). Apache projects on Jira (Commons JCS, Configuration, Geode, Thrift, OpenNLP, CXF, Ivy, MINA, Qpid, TinkerPop) need an ASF Jira account.
- Known upstream, comment rather than file: Apache Ignite 3 ([IGNITE-24233](https://issues.apache.org/jira/browse/IGNITE-24233)), Spring Batch ([spring-batch#5397](https://github.com/spring-projects/spring-batch/issues/5397)).
