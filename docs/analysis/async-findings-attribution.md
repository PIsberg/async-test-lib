# How the async-findings defects are caught: the attribution scorecard

Measured 2026-12-09 for [#1937](https://github.com/PIsberg/async-test-lib/issues/1937). The
[async-findings](../../async-findings/README.md) hunt filed 94 defects with label `async-finding`, and
"found with async-test-lib" can be read as "a detector found it". For most of them that is not what
happened: async-test-lib supplied the contention, the rendezvous and the report, and an assertion
the probe's author wrote caught the bug. This page counts which, so the claim stays the size of the
evidence.

## Pinned tests

Every finding pinned by a test, in [corpus-eval](corpus-eval.md#async-findings-pinned-one-test-each)
or in an isolated build under [async-findings/regressions](../../async-findings/README.md), declares
how its test catches it in a `// caught-by` line after the test file's `package` line, such as
`// caught-by #1874: DETECTOR InterruptMonitor`. `AsyncFindingsAttributionTest` reads those lines,
fails a pinned test that has none, and derives the table below and the row table at the end.

| Kind | Means |
|---|---|
| `DETECTOR` | the test asserts that a detector reports the defect |
| `SPEC` | a ready-made check fails it: `SequentialSpec.winners`, `cleanLoans`, `latestWrite`, `RunOutcomes.assertRunAtMostOnce`, `assertAcknowledgedApplied`, `assertNotCalledBackAfterCancel`, `assertStateOrder`, `injectInterrupts`, `AsyncAssert.assertDeliveryRecovers`, `AsyncAssert.assertSettles` |
| `INVARIANT` | an assertion the test's author wrote fails it |
| `EXCEPTION` | the library throws in the body and the run fails, with no check written |
| `MISS` | the test pins that the defect happens and no detector reports it |

| Caught by | Tests | Findings |
|---|---|---|
| DETECTOR | 11 | 9 |
| SPEC | 20 | 20 |
| INVARIANT | 62 | 61 |
| EXCEPTION | 4 | 4 |
| MISS | 2 | 1 |
| all | 99 | 94 |

Five findings have two tests each, so 99 tests pin 94 findings: #1884 (both `MISS`, on DataSketches
7.0.1 and 9.1.0), #1894 (both `INVARIANT`), #1915 (one `INVARIANT`, one `SPEC`), and #1885 and #1886, each pinned both as an agent pair in `Corpus` and as a
defect test (`AgentPairLibraryDefectTest`) the usefulness comparison runs (#2083). The per-kind
findings add up to 95 because #1915 counts under both `INVARIANT` and `SPEC`. Read as a whole:

- **Detectors catch 9 of 94 pinned findings.** Five are lost interrupts (HdrHistogram, Eclipse
  Collections, Netty, MINA SSHD, Flyway); the other four are shared state: Velocity's and Camel's in
  corpus-eval, and MINA's encoder (`SHARED_CHARSET_CODER`) and JGroups' counter
  (`ATOMICITY_VIOLATIONS`) in the agent pairs.
- **Ready-made checks catch 20.** Fifteen are defects that #1938, #1939, #1940, #1941, #1719, #1971 or
  #2023 turned from a hand-written assertion into a spec call. Three are reconnect
  defects, pinned over a `LoopbackLink` when their builds were added: Milo's delay (#1948) and
  RSocket's stalled resume (#1953) with `AsyncAssert.assertDeliveryRecovers`, and the HiveMQ
  client's redelivery loop (#1951) with `AsyncAssert.assertSettles`. The other two are lost interrupts, Solr's commit
  (#1996) and Dubbo's `ActiveLimitFilter` (#2012), that #2081 moved from a hand-built interrupter
  to `injectInterrupts(true)` (#2041). Neo4j's (#1990) stays `INVARIANT`: its `beginTx()` throws
  with the flag cleared, and `injectInterrupts` counts any exception as the interrupt passed on.
  Since 1.17.0 a body can judge such a call itself with `AsyncTestContext.interruptInjected()`
  (#2078); the pinned test has not been moved.
- **The author's own assertion catches 61 findings,** and the library throwing catches 4 more. That is
  the product too: the run puts the threads in the window, and the check is a line of the test. It
  is not a detector finding, and the README says so.
- **One is a recorded miss:** DataSketches' `compact()` throws while writers update and no detector
  reports it (`LibraryDefectKnownMissTest` on 7.0.1, `CompactWhileWritingTest` on 9.1.0).

Not pinned: #1910 and #1912 (Moquette 0.18, which is not on Maven Central) and #1935 (Cojen Tupl
online snapshots during compaction, no test yet). All three are open.

## How the first signal arrived

The issue that asked for this page counted the first signal for the 62 findings filed by then, from
the inventory written while filing them. This is read, not gated:

| First signal | Findings |
|---|---|
| a detector | 9 (#1874, #1878, #1881, #1889, #1891, #1926, #1879, #1914, #1913; six of them lost interrupts) |
| `OperationHistory`, after the fact | 2 (#1887, #1888) |
| a detector on the same site as the invariant | 2 (#1875, #1877) |
| the probe author's own invariant | 49 |

The two counts agree on the shape: detectors name few of the defects the library helps find, and
nearly all of those few are lost interrupts.

## How a row moves

When a detector or a ready-made check takes over an `INVARIANT` row, change the test so it asserts
on the new catch and change its `caught-by` line; the test fails until this page is regenerated
from its message. A detector that stops reporting a `DETECTOR` row fails the test itself, because the
test asserts the finding. `@AsyncTest(injectInterrupts = true)` (#2041) took over Solr's and Dubbo's
lost interrupts (#2081); the other interrupt regressions assert a consequence it does not check, or,
like Neo4j's, throw an exception it counts as the interrupt passed on (#2078). `perturb` (#2042) is
the next candidate.

## Every pinned test

| Finding | Build | Test | Caught by | How |
|---|---|---|---|---|
| #1874 | corpus-eval | `InterruptSwallowingLibraryDefectTest` | DETECTOR | InterruptMonitor |
| #1875 | regressions/dropwizard-metrics | `ReservoirBoundTest` | INVARIANT |  |
| #1876 | corpus-eval | `CommonsJcsLibraryDefectTest` | SPEC | SequentialSpec.winners |
| #1877 | corpus-eval | `CommonsConfigurationLibraryDefectTest` | EXCEPTION | getList throws ConcurrentModificationException |
| #1878 | corpus-eval | `InterruptSwallowingLibraryDefectTest` | DETECTOR | InterruptMonitor |
| #1879 | corpus-eval | `CacheLimitLibraryDefectTest` | INVARIANT | the cache holds no more than its limit after the run |
| #1880 | corpus-eval | `PrometheusClientLibraryDefectTest` | EXCEPTION | inc() racing clear() throws, or a later increment is missing |
| #1881 | corpus-eval | `InterruptSwallowingLibraryDefectTest` | DETECTOR | InterruptMonitor |
| #1882 | corpus-eval | `QuartzLibraryDefectTest` | EXCEPTION | deleteJob throws |
| #1883 | corpus-eval | `DropwizardMetricsLibraryDefectTest` | EXCEPTION | counter racing remove throws a false type error |
| #1884 | corpus-eval | `LibraryDefectKnownMissTest` | MISS | compact() throws and no detector reports it |
| #1884 | regressions/datasketches | `CompactWhileWritingTest` | MISS | compact() throws and no detector reports it |
| #1885 | corpus-eval | `AgentPairLibraryDefectTest` | DETECTOR | AtomicityValidator |
| #1885 | corpus-eval | `Corpus` | DETECTOR | ATOMICITY_VIOLATIONS |
| #1886 | corpus-eval | `AgentPairLibraryDefectTest` | DETECTOR | SharedCharsetCoderDetector |
| #1886 | corpus-eval | `Corpus` | DETECTOR | SHARED_CHARSET_CODER |
| #1887 | corpus-eval | `LinearizabilityLibraryDefectTest` | SPEC | SequentialSpec.latestWrite |
| #1888 | corpus-eval | `LinearizabilityLibraryDefectTest` | SPEC | SequentialSpec.latestWrite |
| #1889 | corpus-eval | `InterruptSwallowingLibraryDefectTest` | DETECTOR | InterruptMonitor |
| #1890 | corpus-eval | `SpringSecurityLibraryDefectTest` | INVARIANT | live sessions of the round user after a rendezvous |
| #1891 | corpus-eval | `InterruptSwallowingLibraryDefectTest` | DETECTOR | InterruptMonitor |
| #1892 | corpus-eval | `LiquibaseLibraryDefectTest` | INVARIANT | the lock row after update() returns |
| #1893 | regressions/axon | `ClosedStreamTest` | INVARIANT |  |
| #1894 | regressions/artemis | `AutoCommitDuplicateIdTest` | INVARIANT |  |
| #1894 | regressions/artemis | `TransactedDuplicateIdTest` | INVARIANT |  |
| #1895 | corpus-eval | `ConnectionPoolLibraryDefectTest` | SPEC | SequentialSpec.cleanLoans |
| #1896 | corpus-eval | `ConnectionPoolLibraryDefectTest` | INVARIANT | each borrower after the closes gets a working, unshared session |
| #1897 | regressions/openjpa | `StaleQueryAfterOwnCommitTest` | INVARIANT |  |
| #1898 | corpus-eval | `ConnectionPoolLibraryDefectTest` | SPEC | SequentialSpec.cleanLoans |
| #1899 | regressions/spring-batch | `ConcurrentRestartTest` | SPEC | RunOutcomes.assertRunAtMostOnce |
| #1900 | regressions/spring-integration-jdbc | `EvictedLockTest` | INVARIANT |  |
| #1901 | regressions/spring-integration-jdbc | `InterruptedTryLockTest` | INVARIANT |  |
| #1902 | regressions/spring-modulith | `OverlappingResubmissionTest` | SPEC | RunOutcomes.assertRunAtMostOnce |
| #1903 | regressions/ebean | `StaleBeanCacheTest` | INVARIANT |  |
| #1904 | regressions/jberet | `ConcurrentRestartTest` | SPEC | RunOutcomes.assertRunAtMostOnce |
| #1905 | regressions/cayenne | `StaleSnapshotTest` | INVARIANT |  |
| #1906 | regressions/datanucleus | `EvictedCacheLostCommitTest` | INVARIANT |  |
| #1907 | regressions/spring-statemachine | `PayOrCancelTest` | SPEC | RunOutcomes.assertRunAtMostOnce |
| #1908 | corpus-eval | `JGitLibraryDefectTest` | SPEC | SequentialSpec.winners |
| #1909 | regressions/delta-kernel | `ConcurrentCommitsTest` | INVARIANT |  |
| #1911 | regressions/moquette | `ReconnectPacketIdTest` | INVARIANT |  |
| #1913 | corpus-eval | `VelocityLibraryDefectTest` | DETECTOR | SharedCollectionDetector |
| #1914 | corpus-eval | `CamelLibraryDefectTest` | DETECTOR | AtomicityValidator |
| #1915 | regressions/orientdb | `EdgeToDeletedVertexTest` | INVARIANT |  |
| #1915 | regressions/orientdb | `UpdateOfDeletedRecordTest` | SPEC | RunOutcomes.assertAcknowledgedApplied |
| #1916 | regressions/sofa-jraft | `ConditionalWritesInOneBatchTest` | INVARIANT |  |
| #1917 | regressions/ignite3 | `CommitAfterTimeoutTest` | SPEC | RunOutcomes.assertAcknowledgedApplied |
| #1918 | regressions/rocketmq | `CompactedTopicUnderWritesTest` | INVARIANT |  |
| #1919 | regressions/paimon | `RerunAfterConflictingCommitTest` | INVARIANT |  |
| #1920 | regressions/hudi | `PostCommitCleanTest` | INVARIANT |  |
| #1921 | regressions/rdf4j | `LmdbReopenTest` | INVARIANT |  |
| #1922 | regressions/rdf4j | `LmdbCommitHangTest` | INVARIANT |  |
| #1923 | regressions/rdf4j | `SerializableClaimTest` | INVARIANT |  |
| #1924 | regressions/rdf4j | `SnapshotReadTest` | INVARIANT |  |
| #1925 | regressions/rdf4j-milestone | `LostIncrementTest` | INVARIANT |  |
| #1926 | regressions/janusgraph | `InterruptedReaderTest` | INVARIANT |  |
| #1927 | regressions/janusgraph | `ThreadedTransactionSchemaTest` | INVARIANT |  |
| #1928 | corpus-eval | `HollowLibraryDefectTest` | INVARIANT | ids the set holds after 30 deltas |
| #1929 | regressions/qpid-broker | `RejectedInTransactionTest` | SPEC | RunOutcomes.assertAcknowledgedApplied |
| #1930 | regressions/tinkerpop | `DanglingEdgeTest` | INVARIANT |  |
| #1931 | regressions/tinkerpop | `SavedGraphTest` | INVARIANT |  |
| #1932 | regressions/tinkerpop | `IndexUnderConcurrentCommitsTest` | INVARIANT |  |
| #1933 | regressions/tupl | `RolledBackLargeValueTest` | INVARIANT |  |
| #1934 | regressions/tupl | `ReopenAfterRollbackTest` | INVARIANT |  |
| #1948 | regressions/milo | `ReconnectDelayTest` | SPEC | AsyncAssert.assertDeliveryRecovers |
| #1951 | regressions/hivemq-client | `RedeliveryLoopTest` | SPEC | AsyncAssert.assertSettles |
| #1953 | regressions/rsocket | `HalfOpenResumeTest` | SPEC | AsyncAssert.assertDeliveryRecovers |
| #1988 | regressions/jedis | `ConcurrentSubscribeTest` | INVARIANT |  |
| #1990 | regressions/neo4j | `InterruptedBeginTxTest` | INVARIANT |  |
| #1991 | regressions/lmdbjava | `ConcurrentEnvCloseTest` | INVARIANT |  |
| #1994 | regressions/coherence | `InvokeAllLostUpdateTest` | INVARIANT |  |
| #1995 | regressions/cxf | `ContentLengthAfterCloseTest` | INVARIANT |  |
| #1996 | regressions/solr | `InterruptedCommitTest` | SPEC | injectInterrupts |
| #2000 | regressions/micronaut | `ConcurrentRegistrationTest` | INVARIANT |  |
| #2001 | regressions/micronaut | `RefreshableFirstTouchTest` | INVARIANT |  |
| #2002 | regressions/helidon | `ConfigListenersTest` | INVARIANT |  |
| #2003 | regressions/helidon | `ContextSupplierTest` | INVARIANT |  |
| #2004 | regressions/helidon | `ClientWhenCompleteTest` | INVARIANT |  |
| #2005 | regressions/shardingsphere | `ConcurrentDdlTest` | INVARIANT |  |
| #2006 | regressions/shardingsphere | `SnowflakeKeyAfterDdlTest` | INVARIANT |  |
| #2007 | regressions/shardingsphere | `InterruptedSelectTest` | INVARIANT |  |
| #2011 | regressions/quarkus-arc | `ShutdownDuringCreationTest` | INVARIANT |  |
| #2012 | regressions/dubbo | `ActiveLimitInterruptTest` | SPEC | injectInterrupts |
| #2014 | regressions/ignite | `InterruptedPutOfNewClassTest` | INVARIANT |  |
| #2016 | regressions/r2dbc-pool | `CancelledCloseTest` | INVARIANT |  |
| #2017 | regressions/r2dbc-pool | `ValidationThrowTest` | INVARIANT |  |
| #2018 | regressions/smallrye-fault-tolerance | `TimeoutEdgeInterruptTest` | INVARIANT |  |
| #2019 | regressions/smallrye-fault-tolerance | `CircuitBreakerObserverTest` | SPEC | RunOutcomes.assertStateOrder |
| #2020 | regressions/calcite | `SharedConnectionStatementsTest` | INVARIANT |  |
| #2025 | regressions/openfeign | `CancelDuringRetrySleepTest` | SPEC | RunOutcomes.assertNotCalledBackAfterCancel |
| #2026 | regressions/openfeign | `RacingFirstCallersTest` | INVARIANT |  |
| #2027 | regressions/angus-mail | `StopBeforeStartTest` | INVARIANT |  |
| #2029 | regressions/jersey | `SseBurstTest` | INVARIANT |  |
| #2030 | regressions/geode | `ConditionalRemoveTest` | INVARIANT |  |
| #2031 | regressions/opennlp | `ConcurrentModelDownloadTest` | INVARIANT |  |
| #2035 | regressions/arrow | `RefusedAllocationTest` | INVARIANT |  |
| #2037 | regressions/thrift | `StopBeforeServingTest` | INVARIANT |  |
| #2038 | regressions/thrift | `AsyncManagerStopTest` | INVARIANT |  |
| #2039 | regressions/thrift | `InterruptedServeTest` | INVARIANT |  |
