# Async problems in famous Java libraries, found with @AsyncTest (2026-11-28)

## Result

> **Correction (iteration 24):** the `*-noagent` probe runs cited in reports 08-22 were not agent-free. With `async-test-agent` on the classpath, the runner self-attaches the agent to the test's package (`com.example`), so only the library under test ran unwoven. The library defects stand. Strictly agent-free runs need `-Dasynctest.agent=off`. See [24](24-agent-memory-and-noagent-correction.md).

No defect was confirmed in the four libraries probed. Each probe checked a documented invariant under
`@AsyncTest`, and every invariant held on every run. The output that needs attention is four detector
signals from async-test-lib itself. Three look like false positives; one is still unexplained. Each has its
own report below.

| Library (version) | Invariant probed | Invariant held | Detector signals | Status | Report |
|---|---|---|---|---|---|
| commons-pool2 2.13.1 (`GenericObjectPool`) | no object leased to two borrowers; live objects <= maxTotal | yes, every run | AtomicNonAtomicUpdateDetector (PROMPT, HIGH); SpuriousWakeupDetector (FACT) | both unresolved; source reading contradicts the wait claim, the atomic claim is probably a benign pre-check | [01-commons-pool2.md](01-commons-pool2.md) |
| Ehcache 3.12.0 (`Cache.putIfAbsent`) | one putIfAbsent winner per key | yes, 1800 operations | AtomicityValidator (PROMPT) on Ehcache's own `ConcurrentHashMap$Node.val` | probably false positive; cause not yet verified (see fix section) | [02-ehcache.md](02-ehcache.md) |
| Jetty util 12.1.15 (`QueuedThreadPool`) | every submitted task runs once; no thread outlives `stop()` | yes, 1800 tasks; 0 qtp threads alive after `stop()` | ThreadLeakDetector (VERDICT), DaemonThreadHygieneDetector (VERDICT) | worker threads are alive at run end by design; not a leak after stop; JDK control silent, unexplained | [03-jetty-qtp.md](03-jetty-qtp.md) |
| LMAX Disruptor 4.0.0 (multi-producer `RingBuffer`) | every published event delivered exactly once | yes, 1800 events | none | clean | this index |
| Apache Lucene 10.6.0 (`IndexWriter.addDocument`) | no document lost | yes, 600 documents | lock ordering (no name printed); AtomicityValidator (PROMPT) on `FieldType.omitNorms`, `frozen`; AtomicNonAtomicUpdateDetector (PROMPT, 494 sequences) | three findings probably false positives or no reachable cycle; atomic signal unlocalised | [04-lucene.md](04-lucene.md) |
| HdrHistogram 2.2.2 (`Recorder` with interval drains) | every recorded value is in a drained interval | yes, 1800 values | **InterruptSwallowingDetector (FACT): `WriterReaderPhaser.flipPhase` drops the interrupt, confirmed by a failing repro**; atomicity on `AbstractHistogramBase` fields (probably constructor writes) | **confirmed defect [P4], low severity; one-method fix verified on the repro** | [05-hdrhistogram.md](05-hdrhistogram.md) |
| Project Reactor 3.9.0 (`Sinks.many().multicast()`) | every emitted item is received | yes, 1200 items | none | clean | [06-reactor.md](06-reactor.md) |
| Netty 4.2.21.Final (`DefaultPromise` listeners) | every listener runs once; exactly one completion wins | yes, 1800 listeners and completions | AtomicityValidator (PROMPT) on `DefaultFutureListeners`; probably a false positive (hand-off through the promise monitor) | probably false positive, not controlled | [07-netty.md](07-netty.md) |
| Logback 1.6.8 (`AsyncAppender`) | no appended event lost | yes, 1800 events | none (after fixing a probe setup error: the logger context needs an MDC adapter) | clean | this index |
| Micrometer 1.18.0 (`SimpleMeterRegistry` counter and timer) | no increment or recording lost | yes, 1800 each | none | clean | this index |
| Dropwizard Metrics 4.2.40 (`ExponentiallyDecayingReservoir`, size 4) | reservoir holds at most its bound | **no: holds 6 of a bound of 4, in 4 of 4 agent runs and 2 of 3 no-agent runs**; NonAtomicConcurrentMapUpdateDetector (PROMPT) on the same map | **confirmed defect [P3]; candidate fix passed 5 of 5 agent runs** | [08-dropwizard-metrics.md](08-dropwizard-metrics.md) |
| RxJava 3.1.12 (`PublishSubject.toSerialized()`) | every emitted value reaches the subscriber | yes, 1200 values | none | clean | this index |
| Gson 2.15.0 (shared `Gson` instance) | toJson and fromJson on one instance stay consistent | yes, 1800 round trips | none | clean | this index |
| Resilience4j 2.4.0 (`Bulkhead`, `RateLimiter`, `CircuitBreaker` count window) | bulkhead never over 2 inside and every permit returned; exactly 50 permits per rate-limit period; window buffered <= 10 and successful + failed = buffered | yes, 1800 bodies each (rate limiter granted exactly 50 of 1800 attempts) | none | clean | this index |
| JCTools 4.0.7 (`MpmcArrayQueue` capacity 8, `NonBlockingHashMap`) | no value polled twice or lost; map size = putIfAbsent winners - removes | yes, 1800 bodies each | none | clean | this index |
| cache2k 2.6.1.Final (loader `get`, `computeIfAbsent`) | loader runs once per key; every get sees the loaded value | yes, 3600 calls on 32 keys | AtomicityValidator (PROMPT) on `CompactEntry.hitCnt`: real but documented as a deliberate dirty counter; **SpuriousWakeupDetector (FACT): false positive in async-test-lib, reproduced by 3 controls (guarded do/while)** | no cache2k defect; detector FP confirmed | [09-cache2k.md](09-cache2k.md) |
| Failsafe 3.3.2 (`Bulkhead`, bursty `RateLimiter`, count-based `CircuitBreaker`) | bulkhead of 2 never exceeded and all permits returned; exactly 50 permits per period; breaker window <= 10 and successes + failures = executions | yes, 1800 bodies (after fixing a probe setup error: `withFailureThreshold(failures, capacity)` needs failures <= capacity) | none | clean | this index |
| Bucket4j 8.23.0 (local `Bucket`, capacity 500, hourly refill) | tokens consumed = capacity, none left | yes, 1800 bodies | none | clean | this index |
| Conversant Disruptor 1.2.21 (`MultithreadConcurrentQueue`, `DisruptorBlockingQueue`, capacity 8) | no value polled twice or lost | yes, 1800 bodies | AtomicityValidator (PROMPT) on `headCache`, `tailCache`, `waitCache`: plain-long hints that fall back to the authoritative `LongAdder` sum when stale (source comment line 60). Waiters park with a 1 ms timeout, so a stale `waitCache` delays a signal by at most that much | by design, no defect | this index |
| **Apache Commons JCS 3.2.1 (`CacheAccess.putSafe`)** | at most one putSafe success per key | **no: 1-5 keys won twice per run, 5 of 5 agent runs, 1 of 3 without agent** | AtomicityValidator (PROMPT) on `ElementAttributes.lastAccessTime` only; the defect was found by the invariant, not a detector | **confirmed defect [P2]; check-then-act fix passed 5 of 5** | [10-commons-jcs.md](10-commons-jcs.md) |
| **Eclipse Collections 13.0.0 (`ConcurrentHashMap` `updateValue`, `getIfAbsentPut`)** | no increment lost; one instance per key | yes, 1800 bodies | **InterruptMonitor and InterruptSwallowingDetector (FACT): `ResizeContainer.waitForAllResizers:1948` swallows the interrupt**, confirmed by a plain no-agent repro (3 of 3) | **confirmed defect [P3], low severity; fix passed 5 of 5** | [12-eclipse-collections.md](12-eclipse-collections.md) |
| Vavr 1.1.0 (`Lazy`) | each supplier evaluated once; one value per Lazy | yes, 1800 gets over 256 lazies | none | clean | this index |
| **Apache Commons Configuration 2.15.1 (`BaseConfiguration` + `ReadWriteSynchronizer`)** | reads never throw; every add lands | **no: `getList` throws ConcurrentModificationException, 3 of 3 runs without agent (46-54 each), 1 of 1 with** | SharedCollectionDetector (PROMPT), unlocalised; the invariant pinned the site | **confirmed defect [P1]; read-lock fix passed 5 of 5 with agent, 3 of 3 without** | [11-commons-configuration2.md](11-commons-configuration2.md) |
| ConcurrentLinkedHashMap 1.4.2 (`maximumWeightedCapacity(16)`) | size <= capacity; winners - removes - evictions = size | yes, every run | ABAProblemDetector (**VERDICT**, HIGH) on `drainStatus` (expected PROCESSING, set to IDLE) in 1 of 3 runs; AtomicityValidator on `ConcurrentHashMapV8.cellsBusy` | VERDICT unresolved: source reading says only the eviction-lock holder sets PROCESSING and CASes it back, so no other thread can make an A-B-A inside that window. 3 controls copying the protocol (E12, E13 with the read path, E14 with a slow drain) were silent, and 2 reruns of the probe were silent. A flaky VERDICT-tier signal worth a look in async-test-lib | this index |
| OGNL 3.4.17 (`Ognl.getValue`/`setValue` on cold classes) | right values, no exceptions | yes, 1800 bodies | SharedCollectionDetector (PROMPT) **files writes made under `synchronized (cache)` as "concurrent writes"**, reproduced by controls E15 and E16; the real issue is OGNL's unlocked first `HashMap.get` (data race, not shown to fail) | no OGNL defect confirmed; detector misclassification confirmed | [13-ognl.md](13-ognl.md) |
| Apache Commons JEXL 3.7.1 (shared `JexlEngine`, cache 8) | right results from every thread | yes, 1800 bodies (after a probe setup error: JEXL refuses `b.n = ...` on a global by default; `b.setN(...)` used) | NonAtomicConcurrentMapUpdateDetector (**VERDICT**, 17 findings) on `SoftCache`'s synchronized `LinkedHashMap`: get, parse, put of an expression, read in `Engine.parse`. The pattern is real, but both threads put an equivalent parse of the same source, so the only cost is a duplicate parse. AtomicityValidator on `SimpleNode.value` (per-node resolution cache) | by design; the VERDICT wording "concurrent callers lose updates" overstates a memoizing cache | this index |
| Commons BeanUtils 1.11.0 (`copyProperties`, `PropertyUtils.getProperty` on cold classes) | every property copied right, no exceptions | yes, 1800 bodies | SharedCollectionDetector (PROMPT) on `WeakFastHashMap`: in slow mode its writes hold `synchronized (map)`, the inner map's monitor, which the detector does not treat as the wrapper's own (a stated limit) | clean; FP class | this index |
| FreeMarker 2.3.35 (shared `Configuration`, `MruCacheStorage(2, 2)` over 16 templates) | right text from every render | yes, 1800 renders | AtomicityValidator (PROMPT) on `TemplateElement.childBuffer`, `BuiltIn.target`, `CachedTemplate.lastChecked`, not investigated; the first run hit the 5 s budget with 0 rounds done, and `ClassIntrospector.get` reported the interrupt the timeout sent. With a 300 s budget it passed in 28 s, so it was slow, not hung | clean | this index |
| Guice 7.0.0 (`@Singleton` just-in-time bindings, provider bound in Singleton scope) | each singleton constructed once; every caller gets one instance | yes, 1800 `getInstance` calls on 5 types | AtomicityValidator (PROMPT) on `ConstructorBindingImpl$Factory.constructorInjector`/`provisionCallback`, not investigated | clean | this index |
| Joda-Time 2.15.1 (`DateTimeFormat.forPattern` cache, `DateTimeZone.forID`) | every print/parse round-trips | yes, 1800 with up to 5000 distinct patterns | NonAtomicConcurrentMapUpdateDetector (**VERDICT**) on `ZoneInfoProvider.iZoneInfoMap`: `getZone` reads, `loadZoneData` reads the zone file and puts, so two threads can both load 'Australia/Sydney'. Equal zones and a duplicate load, no lost state; a memoizing cache like JEXL's. AtomicityValidator on `CachedDateTimeZone$Info.iNextInfo` (lazy chain), not investigated | clean; VERDICT overstates a memoizing cache | this index |
| XStream 1.4.21 (shared configured instance, toXML/fromXML on cold classes) | every round trip returns an equal object | yes, 1800 round trips | SharedCollectionDetector (PROMPT): "WeakHashMap written by 6 threads" in StringConverter's `synchronizedMap(new WeakCache())`. **False positive, reproduced by E17 vs E18**: a lock held by a wrapper's wrapper is not seen. VERDICT on `CachingMapper`'s class cache: memoization | no XStream defect; detector FP confirmed | [14-xstream.md](14-xstream.md) |
| Hutool 5.8.48 (`LRUCache` 16 and 10000, `get(key, supplier)`) | capacity held; supplier once per key; one value per key | yes, 1800 bodies | none | clean | this index |
| fastjson2 2.0.66 (toJSONString/parseObject on cold classes) | every round trip equal | yes, 1800 round trips | NonAtomicConcurrentMapUpdateDetector (**VERDICT**) on the per-class writer/reader cache (memoization, as with JEXL, Joda-Time, XStream); AtomicityValidator on `KotlinUtils.kotlin_metadata_error` (a one-way flag) | clean | this index |
| Apache Velocity 2.4.1 (shared `VelocityEngine`, resource cache of 4 over 16 templates) | every render right | yes, 1800 renders | AtomicityValidator (PROMPT) on 19 parser and char-stream fields. Velocity pools its parsers in `SimplePool`, whose `get` and `put` are `synchronized`, so a parser passes between threads through a monitor. That is a likely hand-off false positive, not verified | clean | this index |
| **Jayway JsonPath 3.0.0 (default `LRUCache` behind `JsonPath.read`)** | cache within its limit | **no: `LRUCache(8)` held 25-30 paths, 3 of 3 runs without agent; 9 with agent in 2 of 3** | NonAtomicConcurrentMapUpdateDetector (PROMPT..VERDICT): 'size-then-remove' 241 times and 'get-then-put', which pointed at the cause before the sharper probe proved it | **confirmed defect [P2]; lock-the-whole-operation fix passed 5 of 5 with agent, 3 of 3 without** | [15-jsonpath.md](15-jsonpath.md) |
| Commons DBCP2 2.14.0 over H2 2.5.252 (pool of 4) | no double lease; <= 4 leased; <= 4 sessions | yes, 1200 borrows | AtomicityValidator (PROMPT) on `DelegatingConnection.closed`, `defaultQueryTimeoutDuration` (pool hand-off, not investigated) | clean | [16](16-tomcat-jdbc-agent-peek.md) |
| c3p0 0.15.1 over H2 (pool of 4) | same | yes, 1200 borrows | InterruptMonitor and InterruptSwallowingDetector (FACT): `C3P0ImplUtils.runWithContextClassLoaderAndPrivileges:424` logs and drops the interrupt around `t.join()`, real but only on non-default settings (read, not reproduced); SharedCollectionDetector on a HashSet, not traced | clean on the default path; minor swallow | [16](16-tomcat-jdbc-agent-peek.md) |
| **tomcat-jdbc 11.0.29 over H2 (pool of 4)** | same | **no, but only with the agent: 15 borrows threw UnsupportedOperationException; 3 of 3 runs without the agent pass** | **the agent's `queueIsEmpty` hook calls `peek()`, which `FairBlockingQueue` does not support; reproduced in a 2-thread test of the bare queue.** Interrupt detectors (FACT) flag `FairBlockingQueue.poll:157`, which stores the exception and restores or rethrows it later: FP, reproduced by control E20 | **async-test-lib defect: the agent breaks a correct library**; no tomcat-jdbc defect | [16-tomcat-jdbc-agent-peek.md](16-tomcat-jdbc-agent-peek.md) |
| MapDB 3.1.0 (in-memory `HTreeMap`, `BTreeMap`) | one putIfAbsent winner per key; every merge increment lands | yes, 1800 bodies | none | clean | this index |
| Kafka clients 4.4.0 (`Metrics`/`Sensor`: cumulative count, sum, max; get-or-create sensors) | no recording lost | yes, 1800 records plus 1800 into get-or-create sensors | AtomicityValidator (PROMPT) on `Sensor.lastRecordTime`: a `volatile` last-writer-wins timestamp used only for expiry; it can step back by the width of a race, harmless | clean | this index |
| **Prometheus client_java 1.10.0 (`Counter`, `Histogram`; `clear()`)** | every increment counted; an `inc()` after the run is visible | counting yes; **with concurrent `clear()`: `inc()` throws NPE (3 of 3 runs, with and without agent) and a later `inc()` is lost (agent 3 of 3, no agent 1 of 3)** | AtomicityValidator (PROMPT) on `StatefulMetric.noLabels`, which pointed at the cache before the targeted probe confirmed it | **confirmed defect [P1]; fix passed 5 of 5 with agent and 5 of 5 without, no NPE** | [17-prometheus-client.md](17-prometheus-client.md) |
| OpenTelemetry Java SDK 1.68.0 (`LongCounter`, `DoubleHistogram`, `InMemoryMetricReader` collections during recording) | cumulative sum and count equal what was recorded | yes, 1800 each | none | clean | this index |
| HttpCore 5.5 (`StrictConnPool` 2/route 4 total, `LaxConnPool` 2/route) | no double lease; route and total limits; 0 leased and 0 pending at the end; <= 4 connections open | yes, 1800 leases each | AtomicNonAtomicUpdateDetector (PROMPT, HIGH) on `LaxConnPool`'s `releaseSeqNum`, read to compare and bumped with `incrementAndGet()`. **False positive, reproduced by E22 (1465 sequences) vs E21 and E5 (silent)** | clean; detector FP confirmed | [18-httpcore5-log4j2.md](18-httpcore5-log4j2.md) |
| Log4j 2.26.1 (`LoggerContext.setConfiguration` while 6 threads log) | no event delivered to a stopped appender; delivered = logged | yes | none | clean | [18-httpcore5-log4j2.md](18-httpcore5-log4j2.md) |
| **Netty 4.2.21 `HashedWheelTimer`** | each task runs at most once; never after a successful cancel; scheduled = ran + cancelled + unprocessed | yes (but 150 s under the agent) | **InterruptMonitor and InterruptSwallowingDetector (FACT) on `HashedWheelTimer.start:372`: the first `newTimeout()` clears the caller's interrupt flag, 50 of 50 attempts without agent, 3 of 3 runs**; `waitForNextTick:613` is the worker's deliberate shutdown signal; DaemonThreadHygiene on the worker, which the probe stops in `@AfterEach` | **confirmed defect [P3], low severity; fix passed 3 of 3** | [19-netty-wheel-timer.md](19-netty-wheel-timer.md) |
| Netty 4.2.21 `Recycler` (same-thread and cross-thread recycle) | no object held by two holders at once | yes, 7200 gets | none | clean | [19](19-netty-wheel-timer.md) |
| Kryo 5.7.1 (`Pool` thread-safe, max 4) | no double obtain; <= 4 free; round trips right | yes, 1800 | AtomicityValidator (PROMPT) on `Pool.peak` (statistic) | clean | [19](19-netty-wheel-timer.md) |
| Prometheus simpleclient 0.16.0 (legacy; `inc()` vs `clear()`) | an `inc()` after the run is visible; nothing throws | yes | AtomicityValidator (PROMPT) on `SimpleCollector.noLabelsChild` | clean: the 1.x race in [17](17-prometheus-client.md) is not in the legacy client | [19](19-netty-wheel-timer.md) |
| **Quartz 2.5.2 (`RAMJobStore`, schedule one-shot jobs, delete one in three)** | no call throws; no job runs twice; every job not deleted runs | **no: `deleteJob` throws "Unable to unschedule trigger" when the trigger completes mid-delete, 9/10/5 times in 3 runs without agent** | (found by the invariant) | **confirmed defect [P2]; fix passed 3 of 3 with agent, 3 of 3 without** | [20-quartz-vertx.md](20-quartz-vertx.md) |
| Vert.x 5.2.3 (event bus send from non-Vert.x threads, local counter, `LocalMap`) | each message delivered once; consumer never concurrent; counts exact | yes, 1800 bodies | SharedIteratorDetector (**VERDICT**) on `ConcurrentCyclicSequence`, which implements `Iterator` as a lock-free round-robin built for sharing: **FP, reproduced by E23**; narrowed to `send` by 3 variants | clean; detector FP confirmed | [20-quartz-vertx.md](20-quartz-vertx.md) |
| Mutiny 3.3.1 (`Multi` emitter from many threads) | each item once; `onItem` serialized | yes, 1800 items | none | clean | [20-quartz-vertx.md](20-quartz-vertx.md) |
| Hazelcast 5.7.0 (embedded single member: `IMap` putIfAbsent and merge, `PNCounter`, `FlakeIdGenerator`) | one winner per key; merges, increments exact; ids unique | yes, 1200 bodies (the CP `IAtomicLong` is Enterprise-only in 5.7: `UnsupportedOperationException: CP subsystem is a licensed feature`, so `PNCounter` used) | none | clean | this index |
| Infinispan 16.3.2 (embedded local caches: putIfAbsent, merge, computeIfAbsent, `maxCount(16)`) | one winner per key; merges exact; computeIfAbsent function once per key; bound held | yes, 1200 bodies (185 s under the agent) | AtomicityValidator (PROMPT) on `DataConversion` fields that `injectDependencies` writes again on each functional operation: the same values every time, so likely benign; not reproduced | clean | this index |
| OkHttp 5.5.1 (async `Dispatcher` maxRequestsPerHost 2, `ConnectionPool` 2 idle, in-process MockWebServer 5.5.1) | every call ok; never more than 2 at the server; dispatcher empty at the end; <= 2 idle connections | yes, 600 calls (97 s) | InterruptMonitor and InterruptSwallowingDetector (FACT) on `TaskRunner.awaitTaskToRun:238`: on OkHttp's own coordinator thread an interrupt means "cancel everything" (`cancelAll()`), a deliberate use like Netty's `waitForNextTick` | clean | this index |
| greenrobot EventBus 3.3.1 (post, register/unregister, sticky) | every event once to the permanent subscriber; last sticky wins | yes, 1800 bodies | AtomicityValidator and SharedCollectionDetector (PROMPT) on pooled `FindState` objects handed off under `synchronized (FIND_STATE_POOL)`: **FP, reproduced by control E24**; NonAtomicConcurrentMapUpdateDetector (VERDICT) on `METHOD_CACHE` memoization | clean; detector FP class confirmed | [21-eventbus-pooled-handoff.md](21-eventbus-pooled-handoff.md) |
| ExpiringMap 0.5.11 (maxSize 16, putIfAbsent, 1 ms expiry with listener) | bound held; one winner per key; each listener fired exactly once | yes, 1800 bodies | none | clean | [21](21-eventbus-pooled-handoff.md) |
| Apache Shiro 3.0.2 (`MemorySessionDAO`) | ids unique; sessions read back; active = created - deleted | yes, 1800 sessions | none | clean | [21](21-eventbus-pooled-handoff.md) |
| Spring Framework 7.1.0 (`SimpleAsyncTaskExecutor` concurrencyLimit 2, `ConcurrentMapCache.get(key, loader)`, `ConcurrentLruCache(8)`) | <= 2 tasks at once and all complete; loader once per key; LRU bound held; values right | yes, 1200 bodies | none. A canary (an unsynchronized `HashMap` added to the body) drew SharedCollectionDetector, so the silence is real | clean | this index |
| Tomcat 11.0.29 `LimitLatch(2)` (connection limiter) | <= 2 holders; count back to 0; nothing queued | yes, 1800 | none | clean | this index |
| Apache Curator 5.9.0 (`InterProcessMutex` shared by 4 threads, `DistributedAtomicLong`) over an in-process ZooKeeper (curator-test `TestingServer`) | one holder at a time; increments under the mutex exact; mutex released; successful atomic increments counted | yes, 200 bodies (curator-test drags in JUnit 5.6.2, which breaks discovery on JUnit 6; excluded in the pom) | AtomicityValidator (PROMPT) on the probe's own counter, which the ZooKeeper lock guards. The detector cannot see that lock, and its message says so; the documented remedy is `AsyncTestContext.holdingLock` | clean | this index |
| **Dropwizard Metrics 4.2.40 (`MetricRegistry.counter` vs `remove`)** | get-or-create never throws when only one type is used | **no: "already used for a different type of metric", agent 3 of 3 runs, no agent 2 of 9** | (found by the invariant) | **confirmed defect [P3], low severity; retry-loop fix passed 5 of 5 with agent and 6 of 6 without** | [22-dropwizard-registry-remove.md](22-dropwizard-registry-remove.md) |
| Logback 1.6.8 (live `reset()` and new appender while 5 threads log) | logging never throws; one logger per name; one appender and one delivery afterwards | yes, 1800 bodies | AtomicityValidator (PROMPT) on `Logger.effectiveLevelInt`, `COWArrayList.ourCopy`, `Logger.additive`, not investigated | clean | [22](22-dropwizard-registry-remove.md) |
| Commons Configuration 2.15.1 (`FileBasedConfigurationBuilder.getConfiguration` vs `resetResult`) | never throws; always the file's content | yes, 1800 bodies | SharedCollectionDetector (PROMPT), not traced | clean | [22](22-dropwizard-registry-remove.md) |
| Netflix Spectator 1.10.11 (`DefaultRegistry` counters on 16 tagged ids, distribution summary) | no increment or record lost | yes, 1800 | none | clean | [23](23-typesafe-confined-iteration.md) |
| Netflix Hystrix 1.5.18 (semaphore isolation max 2) | <= 2 inside `run()`; each caller gets its own value or the fallback; successes + fallbacks = calls | yes, 1800 | NonAtomicConcurrentMapUpdateDetector (VERDICT) on `commandContainsFallback` memoization; get-then-`putIfAbsent` caches correctly left alone (E28) | clean | [23](23-typesafe-confined-iteration.md) |
| Typesafe Config 1.4.10 (`ConfigFactory.load` vs `invalidateCaches`) | never throws; always sees the system property | yes, 1800 | SynchronizedCollectionIterationDetector (**FACT**) on a private `Properties` copy's `entrySet()`: **FP, reproduced by E27 vs E25** | clean; detector FP confirmed | [23-typesafe-confined-iteration.md](23-typesafe-confined-iteration.md) |
| Apache Commons Logging 1.4.0 (`getLog` vs `release(classLoader)` / `releaseAll()`, as on redeploy) | never throws; never null | yes, 1800 bodies | NonAtomicConcurrentMapUpdateDetector (VERDICT) on `LogFactory.factories` (`getCachedFactory`, build, `cacheFactory`): two first-time callers can each build a factory and the second overwrites the first. The orphan holds no classloader reference anyone keeps, so the only cost is a duplicate build; memoization again | clean | this index |
| Mustache.java 0.9.14 (shared `DefaultMustacheFactory`, `compile(name)` cached) | one Mustache per name; every render right | yes, 1800 | AtomicityValidator (PROMPT) on `GuardedBinding.prevWrappers` (reflection-wrapper cache), not investigated | clean | this index |
| Pebble 4.2.0 (shared engine, `getTemplate` while one thread in 15 calls `invalidateAll()`) | every render right; nothing throws | yes, 1800 | AtomicityValidator (PROMPT) on `BodyNode.onlyRenderInheritanceSafeNodes`, written once in `RootNode`'s constructor and read by renders after the template is published through the cache; publication through a concurrent cache is not credited, the same family as the pooled hand-off in [21](21-eventbus-pooled-handoff.md) | clean | this index |
| Agrona 2.7.2 (`ConcurrentCountersManager` allocate/free with immediate id reuse, `ManyToManyConcurrentArrayQueue(8)`) | no counter id held twice; new counters start at 0 and count their own increments; queue loses and duplicates nothing | yes, 1800 bodies (Agrona 2 needs `--add-exports java.base/jdk.internal.misc=ALL-UNNAMED`) | none. Agrona does its memory operations through `Unsafe` on raw buffers, which the agent does not weave, so the detectors are blind here; only the invariant speaks | clean | this index |
| Ehcache 2.10.9.2 (`addCacheIfAbsent` / `removeCache` while other threads get and put) | `addCacheIfAbsent` never throws; only the documented "not alive" `IllegalStateException` on a removed cache; values right | yes, 1800 bodies (1 "not alive", as documented; 52 s) | none | clean | this index |
| reload4j 1.2.27 (log4j 1.2 line: `LogManager.resetConfiguration` and reconfigure while 5 threads log) | nothing throws; one appender and one delivery afterwards | yes, 1800 bodies | AtomicityValidator (PROMPT) on `Category.additive`, `Hierarchy.thresholdInt` (plain configuration fields reset by `resetConfiguration`), not investigated | clean | this index |
| Byte Buddy 1.18.17 (`TypeCache.findOrInsert` with and without a monitor, generating real classes) | with a monitor: one generation per key; both: every caller gets the winning class | yes, 1200 bodies (after a probe error: a negative number in a generated class name) | none | clean | this index |
| Javassist 3.33.0-GA (shared `ClassPool.get` on 8 JDK classes) | one `CtClass` per name; nothing throws | yes, 1800 | AtomicityValidator (PROMPT) on `CtClassType.count`, a usage counter for the pool's cache compression; lost increments are harmless | clean | this index |
| Apache Commons VFS 2.10.0 (`ram://`: write, read back and list files) | each file reads back; listing = files created | yes with the library unwoven (6 s); **with the agent the test JVM ran out of heap, even at `-Xmx3g`** | detector state: 19.9 M `AtomicityValidator$FieldAccessRecord` (1.6 GB) and 3.5 M `StringBuilderDetector$BuilderState` | **async-test-lib defect: unbounded retained detector state; reproduced by control E29 (OOM at 512 MB with the agent, 2.7 s pass with `asynctest.agent=off`)** | [24-agent-memory-and-noagent-correction.md](24-agent-memory-and-noagent-correction.md) |
| H2 2.5.252 (autocommit `UPDATE v = v + 1` and inserts) | no lost increment or insert | yes with the library unwoven (3 of 3, about 3 s); with the agent at 1200 bodies: lock timeouts after 316 s; at 120 bodies: passed, 180 ms per body | LivelockDetector (PROMPT) on threads slowed by the weave | clean; the agent's slowdown pushes H2 past its lock timeout | [24](24-agent-memory-and-noagent-correction.md) |
| HSQLDB 2.7.4 (same) | no lost increment or insert | yes, 1200 bodies | AtomicityValidator (PROMPT) on index internals (`NodeAVL`, `HashIndex`) guarded by HSQLDB's own locks, not investigated | clean | [24](24-agent-memory-and-noagent-correction.md) |
| **Apache DataSketches 9.1.0 (shared concurrent theta sketch: `buildShared` + a `buildLocal` per thread; `compact()` and `getEstimate()` while writing)** | estimate = keys fed (exact mode); reads never throw | estimate yes (4800 = 4800); **`compact()` while writing: no, `ArrayIndexOutOfBoundsException` in 163 of 300 calls under the agent, 23-50 of 4000 in 3 of 3 plain-JUnit runs with no agent**; `getEstimate`, `getRetainedEntries`, `getUpperBound` never threw | none (found by the invariant) | **confirmed defect [P2]; no fix verified, workaround is compacting only after writers stop** | [25](25-datasketches-compact-grpc-druid.md) |
| Alibaba Druid 1.2.28 over H2 (pool of 4; also with the idle evictor every 1 ms) | no double lease; <= 4 leased; <= 4 sessions; every query right; active count back to 0 | yes, 1200 borrows each | AtomicityValidator (PROMPT) on `DruidConnectionHolder.useCount` (pool hand-off, not verified); InterruptSwallowingDetector (PROMPT, HIGH) on `DruidDataSource.shrink:3077`, on Druid's own destroy thread | clean | [25](25-datasketches-compact-grpc-druid.md) |
| gRPC-java 1.86.0 (in-process channel, blocking unary calls; also with `enterIdle()` racing the calls) | each caller gets its own reply; server handled = client sent; channel and server terminate | yes, 600 calls each | **SharedCollectionDetector (PROMPT): `ClientCalls$ThreadlessExecutor` (a `ConcurrentLinkedQueue` subclass) reported as a data-corruption risk: FP, reproduced by E30 vs E31 (#1685)**; AtomicityValidator on `Rescheduler` and `DelayedClientCall` fields, not investigated | clean; detector FP confirmed | [25](25-datasketches-compact-grpc-druid.md) |
| Apache Commons Lang3 3.22.0 `concurrent` (Lazy/AtomicSafe/Background initializers, Memoizer, TimedSemaphore, two circuit breakers) | init runs once; exactly 50 permits per period; breakers open at 599 < 600, never at 1,000,000 | yes, 600 bodies each | none | clean | [26](26-lang3-concurrent-caffeine.md) |
| Caffeine 3.3.1 (loader once per key; `maximumSize(64)`; `merge`/`compute` counters; `invalidate` racing `get`) | one load; size <= 64 and inserted = resident + removed; no lost increment; no cross-key value | yes, 1200 to 1800 bodies | AtomicNonAtomicUpdateDetector (PROMPT, HIGH) on `BaseMpscLinkedArrayQueueConsumerFields.consumerIndex`, single-consumer queue hand-off, not verified | clean | [26](26-lang3-concurrent-caffeine.md) |
| Guava 33.8.0-jre (`AtomicLongMap`, `ConcurrentHashMultiset`, `Striped`, `Cache` loader and bounded churn, `SettableFuture`, weak `Interner`, `Futures.transform` callbacks) | exact counters; one lock per key; one load; set-once; bounded size and inserted = resident + removed; callbacks exactly once | yes, 1200 bodies each | none | clean | [27](27-guava-concurrent.md) |
| HikariCP 7.1.0 over H2 (pool of 4, `softEvictConnections()` every 25th body) | no double lease; <= 4 leased; every query right; active count back to 0 | yes, 1200 borrows | AtomicityValidator (PROMPT) on `PoolEntry.connection` (pool hand-off, not verified) | clean | [28](28-hikaricp-jackson.md) |
| Jackson databind 2.23.0 (one shared `ObjectMapper`, first-use of records, polymorphic types and beans from 6 threads) | no exception; every round trip equal | yes, 600 round trips | NonAtomicConcurrentMapUpdateDetector (PROMPT, HIGH) on `InternCache`: accurate, documented soft bound (source quoted); AtomicityValidator on `SerializedString._quotedChars` and three `HashMap` reports, not verified | clean | [28](28-hikaricp-jackson.md) |
| Hibernate Validator 9.2.0.Final (one shared `Validator`, bean metadata built lazily on first use from 6 threads) | exact violation count for four bean classes; no exception | yes, 600 bodies | **SharedCollectionDetector (PROMPT): `Collections$SetFromMap` over a `ConcurrentHashMap` reported as a data-corruption risk: FP, reproduced by E32 vs E33 (#1690)**; five `ArrayList` reports not traced | clean; FP filed | [29](29-hibernate-validator-thymeleaf.md) |
| Thymeleaf 3.1.7.RELEASE (one shared `TemplateEngine`, cache on, `clearTemplateCache()` every 20th body) | every rendered string exact; no exception | yes, 600 renders | AtomicityValidator (PROMPT) on lazily computed fields of cached template events and `VariableExpression.cachedExpression`; four `EnumMap` reports; all not verified | clean | [29](29-hibernate-validator-thymeleaf.md) |
| Apache HttpClient 5.6.5 (`PoolingHttpClientConnectionManager`, max 4, local JDK server) | each caller gets its own body; <= 4 leased; 0 leased and 0 pending at the end | yes, 360 requests | AtomicityValidator (PROMPT) on `PoolEntry.state` and `expiryDeadline` (pool hand-off, not verified) | clean | [30](30-httpclient5-jsoup.md) |
| jsoup 1.24.1 (shared `Cleaner` and `Safelist`, parse) | every cleaned output byte-exact; no exception | yes, 600 bodies | two SharedCollectionDetector `HashMap` reports, not traced; control E34 (setup-filled map) is silent | clean | [30](30-httpclient5-jsoup.md) |
| Groovy 6.0.1 (shared `GroovyShell`, parse and run scripts, closures and `String` methods through the metaclass registry) | every result exact; no exception | yes, 300 bodies | AtomicityValidator on vendored ANTLR `ATNConfig` fields and `LockableObject.owner`; four collection reports; all PROMPT, not traced | clean | [31](31-groovy-avro.md) |
| Apache Avro 1.12.2 (shared `Schema`, `GenericDatumWriter` and `GenericDatumReader`, binary round trips) | every round trip exact; schema text parses back equal | yes, 600 bodies | **NonAtomicConcurrentMapUpdateDetector (VERDICT): `FastReaderBuilder` readerCache, accurate and benign (value is locked before use); reproduced by E38/E39; idea #1693 ([P4])** | clean | [31](31-groovy-avro.md) |
| Mockito 5.25.0 (one shared mock, stubbed before the run; every call recorded and verified) | every answer right; `verify(times(600))` on all three methods; 600 distinct captured arguments | yes, 600 bodies | AtomicityValidator (PROMPT) on `InvocationContainerImpl.invocationForStubbing` (the field that attaches a following `when`; documented limitation, not verified) | clean | [32](32-mockito-protobuf.md) |
| protobuf-java 4.36.2 (one shared re-parsed `Struct`; size, hash, bytes and round trip read first-time from 6 threads) | every value equals the reference; no exception | yes, 600 bodies | none | clean | [32](32-mockito-protobuf.md) |
| Apache Camel 4.23.0 (one started context; direct request/reply, splitter, choice, seda hand-off from 6 threads) | every reply right; all 600 seda messages delivered; 1800 split items processed | yes, 600 bodies | AtomicityValidator (PROMPT) on one-slot caches in `FilterProcessor`, `ChoiceProcessor`, `DefaultProducerCache`, `DirectProducer`; not verified | clean | [33](33-camel-jooq.md) |
| jOOQ 3.21.10 (shared `Settings`, per-body `DSLContext` over H2; insert, select, inlined SQL rendering) | own row returned; rendering equals a single-threaded reference | yes, 600 bodies | AtomicityValidator (PROMPT) on `AbstractTable.tableschema`; three `RegularEnumSet` reports; not verified | clean | [33](33-camel-jooq.md) |
| **JGroups 5.5.8.Final (two in-JVM channels on `SHARED_LOOPBACK`; 6 threads multicast through one)** | every message delivered once; counters exact | delivery yes (300 of 300, no duplicate); **`NAKACK2.num_messages_sent`: no, a plain `int` incremented with `++` by every sender, 1.6 to 2.8 percent of 40000 sends lost in 3 of 3 agent-free runs** | AtomicityValidator (PROMPT) named the field: true positive | **confirmed defect, low (a statistic; draft issue not filed)** | [34](34-jgroups-httpclient4.md) |
| Apache HttpClient 4.5.14 (legacy `PoolingHttpClientConnectionManager`, max 4, local JDK server) | own body per caller; <= 4 leased; 0 leased and 0 pending at the end | yes, 360 requests | AtomicityValidator (PROMPT) on `pool.PoolEntry.state` (pool hand-off, not verified) | clean | [34](34-jgroups-httpclient4.md) |
| **Apache MINA 2.2.10 (one connected session over loopback, `TextLineEncoder`, 6 threads calling `session.write`)** | every line arrives once; `getWrittenMessages` exact | 600 of 600 at the probe's volume; **at 40000 writes from 8 threads (agent-free) 3 to 8 lines are lost in 3 of 3 runs, 0 lost from one thread; the writer sees no error, `exceptionCaught` gets `ProtocolEncoderException: IllegalStateException: Current state = RESET, new state = CODING_END`** | **SharedCharsetCoderDetector (VERDICT) named the shared `CharsetEncoder`: true positive**; NonAtomicConcurrentMapUpdateDetector (VERDICT) on the encoder attribute | **confirmed defect, medium (draft issue not filed)** | [35](35-mina-textline-encoder.md) |
| commons-pool 1.6 (`GenericObjectPool`, maxActive 4, blocking) | no double lend; <= 4 lent; active back to 0 | yes, 600 borrows | none | clean | [35](35-mina-textline-encoder.md) |
| BouncyCastle 1.87 (shared `secp256r1` parameters and key pairs: point multiplication, ECDH, SHA-256, ECDSA sign and verify) | every point, secret and digest equals a single-thread reference; every signature verifies | yes, 300 bodies | none | clean | [36](36-bouncycastle-lang3-time.md) |
| commons-lang3 3.22.0 `FastDateFormat` (format, parse, shared instance cache, 4 patterns, 2 zones) | format-parse-format round trip stable; cached instance identical | yes, 600 bodies | one SharedCollectionDetector report (PROMPT), not traced | clean | [36](36-bouncycastle-lang3-time.md) |
| ICU4J 79.1 (8 locales: number format, collation, plural MessageFormat, transliteration, NFC) | every result equals a single-thread reference | yes, 360 bodies | one AtomicityValidator report (PROMPT), not traced | clean | [37](37-icu4j-commons-text.md) |
| commons-text 1.15.0 (shared `StringSubstitutor`, interpolator, Levenshtein, Jaro-Winkler, FuzzyScore, `escapeHtml4`) | every result equals a single-thread reference | yes, 600 bodies | one SharedCollectionDetector report (PROMPT), not traced | clean | [37](37-icu4j-commons-text.md) |
| SnakeYAML 2.7 (one `Yaml` per body over shared static resolver and tag state; load and dump) | load and dump equal a single-thread reference | yes, 600 bodies | none | clean | [38](38-snakeyaml-commons-codec.md) |
| commons-codec 1.23.0 (shared Soundex, DoubleMetaphone, Base64, BeiderMorse; Crypt, Base32, Hex) | every output equals a single-thread reference | yes, 600 bodies | none | clean | [38](38-snakeyaml-commons-codec.md) |
| commons-math3 3.6.1 (`SynchronizedSummaryStatistics`, `SynchronizedDescriptiveStatistics`, `SynchronizedMultivariateSummaryStatistics`) | count 2400 and sum 2881200 in all three | yes, 2400 bodies | one AtomicityValidator report (PROMPT), not traced | clean | [39](39-commons-math3-commons-io.md) |
| commons-io 2.22.0 (`CountingOutputStream`, `CountingInputStream`, io `ByteArrayOutputStream`) | byte counts and sink size exact (88800) | yes, 2400 bodies | none | clean | [39](39-commons-math3-commons-io.md) |
| commons-compress 1.28.0 (shared compressor and archive stream factories; 6 compressors, 5 archivers) | every round trip returns the input | yes, 120 bodies (226.9 s, slow, cause not measured) | none | clean | [40](40-commons-compress-csv.md) |
| commons-csv 1.14.1 (shared `CSVFormat` constants, print then parse) | every record round-trips | yes, 600 bodies | none | clean | [40](40-commons-compress-csv.md) |
| SQLite JDBC 3.54.1.0 (own connection per body on one WAL file, plus one shared connection used one statement at a time) | 180 rows in each table, reads correct | yes, 180 bodies | none | clean | [41](41-sqlite-derby.md) |
| Apache Derby 10.17.1.0 (in-memory, one connection per body, identity column) | 180 rows, 180 distinct ids, reads correct | yes, 180 bodies | **LockLeakDetector (VERDICT): 5 ReentrantLocks held by finished workers, lock not identified, an agent-free run of the workload shows no hang (unresolved)**; NonAtomicConcurrentMapUpdateDetector skipped by an NPE (a null `toString()` key, **#1704**) | data intact; **async-test-lib defect #1704 [P3]**; VERDICT lead unresolved | [41](41-sqlite-derby.md) |
| commons-collections4 4.6.0 (`StaticBucketMap`, synchronized `LazyMap` factory, synchronized `CircularFifoQueue`) | bucket size 600, factory ran once per key (16), queue size 64 | yes, 1200 bodies | none | clean | [42](42-commons-collections4-rng.md) |
| commons-rng 1.7 (seeded generators for 7 sources, Ziggurat Gaussian sampler) | every seeded sequence equals the reference | yes, 599 compared of 600 bodies | none | clean | [42](42-commons-collections4-rng.md) |

## Scope and what was not done

- Libraries were chosen from outside `corpus-eval`, which already covers commons-lang3, commons-collections4,
  Guava, Jackson, Caffeine, Netty buffers, spring-core and HikariCP. Those were not re-probed.
- Only libraries that run in-process were probed. No database, broker or HTTP server was started, so Kafka,
  Hibernate, OkHttp, Jedis and Lucene's disk path were not covered.
- Famous applications (Tomcat, Elasticsearch, Kafka itself) were not scanned. The probes exercise library
  classes through their public API; a finding in an application's own code would need a source scan first.
- No issue was filed, no PR was opened, no commit was made. The four probes live under
  `async-findings/probes/`.

## Method and versions

- async-test-lib built from `origin/main` at `e978994f7` (latest main on 2026-11-28 rerun; the first run used `4b8f7366`, PR #1571 merge). The pom declares version 1.14.4.
- Rerun on `e978994f7`: all four probes gave the same detector signals as the first run, and every invariant held. The coroutine and agent-hook changes between the two commits did not change these results.
  Built in worktree `C:/dev/private/.wt-atl-hunt` on branch `hunt/famous-oss-2026-11-28`, installed into the
  isolated repo `C:/dev/private/.m2-hunt`, so the user's `~/.m2` and the other agent's worktrees were not touched.
- Each probe is a JUnit 5 class under `com.example`, run with the README's quick-start agent snippet:
  `-javaagent:...async-test-agent.jar=fields=true;collections=true;includes=com.example;<library package>`,
  `-Dlicense.mock.mode=true`, `-Dasync-test.report.full=true`.
- JDK 27.0.1.1 and Maven 3.10.1 locally. CI runs JDK 21, 25, 26 and 27; these runs were on 27 only.
- Build and test runs were verified from the Maven output. Claims about library source were read from the
  sources jars, which were downloaded from Maven Central and unpacked under `async-findings/src-cache/`.
  Nothing was run against a patched library.

## What is verified and what is only read

- Verified by running: every probe's pass or fail, the detector output quoted in each report, the ablation
  and control results.
- Read from source, not reproduced: the Ehcache volatile and monitor claims (checked by grep on the 3.12.0
  sources), the commons-pool2 wait loop and the `addObject` pre-check (checked by reading 2.13.1 sources).
- Not verified: whether any detector change fixes the signals described. The fix directions are proposals.


## Iteration 2 (2026-11-28, same build `e978994f7`)

New libraries this iteration: Lucene 10.6.0, Reactor 3.9.0, HdrHistogram 2.2.2. Each was picked from Maven
Central metadata for its latest release. The result is the first confirmed defect in this hunt: a small one.
HdrHistogram's `WriterReaderPhaser.flipPhase` loses the interrupt status. The detector found it, a plain test
confirmed it, and a one-method change passes the test. The fix belongs upstream, and no issue was filed.


## Iteration 3 (2026-11-28, build `e978994f7`, still latest on main)

New libraries this iteration: Netty 4.2.21.Final, Logback 1.6.8, Micrometer 1.18.0. Versions were taken from the
newest final release in Maven Central metadata. Netty gives one probable false positive. Logback and Micrometer
are clean. No new defect was confirmed in this iteration.


## Iteration 4 (2026-11-28, build `e978994f7`, still latest on main)

New libraries this iteration: RxJava 3.1.12, Gson 2.15.0, Dropwizard Metrics 4.2.40. Dropwizard gives a confirmed defect:
`ExponentiallyDecayingReservoir` can hold more samples than its bound under concurrent updates. The detector's pattern
finding was right about the code. Gson and RxJava are clean.


## Iteration 5 (2026-11-28, build `fc2e6ad1d`, latest main: PR #1575 merge)

The hunt worktree was moved to the new main and rebuilt into the isolated `.m2-hunt` repo. The other agent's checkout was not touched.
New libraries this iteration: Resilience4j 2.4.0, JCTools 4.0.7, cache2k 2.6.1.Final, each the latest release in Maven Central metadata. All three libraries are clean.
The finding is in async-test-lib. SpuriousWakeupDetector, through the agent's back-edge weave, reports a correct guarded `do { wait(); } while (cond)`, which is cache2k's `Entry.waitForProcessing`.
A copy of that method fires on 1500 threads, and the same method written as `while` is silent. See [09-cache2k.md](09-cache2k.md).


## Iteration 6 (2026-11-28, build `fc2e6ad1d`, still latest on main)

New libraries this iteration: Failsafe 3.3.2, Bucket4j 8.23.0, Conversant Disruptor 1.2.21 and Apache Commons JCS 3.2.1, each the latest release on Maven Central.
Commons JCS has a confirmed defect: `CacheAccess.putSafe` is a check-then-act, so two callers both win one key. It failed in 5 of 5 agent runs and 1 of 3 without the agent. A fix that takes one lock passed 5 of 5. No detector named the defect: the `@AfterEach` invariant caught it under `@AsyncTest` contention.
The other three libraries are clean. Conversant's atomicity signals are deliberate stale-tolerant hints.


## Iteration 7 (2026-11-28, build `fc2e6ad1d`, still latest on main)

New libraries this iteration: Eclipse Collections 13.0.0, Vavr 1.1.0, Apache Commons Configuration 2.15.1 and ConcurrentLinkedHashMap 1.4.2 (Caffeine's predecessor), each the latest release on Maven Central.
Two confirmed defects, both reproduced without the agent and both with a verified fix:
- Commons Configuration's `getList` copies the internal list outside the synchronizer's read lock, so it throws `ConcurrentModificationException` under concurrent `addProperty`.
- Eclipse Collections' `ConcurrentHashMap` resize wait swallows the interrupt.

Vavr is clean. ConcurrentLinkedHashMap's invariants held. It produced one ABA VERDICT that I could not reproduce or explain from source, recorded as unresolved.


## Iteration 8 (2026-11-28, build `fc2e6ad1d`, still latest on main)

New libraries this iteration: OGNL 3.4.17 (the latest stable; 3.5.0 is still beta), Apache Commons JEXL 3.7.1, Commons BeanUtils 1.11.0 and FreeMarker 2.3.35. These are expression and template engines with per-class caches, probed cold.
All four held their invariants. No library defect was confirmed.
The finding is in async-test-lib. SharedCollectionDetector files a map with lock-guarded writes and unguarded reads (OGNL's `HashMapCache`) as a concurrent-write violation rather than a visibility one. Controls E15 and E16 reproduce it, and the cause is one condition in `analyze()`. See [13-ognl.md](13-ognl.md).
All four probes needed `timeoutMs = 300_000`: under the full agent, introspection-heavy bodies are slow, and the default 5 s budget times out.


## Iteration 9 (2026-11-28, build `1da56ee68`, new main: PR #1584 merge)

Main had moved, so the hunt worktree was rebuilt into `.m2-hunt` on `1da56ee68`. The other agent's checkout was not touched.
New libraries this iteration: Guice 7.0.0, Joda-Time 2.15.1 and XStream 1.4.21, each the newest final release on Maven Central. All three held their invariants. No library defect was confirmed.
The finding is a third async-test-lib false positive, again in SharedCollectionDetector. A `WeakHashMap` guarded by a `Collections.synchronizedMap` one wrapper up (XStream's `StringConverter` cache) is reported as written by 6 threads with no lock. See [14-xstream.md](14-xstream.md).
The JEXL, Joda-Time and XStream caches all draw VERDICT-tier "non-atomic get-then-put" findings for plain memoization, where a duplicate load is the only cost. That pattern is worth one async-test-lib issue rather than three reports.


## Iteration 10 (2026-11-28, build `1da56ee68`, still latest on main)

New libraries this iteration: Hutool 5.8.48 (cache), fastjson2 2.0.66, Apache Velocity 2.4.1 and Jayway JsonPath 3.0.0, each the newest final release on Maven Central.
JsonPath has a confirmed defect, reproduced without the agent: its default path cache updates its map and its LRU queue in separate steps, so under concurrent reads it stops being bounded (8 allowed, 30 held). The detector's 'size-then-remove' finding pointed at it before the targeted probe confirmed it. A fix verified both ways is in [15-jsonpath.md](15-jsonpath.md).
Hutool, fastjson2 and Velocity are clean.


## Iteration 11 (2026-11-28, build `1b9c0134f`, new main: PR #1585 merge)

Main had moved, so the hunt worktree was rebuilt into `.m2-hunt` on `1b9c0134f`. The other agent's checkout was not touched.
New libraries this iteration: three JDBC pools, Commons DBCP2 2.14.0, c3p0 0.15.1 and tomcat-jdbc 11.0.29, over an in-process H2 2.5.252 database, each the newest final release on Maven Central. All three pools held every invariant without the agent.
**The headline is an async-test-lib defect: with `collections=true` the agent makes tomcat-jdbc's `getConnection()` throw.** The `Queue.isEmpty` hook adds a `peek()` call, and `FairBlockingQueue` rejects it. It is reproduced on the bare queue in a 2-thread test. A further FACT-tier interrupt false positive (store the exception, handle it later) is reproduced by control E20. See [16-tomcat-jdbc-agent-peek.md](16-tomcat-jdbc-agent-peek.md).


## Iteration 12 (2026-11-28, build `1b9c0134f`, still latest on main)

New libraries this iteration: MapDB 3.1.0, Kafka clients 4.4.0 (metrics), Prometheus client_java 1.10.0 and the OpenTelemetry Java SDK 1.68.0, each the newest final release on Maven Central.
Prometheus has a confirmed defect, reproduced without the agent. `inc()` racing `clear()` throws `NullPointerException`, or caches a removed data point so every later increment disappears. The detector's PROMPT on `StatefulMetric.noLabels` was the lead. See [17-prometheus-client.md](17-prometheus-client.md).
MapDB, Kafka's metrics and OpenTelemetry are clean.


## Iteration 13 (2026-11-28, build `5118acadf`, new main: PR #1588 merge)

Main had moved, so the hunt worktree was rebuilt into `.m2-hunt`. The other agent's checkout was not touched.
New libraries this iteration: Apache HttpCore 5.5 (both connection pools, driven directly) and Log4j 2.26.1 (live reconfiguration under load). Spring's `ConcurrentReferenceHashMap` and `ConcurrentLruCache` were skipped, since corpus-eval already covers them.
No library defect. The finding is a fourth async-test-lib false-positive class: AtomicNonAtomicUpdateDetector treats an atomic `incrementAndGet()` after an unrelated `get()` as a check-then-update, as in HttpCore's release sequence number. Control E22 reproduces it. See [18-httpcore5-log4j2.md](18-httpcore5-log4j2.md).


## Iteration 14 (2026-11-28, build `5118acadf`, still latest on main)

New libraries this iteration: Netty 4.2.21 `netty-common` (`HashedWheelTimer` and `Recycler`; Netty's `DefaultPromise` was probed in iteration 3), Kryo 5.7.1 and Prometheus simpleclient 0.16.0. commons-lang3's `concurrent` package was skipped, since corpus-eval already covers it.
Netty has a confirmed defect, deterministic without the agent: `HashedWheelTimer.start()` swallows the caller's interrupt on the first `newTimeout()`. The detectors named the line. See [19-netty-wheel-timer.md](19-netty-wheel-timer.md). The rest is clean.


## Iteration 15 (2026-11-28, build `5118acadf`, still latest on main)

New libraries this iteration: Quartz 2.5.2, Vert.x 5.2.3 and Mutiny 3.3.1.
Quartz has a confirmed defect, reproduced without the agent: `deleteJob` throws when the job's one-shot trigger completes during the call, although the trigger is already gone. A one-condition fix is verified both ways.
Vert.x and Mutiny are clean. Vert.x draws a fifth async-test-lib false-positive class: a SharedIteratorDetector VERDICT on an `Iterator` whose `next()` is built for concurrent use, reproduced by control E23. See [20-quartz-vertx.md](20-quartz-vertx.md).


## Iteration 16 (2026-11-28, build `146fb6060`, new main: PR #1589 merge)

Main had moved, so the hunt worktree was rebuilt into `.m2-hunt`. The other agent's checkout was not touched.
New libraries this iteration: Hazelcast 5.7.0 and Infinispan 16.3.2, both embedded in-process, and OkHttp 5.5.1 against an in-process MockWebServer. All three held every invariant. No defect, and no new detector false-positive class.
One recurring pattern is worth one async-test-lib note. The interrupt detectors report, at FACT tier, catches on a library's *own* worker thread where the interrupt is the thread's stop or cancel command: Netty `waitForNextTick` ([19](19-netty-wheel-timer.md)) and OkHttp `TaskRunner.awaitTaskToRun`. These are not swallowed in any harmful sense. The detector cannot tell them from a caller-thread swallow, which is the real defect class found in HdrHistogram, Eclipse Collections and Netty `start()`.


## Iteration 17 (2026-11-28, build `146fb6060`, still latest on main)

New libraries this iteration: greenrobot EventBus 3.3.1, jhalterman ExpiringMap 0.5.11 and Apache Shiro 3.0.2. All three are clean.
The finding is a sixth async-test-lib false-positive class: objects handed between threads through a pool's monitor are reported as concurrently written. Control E24 reproduces it. It also explains the unverified Velocity parser-pool and DBCP2 connection signals from iterations 10 and 11. See [21-eventbus-pooled-handoff.md](21-eventbus-pooled-handoff.md).


## Iteration 18 (2026-11-28, build `146fb6060`, still latest on main)

New libraries this iteration: Spring Framework 7.1.0 (`spring-context` executor and cache, and `ConcurrentLruCache`; corpus-eval covers only `ConcurrentReferenceHashMap`, `LinkedMultiValueMap`, `StopWatch` and conversion), Tomcat 11.0.29's `LimitLatch`, and Apache Curator 5.9.0's distributed lock against an in-process ZooKeeper.
All clean, with no new detector false-positive class. Spring and Tomcat produced no detector output at all, so I added a deliberate race to the Spring probe as a canary. The detector reported it, which shows the silence is genuine.


## Iteration 19 (2026-11-28, build `146fb6060`, still latest on main)

This iteration targeted lifecycle races (reset, remove or reconfigure while in use), the class behind several earlier confirmed defects: Prometheus `clear()`, Netty `start()`, Quartz `deleteJob`. New areas: Logback live reconfiguration, Commons Configuration's builder reset, and Dropwizard's registry `remove`.
Dropwizard has a confirmed defect, reproduced without the agent: `counter(name)` racing `remove(name)` throws a false "different type of metric" error. A fix is verified both ways. See [22-dropwizard-registry-remove.md](22-dropwizard-registry-remove.md). Logback and the Configuration builder are clean.


## Iteration 20 (2026-11-28, build `146fb6060`, still latest on main)

New libraries this iteration: Netflix Spectator 1.10.11, Netflix Hystrix 1.5.18 (end of life, still widely deployed) and Typesafe Config 1.4.10 (load against cache invalidation). All clean.
The finding is a seventh async-test-lib false-positive class, at FACT tier. SynchronizedCollectionIterationDetector reports lock-free iteration of a synchronized wrapper that only one thread ever saw: a private `Properties` copy. Reproduced by control E27, with E25 as the correctly silent twin. See [23-typesafe-confined-iteration.md](23-typesafe-confined-iteration.md).


## Iteration 21 (2026-11-28, build `146fb6060`, still latest on main)

New libraries this iteration, all with a lifecycle angle: Commons Logging 1.4.0 (`release`/`releaseAll` while loggers are fetched, as a container does on redeploy), Mustache.java 0.9.14 (cached compile under load) and Pebble 4.2.0 (render while the template cache is invalidated). All clean, with no new false-positive class.
I checked one signal in source because it could have been a real cross-render bug. Pebble's `onlyRenderInheritanceSafeNodes` flag on the shared template tree is written only once, in the constructor, so one render cannot change another's output.
Across the hunt, NonAtomicConcurrentMapUpdateDetector has now given a VERDICT on plain memoizing caches in 8 libraries: JEXL, Joda-Time, XStream, fastjson2, EventBus, Hystrix, Commons Logging and JsonPath. JsonPath was the one case where the pattern *was* part of a real defect, because its cache also broke its bound.


## Iteration 22 (2026-11-28, build `146fb6060`, still latest on main)

New libraries this iteration: Agrona 2.7.2 (Real Logic's concurrency toolkit under Aeron) and Ehcache 2.10.9.2 (the 2.x line, a separate codebase from the Ehcache 3 probed in iteration 1), both under lifecycle churn. Both clean.
A limit worth stating: Agrona performs its atomics through `Unsafe` on off-heap buffers, and the agent observes none of that. A silent Agrona run is therefore no evidence about Agrona's internals, only the invariant result is.


## Iteration 23 (2026-11-28, build `4098f4dd1`, new main: PR #1591 merge)

Main had moved, so the hunt worktree was rebuilt into `.m2-hunt`. The other agent's checkout was not touched.
New libraries this iteration: reload4j 1.2.27, Byte Buddy 1.18.17 and Javassist 3.33.0-GA. All clean, with no new false-positive class.
That is four iterations (19 to 23) with one library defect between them (Dropwizard's registry, iteration 19), down from roughly one per iteration in 6 to 15. The probes that paid off targeted small homegrown caches, pools and lifecycle methods in older libraries. Most well-known candidates of that kind have now been covered.


## Iteration 24 (2026-11-28, build `4098f4dd1`, still latest on main)

New libraries this iteration: Apache Commons VFS 2.10.0 (in-memory provider), H2 2.5.252 and HSQLDB 2.7.4 (in-memory, concurrent autocommit updates). All three libraries are correct.
Two async-test-lib results:
- **The agent's detectors keep per-object state for thread-confined objects and never drop it.** VFS under the agent ran out of a 3 GB heap. The 20-line control E29 runs out of 512 MB with the agent and passes in 2.7 s with `-Dasynctest.agent=off`. H2's lock timeouts under the agent are the same cost showing as slowness.
- **Correction:** my `*-noagent` runs were not agent-free, because the runner self-attaches to the test package. The library defects stand, and the plain-JUnit repros were genuinely agent-free. See [24](24-agent-memory-and-noagent-correction.md).


## Iteration 25 (2026-12-01, async-test-lib and async-test-agent 1.15.0 from Maven Central)

First iteration on a released build rather than a worktree build of main. The request said "1.5.0"; 1.15.0 is the latest on Central (the repo's pom and the 2026-12-01 release), so that is what the new probes pin. New libraries: Apache DataSketches 9.1.0, Alibaba Druid 1.2.28 and gRPC-java 1.86.0, each the latest release in Maven Central metadata. They were picked for invariants whose failure is a thrown exception or a lost count, to favour high-severity results.
DataSketches has a confirmed defect, reproduced without the agent and without async-test-lib: `compact()` on a shared concurrent theta sketch throws `ArrayIndexOutOfBoundsException` while threads update it (3 of 3 plain runs). Its estimate queries are fine. No detector named it. See [25](25-datasketches-compact-grpc-druid.md).
Druid is clean. gRPC is clean and gives a ninth async-test-lib false-positive class: a subclass of a concurrent collection is reported as a data-corruption risk (control E30 vs E31, issue #1685).


## Iteration 26 (2026-12-02, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New libraries: Apache Commons Lang3 3.22.0 (its hand-written `concurrent` package) and Caffeine 3.3.1, both the latest release in Maven Central metadata. Both are clean on every invariant probed, and neither gave a new async-test-lib false-positive class.
My first Lang3 breaker probe failed, and the defect was in my test: it assumed the order of a test-side counter was the order the breaker counted in. The corrected probe asserts only things that hold under any interleaving. Caffeine produced one HIGH PROMPT signal on its single-consumer queue index that I read but did not reproduce. See [26](26-lang3-concurrent-caffeine.md).

## Iteration 27 (2026-12-02, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Guava 33.8.0-jre, the latest release in Maven Central metadata. Clean on all eight invariants probed, with no detector signal at all and no new false-positive class. Stacked on iteration 26 (PR #1687). See [27](27-guava-concurrent.md).

## Iteration 28 (2026-12-02, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New libraries: HikariCP 7.1.0 and Jackson databind 2.23.0, each the latest release in Maven Central metadata. Both are correct on every invariant probed. The one detector report that stands out is accurate: NonAtomicConcurrentMapUpdateDetector on Jackson's `InternCache` describes exactly what the code does, and the source says the bound is deliberately soft. See [28](28-hikaricp-jackson.md).
Four iterations in a row (25 to 28) now have one library defect between them (DataSketches, iteration 25). Stacked on iteration 27 (#1688), which sits on 26 (#1687).

## Iteration 29 (2026-12-02, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New libraries: Hibernate Validator 9.2.0.Final and Thymeleaf 3.1.7.RELEASE, each the latest release in Maven Central metadata. Both give exact answers under a lazy-metadata race.
The finding is a tenth async-test-lib false-positive class, and the first on a very common idiom: SharedCollectionDetector reports `Collections.newSetFromMap(new ConcurrentHashMap<>())` as a data-corruption risk. Reproduced by control E32, with E33 (the same wrapper over a `HashMap`) firing too, so the detector is sensitive and reads the wrapper only. Filed as #1690 ([P3], ranked first among the open P3s). See [29](29-hibernate-validator-thymeleaf.md).

## Iteration 30 (2026-12-02, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New libraries: Apache HttpClient 5.6.5 (the newest non-beta; Central's `release` tag names 5.7-beta1) and jsoup 1.24.1. Both clean, with no new false-positive class. Control E34 shows a map filled in `@BeforeEach` and only read afterwards draws no report, which rules out one explanation for the jsoup `HashMap` signal and leaves that signal untraced. See [30](30-httpclient5-jsoup.md).

## Iteration 31 (2026-12-02, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New libraries: Groovy 6.0.1 and Apache Avro 1.12.2. Both are correct on every invariant probed.
Avro drew a VERDICT-tier report on a library that is right: a get-then-put on the `FastReaderBuilder` cache. I read it to the end. It is accurate, and benign because each racer locks the `RecordReader` it holds before using it. Controls E35 to E37 show thread-confined maps are handled, and E38 and E39 show a fresh-object miss-fill is a VERDICT by design (#1634 demotes only equal values). Filed as an unmeasured idea, #1693 ([P4]). See [31](31-groovy-avro.md).

## Iteration 32 (2026-12-02, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New libraries: Mockito 5.25.0 and protobuf-java 4.36.2. Both clean, with no new false-positive class and no VERDICT-tier report. Mockito recorded and verified 600 concurrent calls exactly; protobuf's lazily memoised size and hash agreed with a reference on every read. See [32](32-mockito-protobuf.md).
That is eight iterations (25 to 32) with one library defect between them (DataSketches, iteration 25); the well-known libraries with a lazily built shared cache are now mostly covered.

## Iteration 33 (2026-12-02, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New libraries: Apache Camel 4.23.0 and jOOQ 3.21.10. Both clean: every message delivered, every reply and rendered SQL exact. No new false-positive class and no VERDICT-tier report. Both first runs failed on mistakes in my probes (a Camel simple-language operator that does not exist, an unquoted H2 table name), which the report records. See [33](33-camel-jooq.md).

## Iteration 34 (2026-12-02, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New libraries: JGroups 5.5.8.Final and Apache HttpClient 4.5.14 (the legacy line, 4.x pool code separate from 5.x).
JGroups has a confirmed low-severity defect, reproduced without the agent and without async-test-lib: `NAKACK2.num_messages_sent` is a plain `int` incremented by every sending thread, and it undercounts by 1.6 to 2.8 percent of 40000 sends in 3 of 3 runs. Message delivery itself is exact. The AtomicityValidator named the field, so this is a true positive from the library under test. HttpClient 4.5.14 is clean. See [34](34-jgroups-httpclient4.md).

## Iteration 35 (2026-12-02, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New libraries: Apache MINA 2.2.10 and commons-pool 1.6 (the 1.x line, a separate codebase from the 2.x probed in iteration 1).
MINA has a confirmed medium-severity defect, reproduced without the agent and without async-test-lib: `TextLineEncoder` keeps one non-thread-safe `CharsetEncoder` per session and uses it in every writing thread, so concurrent `session.write` calls lose 3 to 8 of 40000 messages with no error to the caller. The probe's own count assertions passed at 600 writes; the VERDICT-tier SharedCharsetCoderDetector named the encoder anyway. commons-pool 1.6 is clean. See [35](35-mina-textline-encoder.md).
Iterations 34 and 35 each found a library defect, after eight iterations (26 to 33) with none.

## Iteration 36 (2026-12-02, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New libraries: BouncyCastle 1.87 and, as a second probe in an existing library, commons-lang3's `FastDateFormat`. Both clean, with no detector report on BouncyCastle at all, no new false-positive class and no VERDICT-tier report. See [36](36-bouncycastle-lang3-time.md).

## Iteration 37 (2026-12-02, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New libraries: ICU4J 79.1 and commons-text 1.15.0. Both clean, with one PROMPT-tier report each and no VERDICT-tier report. See [37](37-icu4j-commons-text.md).

## Iteration 38 (2026-12-02, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New libraries: SnakeYAML 2.7 and commons-codec 1.23.0. Both clean, with no detector report of any tier. See [38](38-snakeyaml-commons-codec.md).

## Iteration 39 (2026-12-02, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New libraries: commons-math3 3.6.1 and commons-io 2.22.0, probed on their counting classes after the JGroups counter defect. Both clean. See [39](39-commons-math3-commons-io.md).

## Iteration 40 (2026-12-02, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New libraries: commons-compress 1.28.0 and commons-csv 1.14.1. Both clean. The compress probe ran at about 1.9 s per body under the agent, cause not measured. See [40](40-commons-compress-csv.md).

## Iteration 41 (2026-12-02, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New libraries: SQLite JDBC 3.54.1.0 (clean) and Apache Derby 10.17.1.0 (data intact). Derby exposed an async-test-lib defect: a map key whose `toString()` returns null makes NonAtomicConcurrentMapUpdateDetector throw and be skipped (issue #1704 [P3], control E40). It also drew a VERDICT-tier LockLeakDetector report of 5 locks held by finished workers that I could not identify or confirm. See [41](41-sqlite-derby.md).

## Iteration 42 (2026-12-02, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New libraries: commons-collections4 4.6.0 and commons-rng 1.7. Both clean, no detector report of any tier. See [42](42-commons-collections4-rng.md).

## Iteration 43 (2026-12-02, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New libraries: nimbus-jose-jwt 10.11 and jjwt 0.13.0, picked because a concurrency defect there would be high or critical. Shared signing, verification and encryption were clean on both, with no detector report. nimbus-jose-jwt's caching JWKSource can miss a just-published key once when another refresh is in flight (low severity, fails closed, reproduced without the agent and without async-test-lib, possibly intended). See [43](43-nimbus-jose-jwt-jjwt.md).

## Iteration 44 (2026-12-02, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New libraries: MyBatis 3.6.0 and Apache Santuario xmlsec 4.0.4, picked because a defect there would be high or critical. MyBatis has a high-impact finding on its opt-in second-level cache: a session that read before another session's write and commits after it puts the old row back, and every later session reads it. Reproduced 5 of 5 with MyBatis and H2 only; it may be known upstream. Santuario is clean. See [44](44-mybatis-xmlsec.md).

## Iteration 45 (2026-12-02, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New libraries: UnboundID LDAP SDK 7.0.6 and Apache MINA SSHD 2.20.1, picked for authentication and session isolation. Both held every invariant. SSHD has a medium defect: `ClientChannel.waitFor` and `awaitUninterruptibly` drop a thread's interrupt, reproduced 5 of 5 without the agent. SSHD also exposed a FACT-tier HIGH false positive in async-test-lib, on 1.15.0 and on main: SpuriousWakeupDetector reports a guarded wait loop whose backward jump tests the deadline (issue #1725 [P2]). See [45](45-unboundid-sshd.md).

## Iteration 46 (2026-12-02, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New libraries: Spring Security 7.2.0 (session control and crypto) and Google Tink 1.24.0. Spring Security's `maximumSessions = 1` is bypassed by simultaneous logins (87 of 100 users over the limit in the probe, up to 6 sessions; reproduced without the agent; high severity, known upstream as spring-security #18155). Its crypto and Tink are clean. async-test-lib: `fields=true` made BCrypt about 100x slower outside a run and about 400x inside one, and the timeout reported a possible deadlock (issue #1729 [P3]). See [46](46-spring-security-tink.md).

## Iteration 47 (2026-12-03, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New libraries: ShedLock 7.12.0 and db-scheduler 17.3.0, picked because their failure is a task run twice. Both held under contention with no detector report. One low, documented behaviour: a ShedLock holder that overruns `lockAtMostFor` releases its successor's lock when it unlocks. See [47](47-shedlock-db-scheduler.md).

## Iteration 49 (2026-12-03, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New libraries: Hibernate ORM 7.4.17 and Jdbi 3.55.0. Ids, optimistic locking, row mapping and database updates held. **async-test-lib defect, #1735 [P2]**: `CompletableFutureCompletionLeakDetector` (VERDICT) reports futures that lost a `putIfAbsent` race and were never visible, 31790 of them on a correct Jdbi run. Report number 48 is reserved. See [49](49-hibernate-jdbi.md).

## Iteration 50 (2026-12-03, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New libraries: Narayana 7.3.4 and JobRunr 9.1.0, picked because their failure is a half-committed transaction or a job run twice. Commits racing the 1 s transaction reaper ended consistently in 960 bodies; 80 jobs enqueued three at a time ran once each. No new async-test-lib issue. See [50](50-narayana-jobrunr.md).

## Iteration 51 (2026-12-03, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New libraries: Apache Fory 1.7.8 and Flyway 13.13.0. Shared serialization returned every caller its own object and concurrent migration applied each script once. **Flyway defect, medium**: schema creation retries swallow interrupts, found by `InterruptSwallowingDetector` (FACT) and reproduced without the agent. No new async-test-lib issue. See [51](51-fory-flyway.md).

## Iteration 52 (2026-12-03, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New libraries: Liquibase 5.0.4 and Axon Framework 5.4.2. **Liquibase, high**: threads of one JVM updating even separate databases leave changelog locks held after `update()` returns (30 to 49 of 100, control 0), blocking the next deployment. Known upstream (liquibase#7956), fixed by #7957 and not yet released. Axon's optimistic appends held; its in-memory engine never releases opened streams (medium). No new async-test-lib issue. See [52](52-liquibase-axon.md).

## Iteration 53 (2026-12-03, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New libraries: Java-WebSocket 1.6.0 and Xodus 2.0.1. 4800 echoed messages and 4000 transactions came through with nothing lost or damaged. The Xodus probe took 200 to 339 s under `fields=true`, most of it on the telemetry drain thread; added to #1729. No new async-test-lib issue. See [53](53-websocket-xodus.md).

## Iteration 54 (2026-12-03, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New libraries: Nitrite 5.4.2 and EclipseStore 4.3.0. The unique index held under eight simultaneous inserts and 1600 concurrently stored entries survived a restart. **async-test-lib defect, #1757 [P3]**: `InterruptMonitor` (FACT) says an `InterruptedException` was caught at a handler that never ran. See [54](54-nitrite-eclipsestore.md).

## Iteration 56 (2026-12-03, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New libraries: Apache Artemis 2.57.0 and ZooKeeper 3.10.0. **High, Artemis**: concurrent sends with the same duplicate-detection id are all accepted (transacted: 366 to 400 delivered for 50 ids, open upstream as ARTEMIS-6366; auto-commit: 55 to 59, not mentioned there). ZooKeeper's version checks, transactions and sequential nodes held. **Two async-test-lib defects, both P1**: #1760, the agent hangs a test on `Semaphore.release(Integer.MAX_VALUE / 2)`; #1761, a wrapped rethrow of an interrupt reported as swallowed when an outer try catches something else. See [56](56-artemis-zookeeper.md).

## Iteration 57 (2026-12-03, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New libraries: Agroal 3.3 and Atomikos 6.0.1. **High, Agroal**: closing a connection with an open transaction commits it (auto-commit on) or leaves it for the next user to commit (auto-commit off); HikariCP rolls it back. A connection shared by two borrowers after a concurrent close was also seen, known upstream and fixed on main. Atomikos committed no half transaction across 960 transactions timed around its timeout. No new async-test-lib defect. See [57](57-agroal-atomikos.md).

## Iteration 58 (2026-12-03, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New libraries: EclipseLink 5.0.2 and ActiveMQ Classic 6.4.0 with KahaDB. Both held: no lost update, stale read or duplicate id in EclipseLink; no lost or twice-committed message in ActiveMQ across a broker restart. Two async-test-lib defects: a repeated `countDown()`, which `CountDownLatch` permits, is graded VERDICT (#1767, P1), and `AtomicityValidator` makes run time grow quadratically with rounds (#1768, P2). EclipseLink's statement cache fill is a second real instance of #1693. See [58](58-eclipselink-activemq.md).

## Iteration 59 (2026-12-03, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New libraries: Weld SE 7.0.0 and Undertow 2.4.4. Both held what was raced: Weld built every singleton once across 600 fresh containers and kept request beans per thread; no Undertow session survived a logout racing a session-id change in 2000 bodies. No new async-test-lib defect. See [59](59-weld-undertow.md).

## Iteration 60 (2026-12-03, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New libraries: OpenJPA 4.2.0 and Vibur DBCP 26.0. **High, OpenJPA**: with the query cache on, a query can return a value older than the caller's own commit, and can keep returning it after all writes stop (5 of 6100 trials, 0 in every control). **High, Vibur**: a connection closed after a failed transaction is lent on with the transaction open, and the next borrower's commit makes the half transfer permanent. No new async-test-lib defect. See [60](60-openjpa-vibur.md).

## Iteration 61 (2026-12-03, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New libraries: Spring Batch (6.0.0 to 6.1.0) and Spring Integration JDBC 7.2.0. **Critical, Spring Batch**: two concurrent restarts of a failed job both run it, on PostgreSQL 36 to 50 of 50 times in 6.x and 0 of 150 in 5.2.6; known upstream as spring-batch#5397. **High, Spring Integration**: after `expireUnusedOlderThan`, two threads can hold the same JDBC lock and another node can take it while one still holds it. No new async-test-lib defect. See [61](61-spring-batch-spring-integration.md).

## Iteration 62 (2026-12-03, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Spring Modulith 2.2.0. **High**: overlapping resubmissions of failed event publications run a listener twice, 10 to 45 of 400 events per run with 8 threads and no induced delay, 0 when resubmissions are made one at a time; known upstream as spring-modulith#1971 with fix #1972 open. No new async-test-lib defect. See [62](62-spring-modulith.md).

## Iteration 63 (2026-12-03, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New libraries: Ebean 19.6.0 and ArcadeDB 26.11.1. **High, Ebean**: a bean cache miss that overlaps a commit leaves the old row in the L2 cache; later updates through it are refused with `OptimisticLockException` (13 to 17 of 2000 accounts per run when the cache is cleared meanwhile; deterministic with a held reader). ArcadeDB held. No new async-test-lib defect. See [63](63-ebean-arcadedb.md).

## Iteration 64 (2026-12-03, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New libraries: JBeret 3.2.0.Final (Jakarta Batch) and Apache Jena 6.3.0. **High, JBeret**: concurrent restarts of one failed job execution all start, 44 to 50 of 50 instances completed twice with two callers on H2 and PostgreSQL, up to 8 times with eight; 0 when made one after the other. Jena held. No new async-test-lib defect. See [64](64-jberet-jena.md).

## Iteration 65 (2026-12-03, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Apache Cayenne 4.2.3. **High**: a lookup by primary key keeps returning an old row after reads and commits overlap (192 to 200 of 200 accounts with one writer and a few readers, H2 and PostgreSQL); with optimistic locking the row can then not be written, without it a single writer silently loses updates. Controls with the shared cache off: 0. 5.0-RC1: 0. Not reported upstream. No new async-test-lib defect. See [65](65-cayenne.md).

## Iteration 66 (2026-12-03, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: DataNucleus 6.0.11 (JPA). **High**: with `Cache.evict` running beside writes, the second level cache hands out mixed or old state; eight writers lose 6 to 41 successful commits per run despite `@Version`, and a single writer loses updates or is locked out of the row (PostgreSQL). Cache off, or nothing evicted: 0. Not reported upstream. No new async-test-lib defect. See [66](66-datanucleus.md).

## Iteration 67 (2026-12-03, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Apache Ratis 3.3.1. A replicated counter held: 45 leader stops under linearizable reads and 13 under the default option, no increment lost or applied twice, no old read. No new async-test-lib defect. See [67](67-ratis.md).

## Iteration 68 (2026-12-03, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Spring Statemachine 4.0.2. **High, known upstream, project unmaintained**: of two events sent at once to one machine, both callers are told `ACCEPTED` and one event is silently dropped (984 to 996 of 1000 rounds; 0 in sequence); no listener reports it. No new async-test-lib defect. See [68](68-spring-statemachine.md).

## Iteration 69 (2026-12-04, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Apache Iceberg 1.12.0. Held: concurrent writers racing a JDBC catalog table (appends, compactions, property updates, table creation, rollback-vs-expiry, two-step transactions) never lost or duplicated an acknowledged commit; losers were refused with an exception. No new async-test-lib defect. See [69](69-iceberg.md).

## Iteration 70 (2026-12-04, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Redisson 4.8.0, run against jedis-mock (a pure-Java, in-process RESP server, no Docker). Held: `RLock` and `RSemaphore` under concurrent racing never let two threads inside at once or lost a count. An explicit lease shorter than the critical section lets a second thread in while the first is still running, matching Redisson's own documented watchdog trade-off, not a defect. No new async-test-lib defect; two VERDICT findings read as jedis-mock artifacts (a connection-pool semaphore snapshot, and a Redisson-specific pub/sub subscribe jedis-mock likely does not support), not confirmed. See [70](70-redisson.md).

## Iteration 71 (2026-12-04, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: RocksDB 11.14.0 (rocksdbjni). Held: a `WriteBatch` never landed half of its two puts; `OptimisticTransactionDB`'s conflict detection matched its final value exactly to its non-conflicting commit count, over 4 and 8 racing writers; `TransactionDB` (pessimistic) lost nothing; a reader's `Snapshot` never disagreed with itself while writers raced underneath. A plain get-then-put control (no transaction) lost updates as expected, since RocksDB makes no such promise there. No async-test-lib run this iteration: a `@AsyncTest` body crashed the forked Surefire JVM even with the agent off, so unrelated to async-test-lib; not investigated further. See [71](71-rocksdb.md).

## Iteration 72 (2026-12-04, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Lettuce 7.9.0 against jedis-mock. Held: a shared connection racing INCR never lost a count; a connection-pool borrower's own INCR sequence never ended wrong; async SET/GET pairs never resolved to another caller's value. A @AsyncTest attempt crashed afterward with an IllegalStateException from Lettuce's new MaintenanceAwareExpiryWriter timer, not chased further (may be a real Lettuce 7.x issue or a harness artifact). See [72](72-lettuce.md).

## Iteration 73 (2026-12-04, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Kafka clients 4.4.0, against a single-node embedded KRaft broker (no Docker). Held: a shared idempotent KafkaProducer raced by 1, 4 and 8 producer threads never lost or duplicated a send, and kept each thread's own records in order within their partition. A @AsyncTest sharing one producer across 6 threads/100 invocations ran clean on all 149 detectors. Transactional producers under concurrency were tried but the embedded single-broker setup made concurrent coordinator discovery too slow to reach a result; not reported as a finding. See [73](73-kafka-clients.md).

## Iteration 74 (2026-12-04, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Eclipse JGit 7.8.1. **High, not reported upstream**: on a reftable repository, threads sharing one `Repository` can all win the same compare-and-swap; 397 to 620 updates reported successful left 200 commits on the branch, and two callers can both create the same tag or branch. Files backend, per-thread instances and atomic batches held. Cause confirmed by a patch. No new async-test-lib defect. See [74](74-jgit.md).

## Iteration 75 (2026-12-04, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: QuestDB 10.2.0, in-process. Held: 8 concurrent writers beside schema changes, dedup upserts, counter updates, two-row transactions, materialized views and HTTP line protocol ingestion lost, duplicated or mis-aggregated nothing that was acknowledged. A `@AsyncTest` run was clean; an earlier hang came from the probe leaking connections up to the server's limit of 64. No new async-test-lib defect. See [75](75-questdb.md).

## Iteration 76 (2026-12-04, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Delta Kernel 4.4.1, tables on a local filesystem, run on Linux (WSL2). **High, not reported upstream**, on storage Delta documents as possibly unsupported for concurrent writes: 8 writers left the table unreadable in 12 of 12 cases, and commits reported successful were gone. The guard in `HDFSLogStore` never engages for `file:` paths, on 4.4.1 or on `master` after upstream's lock fix; adding one condition held. No new async-test-lib defect. See [76](76-delta-kernel.md).

## Iteration 77 (2026-12-04, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Moquette 0.18.2, embedded MQTT broker. **High, no upstream report found**: two ways to lose QoS 1 and 2 messages the publisher was told had arrived. A fixed 32-message session queue, new in 0.18.1, discards the rest (1000 published to an away subscriber, 32 delivered; 0.17 delivered 1000). On both versions, publishes after a reconnect reuse the packet ids of unacknowledged ones and replace them (8 unacked then 8 new: 0 redelivered), confirmed by a patch. No new async-test-lib defect. See [77](77-moquette.md).

## Leftover pool and cache findings (2026-12-04, local build with the fixes for #1752, #1753, #1754 and #1755)

Reruns the 8 probes #1755 named. HikariCP's `PoolEntry.connection` and FreeMarker's three field findings are now silent. Mustache's `GuardedBinding.prevWrappers` is a real race that fixes itself. **Velocity's `DuckType` caches are plain `HashMap`s written by every rendering thread with no lock, a real race still in Velocity 2.5.** Pebble's and Thymeleaf's list reports are false alarms with one cause, fixed in #1820: a reader that came after every write was still counted as overlapping them. Their remaining field reports are real but harmless caches. **Camel's filter and choice statistics lose 2.3% to 6.7% of their counts under 8 threads, still in 4.24.0.** EventBus's method cache is harmless, and FreeMarker's built-in map is the static-initializer false alarm in #1616. See [78](78-leftover-pool-findings.md).

## Iteration 78 (2026-12-04, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: OrientDB 3.2.58, embedded. **High, no open upstream report found**: a transaction that updates a record another transaction has deleted commits successfully, the update is discarded and the rest is stored; on graphs this leaves edges pointing at deleted vertices (122 to 161 per threaded run, surviving reopen). Cause confirmed by a patch. Counters, unique indexes, transfers and sequences held. No new async-test-lib defect. See [78](78-orientdb.md).

## Iteration 79 (2026-12-04, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: SOFAJRaft RheaKV 1.4.1, three nodes in one JVM. **Critical, no upstream report found**: on RocksDB, the default storage, `compareAndPut`, `putIfAbsent` and `getAndPut` applied in one batch are all judged against the value before the batch. Several callers win, the three replicas keep different values (47 to 72 of 100 contended keys), and reads change at failover; a follower that catches up after a restart diverges with a single sequential client. Cause confirmed by a patch. New async-test-lib defect: InterruptMonitor reports as FACT a catch that rethrows through a helper (#1821). See [79](79-rheakv.md).

## Iteration 80 (2026-12-04, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Apache Ignite 3.1.0, one embedded node. **Critical, known upstream (IGNITE-24233, open since 2025-01)**: a read-write transaction that outlives its timeout is rolled back, and `commit`, `commitAsync`, `runInTransaction` and `runInTransactionAsync` report success, embedded and thin client, also at the default 30 s timeout. A contended counter loses committed increments with no sleep anywhere. Cause confirmed by a patch. Serializability checks otherwise held. No new async-test-lib defect. See [80](80-ignite3.md).

## Iteration 81 (2026-12-04, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Apache RocketMQ 5.5.1, one name server and broker. **Critical, no upstream report found**: compacting a topic while it is being written loses the newest acknowledged values of its keys, silently and for good (798 to 1,600 of 3,200 keys in 4 of 7 runs at a 1 s compaction interval, two of them under `@AsyncTest`). `CompactionLog.replaceFiles` empties the live file list without the put lock and a writer starts a new file over the compacted head. Cause confirmed by patches. Delivery, delay, transaction, pop and recall checks held. No new async-test-lib defect. See [81](81-rocketmq.md).

## Iteration 82 (2026-12-04, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Apache Paimon 2.1.1, filesystem catalog. **Critical**: a batch `commit()` that throws "File deletion conflicts detected" has already published its rows, so running the job again doubles them (a table that should sum to 800 read 960 to 2,580 over 15 runs; 70 for 60 single threaded with default options). Cause confirmed by patch. Upstream reported the same two-snapshot shape for one Spark path the same day (apache/paimon#11693); the separate-jobs case and the doubled rows were not found. New async-test-lib defect [#1833](https://github.com/PIsberg/async-test-lib/issues/1833) (P1): the agent breaks classes loaded by a loader that cannot see the library, even with no options. See [82](82-paimon.md)

## Iteration 83 (2026-12-04, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Apache Hudi 1.2.1, Java write client. **Critical**: with several writers, each in its own partition, `commit()` throws after the data is committed (two writers racing on the same pending clean), so rerunning an `insert` duplicates its rows (602 rows for 328 keys under `@AsyncTest`; 268 to 276 for 244 in plain runs with default options). Cause confirmed by patch. Upstream closed this race as fixed (apache/hudi#16187); it still reproduces. No new async-test-lib defect. See [83](83-hudi.md)

## Iteration 84 (2026-12-05, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Eclipse RDF4J 6.1.0 (memory, native and LMDB stores). **Critical**: an `LmdbStore` written with the default configuration cannot be opened again (6.0.0 to 6.2.0-M1); on Windows an `LmdbStore` commit can hang forever with nothing running concurrently (two causes, both confirmed by patch); `MemoryStore` lets two `SERIALIZABLE` transactions claim the same name and `NativeStore` snapshot readers see the old and the new value at once; the unreleased 6.2.0 loses `SERIALIZABLE` increments on `NativeStore` and `LmdbStore`. New async-test-lib issues [#1840](https://github.com/PIsberg/async-test-lib/issues/1840) (P2, no worker stack in a virtual-thread timeout), [#1841](https://github.com/PIsberg/async-test-lib/issues/1841), [#1842](https://github.com/PIsberg/async-test-lib/issues/1842) and [#1843](https://github.com/PIsberg/async-test-lib/issues/1843) (P3). See [84](84-rdf4j.md)

## Iteration 85 (2026-12-05, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: JanusGraph 1.2.0 (BerkeleyJE and in-memory backends). **High**: one interrupted thread, or a Gremlin executor evaluation timeout, leaves an embedded BerkeleyJE graph refusing every transaction until the JVM restarts (known upstream, JanusGraph#2120, still open); a multi-threaded transaction with automatic schema creation throws `SchemaViolationException` in most threads on first use of a name and can commit vertices from calls that threw (cause confirmed by patch). Uniqueness constraints with `LOCK` held in every test. No new async-test-lib defect; `InterruptMonitor` correctly found a swallowed interrupt in JanusGraph. Apache Jackrabbit Oak 2.8.0 was tried first; its lock and identical-write races are documented behaviour. See [85](85-janusgraph.md)

## Iteration 86 (2026-12-05, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Netflix Hollow 7.17.0. **High**: `HollowSparseIntegerSet` following delta updates drops the value of every modified record, so a set of 1,000 ids that never leave the data was empty after 60 deltas (cause confirmed by patch; known upstream, Netflix/hollow#873, open). Producers, indexes under resharding, failed cycles and the new version holds held. New async-test-lib issue [#1848](https://github.com/PIsberg/async-test-lib/issues/1848) (P2): with `fields=true`, scanning an atomic array is quadratic (80,000 elements: 77 s against 1 ms). See [86](86-hollow.md)

## Iteration 87 (2026-12-05, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Apache Qpid Broker-J 10.1.1 with qpid-jms 2.11.0. **High**: a transacted `commit()` returns although the broker rejected messages in the transaction, which are then lost: under async-test-lib 400 committed transfers delivered 400 debits and 50 credits (cause confirmed by patch; one of the four triggers is QPIDJMS-349, open since 2017). Conservation under rollbacks, dropped connections and restarts held. No new async-test-lib issue. See [87](87-qpid-broker.md)

## Iteration 88 (2026-12-05, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Apache TinkerPop 3.8.3 `TinkerTransactionGraph`. **High**: `addEdge` to a vertex another transaction removed commits an edge without it, closing such a graph empties the file it saved before, and concurrent commits of different vertices drop one from the index or half-commit a transaction. Library: with `fields=true` memory grows quadratically on virtual workers (#1857), and a field `isDeleted` is reported as `deleted` (#1858). See [88](88-tinkergraph.md).

## Iteration 89 (2026-12-05, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Cojen Tupl 1.9.1, an embedded transactional database. **Critical**: a rolled back transaction on one thread can silently replace a large record with Tupl's internal descriptor bytes, persisted (also seen after plain concurrent commits; one-condition patch). **High**: a checkpoint during a rollback leaves a database that never opens again (confirmed by patch), and online snapshots taken during compaction with writers restore corrupt (cause not found). Library: analysis with `fields=true` outlasts its budget quadratically (#1865), and without `collections=true` a lock-guarded setter is reported as unlocked (#1866). See [89](89-tupl.md).

## Iteration 90 (2026-12-05, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: QuickFIX/J 3.0.2, a FIX engine. Reconnects under load lost nothing. **QuickFIX/J defect, high**: a session reset (`ResetOnDisconnect`, `reset()`) running while the application sends damages the message store, so a resend delivers another message under the number and the order is never delivered (patched). **async-test-lib [#1871](https://github.com/PIsberg/async-test-lib/issues/1871) [P1]**: default agent options report a setter on a per-thread object as shared. See [90](90-quickfixj.md).

## Iteration 91 (2026-12-05, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Eclipse Milo 1.1.8, an OPC UA server and client. High: after a connection cut of 300 ms the next event or data change of a quiet subscription arrives after about 20 s, because the server keeps the dead channel's Publish requests in front of the new ones (confirmed by patch; 1.2.0-RC4 too). Medium: a second cut while the client is repairing the gap loses events for good, with the client told. See [91](91-milo.md)

## Iteration 92 (2026-12-05, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: HiveMQ MQTT Client 1.4.2. High: after a reconnect to a broker with a smaller Receive Maximum the client publishes one window and then nothing, state `CONNECTED`, futures never complete (confirmed by patch). High: after one cut, a manual-ack QoS 1 subscriber that is behind disconnects itself about once a second and stops making progress, 12 of 40 messages in 230 s (confirmed by patch). async-test-lib names neither: [#1950](https://github.com/PIsberg/async-test-lib/issues/1950) [P3], [#1951](https://github.com/PIsberg/async-test-lib/issues/1951) [P4]. See [92](92-hivemq-client.md).

## Iteration 93 (2026-12-05, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: RSocket-Java 1.1.5. High: after a half-open connection drop the server ignores the client's RESUME until its keepalive timeout, 99 s with default settings, and then ends the session if more than the 100,000 byte cache was produced meanwhile (confirmed by patch). Two-sided cuts resumed exactly in every run. **async-test-lib [#1952](https://github.com/PIsberg/async-test-lib/issues/1952) [P2]**: fields owned by a work-in-progress drain loop are reported as raced; detection support for the finding is [#1953](https://github.com/PIsberg/async-test-lib/issues/1953) [P4]. See [93](93-rsocket.md).

## Iteration 94 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: netty-socketio 2.0.14. High: a long-polling response discards the packet after its 50th (patched). High: a join concurrent with a leave of the same room is lost (patched). Medium: a waiting long-poll is not answered after close. async-test-lib names none of the defects (#1955 to #1958). See [94](94-netty-socketio.md).

## Iteration 95 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: JeroMQ 0.6.0. High: a refused inproc bind takes the address from its owner (patched). High: `ZContext.close()` hangs when a socket is created during it (patched; async-test-lib catches it by timeout). The timeout report calls a thread asleep in `select()` a livelock (#1960); the bind overwrite is not detected (#1959). See [95](95-jeromq.md).

## Iteration 96 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Alibaba Sentinel 1.8.10. High: a call admitted before a breaker opened closes it from half open (patched). High: a newly opened breaker can go half open at once (patched). async-test-lib names neither (#1961, #1962) and gives a `VERDICT` leak on a static daemon thread (#1963). See [96](96-sentinel.md).

## Iteration 97 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Wisp 2.5.0. High: a cancel promise never completes across a shutdown (patched). High: `remove()` can lose a newly scheduled job, which then runs beside a replacement (patched). Medium: cancel during schedule throws (patched). async-test-lib detects both high ones with `fields=true;collections=true` as `VERDICT` and is quiet on the patched build; no issue filed. See [97](97-wisp.md).

## Iteration 98 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: MBassador 1.3.2. High: an unsubscribed listener is relinked by a second cleanup and receives every later message (patched). High: a handler that restores the interrupt flag kills the dispatchers (patched). async-test-lib names neither (#1964, #1965). See [98](98-mbassador.md).

## Iteration 99 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Eclipse Californium 3.14.0 (CoAP). High: a new observer can be left on the old value for good (4 of 3,000; patched 0). High: concurrent GETs of a block-wise resource cancel each other and asynchronous callers get no callback (patched). Low: an early notification is delivered only by retransmission. async-test-lib names none (#1967, #1968, #1969) and gives a false `VERDICT` on a correct buffer (#1966). See [99](99-californium.md).

## Iteration 100 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: SNMP4J 3.13.2. High: a retry timer reports a timeout for a request already answered, and `TableUtils` ends tables with "Request timed out" (14 of 400 near the timer; patched 0). Medium: a retry survives `cancel()` (patched). async-test-lib names neither (#1970, #1971). SNMPv3 discovery under 32 threads held. See [100](100-snmp4j.md).

## Iteration 101 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: sshj 0.41.2. Medium: `rekey()` during an SFTP transfer deadlocks the channel lock against the transport reader and fails the transfer after 30 s (12 of 19 downloads; patched 0 of 20). Server-initiated rekeys held. async-test-lib names no cycle (#1972). See [101](101-sshj.md).

## Iteration 102 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: async-http-client 3.0.15. Medium: `cancel()` on a finished request calls `onThrowable` after `onCompleted` (19,339 of 20,000 when cancelled 100 ms late; patched 0). No mixed-up responses in 60,000 requests. Not detected by async-test-lib (added to #1970). See [102](102-async-http-client.md).

## Iteration 103 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Aeron 1.54.3. No defect: 3.2 million messages from 16 senders through one concurrent IPC publication, channel open/close churn and 20 KB UDP messages from 8 senders all arrived intact. Two early alarms were probe errors, recorded in the report. No issue filed. See [103](103-aeron.md).

## Iteration 104 (2026-12-06, plain Java only; async-test-lib not run)

New library: Apache Pekko 2.0.0. `CircuitBreaker` half-open admitted exactly one call in 1,550 rounds and `Scheduler.cancel()` never ran a task it reported cancelled (only 9 cancels won the race). No defect, no issue. Actors, ask and streams were not probed. See [104](104-pekko.md).

## Iteration 105 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: ClassGraph 6.0.3 (needs JDK 25). No defect: 2,320 concurrent scans all saw the same 135 classes. async-test-lib side: `fields=true` made a 200-scan test at least 30 times slower and failed it on its timeout (#1973). See [105](105-classgraph.md).

## Iteration 106 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Spring Retry 2.0.13 (archived; moved to spring-attic). Medium: `CircuitBreakerRetryPolicy` throws `NullPointerException` under concurrent use (36 to 55 of 3,200 threads; patched 0), a residual of a 2022 fix. The `fields=true` agent names the racy fields at prompt level; default reports nothing; no issue filed. See [106](106-spring-retry.md).

## Iteration 107 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Apache Commons Exec 1.6.0. No defect: 600 watchdog-supervised child processes (including 131 with the kill racing the exit) gave exactly one callback each and left no child behind, and 500 captured outputs were byte-exact. No issue filed. See [107](107-commons-exec.md).

## Iteration 108 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: ModelMapper 3.2.8. No defect: 40,000 first-use mappings from fresh mappers and about 200 million mixed mappings on shared mappers were all correct. A second `fields=true` slowdown data point (4.6 times) went onto #1973. See [108](108-modelmapper.md).

## Iteration 109 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: LangChain4j 1.24.1. `MessageWindowChatMemory.add()` loses messages under concurrent use (2,258 of 6,400 kept at 16 threads; already open upstream as #7254). Only `fields=true` reports it; issue [#1974](https://github.com/PIsberg/async-test-lib/issues/1974) filed. See [109](109-langchain4j.md).

## Iteration 110 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Apache Tika 4.2.0. No defect in a shared `Tika` facade (24,300 results equal). Default-agent atomicity prompts on per-call handlers added as a data point to #1871; fields mode 8.9 times slower. No new issue. See [110](110-tika.md).

## Iteration 111 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Apache Maven Resolver 2.0.26. Concurrent deploys of different versions into one file repository lose versions from `maven-metadata.xml` (21 of 160 listed; 160 of 160 with the deployer's lock made exclusive). async-test-lib reports nothing about it; issue [#1975](https://github.com/PIsberg/async-test-lib/issues/1975) filed. See [111](111-maven-resolver.md).

## Iteration 112 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: GreenMail 2.1.16. No defect: 3,200 concurrent SMTP deliveries all stored once, and 1,440 IMAP appends under 24 concurrent readers all stored. No issue filed. See [112](112-greenmail.md).

## Iteration 113 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Apache Ivy 2.6.0. With the default `no-lock` strategy, 8 concurrent resolves over one cache fail in 39 of 40 cases; a file lock strategy gives 0 failures in 4,000. async-test-lib sees nothing about the cache files; added as a second case to #1975. See [113](113-ivy.md).

## Iteration 114 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: tinylog 2.8.1. The buffered rolling file writer synchronizes on a field it reassigns at every rollover: 16 threads lose about 300 of 48,000 lines and duplicate 3,500 to 6,200 (0 with a final lock). `SynchronizedNonFinalDetector` reports it with `fields=true` only; issue [#1976](https://github.com/PIsberg/async-test-lib/issues/1976) filed. See [114](114-tinylog.md).

## Iteration 115 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: jboss-logmanager 3.2.2.Final. `AsyncHandler.close()` closes its nested handlers while the drain thread still holds queued records: 47,078 of 48,000 lines lost at 16 threads, 0 with a join. The synchronous rotating handler was clean. A shutdown-ordering rule is new to async-test-lib: issue [#1978](https://github.com/PIsberg/async-test-lib/issues/1978) filed; data point added to #1871. See [115](115-jboss-logmanager.md).

## Iteration 116 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: logstash-logback-encoder 9.0. No library defect (drops on a full ring buffer are by design). It exposed a bug in async-test-agent: `fields=true` throws `InternalError: Field not found at offset` into the application for a VarHandle on an inherited field (Disruptor `Sequence`). Issue [#1979](https://github.com/PIsberg/async-test-lib/issues/1979) [P2]. See [116](116-logstash-logback.md).

## Iteration 117 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: zipkin-reporter 3.5.3. No defect: spans lost at `close()` or after one `flush()` are dropped by design with a warning, and a running reporter delivered 24,000 of 24,000. A version check on #1979 (the `InternalError` also occurs in agent 1.14.3 and 1.14.4) is the only issue activity. See [117](117-zipkin-reporter.md).

## Iteration 118 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Handlebars.java 4.5.8. No defect: 336,000 concurrent compile-and-render calls over both template caches, with and without reload, all matched. No issue filed. See [118](118-handlebars.md).

## Iteration 119 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Apache FtpServer 1.2.1. No defect: 1,400 concurrent upload and download round trips were byte-equal; the failures seen were the default login limit (10) and a connect burst refused by the OS. No issue filed. See [119](119-ftpserver.md).

## Iteration 120 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Chronicle Queue 2026.9. No defect: 320,000 concurrent appends read back exactly once. A roll per millisecond fails with one appender too (file system limit). Data point added to #1871. See [120](120-chronicle-queue.md).

## Iteration 121 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: dnsjava 3.7.1. No defect: 99,200 concurrent queries each got the answer for their own name. Data points added to #1871 and #1963. See [121](121-dnsjava.md).

## Iteration 122 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Apache Tomcat 11.0.29 (embedded). No defect: 12,800 session reads, 12,800 async completions and 8,000 shared-session writes were all correct. No issue filed. See [122](122-tomcat-embed.md).

## Iteration 123 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Brave 6.3.1. No defect: 384,000 spans reported exactly once (including concurrent double finish), no tag lost under 64 taggers. No issue filed. See [123](123-brave.md).

## Iteration 124 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Saxon-HE 13.1. No defect: 192,000 shared-stylesheet transforms all correct. The default agent made the test 3.2 times slower and `fields=true` ran out its 250 s budget; data points added to #1973 and #1871. See [124](124-saxon.md).

## Iteration 125 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Okio 3.18.2. No defect: 200 pipes intact and 25,600 timeout results right. The default agent named lock-guarded `AsyncTimeout` fields; a plain control stayed silent, so no issue. Data point on #1963. See [125](125-okio.md).

## Iteration 126 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: JSch 2.28.9. No defect: 6,400 exec replies and 640 SFTP files over shared sessions all correct. Two bare `catch (InterruptedException)` blocks read in the source; `fields=true` reports them, the default agent does not (not examined). See [126](126-jsch.md).

## Iteration 127 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Armeria 1.43.1. No defect in the library: more than 100,000 requests and stream rounds over a shared client, retry, circuit breaker, concurrency limit, throttling, load balancing, reconfigure, close and shutdown were all correct. Two low-severity data races read in `DefaultEventLoopScheduler` (a plain `cleanupCounter++`, and `allActiveRequests` read under a lock that its writers do not hold); `fields=true` reports both. Two agent bugs: `collections=true` throws `VerifyError` in `Server.builder()` (ConstructionWeaver loads local 0 before a constructor `RETURN` whose frame has no locals), and the default agent prints two "Failed to instrument" lines. Filed #1984 [P2], #1985 [P3]. See [127](127-armeria.md).

## Iteration 128 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Chronicle Map 2026.2. No defect: 144,000 counter updates, 1,600 iterations under writes and 320,000 conditional removes all correct; 20 `close()` rounds under load gave only `ChronicleHashClosedException`. Library findings: `LockLeakDetector` reports a lock released by `ctx.close()` as leaked (FACT, HIGH), and `fields=true` ran out of heap (36 million `FieldAccessRecord`); data points for #1973 and #1871. Filed #1986 [P3], #1987 [P2]. See [128](128-chroniclemap.md).

## Iteration 129 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

Jedis 8.1.0 against jedis-mock 1.1.21 ([report](129-jedis.md), [probe](../probes/jedis)): pool, pipeline, MULTI/EXEC, WATCH and unsubscribe held; concurrent `subscribe()` on one `JedisPubSub` loses 24 to 28 percent of the commands silently because `JedisSafeAuthenticator.sendAndFlushCommand` only locks when a re-auth is pending (patched control 401 of 401), and `isSubscribed()` reads a non-volatile int that a spin loop never sees change. Neither is known upstream.
async-test-lib: the default agent reported nothing for the lost subscribes; `fields=true` named `RedisOutputStream.count` at PROMPT only. Pooled `Jedis` hand-off through commons-pool2 draws false PROMPTs.
Filed #1988 [P4, finding], #1982 [P3], #1983 [P3].

## Iteration 130 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

- [130 Neo4j 2026.10.2](reports/130-neo4j.md) (embedded): transactions, unique constraints, MERGE, concurrent schema creation, dense-node degree, create-vs-delete, deadlock detection, terminate, index population and shutdown under load were all correct (11 plain-Java scenarios, 0 lost updates, 0 duplicates, 0 dangling relationships, 0 lost acknowledged commits).
- One LOW defect: `DatabaseAvailabilityGuard.availability(long)` line 203 calls `Thread.interrupted()`, which clears the flag, so an interrupted `beginTx` on an unavailable database ends in a "Timeout ... Waited 1s" error after 0.3 s; a one-line patched control keeps the flag. Not known upstream (search).
- async-test-lib: fields mode named the interrupt catch (FACT), the default agent did not (the preset that runs `INTERRUPT_MISHANDLING` reports it, as documented). Filed #1990 (finding, [P4]), #1992 [P4] (class left unwoven by an ASM limit), #1993 [P3] (map findings name no owner). The never-published future reported as a HIGH VERDICT leak is the case #1735 fixed on main after 1.15.0.

## Iteration 131 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

Apache Kafka Streams 4.4.0 on an embedded KRaft broker ([report](131-kafkastreams.md), [probe](../probes/kafkastreams)): no wrong result. EOS v2 counts stayed exact through a mid-stream rebalance, 6 instance start/close cycles, random add/removeStreamThread from 4 callers (84 adds, 82 removes) and 4 racing `close()` calls; a punctuator plus interactive queries saw 0 regressions.
Two things read worth a look, neither called a defect: 40 random interrupts of StreamThreads left the app permanently REBALANCING with 0 tasks in 2 of 10 runs (Kafka's own message says an interrupt there is a bug), and `close(30s)` returned false for 5 of 6 closes with two peers rebalancing in the same JVM. Three `InterruptedException` catches in `TaskManager` and `StoreChangelogReader` still do not restore the flag in 4.4.0 (KAFKA-20403 lists 4.4.0); `collections=true` reports them, the default agent does not (documented). No issues drafted.

## Iteration 132 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

lmdbjava 0.9.3 ([132](132-lmdbjava.md)): one defect, partly known upstream. `Env.close()` guards the native `mdb_env_close` with a plain boolean, so 8 concurrent callers reached it twice for 2 of 90,000 Envs (JDK 21); `volatile` plus `synchronized` gave 0 of 60,000. `Env.setMapSize` with 6 active readers killed the JVM in 3 of 3 runs (LMDB-documented, absent from the Javadoc). Counters, snapshot reads, concurrent `openDbi`, cursors and a full reader table were clean.
async-test-lib named `Env.closed` (AtomicityValidator PROMPT, mixed compound access and TOCTOU) under self-attach (7 hits) and `fields=true` (3 hits), not under the default `-javaagent`; it also reported `CursorIterable$KeyVal` fields as raced (per-thread objects, the #1871 shape).
Filed #1991 (finding, [P4]); comment on #1871.

## Iteration 133 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

- **Coherence CE 26.10** ([report](133-coherence.md), [probe](../probes/coherence)): one confirmed defect. Concurrent `invokeAll(Filter, processor)` calls lose updates on one entry (999 of 1,000 keys at 200, one at 25 to 55, on the shipped cache config, 4 of 4 runs); the 26.10 sources show `Storage.createQueryResult` reading the value before `lockEntry`, and a patched copy re-reading it after the lock passes 3 of 3. `invokeAll(keys)` and a service-thread-only pool are clean. Near cache, ContinuousQueryCache, write-behind, expiry, listener ordering, locks and `async()` ran clean. Known upstream: no. async-test-lib did not detect it under any of the three configurations (#1998 [P4]), and the default agent's `AtomicityValidator` rows on Coherence message objects are the #1871 shape (comment on #1871).
Finding issue #1994.

## Iteration 134 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Apache CXF 4.2.4. One low-severity defect: `HttpClientBodyPublisher.contentLength()` checks the plain field `stream` and dereferences it again while `close()` nulls it, so an async request fails with `NullPointerException`. It showed once in 4,800 async GETs under `fields=true;collections=true` (twice in two runs) and never in 76,000 agent-free calls; an isolated `-Xint` repro gives 6 to 12 NPEs in 300,000 rounds, and a `synchronized` patch gives 0. Related to CXF-9267, not the same symptom. The library did not report it; the shared `Client`, thread-safe proxy, `WebClient` and `Bus` shutdown were otherwise correct (4,800 of 4,800 right agent off and default, 200 of 200 on the Bus test). See [134](134-cxf.md).
Filed #1995 (finding, [P4]), #1997 [P3] (detection idea); comment on #1693.

## Iteration 135 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Apache Solr 10.1.0 embedded. No data defect: atomic inc, `_version_` read-modify-write, create-if-absent, delete-by-query, core reload during writes, real-time get and close all correct (about 6,000 operations per scenario family). One low-to-medium interrupt defect: `commit(waitSearcher=true)` swallows an interrupt at `DirectUpdateHandler2.commit:945` (`SolrCore.getSearcher` wait does the same) and returns with the new searcher not registered, 5 of 5 odd rounds; a patch restoring the flag fixes that site. `fields=true` reports all four interrupt catches. See [135](135-solr.md).
Filed #1996 (finding, [P4]); comment on #1871.

## Iteration 136 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Apache ShardingSphere JDBC 5.5.3 (in-process over H2). Transactions, inserts and multi-shard reads over one shared datasource were correct (1,866 of 1,866 rows) and `close()` under load ended cleanly. Defects: concurrent DDL through one datasource corrupts shared state, with a plain `TreeMap` in `MemoryRepository` (a CPU-bound hang in 2 of 4 full-agent runs), lost single and sharded tables, and 282 duplicate Snowflake keys in 24,000 inserts because every rule rebuild resets the generator (0 with its state made static); and an interrupted caller of a multi-shard `SELECT` gets 20 of 40 rows with no error (known upstream, apache/shardingsphere#39399, fixed after 5.5.3). `collections=true` reports the three corrupted collections; the default agent does not. See [136](136-shardingsphere.md).
Filed findings #2005, #2006, #2007 and detection issues #2009 [P3], #2010 [P4]; comment on #1871.

## Iteration 137 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

- **Micronaut 5.3.0** ([report](137-micronaut.md), [probe](../probes/micronaut)): two confirmed defects, both reproduced agent-free on the shipped jar and fixed by a patch that was run. (1) `registerSingleton` and `registerBeanDefinition` add to per-type `ArrayList` index lists in `DefaultBeanDefinitionService` that lookups iterate: `ConcurrentModificationException` in 100 of 100 rounds (one writer, four readers), `ArrayIndexOutOfBoundsException` and a later `NullPointerException` from a corrupted list when writers overlap; 0 of 100 with copy-on-write lists. (2) `RefreshScope.getOrCreate` is get, create, `putIfAbsent`, close the loser: 16 threads first-touching one `@Refreshable` bean build 16 targets (16 `@PostConstruct`, 15 `@PreDestroy`, 17 instances alive at once); a per-identifier monitor gives 1 target. Singleton first creation, refresh events under calls, context stop during `getBean` and environment refresh with `addPropertySource` were clean; `@Cacheable` non-atomic repeats are documented. Known upstream: no (related #9913, #12581). async-test-lib reports the list race only under `fields=true;collections=true` (PROMPT, owner unnamed) and the duplicate construction not by name; filed findings #2000, #2001, detection issue #2008 [P3] for the silent get / create / putIfAbsent shape, comments on #1993 and #1871.

## Iteration 138 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

Helidon 27.0.2 ([138-helidon](reports/138-helidon.md), probe [helidon](probes/helidon)): three defects, each reproduced agent-free and removed by a patch: `Config.onChange` registers into a plain `LinkedList` (306 to 3,198 of 3,200 listeners called from 16 threads, `ConcurrentModificationException` on the delivery thread; MEDIUM), a context supplier that registers into its own context deadlocks the registry read lock (LOW to MEDIUM), and `WebClientServiceRequest.whenComplete()` is never completed on read timeout, interrupt or connection refused (LOW).
The shared client, keep-alive reuse after interrupt, timeout and abandoned entities, server stop under load, SSE and request contexts were clean (0 wrong replies in about 10,000 requests).
async-test-lib found all three, but only with `collections=true` (`SharedCollectionDetector`, `LockUpgradeDeadlockDetector`, `CompletableFutureCompletionLeakDetector`); the default agent reported nothing, as documented for the opt-in modes. Findings #2002, #2003, #2004.

## Iteration 139 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

Apache Dubbo 3.3.7 (provider and consumer in one JVM, direct url): one low-severity defect, [reports/139-dubbo.md](139-dubbo.md). `ActiveLimitFilter.invoke` ignores the `InterruptedException` of its slot wait, so a caller interrupted at 200 ms stayed blocked 2,723 ms and lost its flag; a patched filter frees it at 202 ms. Not known upstream. Shared-proxy replies, attachments, async calls, first-use identity and stop under load (8,000 of 8,000 each) were clean.
async-test-lib: default agent missed the catch (documented preset); `fields=true;collections=true` reported it as FACT. Finding #2012; comments on #1871 and #1963.

## Iteration 140 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

Quarkus ArC 4.0.1 (standalone, build-time processor run in the test JVM): one defect, [reports/140-arc.md](140-arc.md). `AbstractSharedContext.destroy()` and `CurrentManagedContext.destroy(ContextState)` snapshot the instances present, destroy them, then clear the map, so a bean created meanwhile, or from another bean's `@PreDestroy`, never gets `@PreDestroy`: 20 of 20 and 40 of 40 rounds unpatched, 0 patched. Lazy init (16 threads x 300 containers), `InstanceHandle.destroy`, request-context sharing and events were clean.
async-test-lib reported only the per-thread-object AtomicityValidator prompts (#1871 shape); nothing for the lost destroy (detection idea #2013 [P4]). Finding #2011.

## Iteration 141 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

Apache Ignite 2.18.0, two in-JVM server nodes, persistence off ([141](141-ignite2.md), probe [ignite2](../probes/ignite2)). Data paths clean: ATOMIC and TRANSACTIONAL `invoke`, CAS, `putIfAbsent`, pessimistic and optimistic-serializable transactions, atomic long, sequence and reference, semaphore, lock, latch, queue, continuous query (8,000 of 8,000 updates), cache destroy and node stop under load; 24 interrupted public calls and 4 interrupted blocked waits leaked no permit, lock or element.
One defect, known upstream (IGNITE-29241, In Progress) and reproduced on 2.18.0: an interrupted ATOMIC `put` of a new `Externalizable` or `writeObject` value is reported as a corrupted B+Tree and calls the failure handler (halts the JVM by default); registering the class first on an uninterrupted thread gives 0 calls. A thread waiting on a transaction key lock ignores interrupts by design (9 of 9).
async-test-lib reported neither; with `fields=true;collections=true` the run was 6x slower (21 s to 139 s, timed out at 480 of 800) and `SemaphoreMisuseDetector` called Ignite's internal semaphore a leak at VERDICT at the timeout. Finding #2014; comments on #1973 (slowdown) and #1841.

## Iteration 142 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

r2dbc-pool 1.0.2 over r2dbc-h2 1.1.0 with reactor-pool 1.3.0 ([142](142-r2dbcpool.md), probe [r2dbcpool](../probes/r2dbcpool)). Acquire and release under contention (16 threads x 500), random cancel of pending acquires, background idle eviction, warmup, transactions rolled back on release and dispose during use were clean: 0 connections owned twice, 1,600 of 1,600 commits and rows.
Two defects, neither filed upstream, each reproduced agent-free and removed by a small patch: a `close()` cancelled while the rollback runs strands the pool slot for good (3 of 3 rounds, 20 of 20 in the tests; `close()` then throws on retry), and a synchronous throw from the driver while the validation query is built skips `ref.invalidate()` (20 of 20). A rare `unexpected decrement below 0` on stderr comes from reactor-pool racing dispose.
async-test-lib reported neither stranded slot with the agent off, default or `fields=true;collections=true`; only AtomicityValidator prompts on reactor-pool's `Borrower.pendingAcquireStart` and `lastInteractionTimestamp` (#1871 and #1952 shapes). Findings #2016, #2017; detection idea #2021 [P4]; comments on #1871 and #1952.

## Iteration 143 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

- **SmallRye Fault Tolerance 7.1.1** ([report](143-smallryeft.md), [probe](../probes/smallryeft)), standalone programmatic API: two confirmed defects, each reproduced agent-free and removed by a patch that was run. (1) `Timeout` interrupts the recorded caller thread after a compare-and-set, so a call returning within a few hundred microseconds of the timeout gets `InterruptedException` from `FutureImpl.awaitBlocking:141` instead of `TimeoutException` (1 to 3 of 12,000 calls; with `Retry` 12 to 21 of 12,000 and the retried action keeps running after the caller was told it failed); a patch that waits for the interrupt before the caller's `Thread.interrupted()` gives 0 in 5 runs. (2) `CircuitBreaker` fires `onStateChange` after the CAS on the calling thread, so notifications arrive out of order: 4.6% of 273,000 arrivals impossible for the state machine, and with `delay=0` 4 to 7% of quiet breakers end with the observer on OPEN while the real state is HALF_OPEN; CAS plus notification under one lock gives 0. Bulkhead (sync, queue, synchronous queueing, cancellation), rate limit (permitted count within bound), breaker probe bound and recovery, and async retry + timeout + bulkhead were clean; rate limit rejected-count semantics (#973) and the non-daemon timer thread (`shutdown()` required) are documented. Known upstream: no. async-test-lib reported neither race under any configuration (the `fields=true` run named the `awaitBlocking:123` swallow site, FACT); findings #2018, #2019; detection ideas #2022, #2023 [P4]; comments on #1963 and #1973.

## Iteration 144 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

Apache Calcite 1.42.0 (Avatica 1.28.0) embedded JDBC driver, [144-calcite](144-calcite.md): statements created on one shared connection collide. `MetaImpl.createStatement` increments a plain `int` (`statementCount++`) and `CalciteServerImpl.statementMap` is a plain `HashMap`; 35 to 59 of 4,800 queries threw, 0 of 4,800 with both patches (three runs). Per-thread connections 800 of 800, cancel 30 of 30, close 30 of 30 without a hang; mutating the root schema during queries threw `ConcurrentModificationException` (not claimed, undocumented use).
The library named `statementCount` only with `fields=true` (PROMPT, among about 30 fields); finding #2020, comments on #1974 and #1973, bug #2024 [P4] (SqlFunctions fails to instrument, Index 65536). Not reported upstream; JIRA CALCITE-906 and CALCITE-4489 are the same class in the remote `JdbcMeta`.

## Iteration 145 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

- [145 OpenFeign 13.19](145-feign.md): two defects confirmed by patch. `AsyncFeign` sends one more request after `cancel()` during a retry sleep (server hits 1 then 2, 3 of 3 runs; patched 1), and `Http2Client` builds one `HttpClient` per racing first caller (16 for 16, expected 1; patched 1). Shared-proxy correctness clean: 3,200 of 3,200 per client for default, java11 and okhttp, 5,600 of 5,600 under `@AsyncTest`.
- The library found the second one under `fields=true;collections=true` (`NonAtomicConcurrentMapUpdate` VERDICT) and the blocking retry sleep (`CompletableFutureBlockingCallback` FACT); the cancel-then-send case was reported by no configuration, comment on #1971. Findings #2025, #2026. Not known upstream.

## Iteration 146 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Angus Mail 2.0.5 (Jakarta Mail) against GreenMail 2.1.16. One defect, confirmed by a one-line patch: `IdleManager.select()` starts with `die = false`, so a `stop()` that runs before the executor starts the task is lost (50 of 50 with a thread-per-task executor, 5 of 5 on a busy pool; the select thread and selector live forever and `watch()` still works). Not known upstream (angus-mail #159, #193, #196 are different). Shared `IMAPStore` (24,000 reads), shared `MimeMessage` and 8 x 60 SMTP sends were clean. ThreadLeakDetector found the leaked threads with the agent off and with fields and collections, but never as a lost `stop()`. Finding #2027. See [146](146-jakartamail.md).

## Iteration 147 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

- **Apache Commons Net 3.13.0** ([report](147-commons-net.md), [probe](../probes/commons-net)): no defect in FTP (embedded FtpServer), SMTP (GreenMail) or Telnet under concurrency. 240 of 240 listings equal across 8 clients, 130 of 130 control replies in step after cutting a download, 1,600 of 1,600 messages delivered once, 33,477 of 33,477 Telnet bursts complete, 200 of 200 close and interrupt trials returned. `disconnect()` from another thread during a transfer gives `NullPointerException` in `completePendingCommand` (undocumented use, not claimed); `TelnetInputStream.start()` sets `threaded` after `thread.start()` (read, not provoked).
- The library found nothing (nothing to find); default agent prompts are the per-call-object shape (comment on #1871). `fields=true` makes a 16 KB Telnet read about 25x slower alone and fails the 8-worker run on its timeout (comment on #1973).

## Iteration 148 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Eclipse Jersey 4.0.3 (Grizzly, HK2, SSE). **Confirmed [P3]: `SseBroadcaster` closes a healthy client and discards its buffered events when a publisher gets 256 events ahead (`BEST_EFFORT` `SubmissionPublisher.offer`): 0 of 300 events received, 200 of 200 pass; a `BLOCKING` strategy patch receives 300 of 300 and 4 x 4,000 of 4,000.** Related upstream #4551 and #5425, not the same. Shared `Client` (3,200 of 3,200), cold start (16 of 16) and `AsyncResponse` resume versus timeout (1,597 + 3, 0 mismatches) clean; `Cache.apply` drops the interrupt flag (agent-free repro). async-test-lib saw none of it under three configurations; finding #2029, detection idea #2032 [P4]. See [148](148-jersey.md).

## Iteration 149 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

- **Apache Geode 2.0.4** ([report](149-geode.md), [probe](../probes/geode)): one defect confirmed by a 4-line patch. `Region.remove(key, value)` on LOCAL and REPLICATE regions returns `true` to every thread racing on one present entry (998 of 1,000 rounds with 8 threads, 6,370 `true` for 1,000 removals; PARTITION and `replace` are correct) because `LocalRegionDataView.destroyExistingEntry` drops the boolean from `mapDestroy`. Patched: exactly one `true` in 2,000 of 2,000 rounds. Transactions, `putIfAbsent`, `replace` CAS, TTL expiry and LRU eviction were clean. Not found in apache JIRA GEODE.
- No async-test-lib configuration reported it (only `AtomicityValidator` PROMPT lines on Geode's own entry fields); finding #2030, detection idea #2033 [P3] (a conditional ConcurrentMap contract check), comments on #1973 (176.6 s with fields and collections against 10.2 s agent off) and #1871.

## Iteration 150 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

New library: Apache OpenNLP 3.0.0 (and PDFBox 3.0.8, clean). **Confirmed [P4]: `DownloadUtil.downloadModel` writes the model under its final name before it is complete, so a second caller fails the SHA-512 check (4 of 4 runs, 8 to 11 of 24 calls under `@AsyncTest`) and a truncated download makes every later call fail until the file is deleted; a 15-line temp-file-and-atomic-move patch fixes both.** Not known upstream. The new `@ThreadSafe` ME classes and stemmers were clean (48,000 and 192,000 shared-instance calls, 480,000 stemmer calls, 0 mismatches). async-test-lib detected none of it; finding #2031, detection idea #2034 [P4], comment on #1871 (`LastResultOwnerOrThreadLocal.set` and PDFBox per-document fields). See [150](150-opennlp.md).

## Iteration 151 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

- **Apache Thrift 0.25.0** ([report](151-thrift.md), [probe](../probes/thrift)): two defects confirmed by patch. **[P3] `TThreadPoolServer.preServe()` resets `stopped_` after an earlier `stop()`: `serve()` never returns and spins on `accept()` logging 880,621 WARN lines in about 20 s (10 of 10 rounds; patched 0 of 20; the other three servers 0 of 80).** **[P3] `TAsyncClientManager.stop()` never calls back a pending or in-flight call (199 of 199 accepted calls lost; patched 0 of 200).** A [P4] interrupt of the `serve()` thread leaves the selector threads alive. Not found in apache JIRA; master has both lines. Server stop under load, 16,000 calls per server type and 1,600 async calls clean.
- async-test-lib reported the leaked thread and the unreleased latch with the agent off and with `fields=true;collections=true`, and neither under the default agent (3 of 3 runs); never the cause. Draft issue for that gap, comments on #1871 and #2027 (same lost-stop shape).
Findings #2037, #2038, #2039; comments on #1871 and #2027.

## Iteration 152 (2026-12-06, async-test-lib and async-test-agent 1.15.0 from Maven Central)

Apache Arrow Java 20.0.0 memory ([152-arrow.md](reports/152-arrow.md)): one defect, confirmed by patch. `Accountant.allocate` adds the request to the counter first and checks the limit after, so a refused oversize request is visible to peers until it is rolled back, and a request that fits is refused with `OutOfMemoryException` (367,943 spurious refusals in 5 s in plain Java; 0 with a compare-and-set patch). Refcount, ownership transfer, child allocators and reservations were clean (counts in the report). Not known upstream (apache/arrow-java searched, read-only). async-test-lib reported nothing under any of the three configurations; one enhancement draft.
Finding #2035, detection idea #2036 [P4].
