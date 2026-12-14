# Detector precision on real libraries: the async-findings reports

Measured 2026-12-09 for [#1942](https://github.com/PIsberg/async-test-lib/issues/1942). The
[corpus eval](corpus-eval.md) measures noise on subjects whose javadoc states a thread-safety
contract. This page measures it on the code the [async-findings](../../async-findings/README.md) hunt
probed: about 150 probe reports over widely used Java libraries, read by a person who decided for
each `VERDICT` and `FACT` report whether it was right. Those verdicts existed only as prose in the
reports. Here they are one row each, with the issue that fixed each wrong one, and the fixes are
rerun on the current build.

## Result

| Tier | Phase | Reports | Right | Benign | Wrong | Not determined | Precision | Floor |
|---|---|---|---|---|---|---|---|---|
| VERDICT | before | 63 | 16 | 13 | 25 | 9 | 30% | 25% |
| VERDICT | after | 39 | 16 | 13 | 1 | 9 | 53% | 41% |
| FACT | before | 35 | 20 | 2 | 8 | 5 | 73% | 63% |
| FACT | after | 29 | 21 | 2 | 1 | 5 | 96% | 79% |

- **Before** is what the reports saw: async-test-lib 1.14.x main builds for reports 01 to 24, 1.15.0
  from Maven Central for the rest.
- **After** is this repository at `40e0b42c7` (main plus PR #2070), and the 1.15.2 release for four
  [#2080](https://github.com/PIsberg/async-test-lib/issues/2080) rows. A wrong row drops out when the
  control that reproduced it no longer makes a `VERDICT` or `FACT` report on that build (it is
  silent, or regraded to `PROMPT`, which this table does not count), and turns right when the finding's text was
  corrected; see [What was rerun](#what-was-rerun).
- **Precision** is right over determined reports. A `VERDICT` says "the code is wrong", so a report
  on correct code that the reader called benign (an accurate pattern with no harm, almost always a
  memoizing cache) counts against it. A `FACT` says "this was observed; whether it is a bug is your
  call", so an accurate observation counts for it either way.
- **Floor** counts every report the reader could not settle as wrong.

So on real libraries a `VERDICT` was right 30% of the time when 1.15.0 shipped and 53% now; a
`FACT` 73% then and 96% now. The remaining `VERDICT` noise is two shapes. Thirteen reports are a
miss-only fill of a cache with fresh, equivalent values, still graded `VERDICT`
([#1693](https://github.com/PIsberg/async-test-lib/issues/1693), raised to P2 on this
measurement; graded `PROMPT` on the working build after the fix, not yet rerun here). Five were threads a class-scoped fixture stops in `@AfterAll`
([#2080](https://github.com/PIsberg/async-test-lib/issues/2080), filed from this measurement). Four of
them are rerun on the 1.15.2 release, which carries the fix: the jeromq, UnboundID, Ratis and Zipkin
probes report `ThreadLeakDetector` as `PROMPT`, so those rows drop out
([#2085](https://github.com/PIsberg/async-test-lib/issues/2085)). The Kafka Streams probe gave no valid
run (measured on Windows only: fields mode and the agent off both ran about 1,220 s, timed out a
round and failed two of the probe's own count assertions, without a `ThreadLeakDetector` line), so
its row still shows the measurement at `40e0b42c7`.
Fixing both would put the `VERDICT` row at 16 of 16 determined, which says more about how few
`VERDICT` reports the hunt recorded than about a 100% rate.

## What this sample is and is not

- **One row per probe, detector and tier.** A detector that printed 17 findings on one map in one
  probe is one row; a detector reported on the same probe in three runs is one row. The unit is "a
  report a user would have to read and judge", not a finding line.
- **Only reports a probe report names.** A row exists because the report's author wrote down the
  detector and its tier. A report the author skipped without comment is not in the sample, so the
  sample leans towards findings someone found worth a sentence.
- **Right is not always a failing repro.** Where the note says "read", the reader checked the source
  and did not provoke the failure. Where it names a control, a repro or a patch, the verdict was run.
- **Not determined stays not determined.** A report marked "not examined", "not traced" or "likely an
  artifact" is not guessed. The floor column is there for them.
- **After assumes a right row still fires.** That was rerun for four right rows (below) and held; the
  other right rows were not rerun.
- **`PROMPT` is out of scope.** `PROMPT` says "look here", not "this is wrong", and the reports
  rarely judged one.

## What was rerun

Each control is the smallest code that reproduced a report, copied out of
[async-findings/probes](../../async-findings/probes/) with only the async-test-lib version changed,
and run with `mvn -B test -Dtest=<control>` from `async-findings/precision-rerun.sh`. 1.15.0 is the
artifact on Maven Central (SHA-1 checked against Central); HEAD is `40e0b42c7` installed into an
isolated local repository. The #2080 controls were rerun on 2026-12-14 against the 1.15.2 release,
resolved from Maven Central into an empty local repository (SHA-1 of both jars checked against
Central): a repository that had installed this build would have served it under the same version.

| Control (probe) | Issue | Agent | At the report | 1.15.0 | HEAD |
|---|---|---|---|---|---|
| `E9DoWhileWaitTest` (controls) | [#1603](https://github.com/PIsberg/async-test-lib/issues/1603) | fields | FACT | silent | silent |
| `E20StoredInterruptTest` (controls) | [#1606](https://github.com/PIsberg/async-test-lib/issues/1606) | fields | FACT | silent | silent |
| `E23ConcurrentCyclicIteratorTest` (controls) | [#1599](https://github.com/PIsberg/async-test-lib/issues/1599) | fields | VERDICT | silent | silent |
| `E27ConfinedPropertiesIterationTest` (controls) | [#1608](https://github.com/PIsberg/async-test-lib/issues/1608) | fields | FACT | silent | silent |
| `JettyQtpProbeTest` (jetty) | [#1576](https://github.com/PIsberg/async-test-lib/issues/1576), [#1601](https://github.com/PIsberg/async-test-lib/issues/1601) | fields | VERDICT | silent | silent |
| `LatchIdempotentSignalControlTest` (controls-1150) | [#1767](https://github.com/PIsberg/async-test-lib/issues/1767) | fields | VERDICT | VERDICT | silent |
| `BackEdgeShapeControlTest` (sshd) | [#1725](https://github.com/PIsberg/async-test-lib/issues/1725) | fields | FACT | FACT | silent |
| `DiscardedFutureTest` (jdbi) | [#1735](https://github.com/PIsberg/async-test-lib/issues/1735) | fields | VERDICT | VERDICT on both the discarded-future twin and the bug | VERDICT on the bug only |
| `NeverCaughtTest` (nitrite) | [#1757](https://github.com/PIsberg/async-test-lib/issues/1757) | default | FACT "caught" | FACT "caught" | FACT "its method ran, whether or not an interrupt arrived" |
| `WrappedInterruptTest` (artemis) | [#1761](https://github.com/PIsberg/async-test-lib/issues/1761) | default | FACT | FACT | silent |
| `SneakyRethrowTest` (rheakv) | [#1821](https://github.com/PIsberg/async-test-lib/issues/1821) | default | FACT | FACT | silent |
| `BufferTwinTest`, `BufferTwinCtorTest` (californium) | [#1966](https://github.com/PIsberg/async-test-lib/issues/1966) | fields | VERDICT | VERDICT | silent |
| `DaemonTest` (sentinel) | [#1963](https://github.com/PIsberg/async-test-lib/issues/1963) | off | VERDICT | VERDICT | silent |
| `ClaimTest` (jeromq) | [#2080](https://github.com/PIsberg/async-test-lib/issues/2080) | fields | VERDICT | VERDICT | VERDICT; `PROMPT` on 1.15.2 |
| `LdapPoolProbeTest` (unboundid), `ClusterProbeTest` (ratis), `ReportTest` (zipkin-reporter) | [#2080](https://github.com/PIsberg/async-test-lib/issues/2080) | fields | VERDICT | VERDICT | VERDICT; `PROMPT` on 1.15.2 |
| `StreamsProbeTest` (kafkastreams) | [#2080](https://github.com/PIsberg/async-test-lib/issues/2080) | fields | VERDICT | VERDICT | VERDICT; no valid run on 1.15.2, fields or off ([#2085](https://github.com/PIsberg/async-test-lib/issues/2085)) |
| `MemoPlainControlTest` (E39), `MemoViaDefaultComputeControlTest` (E38) (controls-1150) | [#1693](https://github.com/PIsberg/async-test-lib/issues/1693) | fields | VERDICT | not run | VERDICT |

The first five were fixed before 1.15.0 shipped, which is why 1.15.0 is already silent; the reports
that drew them ran on 1.14.x main builds, and their committed logs show the finding.
[#1841](https://github.com/PIsberg/async-test-lib/issues/1841) (Ignite 2) and
[#1986](https://github.com/PIsberg/async-test-lib/issues/1986) (Chronicle Map, open) were not rerun:
the Ignite run takes minutes per round under fields mode, and #1986 has no fix to measure.

Recall, the other direction: four right rows were rerun on HEAD and still fire.

| Probe | Report | HEAD |
|---|---|---|
| `HdrRecorderDrainProbeTest` (hdr), with the probe's patched `WriterReaderPhaser` removed | InterruptMonitor, InterruptSwallowingDetector FACT on `flipPhase:247` | both FACT, same line; silent with the patch, on 1.15.0 and HEAD |
| `FlywayProbeTest` (flyway) | Interrupt detectors FACT on the retry sleeps | both FACT |
| `ShutdownTest` (wisp) | CompletableFutureCompletionLeakDetector VERDICT | VERDICT |
| `OrphanTest` (wisp) | NonAtomicConcurrentMapUpdateDetector VERDICT | VERDICT |

## Every report

The summary above is derived from this table by `AsyncFindingsPrecisionTableTest`, which fails when
a row changes and the summary does not. **After** is one of: `silent (measured)`, the control makes
no `VERDICT` or `FACT` report on the After build; `silent (closed, not rerun)`, the issue is closed and the probe was not rerun;
`right (measured)`; `same (measured)`; `same (open)`, the issue is still open; `same (not rerun)`.

| # | Report | Library | Detector | Tier | Outcome | Issue | After | Note |
|---|---|---|---|---|---|---|---|---|
| 1 | [index](../../async-findings/reports/00-index.md) | ConcurrentLinkedHashMap 1.4.2 | `ABAProblemDetector` | VERDICT | not determined |  | same (not rerun) | 1 of 3 runs; controls and reruns silent; source says no ABA possible |
| 2 | [index](../../async-findings/reports/00-index.md) | Commons JEXL 3.7.1 | `NonAtomicConcurrentMapUpdateDetector` | VERDICT | benign |  | same (not rerun) | memoizing parse cache: duplicate parse only |
| 3 | [index](../../async-findings/reports/00-index.md) | Joda-Time 2.15.1 | `NonAtomicConcurrentMapUpdateDetector` | VERDICT | benign |  | same (not rerun) | memoizing zone cache: duplicate load only |
| 4 | [index](../../async-findings/reports/00-index.md) | fastjson2 2.0.66 | `NonAtomicConcurrentMapUpdateDetector` | VERDICT | benign |  | same (not rerun) | per-class writer/reader cache: memoization |
| 5 | [index](../../async-findings/reports/00-index.md) | OkHttp 5.5.1 | `InterruptSwallowingDetector` | FACT | benign |  | same (not rerun) | TaskRunner coordinator treats an interrupt as cancel-all, deliberately |
| 6 | [index](../../async-findings/reports/00-index.md) | Commons Logging 1.4.0 | `NonAtomicConcurrentMapUpdateDetector` | VERDICT | benign |  | same (not rerun) | LogFactory.factories: duplicate build only |
| 7 | [01](../../async-findings/reports/01-commons-pool2.md) | commons-pool2 2.13.1 | `SpuriousWakeupDetector` | FACT | not determined |  | same (not rerun) | unresolved; source reading contradicts the wait claim |
| 8 | [03](../../async-findings/reports/03-jetty-qtp.md) | Jetty util 12.1.15 | `ThreadLeakDetector` | VERDICT | wrong | [#1576](https://github.com/PIsberg/async-test-lib/issues/1576) | silent (measured) | pool workers alive at run end by design; none outlive stop() |
| 9 | [03](../../async-findings/reports/03-jetty-qtp.md) | Jetty util 12.1.15 | `DaemonThreadHygieneDetector` | VERDICT | wrong | [#1601](https://github.com/PIsberg/async-test-lib/issues/1601) | silent (measured) | same workers, alive by design |
| 10 | [05](../../async-findings/reports/05-hdrhistogram.md) | HdrHistogram 2.2.2 | `InterruptSwallowingDetector` | FACT | right | [#1874](https://github.com/PIsberg/async-test-lib/issues/1874) | right (measured) | WriterReaderPhaser.flipPhase drops the interrupt; failing repro |
| 11 | [09](../../async-findings/reports/09-cache2k.md) | cache2k 2.6.1 | `SpuriousWakeupDetector` | FACT | wrong | [#1603](https://github.com/PIsberg/async-test-lib/issues/1603) | silent (measured) | guarded do/while flagged; 3 controls reproduce the FP |
| 12 | [12](../../async-findings/reports/12-eclipse-collections.md) | Eclipse Collections 13.0.0 | `InterruptSwallowingDetector` | FACT | right | [#1878](https://github.com/PIsberg/async-test-lib/issues/1878) | same (not rerun) | ResizeContainer.waitForAllResizers swallows; no-agent repro 3 of 3 |
| 13 | [14](../../async-findings/reports/14-xstream.md) | XStream 1.4.21 | `NonAtomicConcurrentMapUpdateDetector` | VERDICT | benign |  | same (not rerun) | CachingMapper class cache: memoization |
| 14 | [15](../../async-findings/reports/15-jsonpath.md) | Jayway JsonPath 3.0.0 | `NonAtomicConcurrentMapUpdateDetector` | VERDICT | right | [#1879](https://github.com/PIsberg/async-test-lib/issues/1879) | same (not rerun) | size-then-remove pointed at the LRUCache overflow before the sharper probe proved it |
| 15 | [16](../../async-findings/reports/16-tomcat-jdbc-agent-peek.md) | c3p0 0.15.1 | `InterruptSwallowingDetector` | FACT | right |  | same (not rerun) | runWithContextClassLoaderAndPrivileges logs and drops the interrupt; read, not reproduced; non-default settings only |
| 16 | [16](../../async-findings/reports/16-tomcat-jdbc-agent-peek.md) | tomcat-jdbc 11.0.29 | `InterruptSwallowingDetector` | FACT | wrong | [#1606](https://github.com/PIsberg/async-test-lib/issues/1606) | silent (measured) | FairBlockingQueue.poll stores the exception and rethrows later; control E20 |
| 17 | [19](../../async-findings/reports/19-netty-wheel-timer.md) | Netty 4.2.21 HashedWheelTimer | `InterruptSwallowingDetector` | FACT | right | [#1881](https://github.com/PIsberg/async-test-lib/issues/1881) | same (not rerun) | start:372 clears the caller flag, 50 of 50 without agent (waitForNextTick:613 in the same report is deliberate) |
| 18 | [19](../../async-findings/reports/19-netty-wheel-timer.md) | Netty 4.2.21 HashedWheelTimer | `DaemonThreadHygieneDetector` | VERDICT | wrong | [#1601](https://github.com/PIsberg/async-test-lib/issues/1601) | silent (measured) | worker stopped in @AfterEach, which runs after analysis; non-daemon by design |
| 19 | [20](../../async-findings/reports/20-quartz-vertx.md) | Vert.x 5.2.3 | `SharedIteratorDetector` | VERDICT | wrong | [#1599](https://github.com/PIsberg/async-test-lib/issues/1599) | silent (measured) | ConcurrentCyclicSequence is a lock-free iterator built for sharing; control E23 |
| 20 | [21](../../async-findings/reports/21-eventbus-pooled-handoff.md) | greenrobot EventBus 3.3.1 | `NonAtomicConcurrentMapUpdateDetector` | VERDICT | benign |  | same (not rerun) | METHOD_CACHE memoization |
| 21 | [23](../../async-findings/reports/23-typesafe-confined-iteration.md) | Netflix Hystrix 1.5.18 | `NonAtomicConcurrentMapUpdateDetector` | VERDICT | benign |  | same (not rerun) | commandContainsFallback memoization |
| 22 | [23](../../async-findings/reports/23-typesafe-confined-iteration.md) | Typesafe Config 1.4.10 | `SynchronizedCollectionIterationDetector` | FACT | wrong | [#1608](https://github.com/PIsberg/async-test-lib/issues/1608) | silent (measured) | iteration of a private Properties copy; E27 vs E25 |
| 23 | [31](../../async-findings/reports/31-groovy-avro.md) | Apache Avro 1.12.2 | `NonAtomicConcurrentMapUpdateDetector` | VERDICT | benign |  | same (not rerun) | FastReaderBuilder readerCache: accurate, value locked before use; E38/E39 |
| 24 | [35](../../async-findings/reports/35-mina-textline-encoder.md) | Apache MINA 2.2.10 | `SharedCharsetCoderDetector` | VERDICT | right |  | same (not rerun) | named the shared CharsetEncoder; 3 to 8 lines lost in 3 of 3 agent-free runs |
| 25 | [35](../../async-findings/reports/35-mina-textline-encoder.md) | Apache MINA 2.2.10 | `NonAtomicConcurrentMapUpdateDetector` | VERDICT | not determined |  | same (not rerun) | encoder attribute; not followed up |
| 26 | [41](../../async-findings/reports/41-sqlite-derby.md) | Apache Derby 10.17.1.0 | `LockLeakDetector` | VERDICT | not determined |  | same (not rerun) | 5 ReentrantLocks held by finished workers; lock not identified |
| 27 | [41](../../async-findings/reports/41-sqlite-derby.md) | Apache Derby 10.17.1.0 | `InterruptSwallowingDetector` | FACT | not determined |  | same (not rerun) | ActiveLock.waitForGrant:121; read, not traced |
| 28 | [44](../../async-findings/reports/44-mybatis-xmlsec.md) | MyBatis 3.6.0 | `NonAtomicConcurrentMapUpdateDetector` | VERDICT | benign | [#1693](https://github.com/PIsberg/async-test-lib/issues/1693) | same (measured) | OgnlCache.parseExpression memoization |
| 29 | [45](../../async-findings/reports/45-unboundid-sshd.md) | Apache MINA SSHD 2.20.1 | `InterruptSwallowingDetector` | FACT | right | [#1889](https://github.com/PIsberg/async-test-lib/issues/1889) | same (not rerun) | ClientChannel.waitFor drops the interrupt; 5 of 5 without agent |
| 30 | [45](../../async-findings/reports/45-unboundid-sshd.md) | Apache MINA SSHD 2.20.1 | `SpuriousWakeupDetector` | FACT | wrong | [#1725](https://github.com/PIsberg/async-test-lib/issues/1725) | silent (measured) | guarded wait loop whose back edge tests the deadline |
| 31 | [45](../../async-findings/reports/45-unboundid-sshd.md) | UnboundID LDAP SDK 7.0.6 | `ThreadLeakDetector` | VERDICT | wrong | [#2080](https://github.com/PIsberg/async-test-lib/issues/2080) | silent (measured) | class-scoped pool closed in @AfterAll; detector looks after @AfterEach; 1.15.2 grades it `PROMPT` (#2085) |
| 32 | [46](../../async-findings/reports/46-spring-security-tink.md) | Spring Security | `NonAtomicConcurrentMapUpdateDetector` | VERDICT | right |  | same (not rerun) | SessionRegistryImpl: probe mock sessions shared ids; detector right about what it saw |
| 33 | [49](../../async-findings/reports/49-hibernate-jdbi.md) | Jdbi 3.55.0 | `CompletableFutureCompletionLeakDetector` | VERDICT | wrong | [#1735](https://github.com/PIsberg/async-test-lib/issues/1735) | silent (measured) | futures that lost a putIfAbsent race and were never visible |
| 34 | [49](../../async-findings/reports/49-hibernate-jdbi.md) | Hibernate ORM 7.4.17 | `NonAtomicConcurrentMapUpdateDetector` | VERDICT | benign | [#1693](https://github.com/PIsberg/async-test-lib/issues/1693) | same (measured) | HQL interpretation cache memoization |
| 35 | [50](../../async-findings/reports/50-narayana-jobrunr.md) | Narayana | `ThreadLeakDetector` | VERDICT | wrong | [#1963](https://github.com/PIsberg/async-test-lib/issues/1963) | silent (measured) | Transaction Reaper and listener kept for the JVM by design |
| 36 | [50](../../async-findings/reports/50-narayana-jobrunr.md) | Narayana | `SynchronizedCollectionIterationDetector` | FACT | not determined |  | same (not rerun) | 514 entries with no location |
| 37 | [51](../../async-findings/reports/51-fory-flyway.md) | Flyway 13.13.0 | `InterruptSwallowingDetector` | FACT | right | [#1891](https://github.com/PIsberg/async-test-lib/issues/1891) | right (measured) | schema creation retries swallow interrupts; reproduced without agent |
| 38 | [54](../../async-findings/reports/54-nitrite-eclipsestore.md) | Nitrite 5.4.2 | `InterruptMonitor` | FACT | wrong | [#1757](https://github.com/PIsberg/async-test-lib/issues/1757) | right (measured) | reports a catch at a handler that never ran |
| 39 | [54](../../async-findings/reports/54-nitrite-eclipsestore.md) | Nitrite 5.4.2 | `InterruptSwallowingDetector` | FACT | right |  | same (not rerun) | SnowflakeIdGenerator.getId:92 empty catch (handler never ran) |
| 40 | [56](../../async-findings/reports/56-artemis-zookeeper.md) | ActiveMQ Artemis | `InterruptSwallowingDetector` | FACT | wrong | [#1761](https://github.com/PIsberg/async-test-lib/issues/1761) | silent (measured) | InVMConnection.write:248 wraps and rethrows |
| 41 | [58](../../async-findings/reports/58-eclipselink-activemq.md) | EclipseLink 5.0.2 | `NonAtomicConcurrentMapUpdateDetector` | VERDICT | benign | [#1693](https://github.com/PIsberg/async-test-lib/issues/1693) | same (measured) | statement cache fill of fresh objects |
| 42 | [58](../../async-findings/reports/58-eclipselink-activemq.md) | EclipseLink 5.0.2 | `InterruptSwallowingDetector` | FACT | right |  | same (not rerun) | acquireWithWait and two more: none restores the flag (read) |
| 43 | [58](../../async-findings/reports/58-eclipselink-activemq.md) | ActiveMQ Classic 6.4.0 | `InterruptMonitor` | FACT | right |  | same (not rerun) | waitForRedeliveries breaks without restoring (read) |
| 44 | [58](../../async-findings/reports/58-eclipselink-activemq.md) | ActiveMQ Classic 6.4.0 | `SpuriousWakeupDetector` | FACT | not determined |  | same (not rerun) | waiting code not identified |
| 45 | [58](../../async-findings/reports/58-eclipselink-activemq.md) | ActiveMQ Classic 6.4.0 | `LatchMisuseDetector` | VERDICT | wrong | [#1767](https://github.com/PIsberg/async-test-lib/issues/1767) | silent (measured) | repeated countDown() past zero is permitted |
| 46 | [59](../../async-findings/reports/59-weld-undertow.md) | Weld | `SleepInLockDetector` | VERDICT | right |  | same (not rerun) | probe sleeps under Weld creation lock |
| 47 | [61](../../async-findings/reports/61-spring-batch-spring-integration.md) | Spring Integration | `SleepInLockDetector` | VERDICT | right |  | same (not rerun) | probe sleeps while holding the lock |
| 48 | [63](../../async-findings/reports/63-ebean-arcadedb.md) | Ebean | `NonAtomicConcurrentMapUpdateDetector` | VERDICT | benign | [#1693](https://github.com/PIsberg/async-test-lib/issues/1693) | same (measured) | queryPlanCache miss fill |
| 49 | [66](../../async-findings/reports/66-datanucleus.md) | DataNucleus | `SharedDecimalFormatDetector` | VERDICT | right |  | same (not rerun) | Localiser formats shared MessageFormat unsynchronized (read) |
| 50 | [66](../../async-findings/reports/66-datanucleus.md) | DataNucleus | `NonAtomicConcurrentMapUpdateDetector` | VERDICT | not determined |  | same (not rerun) | not examined |
| 51 | [67](../../async-findings/reports/67-ratis.md) | Apache Ratis | `CompletableFutureCompletionLeakDetector` | VERDICT | wrong | [#1735](https://github.com/PIsberg/async-test-lib/issues/1735) | silent (measured) | 1201 replyFutures nobody waits on |
| 52 | [67](../../async-findings/reports/67-ratis.md) | Apache Ratis | `ThreadLeakDetector` | VERDICT | wrong | [#2080](https://github.com/PIsberg/async-test-lib/issues/2080) | silent (measured) | JvmPauseMonitor threads running on purpose until @AfterAll; 1.15.2 grades it `PROMPT` (#2085) |
| 53 | [70](../../async-findings/reports/70-redisson.md) | Redisson 4.8.0 | `SemaphoreMisuseDetector` | VERDICT | not determined |  | same (not rerun) | pool permits at the @AfterAll snapshot; likely jedis-mock artifact |
| 54 | [70](../../async-findings/reports/70-redisson.md) | Redisson 4.8.0 | `CompletableFutureCompletionLeakDetector` | VERDICT | not determined |  | same (not rerun) | 222 pub/sub futures; likely jedis-mock artifact |
| 55 | [70](../../async-findings/reports/70-redisson.md) | Redisson 4.8.0 | `InterruptSwallowingDetector` | FACT | benign |  | same (not rerun) | RedissonLock.lock absorbs the interrupt as Lock.lock() specifies |
| 56 | [74](../../async-findings/reports/74-jgit.md) | JGit | `InterruptMonitor` | FACT | right | [#1757](https://github.com/PIsberg/async-test-lib/issues/1757) | same (not rerun) | FileUtils.delete:219 ignores it (source); "caught" wording for an unrun handler |
| 57 | [78](../../async-findings/reports/78-orientdb.md) | OrientDB | `InterruptMonitor` | FACT | right |  | same (not rerun) | CASDiskWriteAheadLog.log:952 logs and keeps waiting (read) |
| 58 | [79](../../async-findings/reports/79-rheakv.md) | SOFAJRaft RheaKV 1.4.1 | `InterruptMonitor` | FACT | wrong | [#1821](https://github.com/PIsberg/async-test-lib/issues/1821) | silent (measured) | catch that rethrows through a helper |
| 59 | [80](../../async-findings/reports/80-ignite3.md) | Apache Ignite 3 | `CompletableFutureCompletionLeakDetector` | VERDICT | wrong | [#1735](https://github.com/PIsberg/async-test-lib/issues/1735) | silent (measured) | per-transaction futures completed only if a commit waits |
| 60 | [81](../../async-findings/reports/81-rocketmq.md) | Apache RocketMQ | `InterruptMonitor` | FACT | right |  | same (not rerun) | MQClientInstance:1017 only logs (read) |
| 61 | [82](../../async-findings/reports/82-paimon.md) | Apache Paimon | `NonAtomicConcurrentMapUpdateDetector` | VERDICT | not determined |  | same (not rerun) | shaded Parquet codec cache; source not read |
| 62 | [82](../../async-findings/reports/82-paimon.md) | Apache Paimon | `VirtualThreadPinningDetector` | FACT | not determined |  | same (not rerun) | 3 pinned virtual threads; not traced |
| 63 | [95](../../async-findings/reports/95-jeromq.md) | JeroMQ | `ThreadLeakDetector` | VERDICT | wrong | [#2080](https://github.com/PIsberg/async-test-lib/issues/2080) | silent (measured) | iothread and reaper alive until @AfterAll closes the static context; 1.15.2 grades it `PROMPT` (#2085) |
| 64 | [96](../../async-findings/reports/96-sentinel.md) | Alibaba Sentinel 1.8.10 | `ThreadLeakDetector` | VERDICT | wrong | [#1963](https://github.com/PIsberg/async-test-lib/issues/1963) | silent (measured) | leak on a static daemon thread |
| 65 | [97](../../async-findings/reports/97-wisp.md) | Wisp 2.5.0 | `CompletableFutureCompletionLeakDetector` | VERDICT | right |  | right (measured) | cancel promise never completes (finding 1); silent on the patch |
| 66 | [97](../../async-findings/reports/97-wisp.md) | Wisp 2.5.0 | `NonAtomicConcurrentMapUpdateDetector` | VERDICT | right |  | right (measured) | get-then-remove loses a scheduled job (finding 2); silent on the patch |
| 67 | [99](../../async-findings/reports/99-californium.md) | Eclipse Californium 3.14.0 | `SharedByteBufferDetector` | VERDICT | wrong | [#1966](https://github.com/PIsberg/async-test-lib/issues/1966) | silent (measured) | a correct buffer |
| 68 | [99](../../async-findings/reports/99-californium.md) | Eclipse Californium 3.14.0 | `ThreadLeakDetector` | VERDICT | wrong | [#1963](https://github.com/PIsberg/async-test-lib/issues/1963) | silent (measured) | lazily started daemon network threads |
| 69 | [99](../../async-findings/reports/99-californium.md) | Eclipse Californium 3.14.0 | `LatchMisuseDetector` | VERDICT | wrong | [#1767](https://github.com/PIsberg/async-test-lib/issues/1767) | silent (measured) | probe latch counted down once per notification |
| 70 | [114](../../async-findings/reports/114-tinylog.md) | tinylog | `SynchronizedNonFinalDetector` | VERDICT | right | [#1976](https://github.com/PIsberg/async-test-lib/issues/1976) | same (not rerun) | RollingFileWriter.writer replaced under its own monitor: the defect |
| 71 | [115](../../async-findings/reports/115-jboss-logmanager.md) | JBoss LogManager | `ThreadLeakDetector` | VERDICT | not determined |  | same (not rerun) | not examined |
| 72 | [117](../../async-findings/reports/117-zipkin-reporter.md) | Zipkin Reporter | `ThreadLeakDetector` | VERDICT | wrong | [#2080](https://github.com/PIsberg/async-test-lib/issues/2080) | silent (measured) | flusher thread running at test end by design; 1.15.2 grades it `PROMPT` (#2085) |
| 73 | [121](../../async-findings/reports/121-dnsjava.md) | dnsjava | `ThreadLeakDetector` | VERDICT | wrong | [#1963](https://github.com/PIsberg/async-test-lib/issues/1963) | silent (measured) | lazily started NIO selector thread kept by design |
| 74 | [125](../../async-findings/reports/125-okio.md) | Okio | `ThreadLeakDetector` | VERDICT | wrong | [#1963](https://github.com/PIsberg/async-test-lib/issues/1963) | silent (measured) | lazily started watchdog daemon |
| 75 | [126](../../async-findings/reports/126-jsch.md) | JSch 2.28.9 | `InterruptSwallowingDetector` | FACT | right |  | same (not rerun) | Session.write:1888 and sendChannelOpen:821 empty catches (read) |
| 76 | [128](../../async-findings/reports/128-chroniclemap.md) | Chronicle Map 2026.2 | `LockLeakDetector` | FACT | wrong | [#1986](https://github.com/PIsberg/async-test-lib/issues/1986) | same (open) | a lock released by ctx.close() |
| 77 | [130](../../async-findings/reports/130-neo4j.md) | Neo4j | `InterruptSwallowingDetector` | FACT | right | [#1990](https://github.com/PIsberg/async-test-lib/issues/1990) | same (not rerun) | fields mode named the interrupt catch |
| 78 | [130](../../async-findings/reports/130-neo4j.md) | Neo4j | `CompletableFutureCompletionLeakDetector` | VERDICT | wrong | [#1735](https://github.com/PIsberg/async-test-lib/issues/1735) | silent (measured) | never-published future reported as a leak (fixed on main after 1.15.0) |
| 79 | [130](../../async-findings/reports/130-neo4j.md) | Neo4j | `NonAtomicConcurrentMapUpdateDetector` | VERDICT | not determined |  | same (not rerun) | 5 maps, owner not identified |
| 80 | [131](../../async-findings/reports/131-kafkastreams.md) | Kafka Streams | `ThreadLeakDetector` | VERDICT | wrong | [#2080](https://github.com/PIsberg/async-test-lib/issues/2080) | same (measured) | fixture StreamThreads alive at run end by design; no valid run on 1.15.2 (#2085) |
| 81 | [134](../../async-findings/reports/134-cxf.md) | Apache CXF | `InterruptSwallowingDetector` | FACT | right |  | same (not rerun) | waitForResponseCode:700 and setupConnection:482 (read) |
| 82 | [134](../../async-findings/reports/134-cxf.md) | Apache CXF | `NonAtomicConcurrentMapUpdateDetector` | VERDICT | benign | [#1693](https://github.com/PIsberg/async-test-lib/issues/1693) | same (measured) | URITemplate cache filled with equal fresh templates |
| 83 | [135](../../async-findings/reports/135-solr.md) | Apache Solr | `InterruptSwallowingDetector` | FACT | right | [#1996](https://github.com/PIsberg/async-test-lib/issues/1996) | same (not rerun) | all four lost-interrupt catches |
| 84 | [137](../../async-findings/reports/137-micronaut.md) | Micronaut | `SleepInLockDetector` | VERDICT | right |  | same (not rerun) | patch holds a monitor across a 1 ms sleep: expected |
| 85 | [138](../../async-findings/reports/138-helidon.md) | Helidon | `LockUpgradeDeadlockDetector` | FACT | right |  | same (not rerun) | read-write lock upgrade in the defect 2 path |
| 86 | [138](../../async-findings/reports/138-helidon.md) | Helidon | `CompletableFutureCompletionLeakDetector` | VERDICT | right |  | same (not rerun) | 181 uncompleted futures: defect 3 |
| 87 | [139](../../async-findings/reports/139-dubbo.md) | Apache Dubbo 3.3 | `InterruptSwallowingDetector` | FACT | right | [#2012](https://github.com/PIsberg/async-test-lib/issues/2012) | same (not rerun) | ActiveLimitFilter loses the interrupt |
| 88 | [139](../../async-findings/reports/139-dubbo.md) | Apache Dubbo 3.3 | `ThreadLeakDetector` | VERDICT | wrong | [#1963](https://github.com/PIsberg/async-test-lib/issues/1963) | silent (measured) | lazily started daemon timeout thread |
| 89 | [141](../../async-findings/reports/141-ignite2.md) | Apache Ignite 2 | `SemaphoreMisuseDetector` | VERDICT | wrong | [#1841](https://github.com/PIsberg/async-test-lib/issues/1841) | silent (closed, not rerun) | internal semaphore called a leak at the round timeout |
| 90 | [143](../../async-findings/reports/143-smallryeft.md) | SmallRye Fault Tolerance 7.1.1 | `InterruptSwallowingDetector` | FACT | right |  | same (not rerun) | FutureImpl.awaitBlocking:123, the swallow behind defect 1 |
| 91 | [143](../../async-findings/reports/143-smallryeft.md) | SmallRye Fault Tolerance 7.1.1 | `ThreadLeakDetector` | VERDICT | wrong | [#1963](https://github.com/PIsberg/async-test-lib/issues/1963) | silent (measured) | process-wide timer thread |
| 92 | [143](../../async-findings/reports/143-smallryeft.md) | SmallRye Fault Tolerance 7.1.1 | `DaemonThreadHygieneDetector` | VERDICT | wrong | [#1963](https://github.com/PIsberg/async-test-lib/issues/1963) | silent (measured) | process-wide timer thread |
| 93 | [144](../../async-findings/reports/144-calcite.md) | Apache Calcite / Avatica | `NonAtomicConcurrentMapUpdateDetector` | VERDICT | right |  | same (not rerun) | statementMap race, consequence of the duplicate-id defect |
| 94 | [145](../../async-findings/reports/145-feign.md) | Feign | `NonAtomicConcurrentMapUpdateDetector` | VERDICT | right | [#2026](https://github.com/PIsberg/async-test-lib/issues/2026) | same (not rerun) | found the Http2Client defect |
| 95 | [145](../../async-findings/reports/145-feign.md) | Feign | `CompletableFutureBlockingCallbackDetector` | FACT | right | [#2025](https://github.com/PIsberg/async-test-lib/issues/2025) | same (not rerun) | the blocking retry sleep |
| 96 | [146](../../async-findings/reports/146-jakartamail.md) | Jakarta Mail | `ThreadLeakDetector` | VERDICT | right |  | same (not rerun) | 80 idle threads still running after stop(): the defect |
| 97 | [151](../../async-findings/reports/151-thrift.md) | Apache Thrift 0.25.0 | `CountDownLatchDetector` | VERDICT | right |  | same (not rerun) | latch never counted down because serve() cannot be stopped |
| 98 | [151](../../async-findings/reports/151-thrift.md) | Apache Thrift 0.25.0 | `ThreadLeakDetector` | VERDICT | right |  | same (not rerun) | serve thread spinning in accept(): the defect |

## How to add a row

When a probe report names a `VERDICT` or `FACT` report, add its row here with the outcome the
report reached, and run `AsyncFindingsPrecisionTableTest`: it prints the summary table the rows now
give. When an issue fixes a wrong row, rerun its control on the fixed build and, when it makes no `VERDICT` or
`FACT` report there, change **After** to `silent (measured)`.
