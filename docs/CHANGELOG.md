# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).
Releases 1.13.2 and older are in [CHANGELOG-ARCHIVE.md](CHANGELOG-ARCHIVE.md).

## [Unreleased]

### Added

- **Agent option `synchronizedMethods=true`: under `controlledSchedule` the seed decides who enters a
  `synchronized` method** (#2113). The JVM takes such a method's monitor before the first woven call, so with
  more than two workers, or one that enters twice in a row, it chose who went first and a seed did not replay:
  four workers that enter one method three times each came in two orders for the same seed. Six workers in
  Liquibase 5.0.4's `update()` escaped 2,057 times in 20 rounds without the option and 36 times with it. It loads each
  `synchronized` method of an instrumented type as a `synchronized` block. Off by default, because reflection
  then no longer calls the method synchronized. It needs the agent at startup, with `fields=true`,
  `collections=true` or `arrays=true`. The line that names a seed says how many escapes the option would have
  spared. `ControlledSchedule.Summary` has a new component, `atMonitors`.
- **Under `controlledSchedule`, the line that names a seed also names a thread it could not place** (#2321). Work the
  body hands to a library's own executor in code that is not woven, or as a `FutureTask`, cannot be told from
  another part of the program, so such a round offered its seed as one that replays and said nothing. It still
  offers it, and adds that the thread was in woven code meanwhile. `ControlledSchedule.Summary` has a new
  component, `stranger`.

- **A replay that passes says when it did not replay** (#2370). A run on a pinned `replaySeed` or `runSeed` under
  `controlledSchedule` printed nothing when its rounds passed, also when a worker had left the schedule, so a pass
  that proved nothing read as a fixed bug. A line now names how often that happened and says to run it again.

- **With `collections=true`, a copy of a shared collection is a read of it** (#2374). One thread adds to a list under a
  lock, another takes `new ArrayList<>(list)` under none: that race was silent, and so were `List.copyOf(list)`,
  `new HashMap<>(map)`, and the source of an `addAll` or `putAll`.
- **So is a copy made with Kotlin's `toList()`, `toSet()`, `toMap()` and their kin** (#2375), **and one made through a
  method reference**, `ArrayList::new` or `List::copyOf` (#2376).
- **An entry lost between a snapshot of a map and the `clear` after it is reported when the snapshot is a copy of the
  map itself** (#2013): `Map<K, V> batch = new HashMap<>(map); map.clear();` beside a `put`. It was for `map.values()`.
- **`SYNCHRONIZED_COLLECTION_ITERATION` reports a copy that walks a synchronized wrapper without its lock** (#2378).
  `new HashMap<>(syncMap)`, `new HashSet<>(syncList)` and `Set.copyOf(syncList)` go through the wrapper's iterator,
  which it does not lock: beside a writer at least 9 in 10 of them threw `ConcurrentModificationException`.
  `new ArrayList<>(syncList)` and `List.copyOf(syncList)` call `toArray`, which it does, and stay silent.

### Changed

- **The README's quick start says what to write after the first test** (#2338): a check over what the workers did, a
  schedule a seed repeats, or a build gate, each with a link to its example.
- **The README's Maven quick start attaches the agent with `async-test-maven-plugin`** (#1100), one plugin in
  place of two and composing with JaCoCo by itself. The wiring by hand moved to `docs/agent/attaching.md`. Gradle's
  quick start keeps it until the Gradle plugin is on the Plugin Portal (#1114).

### Fixed

- **The agent can no longer hang the JVM through a `hashCode()` of your own threads** (#2382). Byte Buddy notes which thread
  is weaving a class in a map of threads, so it called `hashCode()` on a thread of a class of yours in a lock that every
  thread takes as it loads a class. Two threads then waited for each other for good, seen once on CI as a build that
  stood still for 49 minutes. A `hashCode()` that throws left the class that was loading unwoven, and so did a thread that equals one
  that was weaving. The agent now tells threads apart by their id.
- **The report of a hang does not run your threads' `hashCode()`** (#2383). Four detectors asked `Thread.getAllStackTraces()`,
  which puts every live thread in a map. One whose `hashCode()` throws cost `StaticInitDeadlockDetector` its look at the live
  threads, and one that waits kept the report of a timed-out run from ever being made.
- **With the agent, a run is no longer judged before all that it recorded has arrived** (#2384). A thread stopped by the
  scheduler in the middle of recording an access held back what other threads recorded after it, and a race among those
  went unreported.
- **With the agent, the tasks of a scheduler of your own class are followed** (#2294). A task given to a
  `ScheduledThreadPoolExecutor` was part of the run only when the scheduler was of exactly that class. With a subclass a
  race between its tasks was missed, by `execute`, `submit` and every `schedule` form, and a correct program that read a
  task which the shutdown had cancelled was reported. In the newest jar of each of 3,631 artifacts in a local Maven
  repository 31 classes extend it, and 19 of those override nothing that is handed a task. A `decorateTask` of your own, as Spring's
  `ThreadPoolTaskScheduler` has, is handed the task you gave when the agent weaves its class. A class with a scheduling
  method of its own is left alone as before. On JDK 25 and later the tasks a `ForkJoinPool` schedules are followed too. A
  task cancelled by a `set...AfterShutdownPolicy(false)` on a scheduler that is shut down comes after that call.
- **With the agent and `fields=true`, a number published through a view of a `ByteBuffer` or a `byte[]` orders its
  reader** (#2296). A ring or a queue that keeps its head and tail in shared memory, written with `setRelease` and
  read with `getAcquire` on a `byteBufferViewVarHandle`, was reported as a race although it is correct. Netty's
  `io_uring` queues and Neo4j's off-heap arrays are of that kind. Two buffers over the same memory outside the heap, a
  `duplicate()` say, still count as two, and a handle of a `MemorySegment` still orders nobody.
- **With the agent and `fields=true`, an object handed over through a plain collection under one lock is ordered
  whichever calls did it** (#1752). That held for `add`, `set`, `put` and `putIfAbsent`, and for `get`, `remove` and
  a list's iterator. A correct pool was reported as a race when it was filled with `addAll`, `putAll`, `compute`,
  `computeIfAbsent`, `merge` or `replaceAll`, or emptied through `values()`, `forEach`, `stream`, `toArray` or an
  `addAll` into a batch.
- **The value that a `put` or `replace` on a `ConcurrentHashMap`, or a `set` on a `CopyOnWriteArrayList`, gives back
  is ordered after the call that stored it** (#1752). A program that swaps a new object in and goes on with the old one
  was reported.
- **With the agent and `fields=true`, an object used out of a copy is ordered after the thread that put it into the
  source** (#2374). `new ArrayList<>(queue)`, `List.copyOf(listeners)` or `new ArrayList<>(map.values())`, over a
  concurrent container or under the lock a plain one is filled under, and then a use of what it holds, was reported as a race.
- **A `getAndSetAcquire` or `getAndSetRelease` of a reference through a `VarHandle` orders the side it names** (#2296).
  It ordered nobody, so a correct hand-over made with one was reported.
- **`SYNCHRONIZED_COLLECTION_ITERATION` no longer reports a walk of a `Properties`** (#2379). Its views are built
  as a synchronized wrapper's are, but since JDK 9 their iterators are safe beside a writer, and its javadoc says so.
- **Nor a walk of a part of a `synchronizedSortedMap` made under the lock of the map** (#2380), which is how the
  javadoc of `Collections.synchronizedSortedMap` says to walk a `subMap`, `headMap` or `tailMap`.
- **With `collections=true`, a call through a method reference kept in a constant is seen** (#2381), such as
  `static final BiConsumer<List<String>, String> ADD = List::add`. The agent skipped the static initializer that
  makes it, so four threads adding through it to one `ArrayList` under no lock drew nothing.
- **The README's first example passed on the race it shows** (#2371). It set `failOn = FailOn.CRITICAL` and said that
  makes a finding fail the test, but the race is `HIGH`, so the run printed it and was green. It says
  `FailOn.HIGH` now, in the Maven and the Gradle quick start.
- **Under `controlledSchedule`, a seed now and then did not replay although the body never blocked** (#2370). After a
  garbage collection a worker can wait a moment for a lock inside the library's own records, and the schedule took
  that for a body that had stopped and let the next worker run beside it. With three other threads in woven code,
  a body that never blocks escaped in 9 of 3,000 rounds on JDK 25 and in 29 on JDK 21, and in none now. Part of it was one worker that
  dropped the records of every collected object at once, for more than half a second; each call drops a few now.
- **With the agent, `execute` and `submit` threw on a pool whose own `getQueue()` or
  `getRejectedExecutionHandler()` throws** (#2295). The hooks asked the pool through those methods, so a correct
  pool that keeps its queue from its callers failed inside a run with the exception it meant for them. They read
  what the JDK's pool uses now, and its tasks are followed like any other's. A pool class with a getter of its
  own is left out of `DISCARDED_TASK_FUTURE` and `UNREACHABLE_MAX_POOL_SIZE`, whose judgement rests on the
  answers, and a refusal's `getStackTrace()` is asked only when it is the JDK's.
- **A `Thread` or a pool with getters of its own no longer makes a detector throw** (#2367). Where a detector or the
  schedule reads a thread's stack, it asked the thread, and a `Thread` subclass whose `getStackTrace()` throws made the
  call fail in the body of a correct test. The stack is read from the JVM for such a class now. `VirtualThreadPoolingDetector`
  leaves a pool alone whose `getThreadFactory()` or `getMaximumPoolSize()` is its own, `ThreadPoolDeadlockDetector`
  takes a pool that will not say its size for one of unknown size, and one executor whose `isShutdown()` throws no longer
  costs the others their `ExecutorShutdownDetector` report.
- **With `collections=true`, a `FutureTask` run through `new FutureTask<>(task, value)` ordered nobody who read it**
  (#2299), since the JDK runs it where nothing is woven, so correct code was reported. It orders its reader now, as one
  run through `Executors.callable(task)` does.
- **With `collections=true`, what a `FutureTask` subclass did after a `runAndReset()` that failed counted as part of its
  work** (#2299). The reader of the task was taken to come after it, so a race with it drew no finding; where it went on for
  more than 100 ms the reader came after nothing, and correct code was reported.

## [1.17.0] - 2027-01-01

### Upgrading

1.17.0 is a minor release: sixteen new detectors (163 to 179), new test-author API (`runSeed`,
`scheduleDepth`, `uninstrumentedRounds`, `presets` and five new bundles,
`AsyncTestContext.interruptInjected()` and `detector(...)`, new checks on `RunOutcomes` and
`AsyncAssert`), and no removed API. None of the new detectors is in `Preset.ESSENTIALS`, so a bare
`@AsyncTest` does not run them. These can turn a green build red, on a real defect:

- The sixteen new detectors: `INTRINSIC_MONITOR_ON_SYNCHRONIZER` (#2231), `DISCARDED_TASK_FUTURE` (#2232),
  `BLOCKING_CLEANER_ACTION` (#2233), `UNREACHABLE_MAX_POOL_SIZE` (#2234), `SHARED_SERVICE_LOADER`
  (#2235), `FILE_CHECK_THEN_ACT` (#2034), `CONCURRENT_MAP_BLOCKING_COMPUTE` (#2325),
  `COMPLETABLE_FUTURE_COMPLETE_UNDER_LOCK` (#2327), `UNMODIFIABLE_VIEW_BACKING_MUTATION` (#2323),
  `THREAD_CONTEXT_CLASSLOADER_LEAK` (#2326), `CLEANER_SELF_REFERENCE_LEAK` (#2324),
  `SHARED_SSL_ENGINE` (#2328), `LOCK_SUPPORT_MISUSE` (#2331), `ATOMIC_REFERENCE_VALUE_IDENTITY_CAS`
  (#2332), `NON_PARALLEL_CAPABLE_CLASSLOADER` (#2329) and `SHUTDOWN_HOOK_MISUSE` (#2330).
- With the agent, races between tasks handed over through `invokeAll`, `invokeAny`, `schedule`,
  `completeAsync`, a completion service or a fork/join task are seen (#2290, #2293), and so are lock-order
  inversions, leaked threads, dropped queue elements and ABA swaps on threads the body starts
  (#2276, #2277).
- With the agent, `LOCK_ORDER` counts a key of a `ConcurrentHashMap` as a lock while the function of a
  `compute` or a `merge` runs (#2344).
- With the agent, `CONCURRENT_MAP_CHECK_THEN_ACT` reports an entry a `clear` may throw away (#2013) and
  a value put back over an invalidation (#1945), and `MISSED_SIGNAL` a stop the run loop overwrote
  (#2046, #2262).
- With the agent, a future left pending in a collection or returned through a generic type is
  reported (#1854, #1804), and a shared list that several threads sort counts as written (#2269).
- `injectInterrupts` also interrupts a `Callable` or `Supplier` a worker hands to a pool (#2077).

These change a result or the shape of the output:

- Listeners, JSON and SARIF say `HIGH` for `ThreadLeakDetector`, `BlockingQueueDetector` and
  `LockLeakDetector`, as the `failOn` gate already did; they said `MEDIUM`, `MEDIUM` and `CRITICAL`
  (#1583, #1649).
- A lock name or an exception message that holds a severity word no longer changes a finding's
  severity, so a finding that passed or failed `failOn` because of one is judged by what it found
  (#2259).
- Under `controlledSchedule`, a round that raced work the schedule does not control no longer says that
  its seed replays the interleaving (#2297, #2308, #2313).
- The line that names a seed is now the filled-in `@AsyncTest(...)` to paste. It still starts with
  `[AsyncTest] Failure with replaySeed=...L`; a tool that reads the rest needs the new wording (#2338).
- The `runner.*` log events of a named `AsyncTestRunner.run("name", ...)` say `test=name`, not
  `test=run` (#2349).

Two methods of `ABAProblemDetector.AgentSlot`, which the agent's hooks call, are deprecated and still work:
`getStampedReference(atomic)`, in favour of `getStamped`, and the three-argument
`compareAndSet(atomic, expected, update)`, in favour of the overload that takes the swap itself.

Most Fixed entries below go the other way: correct code that hands work over through futures, pools,
`VarHandle`s, interrupts or hand-written locks draws fewer false positives.

### Added

- **A failed controlled round prints who ran when** (#2337). The seed brought the interleaving back and did not say what it was, so the
  reader had to replay it under a debugger to see which thread was stopped where. Below the replay line, the failure now lists each
  stretch in which one thread ran alone, how many scheduling points it passed and where it stopped: paused by the schedule, waiting for
  a lock, for a child or at a rendezvous. A controlled run that timed out lists its last round the same way. `ControlledSchedule.interleaving()` returns the text.
- **`fields=true` without `includes=` says how much of what it wove is not yours** (#2352). An agent attached by hand with no package
  weaves the libraries around the test as well, which slows the run and can keep a race from happening. Once 200 woven classes are
  outside the test's own package, one stderr line per JVM gives the count, the package that has most of them and the `includes=` to add.
  What is woven has not changed.
- **A round that is not linearizable says how to run it again** (#2337). `OperationHistory` checks its rounds once the run has passed,
  so nothing had printed the seed of the round that failed. The failure, and the finding of `verifiedAgainst`, now end with the
  `@AsyncTest(threads = ..., replaySeed = ..., controlledSchedule = true)` line that replays the round, or say what the schedule did not
  decide. Below it stands who ran when in that round, and in the smallest scenario a drawn or enumerated round was shrunk to, so the
  switch that broke the object can be read off without a replay. ASYNC_ASSERT.md shows the two together.
- **The smallest failing scenario is shown with the fewest thread switches** (#1720). The seed that broke the object often switched more
  than that takes, and the reader had to find out which switch did it. `OperationHistory` now runs the scenario it shrank or enumerated
  under up to 64 seeds at each lower `scheduleDepth` as well, and shows the run that fails with the fewest.
- **`@AsyncTest(uninstrumentedRounds = N)`: rounds without the agent's code, for a race the agent hides** (#2334). Woven code is slower,
  and with `fields=true` a race that the test's own assertions catch without the agent can stop happening, with nothing to say so. The
  option adds N rounds after the others for which the agent gives the loaded classes their own bytes back.
  On Eclipse RDF4J 6.1.0 they caught a claim race in 38 to 57 of 100 names, where the watched rounds before them caught 0 to 3.
  No detector judges these rounds, and they run while no other `@AsyncTest` does. A pool thread that let go of a lock during them no
  longer counts as holding it in the next run (#2348), nor when it takes the same lock again first (#2354). `-Dasync-test.uninstrumentedRounds=N` sets it for a
  whole build. A clean run with `fields=true` names the option, once per JVM.
- **Presets for a build gate and for a domain, and several at once** (#2335). `Preset.CI_GATE` holds the detectors of tier `VERDICT`, for
  `failOn`. `VIRTUAL_THREADS`, `IO_AND_RESOURCES`, `CRYPTO_AND_SECURITY` and `KOTLIN` hold one domain each. `@AsyncTest(presets =
  {Preset.ESSENTIALS, Preset.VIRTUAL_THREADS})` and `AsyncTestConfig.Builder.presets(...)` add them up. The default is unchanged.
- **`AsyncTestContext.detector(TimerDetector.class)`** finds any built-in detector of the run (#2335). The accessor of each stays.
- **A detector that `includes` names and nothing could feed says so** (#2335): `runner.detector.dormant`, at INFO and once per JVM for each,
  when it hears only what a test records and nothing asked for it, or when the agent feeds it and is not attached. The clean report of
  such a run read as a clean bill of health.
- **`SHUTDOWN_HOOK_MISUSE`: shutdown hooks one place keeps registering and nobody removes** (#2330). The JVM holds each hook, and all it
  refers to, until it ends. `ShutdownHookMisuseDetector` reports a place whose hooks are still registered at the end of the run and
  came from more than one round or more than one thread (MEDIUM), so the one hook of a component that stays is silent. Fed by the woven
  `Runtime.addShutdownHook` and `removeShutdownHook`. FACT on `OBSERVED`. Catalog entry 179.
- **`NON_PARALLEL_CAPABLE_CLASSLOADER`: a class loader threads share that locks itself for each class** (#2329). A loader that never
  called `ClassLoader.registerAsParallelCapable()`, or whose superclass did not, takes its own monitor for every load.
  `NonParallelCapableClassLoaderDetector` reports one that two threads load with (MEDIUM), and two that were seen calling into each
  other with their locks held, which deadlock once two threads meet (HIGH). Fed by the woven `ClassLoader.loadClass(String)` and
  `Class.forName(String, boolean, ClassLoader)`. FACT on `OBSERVED`. Catalog entry 178.
- **`ATOMIC_REFERENCE_VALUE_IDENTITY_CAS`: a `compareAndSet` that fails on an equal value** (#2332). `AtomicReference` compares the
  object, so a swap that expects a freshly boxed 1000 or a text read from a file fails although the value is there, and works in tests
  with small numbers and literals. `AtomicReferenceValueIdentityCasDetector` reports a refused swap whose expected object equals the one
  there and was never in a reference (HIGH), so a correct loop that loses to an equal value stays silent. Fed, with `fields=true`, by the
  woven `AtomicReference`, `AtomicReferenceArray`, `AtomicStampedReference` and `AtomicMarkableReference`. VERDICT on `OBSERVED`.
  Catalog entry 177.
- **`LOCK_SUPPORT_MISUSE`: a `LockSupport.park` with a lock held, or in a loop that spins on an interrupt** (#2331). `park` releases no
  lock, unlike `wait` and `await`, and returns at once without clearing an interrupt, unlike `sleep`. `LockSupportMisuseDetector`
  reports a park under a lock the thread really holds (MEDIUM, HIGH when it has not returned at the end of the run) and three calls in
  a row that an uncleared interrupt ended (HIGH). Fed by the woven `park`, `parkNanos` and `parkUntil`. FACT on `OBSERVED`. Catalog
  entry 176.
- **`SHARED_SSL_ENGINE`: an `SSLEngine` that two threads wrap with, or unwrap with, at the same time** (#2328). The records can then be
  sent in another order than they were made in, and the peer ends the connection with `bad_record_mac`. `SharedSslEngineDetector`
  judges the two directions apart, since one thread may wrap while another unwraps, and accepts a common lock or a happens-before
  order. Fed by the woven `wrap` and `unwrap`. HIGH. VERDICT on `CONTEXTUAL`. Catalog entry 175.
- **`CLEANER_SELF_REFERENCE_LEAK`: a `Cleaner` action that holds the object it was registered for** (#2324). The `Cleaner` keeps
  the action until the object is unreachable, and the action keeps it reachable, so it never runs and what it was to free leaks.
  `CleanerSelfReferenceLeakDetector` follows the `final` fields of the action to the object at the registration, up to four deep, and
  names the path, such as `action.this$0`. Fed by the woven `Cleaner.register`. HIGH. VERDICT on `OBSERVED`. Catalog entry 174.
- **`THREAD_CONTEXT_CLASSLOADER_LEAK`: a task that leaves the context class loader of a reused thread changed** (#2326).
  The setting belongs to the thread, so on a pool the next task looks its services, drivers and resources up in a class loader it never
  asked for, and the thread keeps that loader's classes alive. `ThreadContextClassLoaderLeakDetector` compares the loader before and
  after each test body, which needs no agent, and with the agent before and after each task handed to an executor, naming the
  `setContextClassLoader` call. One set on another thread that is already running tasks is reported as well, with the thread that set
  it (#2346). HIGH. FACT on `OBSERVED`. Catalog entry 173.
- **`UNMODIFIABLE_VIEW_BACKING_MUTATION`: a live view of a collection used by one thread while another changes the collection behind it** (#2323).
  `Collections.unmodifiableList`, `subList` and `keySet` copy nothing, and `SHARED_COLLECTIONS` tells collections apart by identity,
  so a list one thread grows and a view another thread reads were two objects with nothing wrong. `UnmodifiableViewBackingMutationDetector`
  resolves the view to its collection and reports two uses in one round with no common lock and no order between them, at HIGH. The agent
  feeds it with `collections=true`. VERDICT on `CONTEXTUAL`. Catalog entry 172.
- **`COMPLETABLE_FUTURE_COMPLETE_UNDER_LOCK`: a `CompletableFuture` completed with a lock held, whose dependents then ran under it** (#2327).
  `complete`, `completeExceptionally`, `cancel` and the `obtrude` methods run every synchronous dependent before they return, so the
  completing code lends its lock to functions it cannot see. `CompletableFutureCompleteUnderLockDetector` reports a dependent that takes
  another lock, blocks, or takes a held lock again at HIGH, and one of another class that does none of that at MEDIUM. The agent feeds it
  with `collections=true`. FACT on `OBSERVED`. Catalog entry 171.
- **`CONCURRENT_MAP_BLOCKING_COMPUTE`: a blocking call inside the function of `ConcurrentHashMap.compute`, `computeIfAbsent`,
  `computeIfPresent` or `merge`** (#2325). The map keeps the key's bin locked until the function returns, so a write to any other key of
  that bin waits for the call too. `ConcurrentMapBlockingComputeDetector` reports a sleep, a wait, a join, a remote or database call and a
  lock another thread holds at HIGH, and a local file at MEDIUM, on a map at least two threads compute on. That
  includes the monitor of a `synchronized` block or method (#2345, #2353). The agent feeds it with
  `collections=true`. FACT on `OBSERVED`. Catalog entry 170. A `Semaphore.acquire` that finds no permit now also counts as a block inside a
  Cleaner action.
- **A skill a coding agent can load** (#2339). `skills/async-test-lib/SKILL.md` tells an agent how to set the library up, write a test and
  read the result, in 170 lines. It replaces `.claude/SKILL.md`, which sat where no agent looks, had no frontmatter, named 115 of the 169
  detectors and still called every detector the default. `UsageSkillTest` compiles its examples and looks its links and options up.

- **Every example has a README** (#2303). Examples 146 to 172 had none, so their directory on GitHub showed a list of
  files. Each README now has the bug, the fix, what the detector reports with its severities, and how to run the example;
  153 to 172 also say what to change to see the test fail. `ExampleCoverageTest` fails for an example without one.

- **A race between tasks handed over through `invokeAll`, `invokeAny`, `schedule`, `scheduleAtFixedRate`,
  `scheduleWithFixedDelay`, `completeAsync` or an `ExecutorCompletionService` is reported** (#2290). The agent counted a pool thread's accesses as the run's for a `submit`,
  an `execute`, a `supplyAsync` or `runAsync` and a stage function only, so two such tasks could race on a field unseen. The caller comes
  after the tasks it waited for: all of an `invokeAll`, the one whose future it took from a completion service or from the queue it gave that, and of an `invokeAny` the one whose value it returned and, on a
  `ThreadPoolExecutor`, those that had failed before that, so a task that still runs when `invokeAny` returns can race with the caller. Each run of a periodic task comes after the one
  before it, and a cancel orders nobody after a run, unless the pool made it because it was shut down. The subscribers of a `SubmissionPublisher` are still
  not followed.

- **A race between `RecursiveTask`s or `RecursiveAction`s is reported** (#2290). With `collections=true` the agent follows a task of a woven
  class from its `fork`, `invoke`, `invokeAll` or `ForkJoinPool.submit`, `invoke` or `execute` to whoever joins it, so two tasks that update the
  same field, or a task and the one that forked it before the `join`, are seen. Whoever finds a pool quiescent comes after what its threads ran,
  but not after a task that a thread from outside helped with, which the pool does not wait for.

- **More ways to ask whether another thread is through order the one that asks.** With the agent, code that polled
  `CountDownLatch.getCount()`, `Phaser.getPhase()` or `isTerminated()`, `containsKey` or `contains` on a concurrent
  collection, `AtomicStampedReference.getStamp()` or `Thread.getState()` until it said yes, and then used what the other
  thread wrote, was reported as a race. So was any hand-off through an `AtomicMarkableReference`, and one through
  a stage that `toCompletableFuture()` or `minimalCompletionStage()` made. A poll that says no still orders nothing, and a
  `String` found in one collection says nothing of who added it to another. `containsKey` and `contains` find an equal
  key in a `ConcurrentHashMap` and its key sets only; elsewhere the object asked for has to be the one that was put in, and
  a `String` or a boxed number still orders nothing there.

- **A lock-order inversion between threads the body starts is reported** (#2276). With the agent and
  `collections=true`, `LOCK_ORDER` recorded only what a worker nested itself, so two threads of the
  code under test, or two pool tasks, could take two locks in opposite orders unseen. They are recorded
  now, as a `HIGH` prompt, and only when both nestings fell in one round and no start, join, result,
  latch, hand-off or terminated pool the agent saw orders them. An inversion between two workers is judged as before.

- **`LOCK_ORDER` hears `CompletableFuture` stage functions and the lambdas of a parallel stream** (#2279).
  Two of them that can run at once and nest two locks the opposite way round are reported as two tasks are; a stage that follows the
  other, or runs while its registrar waits under a common lock, is not. A function a thread runs only because it waits in a
  `get` or `join` is not taken to be guarded by the lock that thread's own task was submitted under (#2289).

- **A `notify` or a `Condition.signal` keeps two nestings apart in `LOCK_ORDER`** (#2278). Code where one
  thread nests, changes a flag under a lock and signals, and another waits for that flag before it
  nests the other way round, was reported as a possible deadlock. It counts for a thread that found the flag
  changed already too. Only this detector credits it, and only where a thread the body started takes part.

- **A method reference to an atomic counts as the call it makes.** With the agent, a flag polled through a
  `BooleanSupplier` made of `flag::get`, or set through `slot::set`, ordered nobody, so what it published was
  reported as a race. A serializable one is still left alone, and counting up to a number through
  `done::incrementAndGet` still orders nobody.

- **A `Future` got by a thread that did not submit it orders that thread after the task** (#2278).
  `get`, `join`, a true `isDone` and a stage registered on it were seen on the submitting thread alone, so
  code that shares a future between threads was reported as a race on what the task wrote, and by
  `LOCK_ORDER` when the getter then nested the same locks the other way round.

- **A cancelled task's writes are no longer taken as seen by whoever finds its future done** (#2278). The same
  goes for the future of one task or stage that a timeout or a `complete` finished while the task still ran. That hid a race between
  such a task and the thread that went on without it. A future class with an `isDone` or `isCancelled` of its own
  still orders its reader after the task.

- **A `Future` whose `isDone` throws a `RuntimeException` can be read with the agent attached** (#2278). `get` and
  `join` threw that exception, although the same call returns the value without the agent.

- **What a parallel stream runs after a `sorted` comes after all it ran before it**, so a plain field that one
  side writes and the other reads is no longer reported.

- **A count in an `AtomicLong` orders whoever completes it** (#2266), as one in an `AtomicInteger` does:
  with `fields=true`, the thread that finds `bytes.incrementAndGet() == total` comes after the others, so what
  it then reads of theirs is no longer reported. So does an `int` count compared with a `long`.

- **Four more detectors hear the threads the body starts** (#2277). A thread left running, a queue
  element dropped because nobody read what `offer` returned, and a value swapped out and back were
  reported only when a worker did it. With the agent and `collections=true` they are now reported on a
  thread the body starts and in a task it submits: `THREAD_LEAKS`, `DAEMON_THREAD_HYGIENE`,
  `BLOCKING_QUEUE` and, with `fields=true`, `ABA_PROBLEM`. Such a thread's own
  calls never mark a bounded queue as saturated, since a full one is backpressure, and a thread started by a virtual thread, a fork-join worker or a thread the
  code made a daemon is no hygiene finding. One left by a task on a pool whose daemon threads the JDK makes is.

- **A pool polled until `isTerminated()` says yes orders its tasks before the caller** (#2278), as an
  `awaitTermination` that returned `true` already did. `while (!pool.isTerminated()) sleep(1)` followed by
  a read of what the tasks wrote was reported by `AtomicityValidator` as unordered, and by `LOCK_ORDER`
  when the caller then nested the same locks the other way round. A `false` answer still orders nothing.

- **`ABA_PROBLEM` judges a pool task by its own read only** (#2280). Two tasks on one pool thread shared
  the last value read, so a task that swapped what its submitter had just read was reported for a change
  made after an earlier task's read. For the same reason a value one stage function, one run of a
  periodic task or one step of a coroutine reads and the next one swaps is no longer judged.

- **The usefulness comparison is measured again, with every finding in it** (#2210, #2216). Ten runs of
  the 24 corpus-eval defects and three of the 52 regression builds, which now include #1951, #1953, #2019
  and #2025. The pinned tests catch all 69 regression findings in every run, a plain threaded test 54:
  for 14 of the other 15 it has no check without the library. The page now also says that a run whose
  check fails afterwards prints a `runSeed`.

- **The corpus holds `PLATFORM_THREAD_PER_TASK`'s executor probe as well** (#1182): an executor with a
  platform factory must be reported, a virtual one must not. Tests only.

- **An entry that a `clear` may throw away unseen is reported** (#2013). A thread walks a map to close or
  flush what is in it, another thread puts a new entry in, and the first then clears the map: the late
  entry is gone and was never closed. Quarkus ArC loses a bean's `@PreDestroy` that way. With the agent
  attached, `CONCURRENT_MAP_CHECK_THEN_ACT` reports that order as a `MEDIUM` prompt, one per
  place that clears. On ArC 4.0.1 it names `ComputingCache.clear`. An entry added with `merge` or
  `compute`, or with `putAll` on a concurrent map of the JDK, counts as well as one that is `put`.

- **A value put back over an invalidation is reported** (#1945). A thread misses a key, another thread
  removes that key, finding nothing, or clears the map, and the first then puts what it had loaded:
  the cache serves the old value and the invalidation is lost, as in MyBatis's second-level cache and Ebean's bean cache. With the agent attached, `CONCURRENT_MAP_CHECK_THEN_ACT` now reports that order as a
  `MEDIUM` prompt, one per map, on any `Map`. `Map.clear` is woven for it, so two threads that
  clear a plain `HashMap` are a shared-collection finding too, as with `Collection.clear`.

- **The DataSketches miss is also pinned on its current release** (#1711). The corpus runs 7.0.1, the
  newest its Java 21 leg can load; a JDK 25 regression build now holds the same two facts on 9.1.0:
  `compact()` throws while writers update, and no detector reports it. Tests only.

- **`RunOutcomes` checks the order an observer is told state changes in** (#2023). SmallRye Fault
  Tolerance's circuit breaker tells its `onStateChange` observer after the compare-and-set, on
  whichever thread won, so the observer can hear `OPEN` twice in a row or end on a state that is gone.
  `recordState(subject, state)` records what an observer was told, `assertStateOrder(initial, legal)`
  names each subject told an order its legal transitions do not allow, and
  `assertLastState(subject, actual)` compares the last state told with the real one. The pinned
  SmallRye defect (#2019) now fails on it instead of a hand-written switch.

- **`RunOutcomes` checks that nothing calls back after a cancel** (#1971). SNMP4J calls its listener
  again after `Snmp.cancel()` returned, because a retry stays armed, and OpenFeign's async client
  sends one more request after its future was cancelled; neither had a ready-made check.
  `recordCancelled(call)` marks the cancel as returned, `recordCallback(call, outcome)` records each
  callback as before, and `assertNotCalledBackAfterCancel(grace)` names every call called back later
  than `grace` after it, with what it was told and how late. OpenFeign's pinned defect (#2025) now
  fails on it instead of a hand-written count.

- **`ABA_PROBLEM` reports a stale swap taken from two references away** (#1326). A pop of two nodes
  installs `head.next.next`; when the head came back over the same `next` but that node was pushed
  back over another, the swap put a popped node back and nothing was reported, because only the
  head's own fields were compared. The woven read now also remembers up to 12 nodes two links
  behind the value, and a compare-and-set that installs one its path no longer leads to is
  reported. A push is no longer judged on where the links of the node it is pushed over lead,
  which reported a correct push after the head came back over a different `next`.

- **`MISSED_SIGNAL` reports a stop flag the run loop cleared before it saw it** (#2046, #2261).
  Thrift's `TThreadPoolServer` clears `stopped_` in `preServe` and Angus Mail's `IdleManager.select`
  sets `die = false`, so a `stop()` that ran first is undone and the loop runs on; the library
  reported only the symptom (a leaked thread, a latch never released). With `fields=true`, a
  `volatile boolean` set `true` on one thread and set `false` on another before any thread but the
  setter read it `true`, with no happens-before between the two, is reported at `HIGH` when the
  clearing thread read the flag back `false` twice, or, for a field named like a stop (`stopped`,
  `die`, `shutdown`, ...), once in a method it was still inside when the round ended (Thrift's
  `execute`, blocked in `accept`). A later set by any thread, or a read of `true` by the clearing
  thread, cancels it. A restart ordered after the stop, a flusher clearing a flag it read set, a
  `wakeup` flag cleared and tested once before blocking, and a `stop()` whose single check has
  returned stay silent.

- **`-Dasynctest.serialBodies=true` runs the same bodies one at a time** (#1708), the control that says
  whether a failure needs two of them to overlap. Workers, rounds and body counts stay as they are, so
  exact-count checks still hold. A run whose body fails now names the property, and with
  the agent attached how to run without it; a pass under the property says that nothing overlapped.

- **`MISSED_SIGNAL` reports a stop a loop overwrote with its own `running = true`** (#2262). A
  `stop()` between the launch of `run() { running = true; while (running) ... }` and that first store
  is undone just as a cleared stop flag is. With `fields=true` and `collections=true` it is reported
  when the flag is named like a running loop, the `false` came from a method named like a stop on a
  thread that knew of the launch, and nothing orders it before the loop's `true`. A flag set before
  the launch, a restart, and a constructor's `running = false` stay silent. A class that sets the flag
  through its own setter is followed too, and an unrelated thread's later stop does not hide the lost one
  (#2264).

- **A woven field read costs about a tenth less under `fields=true`** (#1798). Each read looked its thread
  up three times, and a reference load twice more for a hand-off that needs a held lock. It is once now,
  plus one check for a held lock. A BCrypt hash of strength 6 went from 176 to 161 ms (medians of eight
  JVMs each).

- **A round start no longer walks every collection the run has seen** (#1658). `SharedCollectionDetector`,
  `SynchronizedCollectionIterationDetector` and `AtomicNonAtomicUpdateDetector` cleared the state of each
  tracked object before every round, while all workers waited, so a body that makes collections paid the
  square of its rounds: 2,000 rounds that each make 200 lists and keep them spent 72 s in round starts, now
  24 ms. They close only the states the round used. The H2 probe of the issue makes few and is no faster.

- **`AtomicityValidator` records a `fields=true` event in about half the time** (#2068). One thread judges
  every field event, and the workers wait for it when it falls behind. The validator joined and hashed a
  `field@object` string twice per event, made a weak reference to look the object up, and read the
  object's state twice. In a loop over the validator alone an event went from 229 to 106 ns with 200 objects and from 631 to 365 ns
  with 20,000 (JDK 21, best of six).

- **The last thread out of an atomic countdown is ordered after the others** (#1445). A task that wrote its
  part and called `pending.decrementAndGet()`, where whoever reached zero read all the parts, was reported
  as unordered by `AtomicityValidator` with `fields=true`. The step to zero of an `AtomicInteger`, an
  `AtomicLong` or a field updater's counter now acquires what the earlier steps published, if the counter
  was only ever lowered. A gauge that is raised and lowered reaches zero by chance and still orders nothing.
  The last release of a reference count, a counter raised from 1 first and never from zero, is ordered the
  same way, so freeing a buffer after `refCnt.decrementAndGet() == 0` is not read as a race (#2266).
  So is whoever completes a count: `if (done.incrementAndGet() == parties)` on an `AtomicInteger` or an
  `AtomicIntegerFieldUpdater` nobody lowered may read what the others wrote, unless the thread counted
  something else before it compared. A limit check (`> max`) orders nobody.

- **`LoopbackLink.cutClientSide()` leaves the server a half-open connection** (#1953). A plain cut tells
  both ends, so a server that makes a resuming client wait until the old connection dies passed it;
  RSocket-Java 1.1.5 stalls for 99 s that way. Only the client's side is closed now, and the server's
  stays open and silent until the server, the next `cut()` or `close()` ends it. The new regression build
  `async-findings/regressions/rsocket/` pins it on the real library: no answer within 20 s, and the twin,
  a cut both sides see, recovers.

- **`AsyncAssert.assertSettles` fails a client that never stops reconnecting** (#1951). It reads a count,
  such as the new `LoopbackLink.connections()`, until it has stayed the same for a while, and fails when
  that does not happen in time. The HiveMQ MQTT client 1.4.2 redelivery loop has this shape: every
  reconnect looks fine, and there is always one more. `async-findings/regressions/hivemq-client/` pins it.

- **CI: a pull request runs only the findings regression builds it can change** (#2129). All 49 resolved
  their dependency trees on every push and drew 429s from Maven Central in required workflows. The
  nightly run still covers every build, and a dispatch with `usefulness-builds` now runs just those,
  also with `usefulness-runs=0`.

- **Findings decided at the end of a run name the call behind them** (#1828). `LOCK_LEAKS`,
  `FUTURE_IGNORED`, `COMPLETABLE_FUTURE_EXCEPTIONS` and `THREAD_LOCAL_LEAKS` said that a lock was
  still held, a dropped future had failed or a value was left behind, and not where. The agent now
  weaves the place in as a constant, so with it attached the report has a line such as
  `accessed at: held since Orders.place(Orders.java:42)` and the `Violation` carries the site.
  No stack is read. A call made through a method reference (`lock::lock`) still has no place.

- **`CONCURRENT_MAP_CHECK_THEN_ACT` reports a conditional removal that succeeds more often than
  there were entries** (#2033). Apache Geode 2.0.4's `Region.remove(key, value)` answered `true` to
  every thread racing on one present entry (6,370 for 1,000 removals), and no configuration reported
  it. With `collections=true`, the map hooks count per key and round the creations and the
  removals that answered success on a `ConcurrentMap`, `Hashtable` or synchronized map; removals
  more than one past the creations are reported as a `HIGH` `PROMPT`. A map a `compute`,
  `computeIfAbsent`, `merge` or `putAll` touched, a sorted map with its own comparator, and a key
  no counted call ever created (a cache's own loader) are not judged. An entry created by a call the
  count does not see, on a key a counted call also creates, reads as a missing creation, which is
  why it is a prompt.

- **`injectInterrupts` also interrupts a task a worker hands to a pool** (#2077). A race where the
  interrupted thread is a pool task, such as Thrift's `serve()` (#2039), was never reached, because
  only the round's workers were interrupted. With the agent attached, a `Callable` or `Supplier` the
  drawn worker hands to a JDK executor through a woven `submit` or `supplyAsync` is interrupted while
  it waits in its own code: odd rounds look for the waiting worker first, and even rounds for such a
  task, only for one once the run has handed any over. A task that returns its value normally with
  the flag cleared fails the round it ends in, since its reader takes a value computed through an
  interrupted wait with nothing saying so. Throwing, or keeping the flag, passes, and so does a body
  that lets the future's failure out. A `Runnable` is left alone, since returning is how a loop
  task stops, and so is a thread the body starts. A task still running at the run's last check is
  not judged.

- **`-Dasynctest.attributeUnownedThreads=true` counts a thread no run owns as the run's while it is
  the only run in progress** (#2096). A woven field access in a task that unwoven code hands to a pool,
  as the JDK's `HttpClient` hands a request body publisher to its executor, ran on a thread no run
  owns and was dropped, so Apache CXF 4.2.4's `HttpClientBodyPublisher.contentLength` race (#1997)
  drew no finding in a test driving CXF through `HttpClient`. Opted in, such an access counts as the
  run's while no other `@AsyncTest` run has overlapped it, and the run logs
  `runner.telemetry.unowned-attributed` with the count. Off by default: the thread may be one an
  earlier test left running, so its findings stay `AtomicityValidator`'s `PROMPT` grade. Refused
  under JUnit parallel execution (`junit.jupiter.execution.parallel.enabled=true`, whatever the
  mode defaults or `@Isolated`), with one `runner.telemetry.unowned-refused` warning per JVM, since an ordinary `@Test` beside the run is not
  counted as overlapping it and would be taken as the run's (#2252). Once another run overlaps, even
  briefly, nothing more is attributed, and the thread running the run (its per-invocation hooks) is
  never counted. What is attributed: field accesses and the queue and `StampedLock` marks, and (#2253)
  every detector the agent's hooks reach on such a thread (collections, shared instances,
  executors, locks, latches, coroutines), a check-then-act on a `ConcurrentHashMap` among them, with
  the threads and pool tasks it starts or submits. Never attributed: such a thread's death, which a
  run fails on only for a thread it started, and the test-author `AsyncTestContext` accessors, which
  still refuse outside a run.

- **`CONCURRENT_CLOSE_RACE` hears a `Formatter` closed under its writer** (#2206). With `collections=true`
  both `format` overloads, `flush`, `out`, `locale` and `toString` are bracketed and `close()` recorded as
  an idempotent close, as for a `Scanner` below. `format` keeps going to `SHARED_FORMATTER`'s hook, which
  now brackets it too. Only a call typed `Formatter` is followed: `String.valueOf`, string concatenation and
  a `Flushable`-typed `flush` are not. Streams and channels are still not followed.
- **`CONCURRENT_CLOSE_RACE` hears a `Scanner` closed under its reader** (#2206). With `collections=true`
  the agent brackets a `Scanner`'s `hasNext`, `next`, `hasNextLine`, `nextLine` and `int` and `long`
  reads, and records `close()`, which has no effect once closed, as an idempotent close (two closes at
  once can still race inside `Scanner`; that is not reported). A read that
  starts after or during another thread's close is reported as `useAfterClose` or `useDuringClose`, on
  `OBSERVED` evidence; a close made through a `Closeable` helper counts too.
- **A gate for calls two weaving tables both match** (`CrossTableOverlapTest`, #2206 review). A call is
  substituted once, by whichever table's wrapper sees it first, so a row another table also matches is
  dead and nothing fails: a `Scanner.hasNext()` went to the `Iterator` row and never reached the
  close-race hook. The test lists every such pair of rows and requires each to be decided, with its reason;
  twelve are today. It also fails on a row an earlier row of its own table takes for every call, on
  owners a JDK class implements both of (a `LinkedList.getFirst()` the `Deque` row takes before the
  `List` one, decided: both hooks record the same read), and on a `close()` row a user subclass can
  reach whose hook is not checked to credit the lock release below (#2250). Owners only a user type
  could join, a `Supplier` that is also a `Future`, are not listed: some 180 pairs share a method
  shape that way, nearly all absurd, and no JDK class makes one real.
- **A report says which agent options it was made with** (#2047). The options decide what can be reported,
  and a report in a CI log did not name them. The first reports printed in full are now followed by one
  line, once per JVM, with the `-javaagent` arguments to rerun with.
- **`INTRINSIC_MONITOR_ON_SYNCHRONIZER`: a lock or condition used through its monitor** (#2231).
  `synchronized (lock)` on a `ReentrantLock` excludes nobody who called `lock.lock()`, and
  `condition.notifyAll()` without its monitor throws. `IntrinsicMonitorOnSynchronizerDetector` reports
  `bypassedLock` (HIGH) for one lock or condition used both ways in a run, `unheldMonitorCall` (HIGH)
  for a `wait` or `notify` made without the monitor, and `monitorOnSynchronizer` (MEDIUM) for the
  monitor alone. Your own lock classes and the atomics are left out, since a monitor on either is
  often correct. With the agent nothing needs recording. FACT on `OBSERVED`. Catalog entry 164.
- **`DISCARDED_TASK_FUTURE`: a future whose task a full pool dropped in silence** (#2232). With
  `DiscardPolicy` or `DiscardOldestPolicy` a full `ThreadPoolExecutor` drops a task and neither
  completes nor cancels its future, so `get()` never returns. `DiscardedTaskFutureDetector` reports
  `waitOnDiscardedTask` (HIGH) when a thread waited and `discardedTask` (MEDIUM) when the future was
  kept. What `shutdownNow()` handed back and, with the agent, a future the caller never kept are
  silent. The woven `submit`, `supplyAsync`, `runAsync`, `get` and `join` feed it, and so does an
  untimed `invokeAll` that never returns because one of its tasks was dropped, also while other tasks keep the pool busy (#2240, #2244). FACT on
  `OBSERVED`. Catalog entry 165.
- **`SHARED_SERVICE_LOADER`: one `ServiceLoader` used by several threads** (#2235). A loader finds and
  keeps providers in plain fields while it is iterated, and its contract forbids use by several
  threads. `SharedServiceLoaderDetector` reports such a loader at HIGH unless one lock guarded every
  use. The agent now weaves `iterator`, `stream`, `findFirst` and `reload`, and sees a loader
  walked through an `Iterable` or with `forEach` (#2239). FACT on `OBSERVED`. Catalog entry 166.
- **`UNREACHABLE_MAX_POOL_SIZE`: a pool its unbounded queue keeps at its core size** (#2234). A
  `ThreadPoolExecutor` grows beyond its core size only when its queue refuses a task, which an
  unbounded one never does. `UnreachableMaxPoolSizeDetector` reports, at MEDIUM, a pool seen with
  tasks waiting and every thread busy while its larger maximum was out of reach; the configuration
  alone draws nothing. The woven `execute`, `submit`, `supplyAsync` and `runAsync` feed it. FACT on
  `OBSERVED`. Catalog entry 167.
- **`BLOCKING_CLEANER_ACTION`: a `Cleaner` action that blocks its Cleaner's thread** (#2233). A
  `Cleaner` runs all its actions on one thread, so one that sleeps, waits, calls a database or asks
  for a lock someone else holds keeps every other cleanup waiting. `BlockingCleanerActionDetector`
  reports it at MEDIUM with the call and its place, a wait to enter a `synchronized` block included
  (#2237), and a wait to enter a `synchronized` method, seen from the holder: the end of a woven
  `synchronized` method or block asks whether an action's thread is blocked on that monitor, and the
  finding names the method and the line that called it (#2243). The same action run by `clean()` on its caller is silent, and so are a free lock and file
  I/O. The agent now weaves `Cleaner.register`. PROMPT on `OBSERVED`. Catalog entry 168.
- **`FILE_CHECK_THEN_ACT`: a file written on a check or a read another thread had made stale** (#2034,
  #1975). `FileCheckThenActDetector` reports, at MEDIUM, a thread that found no file and wrote it in
  place after another thread had, and one that read a file and wrote it back over another thread's
  change. It judges the order of the calls per path and round, so it needs to know no lock. The agent
  now weaves `Files.exists`, `notExists`, `copy`, `move`, `newOutputStream`, `newBufferedWriter` and
  `File.exists`, and (#2238) `newInputStream`, `newBufferedReader`, `lines`, `FileChannel.open` and the
  `java.io` stream, reader and writer constructors that open a file by name. PROMPT on `OBSERVED`.
  Catalog entry 169.
- **`@AsyncTest(runSeed = N)` repeats a whole run, not only one round** (#2108, #2106). The seed a
  failing run prints is the failing round's, and `replaySeed` puts every round on it, so a failure
  that needs what earlier rounds left behind could not be brought back, and a check made after the run
  (a ready-made check's verdict, an assertion on what the bodies left) had no seed to paste at all.
  The rounds' seeds are now drawn from one run seed. It is printed beside the round's seed when a run
  fails with completed rounds behind it, when a run times out, and once every round of a
  `controlledSchedule` run has completed; pasted into `runSeed`, it draws the same seed for every round
  again. The lines name the thread count, and say how often a worker left the
  schedule during the run, since the replay may then interleave differently. `runner.config` logs
  `runSeed=` at DEBUG. `runSeed` and `replaySeed` cannot both be set. The existing replay line is
  unchanged, except that a failing run which pins `runSeed` adds that `replaySeed` goes in its place.
- **`@AsyncTest(controlledSchedule = true, scheduleDepth = N)`** (#2111). A controlled round made two
  random switches of its own, which never take the turn from one worker twice while its peer still has
  work, so a window that needs that (Dropwizard Metrics #1883) was reached only through switches the
  schedule did not choose, which do not replay. A depth of 4 makes three. The default stays 3, so every
  seed printed before means what it did; the lines a run prints name any other depth, and
  `runner.config` logs `scheduleDepth=` at DEBUG.
- **`AsyncTestContext.interruptInjected()`** (#2078). `injectInterrupts` fails a body that loses the
  interrupt. It passed a call that answers one with a partial result and the flag kept, or with an
  exception that does not mention it, since only the test knows what is right there. The body can now ask
  whether it was the worker interrupted, and hold that call to its own rule.
- **A future returned pending through a generic type is reported** (#1804). The agent checked returns only in
  methods declared to return a `CompletableFuture`, `CompletionStage` or `Future`, so a `Supplier<T>` lambda
  or a `<T> T build()`, which compile to a method returning `Object`, was missed. Such a method is now checked
  when it builds a `CompletableFuture` itself; one that builds none carries no extra call.
- **Every read and write of a `RandomAccessFile` counts for `CONCURRENT_CLOSE_RACE`** (#2206). `readLine`,
  `skipBytes`, `writeBytes`, `writeChars` and the `boolean`, `byte`, `short`, `char`, `float` and `double`
  pairs were left unwoven, so a file closed under a thread that used one of them was not reported. What
  goes through `getChannel()` still is not.
- **A one-sided swap of a reference orders the side it names** (#1336). `compareAndExchangeRelease` and
  `weakCompareAndSetRelease` on an `AtomicReference`, an `AtomicReferenceArray` element or a `VarHandle`
  were not woven, so an object published through one was reported as racing its reader. A won release
  swap now publishes what it stored, and `compareAndExchangeAcquire` and `weakCompareAndSetAcquire`
  acquire what they read. The side a swap does not name still orders nothing and keeps its finding.
- **A correct object is not reported because its identity hash equals another's** (#2127).
  `AtomicityValidator` leaves out what a thread does to an object it is still building, and kept that state
  by identity hash. Two live objects can have the same hash, so one built after the other was shared was
  never seen as under construction, and its builder's write was reported. Each now has its own state.
- **With the agent on, an `addAll` or `putAll` reads its source once.** The hook read the source before the
  call did, so a lazy view (a Guava `transform`, say) built its elements twice, ran its function twice,
  and stored objects the hook had never seen. The source is now read once, and what was read is what goes
  in, unless the receiver has an `addAll` or `putAll` of its own (#2225).
- **A `ThreadPoolExecutor` with a `PriorityBlockingQueue` works under the agent** (#2227). Inside a run
  the agent queues a wrapper around each task, and a priority queue compares its tasks, so a correct
  `execute` threw a `ClassCastException`. A task is now wrapped only for a pool whose queue is, or
  extends, one of the JDK's first-in-first-out queues.
- **Casting a pool's queue to its own class no longer throws inside a run** (found with #2229). Woven
  code reads `pool.getQueue()` through a view that shows your own tasks, so
  `((TaskQueue) pool.getQueue()).force(task)` threw a `ClassCastException`, and an `instanceof` was
  false. Such a cast or `instanceof` now reaches the queue itself.
- **A refused task that is queued by hand is observed** (#2229). Dubbo's `EagerThreadPoolExecutor` puts a
  task into its queue when `super.execute` refused it, and a rejection handler that waits for room does
  the same. That task ran as a thread of no run. It is now wrapped as it goes into the queue, when the
  pool, its queue class and the handler are inside `includes=`.
- **A pool that overrides `execute`, `remove` or `shutdownNow` is observed** (#1238). Dubbo's eager
  pool has this shape. Tasks given to their `execute` used to be left out of the run. The agent now rewrites the super
  calls of such a pool inside `includes=`, so its overrides still see your own tasks.
- **A drain that backs off on an executor outside the JDK is not called stalled** (#2156). A pass that
  re-armed itself before taking anything was reported after 2 s on a Netty event loop or a subclass of the
  JDK's scheduler, though not on the JDK's own. The bound is the same: 2 s past the drain's last progress.
- **A run that cannot start because virtual threads spin says so** (#1790). A run of more than 256 threads
  timed out when an earlier test's threads held every carrier; it now fails with that test's name. When the
  spinning threads were started by a test body, which the library cannot see, the timeout message now says
  that no virtual thread can start.
- **An array pool whose helper runs under its caller's lock no longer reads as raced** (#1815). With
  `fields=true`, an element hand-off was only seen in a method or class that showed a lock itself. Every
  reference element store and load is now woven, as every field load is. It costs about 1 ns per access.
- **Opening a `Semaphore` for good at the end of a busy run is not an over-release** (#1776). A closing
  `release(1110)` was reported once the run had taken 12 permits, since it was less than 100 times that.
  10 times is now enough for the run's only release of 500 or more extra permits, when nobody takes a
  permit after it. A second one, or a take after it, is reported as before.
- **A future left pending in a collection or a queue is reported** (#1854). `waiters.add(new CompletableFuture<>())`
  whose turn never comes was missed unless something waited for it; only a JDK map was checked. A JDK
  collection or queue that still holds the future, pending, when the run ends now counts too, whether an
  `add`, an `addAll` or a `List.set` put it there. One of the
  user's or a library's own is left alone, since looking into it would run its code after the last round.
- **A pool whose rejection handler is a lambda is observed** (#1238). Inside a run the agent queues a
  wrapper around a task given to a `ThreadPoolExecutor`, so the task is ordered after its `execute` and
  belongs to the run. It left a pool alone when its handler was `(task, pool) -> ...`, since the handler
  would have seen the wrapper, and what the tasks did was dropped. The lambda is now handed the caller's
  task, and so is a reference to a method of the same class that nothing can override. A reference to
  another class's method still leaves the pool alone.
- **`perturb = true` finds the shared window behind many private ones** (#2074). Its 3 pauses per body
  were drawn evenly over every read-then-write the body makes, so a body that first updates 60 objects of
  its own paused in the one update it shares in about one round in twenty. The run now remembers which
  windows two threads have both reached, and draws one of the 3 pauses over those alone. A thread a
  worker starts and a task it hands to a pool do the same (#2224). The cap on pauses, and so on cost, is
  unchanged.
- **A run names a pool it could not ask** (#2211). Before `POOLED_OBJECT_USE_AFTER_RETURN` reports a use the
  agent saw, it asks the pool whether the object is back. When the pool cannot be read the use is not
  reported, and the run now says so once, with the pool's class, in `runner.telemetry.pool-unreadable` at
  INFO.
- **A run names an atomic holder it could not read** (#2100). `ATOMIC_NON_ATOMIC_UPDATE`'s early-publication
  check reads an object's `AtomicReference` fields to see whether it holds a state just published, and
  an object whose module does not open its package to the library was skipped without a word, which
  made the check silently inert there. The run now names the class declaring such a field once per test in
  `runner.telemetry.atomic-holder-unreadable` at INFO, with the `opens` it needs.

### Changed

- **The line that names a seed is the annotation to paste, filled in** (#2338). It read `paste into @AsyncTest(replaySeed=..., controlledSchedule =
  true)` and left the seed, the thread count and the way to put them together to the reader. It now ends with `@AsyncTest(threads = 8,
  replaySeed = 8134729471193L, controlledSchedule = true) replays this interleaving.`, and the lines about `runSeed` say theirs the same way.
  Without a controlled schedule the line no longer says that adding one replays the interleaving: the machine made that one, and no
  seed brings it back. A tool that reads these lines needs the new wording; the start, `[AsyncTest] Failure with replaySeed=...L`, is unchanged.
- **The library's test classes share their JVMs** (#2336). Surefire and Gradle started one per class, about 0.75 s each, and Gradle one
  for every nested class as well. `mvn test -P fast` for the library went from 323 to 109 s on 16 cores. A class that needs a JVM of its own
  says why with `@IsolatedJvm`, and `SharedJvmGuard` fails a class that leaves a shared one changed; it found two that did. Three
  `@Nested` groups that Gradle had been leaving out run there again. Nothing in the published jars changes.

- **`LOCK_ORDER` takes a key of a `ConcurrentHashMap` for a lock** (#2344). The map holds one while the function of `compute`,
  `computeIfAbsent`, `computeIfPresent` or `merge` runs, and every other update of the key waits for it. A thread that takes a lock inside
  the function and one that updates the key with that lock held can deadlock, and the report had no edge for it. With `collections=true`
  it is now an inversion like any other. Two keys are two locks unless their hash codes are equal. Two functions on one key that take
  two locks in opposite orders were reported although the map never runs them at once; they no longer are.

- **The agent's call weaver is fourteen classes instead of one of 5,015 lines** (#2333). The rows of `CollectionAccessWeaver` are in
  five tables by family, and resolving them, learning which methods wait and rewriting a method have a class each. Every row, every
  resolved hook and the bytes of 652 woven classes are the same before and after.

- **The happens-before model is five classes instead of one** (#2333). `HappensBefore` had 1,396 lines of code, four under its ceiling. The clocks
  of an object and of a field (`SyncClock`, `FieldClock`), the hand-off under a lock (`GuardedHandOffs`) and the pools it trusts
  (`TrustedPools`) have a class each now, moved without a change. 962 lines are left, so it needs no ceiling of its own.

- **The atomicity validator keeps its rules in a class of their own** (#2333). `RoundRules` has the eighteen questions `AtomicityValidator` asks
  of a field's recorded accesses, `FieldGuard` what is known of the field's locks, and `FieldAccessRecord` one access. Moved without a
  change: 1,630 lines of code are 1,143, and the ceiling came down from 1,700 to 1,200.

- **The members a map loses are followed in a class of their own** (#2333). `LostMembers` has the collections read out of a concurrent map,
  each thread's adds to them and the removals that took one out with a member in it; `NonAtomicConcurrentMapUpdateDetector` calls it. Moved
  without a change: 1,250 lines of code are 883, so the detector needs no ceiling of its own.

- **What stands behind the telemetry hooks is in four classes** (#2333). `TelemetryDrain` has the event ring and the thread that empties it,
  `FieldEvents` a field or array access, `HandOffEvents` a hand-off, an optimistic read, a thread start or a task, and `AgentAttachment` what
  the agent said when it attached. `TelemetryRegistry` keeps every public hook, since woven code calls them by name, and has 3825 lines of
  code where it had 4,229; its ceiling came down from 4,450 to 3,900. Moved without a change, and a million recorded accesses take as long
  as before.

- **A long suite no longer carries every earlier run's threads along** (#2342). The happens-before clocks kept an entry for each thread of
  the runs before, wherever the next run met them again, through a lock that all tests share for example: 8 entries per run of 8 threads, 48
  with a helper thread per body, up to 4,096. Every stamp built copies them, 12 bytes each, so a test cost more time and memory at the end of
  a suite than alone. A run now drops the threads that had ended before it began. Twenty runs of 4 threads with one lock left 245 entries in
  the test thread's clock, and leave at most 12.

- **The largest classes have a ceiling** (#2132). `AgentConcurrencyUtilHooks` and
  `TelemetryRegistry` doubled in five weeks, in steps of up to 970 lines. `MainClassSizeTest`
  records a ceiling in lines of code, comments not counted, for each main class over 1,000, and
  fails when one is passed or left more than 400 lines above its class. Tests only.

- **Main builds the next `-SNAPSHOT` between releases** (#2130). After 1.16.0, main had stayed on
  1.16.0, so a `mvn install` from it wrote a jar under the coordinate Central serves, and that jar
  shadowed the release for every consumer on the machine (during the 1.15.2 release a local 1.15.2
  jar's sha1 differed from Central's). The reactor, `versions/pom.xml`, the fixtures and the corpus
  are now on `1.17.0-SNAPSHOT`; `README.md`, `docs/USAGE.md`, `docs/QUICK_REFERENCE.md`,
  `docs/DISTRIBUTION.md` and `.claude/SKILL.md` keep naming 1.16.0, the release users can resolve.
  `bump-version.sh` leaves those five alone on a `-SNAPSHOT` target and moves them from the release
  README's install snippet names on a release from a `-SNAPSHOT`. The javadoc site keeps a
  `-SNAPSHOT` out of `api/latest`, which `sort -V` would otherwise give it, and `javadoc.yml`
  refuses to deploy one. `publish.yml` refuses a tag whose version is not
  the poms', and a `-SNAPSHOT` pom, before it signs or deploys anything. The japicmp baseline moves
  to 1.16.0, so a pull request that breaks API added in 1.16.0 now fails in its own CI rather than at
  the next release. The release skill and `docs/RELEASE.md` gain a step 8 that opens the next
  development version.

- **`VIRTUAL_THREAD_NATIVE_CARRIER_HOLD` documents its supertype miss as an accepted limit** (#2198). A call typed
  to a supertype whose method is not `native`, such as sqlite-jdbc's `DB.step` reaching `NativeDB.step`, is not
  timed. Timing the override would mean renaming the native method through a native-method prefix. JNA's
  direct mapping binds a class's `native` methods by name, so the rename would turn such a class into an
  `UnsatisfiedLinkError`, and the agent cannot see that coming when it weaves. `docs/agent/attaching.md`,
  `docs/agent/weaving.md` and the catalog now say so, and name the workaround: `recordNativeEnter` and
  `recordNativeExit` around such a call.

- **The changelog is split in two** (#2135). `docs/CHANGELOG.md` was 14,080 lines under 55 headings. It now holds
  1.14.0 and newer, 5,633 lines, and `docs/CHANGELOG-ARCHIVE.md` holds 1.13.2 back to 0.5.0, unchanged. The
  release script, the gates that exempt history and the 1.13.0 migration note know both files.

### Fixed

- **A CI test shard that hangs leaves a thread dump** (#2363). A shard that prints nothing for five minutes has the threads of every JVM
  written to its log and its artifact. One had stopped for 57 minutes with nothing to say what it waited for. The library is unchanged.
- **The blocking Windows job compiles without the C2 compiler** (#2364). On that runner Temurin 21.0.13 rejected a correct line that no commit
  had touched, 6 times of 6, once a class was added elsewhere. It compiled each time with C2 off. The library is unchanged.
- **A race is no longer reported now and then although the reader had waited for the `Future`** (#2356). The library keeps the futures that
  order a thread in a table, and each later future had a chance of 1 in 4,096 to push out the one the thread reads next. A test of the
  library's own failed for it 15 times in 78,450 runs. It now takes eight that are still in use.
- **A `put` no longer calls `equals` on a list of yours that another thread put** (#2357). When two threads filled the same missing key of a
  map, the check-then-act detector compared the two values inside the second thread's `put`. For a `Collections.synchronizedList` that
  waits for the list's monitor, so a program whose first thread held it while it waited for the second hung with the agent attached and
  not without it. For a collection class of your own it could load the collection. Neither is compared now, and the finding is the same.
- **The entry count of a hand-written reentrant lock is no longer reported by `ATOMIC_NON_ATOMIC_UPDATE`** (#2292). The owner of such a
  lock swaps an `int` from 0 to 1 and then steps it with a `get` and a `set` each time it enters again or leaves. With the agent
  attached every such step was a HIGH finding, whether the number is an `AtomicInteger` or a field behind an updater or a `VarHandle`.
  A step by a thread that did not take the number, or one that another thread's update overtakes, is reported as before.
- **What a counter lets one thread at a time do is no longer reported when a store ends the turn, with `fields=true`** (#2292). In
  `if (busy.getAndIncrement() == 0) { work(); busy.set(0); }` only the thread that finds the 0 works, but the next one was ordered after
  the last only if that one had counted down again, so `work()` was reported as `mixed read/write compound access`. The same went for a
  counter moved by `updateAndGet` and for one in an `AtomicIntegerArray` or `AtomicLongArray`. Work that is done after the store, or by a
  thread that did not find the 0, is reported as before.
- **An event on a thread the test body started allocates nothing to find its run** (#2350). The run was looked up by a thread id boxed
  for each lookup: once per hook, and twice more per access of a shared instance, 24 bytes each on JDK 25. The id is now boxed once per
  thread.
- **A named programmatic run has its name in the log** (#2349). Every `runner.*` event of `AsyncTestRunner.run("checkoutRace", ...)` said
  `test=run`, so two such runs in one log could not be told apart, although the javadoc promised the name. They say
  `test=checkoutRace` now. A run without a name, and an annotated test, log what they did.
- **`MISSED_SIGNAL` on a correct polling loop, with `-javaagent:`.** A loop around a wait in another class is recognized once that class
  loads, by weaving the caller again (#715). With the agent started by `-javaagent:` the JVM never handed a loaded class to it a second
  time, so only a runtime attach had this. The startup agent now registers for it too.
- **A class stayed unwoven when a class that names it was woven a second time.** With the agent attached to the running JVM, that second
  weaving looked at the loaded class by reflection, which loads every class its fields and methods name. Those loaded where the agent is
  not asked about them, so their accesses and calls were missing from every report, with no line that said so. A loaded class is now read
  from its bytes, as one that is only loading.
- **JaCoCo beside the agent.** With the agent's `-javaagent:` before JaCoCo's and no `includes=`, the agent wove JaCoCo's runtime, which the
  library's own covered classes call: the test JVM ended in a `StackOverflowError`. With `arrays=true` JaCoCo's probe array was reported as
  `boolean[4]: written by 5 threads with no lock` on correct classes, in either order. The agent now leaves both alone.
- **`ALIEN_CALL_UNDER_LOCK` no longer takes an update of a `ConcurrentHashMap` for a lock.** The agent holds a stand-in for the map's bin
  lock while `compute`, `computeIfAbsent`, `computeIfPresent` or `merge` runs. A listener that was called under a lock and counted with
  `merge` was therefore reported as taking another lock. And a callback called from a map's function was compared with the stand-in, so
  the real lock around the map was missed.
- **A key that cannot be hashed no longer fails the put it is in.** A `ConcurrentSkipListMap` compares its keys and never hashes them, but
  with the agent attached the check-then-act detector did. For a key whose `hashCode` throws, `if (!map.containsKey(k)) map.put(k, v)`
  threw that exception, and passed without the agent. The same went for a key whose `equals` throws. The detector now leaves such a key out.
- **A swap on `null` throws what the JDK throws, also with the ABA detector on.** With the agent attached and `detectABAProblem` enabled, an
  `AtomicReferenceFieldUpdater` call on a `null` object threw a `NullPointerException` from inside the detector instead of the JDK's
  `ClassCastException`, and a `VarHandle` write to a `final` field of `null` did instead of an `UnsupportedOperationException`.
- **A run whose virtual threads deadlocked is no longer told that there is no deadlock** (#2312). `@AsyncTest` runs its workers on
  virtual threads by default, and the dump of a timed-out run asked only `ThreadMXBean`, which reports none of them: it said `No circular
  deadlocks detected` and named neither worker. From JDK 25 it now draws the cycle and lists the run's virtual threads with their state, the
  lock each waits for, its owner and their stacks, up to 64 of them, and reads one thread dump for this and for the finding below it. On JDK 21 to 24, whose
  thread dump does not name locks, it says that a deadlock of virtual threads cannot be ruled out, that `useVirtualThreads = false` shows
  one on every JDK, and which log lines have the stacks. It says the same when `-Dasync-test.deadlock.virtual-scan=false` is set.
  `DeadlockDetector.printThreadDump()`, which the finding tells the reader to call, shows virtual threads too.
- **A controlled round that raced a task on a library's own executor no longer offers its seed as one that replays** (#2313). Under
  `controlledSchedule = true`, a task a worker handed to an executor outside `java.util.concurrent`, such as the event loop of a network
  library, was not counted as work outside the schedule: the failure line said `to replay this interleaving`, and the seed need not. It is
  counted now, as `outside=` in `runner.schedule.round`, once it reaches a call the agent wove.
- **A volatile field that threads write in turns is no longer reported with `fields=true`** (#2292). In a ticket lock's
  `while (serving != ticket) Thread.onSpinWait();`, in two threads that hand a `turn` to each other, or with a flag one sets and
  the other clears, whoever waits reads old values on the way, and `AtomicityValidator` took each for a check that another store had
  overtaken: `mixed read/write compound access`, in every run. The agent marks a volatile read in a loop that only looks, and the
  validator judges the stores without them. A flag that two threads find down and both raise is still reported.
- **Three example demonstrations show their finding again.** `46-daemon-thread` and `84-thread-leak` stopped their threads in
  `@AfterEach`, which the library waits for since 1.15.0 before it calls a thread leaked, so with `@Disabled` removed they passed.
  `06-deadlock` transferred twice per body and got through 50 rounds on four cores without a deadlock; it now deadlocks in the first
  round on two. `26-future-blocking`, which passed in 2 of 12 runs of the weekly audit in December, no longer depends on timing.
- **The plain owner field of a hand-written reentrant lock is no longer reported with `fields=true`** (#2292). The lock asks
  `owner == Thread.currentThread()` before it has the lock, as `AbstractQueuedSynchronizer` does, and `AtomicityValidator` reported a
  `mixed read/write compound access` on `owner` in every run. No store by another thread can make that answer wrong, unless it stores
  the one who asks, which is still reported, as are two threads that both become the owner with nothing between them.
- **A countdown that a swap arms is ordered at its last step, with `fields=true`** (#2266). `if (pending.compareAndSet(0, parties))`
  counted as a raise, so the counter was a gauge for good, and what the last party read of the others was reported. A swap from 0 to
  2 or more now arms the next round.
- **A permit kept in an atomic counter is no longer reported with `fields=true`** (#2292). `if (permits.decrementAndGet() >= 0) { ...
  permits.incrementAndGet(); }` with one permit is a lock, and what it guards was reported in every run. Whoever gets a permit comes
  after whoever gave one back, as with a `Semaphore`. A field that two permits let two threads write is still reported, and so is one
  behind a budget that nobody gives back.
- **A race in a `ForkJoinTask` with an `exec()` of its own, or in one made with `ForkJoinTask.adapt` or `adaptInterruptible`, is reported** (#2293). With
  `collections=true` the agent follows both from the `fork` to the `join`, as it does a `RecursiveTask`; before, what they did counted for
  no run. Whoever finds such a task done comes after it, unless its `exec()` answered `false` and somebody else completed it.
- **A race between the parts of a `CountedCompleter` is reported** (#2293). With `collections=true` its `compute()` counts for the run
  that forked it. Whoever counts a task down comes before the `onCompletion` of the one above and before whoever finds the topmost
  done, so a sum that is added up by the last part to finish stays quiet, and a part that the pending count leaves out is reported.
- **A task that keeps its result in a field is no longer reported when it is joined** (#2293). A `join()` calls the task's own
  `getRawResult()` before it returns, and with `fields=true` what that read was taken for unordered: `mixed read/write compound access`
  on the result of every `ForkJoinTask` subclass that is no `RecursiveTask`, and of one completed by hand through `complete(value)`.
- **A detector no longer calls the `hashCode()` and `equals()` of the latches, barriers, locks, pools, factories and threads it is
  given** (#2295). 24 detectors and the controlled schedule kept such objects as map keys. Where the program's own `hashCode()` threw,
  the test body failed on a call the program never made. Where two of them were equal they were kept as one, so a `CountDownLatch` that
  opened hid the timeout of another. They are told apart by reference now, as their documentation said.

- **The second of two threads that each bring a half is not reported for putting them together** (#2292). With `fields=true`,
  `left = compute(); if (!first.compareAndSet(false, true)) use(left, right);` was a race on both halves, in every run: a swap from 0 to 1 is how a
  lock is taken, and a lost one ordered nobody. A thread that loses and goes on without the lock now comes after what the winner had done before
  its swap, not after what it does since. One that takes the lock later still comes after nobody.

- **A drain loop, a countdown or a reference count behind a `VarHandle` is read as one behind an `AtomicInteger` is** (#2292). What the loop
  touches between `(int) WIP.getAndAdd(this, 1) == 0` and the step back to zero was reported as a race, and so was what the last of a
  `getAndAdd(this, -1)` countdown reads. A `getAndAddAcquire` may take the loop and a `getAndAddRelease` give it up. Both rules hold for
  `int` and `long` fields.

- **A seed is no longer offered for replay when the round raced work the schedule does not control** (#2297). Under
  `controlledSchedule = true`, a task handed to a `ScheduledExecutorService`, a `Timer`, an `invokeAll`, a completion
  service or a fork/join pool, or a stage of a future, runs on a pool thread beside the workers. When it was done before
  anyone waited for it no worker left the schedule, and the failure line said its seed replays the interleaving, which
  it need not. The line now says how many times such work started while the round was open, and `runner.schedule.round`
  counts it as `outside=`. A timeout that never fires costs a round nothing. A task, a stage or a thread that an earlier
  round left running counts in each later round in which it reaches a woven call (#2308).

- **An atomic updated in turns is no longer reported as a lost update** (#2300). With `fields=true`,
  `AtomicNonAtomicUpdateDetector` reported `n.set(n.get() + 1)` in two tasks of which the second was submitted after a
  `get()` of the first, or in a thread started after a `join()` of another: it counted two threads of a round and did
  not ask whether one update was over before the other began. It now drops a pair that came before the other's read,
  when something other than the atomic says so. A thread that reads the atomic is ordered after whoever stored the
  value, so that order alone would hide two workers that race and happen not to overlap; they are still reported.
  Under `controlledSchedule`, `AtomicReference.get` and the `long` updater and `VarHandle` reads are now recorded
  after the scheduling point, as `AtomicInteger.get` is, so another thread's update made at that point no longer
  counts as one between the read and what follows it.

- **Thirteen examples demonstrate their detectors again** (#2304). In examples 10 to 20 the `@AsyncTest` was commented
  out until a release that shipped long ago, and most ran `assertTrue(true)` instead, under READMEs that quoted reports
  the library never printed. Examples 02, 04 and 10 to 20 now have a demonstration that runs once `@Disabled` is
  removed and fails on its own detector's finding, and nine of them an enabled twin on the fixed code. The READMEs
  quote the real reports. Example 02 no longer says that `VisibilityMonitor` recognises a missing `volatile`: it reports
  that two threads recorded different values in one round. Example 04's service clears its user when a request
  succeeds, as its comments said. Example 16 compiles on JDK 26 and later, which have no `Thread.stop()`. A new gate in
  `ExampleCoverageTest` requires every detector to be used by the code of an example, comments not counted.

- **Example 157 no longer times out on a busy machine** (#2303). It put its 10 ms deadline on an attempt whose thread might
  not have started. A `CompletableFuture` that times out before its task starts never runs the task, so each such round
  waited 10 seconds for an attempt that did not exist. The deadline now goes on once the attempt runs.

- **Claiming a state with a `compareAndSet` orders the claimer after the thread that stored it.** With `fields=true`,
  `if (state.compareAndSet(READY, TAKEN)) use(data)` was reported as a race on `data` unless the code also read
  `state` with a `get`. It holds now for every atomic, updater, `VarHandle` and array element the agent follows, for a
  stamped and a markable reference, and for a swap that lost, also to one made at the same instant, except through a
  `VarHandle` whose slot the agent cannot read (`docs/agent/attaching.md` lists them). A
  `compareAndSet` from 0 or `false` to 1 or `true` of an `AtomicInteger`, an `AtomicBoolean` or an `int` field still orders
  nobody after the thread that held the lock before: the lockset judges locks. So one that lets go with `compareAndSet(1, 0)`,
  `getAndSet(0)` or `decrementAndGet()` no longer hides a race of code outside the lock, as those did.

- **What `SLOT.getAndSet(this, value);` stores orders whoever reads it.** Through a `VarHandle` of a reference field, a
  static one or an array element, a `getAndSet` or `compareAndExchange` whose answer the code ignored was not seen
  by the agent, so what it published was reported as a race. The same call with its answer used was seen.

- **An object replaced with a `getAndSet` whose answer is dropped is no longer taken to be handed over.** After
  `live.getAndSet(fresh);` the agent took the replacing thread to own the old object, since that is what `old = live.getAndSet(fresh)`
  means. A thread that knew the old object from before and went on writing to it was then not reported, although another one still used
  it. That goes for an `AtomicReference`, an `AtomicReferenceArray`, a field updater and a `VarHandle`.

- **`executor.execute(task); task.get()` with a `FutureTask` orders the caller after the task** (#1307). Only one whose `run()` the program
  called itself, or that a `new Thread(task)` ran, did. Handed to `execute`, `submit`, `schedule`, `runAsync` or `thenRun`, or taken out of a queue and
  run as a `Runnable`, it was reported as a race on what it wrote. A second run, which finds the task done, no longer orders anybody.
  Neither does a run that leaves the task to be run again. What a woven `done()` of the task's class does runs beside whoever found it done, and a
  race with that is reported now. A `done()` that calls `get()` on a task a `new Thread(task)` runs no longer takes 100 ms.

- **Calls on a variable of type `ForkJoinPool` or `DelayQueue` are followed.** The JDK gives their `submit`, `put`, `take` and the like narrower
  types than `ExecutorService` and `BlockingQueue` do, and the agent missed a call for that. Two tasks that raced on a field went unreported when they
  were submitted to a `ForkJoinPool pool`, and seen when it was an `ExecutorService pool`; what one thread put in a `DelayQueue` and another took out was
  reported as a race. The same goes for `keySet()` of a `ConcurrentHashMap` or `ConcurrentNavigableMap`, `flip`, `clear`, `rewind` and
  `compact` of a `MappedByteBuffer`, and `next()` of a `PrimitiveIterator`.

- **What a thread stored in a volatile field is no longer forgotten when another thread's update of it fails.** Where the store said nothing new, as a
  second `flag = 1` does, it had no place of its own, and went with the failed attempt it came after. A thread that then read the value was reported
  as racing with the one that stored it.

- **A static method of a JDK class called through a subclass is followed**: `sleep(100)` in a class that extends `Thread`, or `supplyAsync(work)`
  in one that extends `CompletableFuture`.

- **Waiting for a pool to end under another name than the tasks were given to it by orders the caller after them.** Tasks handed to an
  `Executors.unconfigurableExecutorService(pool)` were unknown to a `pool.awaitTermination`, and the other way round.

- **A latch that a `Timer` task counts down in every run is no longer reported as counted down too often.** `LATCH_MISUSE` took each
  run after the count was at zero for an arrival too many. The runs of a `scheduleAtFixedRate` or `scheduleWithFixedDelay` task are not counted either,
  nor is what is left of a run that brings the count to zero half-way. One run that counts a latch down more often than it was made for is reported.

- **A `FutureTask` whose `isDone()` calls `get(0, NANOSECONDS)` no longer overflows the stack under the agent.** The woven `get` asked the task
  whether it was done, which called `get`. It asks the JDK's own part of the task now. A future of the program's own class is asked once by a `get`
  or a `join`, whatever it answers or throws, and so is a `FutureTask` with a `get` of its own.

- **Whoever finds a pool shut down comes after the thread that shut it down.** `results.add(last); pool.shutdown();` on one thread, and a read of
  `results` on another after `pool.isShutdown()`, `isTerminating()`, `isTerminated()` or `awaitTermination` said yes, or after the pool refused a
  task, was reported as a race. A periodic or delayed task that a shut-down pool cancelled orders its reader the same way. What a pool's own
  `shutdown()` does before its super call counts, and a second `shutdown()`, which changes nothing, orders nobody. A `shutdownNow()` by a thread that lost patience
  after the `shutdown()` comes before whoever finds the pool ended. A handler that a shut-down pool calls with a refused task comes after the shutdown too. And `((Future<?>) task).cancel(false)` on what `shutdownNow()` handed back comes
  after the task's last run.

- **A `FutureTask` orders whoever finds it done after what made it done, and after no more** (#2299). In a subclass that went on after
  `super.run()`, `super.set(value)` or `super.setException(e)`, or a `Thread` subclass that did after the `super.run()` that ran the task, the agent took
  that for part of the run. A reader was ordered after it if it ended within 100 ms, which hid a race with it, and after nothing if it took longer, so
  correct code was reported. A task that another thread settled with `set` or `setException`, and one run through `Executors.callable(task)`, ordered nobody.

- **A finished task taken out of a queue orders the one that takes it after whoever put it there, and no longer after its work** (#2298). A
  thread that polled a `FutureTask` or a fork/join task out of a `BlockingQueue` was ordered after its `run()` or `compute()` too, and one that polled a
  `CompletableFuture` after whoever completed or cancelled it, though it had not asked whether it was done. That hid a race with the work. It is
  ordered after that once it asks.

- **What the predicate of a `removeIf` and the function of a `replaceAll` read is ordered after whoever put it there** (#2298). With
  `collections=true` and a concurrent collection or map, an element's fields read there were reported as a race, and so was the read of an
  element that a `replaceAll` had stored.

- **Whoever sees a future in the queue of an `ExecutorCompletionService` comes after its work, without taking it** (#2298): by a `peek()`, a for-each,
  `forEach`, `stream()`, `toArray()` or `removeIf`.

- **`Headers` of the JDK's HTTP server shared by threads without a lock are reported** (#2298), for their `get`, `put` and `remove` as for a
  `HashMap`'s, with `collections=true`, and for their own `add`, `set` and `getFirst` (#2309), which most handlers use alone.

- **More ways to interrupt a thread order whoever finds it interrupted** (#2301). With `fields=true`, what a `Thread` subclass writes in its own
  `interrupt()` before `super.interrupt()`, or a `FutureTask` subclass in its own `cancel` before `super.cancel(true)`, was reported as a race with the
  thread that then found itself interrupted. So was what a thread did before a `ThreadGroup.interrupt()`, and whatever came before an interrupt
  that the thread found through a method reference (`BooleanSupplier stopped = Thread::interrupted`). Whoever finds such a task cancelled comes after
  what its `cancel` did before the super call, too. The same goes for an interrupt that the JDK makes: a task that an `invokeAny` gives up comes
  after the one that won, one that a timed `invokeAll` gives up after those before it that had ended, and the tasks of a pool whose `close()` is
  interrupted, or of a batch whose caller is, after whoever did that. A stage of `thenAcceptAsync(fn, pool)`, and a task that a `CallerRunsPolicy`
  runs on a thread of another pool, come after a `shutdownNow()` of the pool whose thread runs them. The second no longer comes after one of the pool
  that had no thread for it, which had hidden races.

- **A run that times out is no longer said to be deadlocked because an earlier test was** (#2311). Two threads deadlocked on monitors never end, so in a
  JVM that several test classes share every later timeout's dump opened with `CRITICAL: Application threads are deadlocked` and drew their cycle. The
  dump's verdict is about the run's own threads now, as the finding was before. The others are named below it, since the run may wait for a lock that one
  of them holds. `DeadlockDetector.printThreadDump()` still prints the whole JVM's, and `printRunThreadDump()` is the run's.

- **More ways to find a pool shut down order the one that does** (#2294). A read after `stage.join()` failed, since the pool
  of a `thenApplyAsync(fn, pool)` was shut down and refused the function, was reported as a race with what was done before the
  shutdown. So was one after a pool asked itself with `super.isShutdown()`, `super.isTerminating()` or `super.isTerminated()`, and one of what a pool's own `close()`
  does before `super.close()`, its `shutdownNow()` between its `shutdown()` and `super.shutdownNow()`, or its `terminated()`, once the
  pool has ended. A stage that a full pool refused, or whose function failed, orders nobody by a later shutdown.

- **An unchecked poll of a thread that is then started or joined is reported.** `if (!queue.isEmpty()) queue.poll().start();` with `collections=true`:
  the agent took the hook for `start()` for a test of what the poll returned.

- **Whoever finds a thread interrupted comes after the thread that interrupted it.** `reason = "stop"; worker.interrupt();` and a read of
  `reason` in the worker's `catch (InterruptedException e)`, or once `isInterrupted()` or `Thread.interrupted()` said yes, was reported as a race.
  So was one after `future.cancel(true)`, `pool.shutdownNow()` or a `pool.close()` by an interrupted thread in the task that was interrupted. The Java memory model orders both (JLS 17.4.4).

- **Correct lock-free code is reported less often.** With `fields=true`, these were reported as races and are not any more: a lock that
  everybody but the first to raise a counter steps back from (`if (busy.incrementAndGet() != 1) busy.decrementAndGet();`), a state machine whose
  first step is `compareAndSet(0, 1)` and that has other states than those two, such as a slot that is empty, being filled, full or being emptied,
  and a stack or another `AtomicReference` that eight or more threads swap as fast as they can. A slot keeps 48 of its latest releases, as
  before, and a reader that comes later than that is ordered after the oldest of them. So is a slot or a gate that others claim with a
  `compareAndSet(0, 1)` once a thread has opened it, whatever it was closed with and however many claim it one after the other. So is a
  reader-writer lock that counts its readers up and down in one number: a reader that left as another came and went was
  lost to the writer. So is what a thread publishes by setting a version that many others count on
  (`config = read(); version.incrementAndGet();` and a reader that looks at `version.get()` first): with 8 and 16 threads that was reported in 40 of 40
  short runs, and in 1 of 40 now. A number keeps its last four releases as before, and 48 once a reader came too late.

- **`Timer.schedule` no longer throws when the task's `hashCode()` does.** The agent kept scheduled tasks in a map by their own hash. It goes by
  identity now, so two tasks that equal each other are two as well.

- **The agent asks no thread, lock, phaser, pool, job or thread-local of the program for its `hashCode()` or `equals()`** (#2295). Twenty
  maps of the hooks and the ordering model did, so a `Thread` or a `Lock` whose `hashCode()` throws made `start()` or `readLock()` throw under the
  agent, and two threads that equal each other were one to the ordering model: a race between them went unreported. They go by
  identity now.

- **A `VarHandle` publishes whatever it is a handle of** (#1317). With `fields=true` only a handle of an `int`, a `long` or a reference
  field ordered anybody. `READY.setRelease(this, true)` and a `getAcquire` that finds it, a hand-off through a `byte`, a `double`,
  a `static` number or an element of an `int[]`, or through a field that holds its number boxed, was reported as a race on what
  it published. It meets a direct read or write of the same volatile field as well, but for a static one that holds its number boxed.

- **A number swapped through a `VarHandle` orders its reader whatever the code takes the answer as.** `Object old = COUNT.getAndAdd(this, 1)`,
  `Integer old = …`, a `long` from a call given an `int`, and `() -> COUNT.getAndAdd(this, 1)` as a `Runnable` were not seen by the
  agent, so what they published was reported as a race.

- **A `getAndSet` through a `VarHandle`, a field updater or an `AtomicReferenceArray` orders its caller after the store of what it found.**
  Only one of an `AtomicReference` did, so a hand-off taken with `SLOT.getAndSet(this, null)` was reported when what it guarded was
  not the object itself.

- **`COUNT.getAndAdd(this, 1);` on a `long` field no longer throws under the agent.** Written as a statement, a
  `VarHandle` call may pass an `int` where the field is a `long`, `float` or `double`. With `fields=true` such a
  `getAndAdd`, `getAndSet`, `getAndBitwiseOr`, `getAndBitwiseAnd`, `getAndBitwiseXor` or `compareAndExchange` ended in a
  `WrongMethodTypeException`. On an `Integer` or `Long` field that held `null`, `BOXED.getAndSet(this, 1);` ended in a
  `NullPointerException`. Neither asks for the old value, so neither fails now.

- **A second `WEIGHT.compareAndSet(this, 0, 1)` on a `float` field no longer throws under the agent.** A swap from 0 to 1
  through a `VarHandle` was taken for a spin lock whatever the field's type, and asking later whether it was still held
  read the field as an `int`. On a `float`, `double` or `Object` field that threw, and on an `Integer` one that was
  `null` by then too. Only an `int` field is a spin lock now.

- **A lock taken with `getAndSet` is no longer reported now and then.** Under `while (locked.getAndSet(1) != 0)`, with three
  threads that try while a fourth holds it, what the lock guards was reported in up to 31 of 40 short runs when the lock was
  released with a `compareAndSet`, and in up to 7 when it was released with a store. Each try stores the 1 once more, and the last four
  stores are what a read is matched with, so the 0 that let the next one in was forgotten before that one had looked it up.

- **Two threads that take turns through the same few states are no longer reported now and then.** A won swap is
  published just after it is made, and a reader that came in between took an older store of the same state for the
  one it saw, or, on an `AtomicInteger`, a `long`, an updater or a handle, found nothing. The reader now waits for the
  swap under way, at most a millisecond, as one of a reference slot already did for an object nobody had stored before
  (#1328).

- **`supplyAsync(work).exceptionally(handler).join()` is ordered after `work`.** With the agent, a stage whose
  function is never called, an `exceptionally` after a success or a `thenApply` after a failure, ordered nobody
  after the stage before it, so a plain field the task wrote and the code after the `join` read was reported as
  a race. Any chain that ended in such a stage was affected, on the thread that built it and on others.

- **A future polled with `getNow`, `state`, `resultNow`, `exceptionNow`, `isCancelled` or
  `isCompletedExceptionally` orders its reader after the task.** Only `get`, `join` and `isDone` did, so
  `while (f.state() == RUNNING) sleep(1)` followed by a read of what the task wrote was reported as a race.
  A poll that found the future not done yet still orders nothing.

- **A long chain of futures can be joined with the agent attached.** A loop of asynchronous steps,
  `step().thenCompose(x -> loop(i + 1))`, 10,000 long, or an `allOf` of an `allOf` 3,000 deep, threw a
  `StackOverflowError` from the woven `join`, although the same code returns without the agent.

- **A task that cancels its own future is ordered before whoever finds it cancelled** (#2288). `Future.cancel` is
  woven now and publishes what its thread did, as `complete` does. A `get` or `join` that throws the
  `CancellationException` hears it too.

- **An `allOf`, an `anyOf`, a `copy` or a composed stage that a `cancel`, an `orTimeout` or a `complete` made done no
  longer orders its reader after the work behind it** (#2288). That work may be running still, so a race with it
  was hidden. A `completeOnTimeout` is told apart when the future is read while that work still runs.

- **A future made of others orders a thread that did not make it.** What an `allOf` waited for, and the future a
  composing function returned, were known to the thread that made the future alone. It holds when the program has
  dropped the future waited for as well: a `complete` of one that was garbage since was forgotten with it.

- **Correct code is no longer reported when the lock is one the JDK takes around it** (#1982, #2269).
  Nothing in `java.base` is woven, so with `fields=true` or `collections=true` these counted as
  unguarded, a `StringBuilder` in the first as a `VERDICT`:
  - a stream or reader of your own behind a `PrintStream`, `BufferedWriter`, `BufferedOutputStream`,
    `BufferedInputStream` and the like;
  - what `compute`, `forEach`, `sort`, `replaceAll` and the like on a `Collections.synchronized*` wrapper, a `Hashtable`
    or a `Vector` run, such as an LRU cache that counts in `removeEldestEntry`.

  Accesses that go around the lock are still reported, and so is one stream behind a wrapper per thread, once
  two threads were seen inside it at once.

- **What a flag guards is no longer reported** (#2270). A hand-written pool that marks an item `inUse` under
  its monitor, a busy flag with `wait` and `notifyAll`, and a `start()` that turns a second caller away lend
  something to one thread at a time with no lock held meanwhile. With `fields=true` a counter in a pooled item
  was reported, and its `StringBuilder` as a `VERDICT`. The flag now counts as a lock between the store that
  takes it and the holder's store that gives it back, as long as nothing seen of it says otherwise: a flag
  that is set without a look at it, cleared by another thread or stored under no common lock guards nothing.

- **A hand-written lock that keeps its owner counts as a lock** (#2273). With `fields=true`, a plain
  `Thread owner` field that a method sets to the current thread after finding it `null`, or its own already,
  now guards what that thread does until it stores `null`, as a `boolean` flag does.

- **A mutex written on `AbstractQueuedSynchronizer` counts as a lock** (#2271, #2272), as a class that
  implements `Lock` always did: through `acquire`, through a `tryLock` that calls `tryAcquire`, and around a
  wait on its condition. What it guards was reported with `fields=true`.

- **`List.sort`, `Collections.sort`, `List.replaceAll` and `Map.replaceAll` count as writes** (#2269). With
  `collections=true` a shared `ArrayList` sorted by several threads was not seen as written.

- **`forEach` and `toArray` on a `Collections.synchronized*` collection are no unsafe iteration** (#2269).
  The wrapper holds its mutex for the whole walk; only `iterator` and `stream` need `synchronized`.

- **A lock name or an exception message no longer changes a finding's severity** (#2259). 68
  detectors looked for a severity word in their own report, which also holds the test's words: a
  dropped task that failed with `"LOW disk space"` was filed at `LOW` and passed a `failOn = HIGH`
  gate, and a lock named `CRITICAL-orders` could fail one. Each states its severity from what it
  found, the same as before for every report without such a word.

- **Listeners, JSON and SARIF read the severity the `failOn` gate judges for a leaked thread, a leaked
  lock and a full or lossy queue** (#1583, #1649). The gate judged all three at `HIGH` while the
  reports said `MEDIUM` for `ThreadLeakDetector` and `BlockingQueueDetector` and `CRITICAL` for
  `LockLeakDetector`, so a build could fail at `HIGH` over a finding SARIF showed as a `warning`. All
  now say `HIGH`. No build passes or fails differently at `failOn`; a listener or an assertion that
  matched the old severities does. The two values parted in 1.12.4, when the table that gave the gate
  `MEDIUM`, `MEDIUM` and `CRITICAL` was emptied (#801). `StructuredViolationCoverageTest` now compares
  the two for every graded report it drives.

- **A racy single-check cache of a primitive is no longer reported as a lost update** (#1252). With
  `fields=true`, `int h = hash; if (h == 0) { h = text.hashCode(); hash = h; } return h;`, the shape of
  `String.hashCode()`, drew a `HIGH` `PROMPT` from `AtomicityValidator` whenever two threads missed in
  one of the last two rounds, although each stored the same value and lost nothing. The weaver now
  recognises the shape from the method's bytecode (`SingleCheckCacheAnalysis`) and passes the stored
  value, and the finding goes only when every access to the field comes from such a method and every store
  held the same value. Threads that all store `count + 1` also agree on a value and are still reported, as
  are a value that differs per caller (once two threads miss together: one store disagrees with nobody),
  a start-once check, a field read twice and a cache a plain getter reads.
  What it cannot see is an effect inside the computing call: `port = server.bind()` run twice reads as a cache.

- **A lock a user subclass of `ExecutorService`, `ZipFile`, `RandomAccessFile`, `Deflater` or
  `Inflater` releases in its own `close()` is credited** (#2250). The lock-owner release of #1986
  and #2097 ran only from `LockOwnerCloseWeaver`, and a `close()` on such a subclass is
  substituted by that type's table row first, so the weaver never saw it: the hold stayed in
  `LockLeakDetector`, `HeldLocks` and `LockOrderValidator`, a leak reported and every later access
  on that thread read as guarded. Those rows' hooks now hand a receiver whose runtime class is outside
  the JDK to `AgentLockHooks.userOwnerClosing` before the close (`SubstitutedCloseReleasesOwnedLockTest`).
- **Before JDK 25, a `Deflater` or `Inflater` subclass's own `close()` runs under the agent**
  (#2250 review). The two types have no `close()` before JDK 25, so one on a subclass is the user's,
  and the agent's row replaced it with `end()` without running it: whatever else it did, a pool
  return or a lock release, was skipped. The rows now exist only where the JDK declares the method.

- **A native method inherited without being redeclared is timed through the subclass** (#2198 review).
  `VIRTUAL_THREAD_NATIVE_CARRIER_HOLD`'s agent feed read only the methods the call's owner declares,
  while javac names the subclass as owner of `Sub.blocking()` or `sub.read()` when `Sub` inherits them,
  so such a call was never timed. The lookup now walks up the superclasses to the first that declares
  the method, short of the JDK's, as JVM resolution does: a private method of a superclass ends the walk
  as not native. A superclass whose methods cannot be read (retransformation reads loaded classes by
  reflection, which throws a `NoClassDefFoundError` for a signature naming a missing class) counts as
  not native instead of leaving the whole class unwoven, and each method named is answered once per
  woven class.

- **`MISSED_SIGNAL` no longer calls a drain that keeps backing off a lost wake-up** (#2148). A correct drain
  that re-arms itself with a fresh lambda each pass and takes nothing for over 2 s, waiting for something
  other than its counter such as a channel becoming writable, was reported as a drain that stopped with
  work still counted, ranked `CRITICAL`. A gate whose passes scheduled a task of its class twice or more
  since its last take or add from 0, each made once the earliest one before it was half way due (the timers one pass schedules are one, in any order, and a delay under 1 ms never counts), the latest due past the
  pass deferral limit and still recent at the analysis, is now reported in a list of its own ("kept
  re-arming itself without taking") at `MEDIUM`, with a fix for each reading. It is still reported,
  because a heartbeat of the drain's class beside an abandoned drain leaves the same calls. A single long
  re-arm, two timers one pass schedules, a drain that backed off and then gave up (once its last
  re-arm is 2 s past due, so a last timer of its class scheduled far out keeps it `MEDIUM` for up to 10
  minutes), and schedules made outside any pass are still an abandoned drain.

- **Three calls the agent judged by their static type** (#2206 review, found by `CrossTableOverlapTest`).
  A call is substituted once, by the first table that matches it, so:
  - a poll typed `BlockingQueue` never withdrew an earlier `isEmpty()`, and a queue dropped after a
    drainer took a job from it was reported as losing members; it now withdraws the check, as a poll
    typed `Queue` does (#2115);
  - an `offer` or `poll` typed `BlockingQueue` on a queue handed to a timed-out task was never a late
    write for `DEADLINE_OUTLIVED_MUTATION`; now it is, as one typed `Queue` is (#2186);
  - a `FutureTask` subclass run through its own type was never a callback for `ALIEN_CALL_UNDER_LOCK`;
    now it is. A JDK `FutureTask` hides whose task it runs, so the rule that spares the component's own
    code cannot apply to it, and it is left out however the call is typed: before, one typed
    `Runnable` was always reported as foreign.
- **A file read through `Files.newInputStream` or `newBufferedReader` counts where it is read** (#2247).
  `FILE_CHECK_THEN_ACT` took the open for the read, so code that opened the file, then took the lock that
  guards it, then read and wrote it inside, was reported as a `lostUpdate`. The stream or reader is now
  wrapped and the read recorded at its first read; one never read records nothing. `Files.lines` and the
  `java.io` constructors still count at the open, since what they return cannot be wrapped as itself.
- **Four gaps the review of #2238 and #2229 found** (#2242 review).
  - **A lock file is no longer a write.** A `FileOutputStream` opened on an empty or absent file only to
    lock it was recorded as a write, so a lock-file idiom was reported as `staleAbsence`. Such an open is
    now withdrawn when the same thread locks that file's channel before its next `java.io` open. Without
    the lock it stays a write. Writes to the stream itself are not followed, so content written under
    that lock is missed.
  - **The `java.io` hooks do not throw** for a `File` subclass whose `toPath()` throws. The same holds for `File.exists`.
  - **An unchecked `poll()` in a pool that reads its own queue is judged again.** The call the agent puts
    before a cast was taken for a null test.
  - **A pool with its own `execute` and `DiscardOldestPolicy` wraps a task once.** Before, the task the
    policy hands back was wrapped twice, and `getQueue` and `remove` missed it. A handler that requeues
    the task wraps it behind an `Executors` wrapper too.
- **With `fields=true` alone, a field guarded by a `ReentrantLock` is no longer reported** (#1869). The agent
  wove `java.util.concurrent` lock calls only with `collections=true`, so `AtomicityValidator` said that
  correct code wrote the field with no lock, and could only add that it might have missed one. Lock calls are
  now woven with either option, and with `arrays=true`, where an array element had the same problem. A
  `LockLeakDetector` or lock-order finding that needed `collections=true` can therefore appear without it too.
- **A controlled schedule no longer stalls `synchronized` code that waits when the agent runs with
  `fields=true` or `arrays=true` and without `collections=true`** (#2218). Those modes wove monitor entries but
  not `Object.wait`, so the schedule kept the waiter's monitor from the thread that was to notify it, and
  correct code timed out while any other worker could run.
- **A controlled schedule notices a lock let go in a wait the agent does not weave** (#2220). A wait in a class
  outside `includes=`, a `super.wait()` or the condition of a write lock left the waiter recorded as the
  holder, so correct code timed out while a third worker kept running.
- **An injected interrupt that reached a woven wait names the body's line again** (#2218 review). The failure
  and `runner.interrupt site=` named the agent's hook instead.
- **A thread's own recorded store replaces its read in `ABAProblemDetector`** (#1622). Recorded by hand, a thread
  that read A, later stored A itself and then compared against it was judged by the old read, and reported when
  another thread had toggled the value before that store. Only what others did after the store counts now. A
  store recorded late, whose old value is not what the change before it left, replaces nothing.
- **A pool subclass that lends by itself no longer hides races behind a call typed by the pool class**
  (#2209). A `borrowObject()` on a `GenericObjectPool`-typed field ordered the two borrowers whatever
  the object behind the field did, so an override that hands out one object with no lock was never
  reported. The agent now marks the entry of a woven override, and the call site adds nothing when its
  call ran one that made no borrow of its own and the pool made no loan of the object meanwhile (#2217), so a
  pool that only counts or times its borrows stays silent. An override outside
  `includes=`, and one above a class outside it that declares the same method, keep the old behaviour.
- **A child launched later by a singleton's coroutine is no leak of the run that woke it** (#2214). With
  `collections=true` alone, a coroutine launched by a Kotlin `object`'s initializer was left out of
  `UNSTRUCTURED_COROUTINE_LEAK`, but a child it launched afterwards on one of the run's threads was
  reported. The launch hook now asks the child's `Job` for its parents, also when the class was first
  touched by another test or before any run. With `fields=true` the same holds for a singleton outside
  `includes=`: its coroutine belongs to its class from the start, before a dispatcher's worker steps it.
- **A use after return is reported with commons-pool2 on the module path** (#2211). Since 2.12.0 it is a module that
  opens nothing, so the library could not read the pool's table and reported nothing. The agent now opens
  the pool's `pool2.impl` package to the library's module alone.

## [1.16.0] - 2026-12-16

### Fixed

- **A pool factory's `passivateObject` no longer reads as a race with the next borrower** (#2141).
  With `fields=true`, a commons-pool2 pool whose factory reset state reached through the pooled
  object (a connection's buffer, say) in `passivateObject` was reported by `ATOMICITY_VIOLATIONS`
  as a mixed read/write compound access and a check/use window race on that state, although the
  pool's idle deque orders the reset before the next `borrowObject`. The woven call site releases
  the object before `returnObject` runs, so the reset, made inside it, fell after the release.
  Now a field or array element access, or a call on a collection, a `StringBuilder` or another
  shared instance the agent follows (#2208), made in a `passivateObject` or `validateObject` that the very
  `returnObject` the woven call site released the object to calls directly is released again
  with the object; the frame is told by its caller's class, method and bytecode index. A write
  after `returnObject` has returned, the work a keyed pool does there after the object is idle
  again (`reuseCapacity`), and another pool's `returnObject` the agent did not see are still
  reported. Reproduced first in `OwnershipTransferWeavingTest` (red, then green); twins pin each
  guard by going red without it: a second pool's return the agent did not see, a write after the
  chunk is idle again, four returns in a loop from one instruction, five whose last chunk alone
  changes hands, a return made again inside its own callback (directly, after a field write, and
  70 frames up), a sixth nested return after the marks overflowed, and returns to a pool that
  lends to all after, inside, or around one to a confirmed pool from the same instruction (such a
  return drops every mark on its thread), besides keyed and
  interface-typed passivate writes that stay silent. `PassivateBufferHandOffTest` pins a list and a
  `StringBuilder` with `collections=true` alone, where the same finding appeared without
  `fields=true`. The agent's default mode, which follows the pooled object only, was already silent
  (`DefaultModePoolHandOffTest` pins it). Not covered,
  each keeping its finding: more than four returns nested inside each other's callbacks, a return made again
  from the same instruction inside its own callback (a recursion), an access more than 64
  frames above the call site, and every return on a thread once a walk there was cut at 64
  frames with a recursion not ruled out (#2208).
  The cost is a stack walk per access on a thread with a return in progress, from the access
  down to the woven call site, or to the bottom of the stack once that method has moved on, at
  most 64 frames; `RunnerAllocationBudgetTest` gains a
  pool-return body held to 120,000 bytes per execution (77,628 to 105,981 measured on JDK 21, 25
  and 27; walking the whole stack read 134,467 and up on JDK 21 and 25). A collection call inside
  the callback adds about 2,400 bytes per return on JDK 27 and 2,800 on JDK 21, one reading each,
  which no test holds.

- **A pool factory's `activateObject` no longer reads as a race with the previous borrower** (#2208).
  The borrow side of #2141: a commons-pool2 pool calls `activateObject`, and with `testOnBorrow` also
  `validateObject`, on the borrowing thread inside `borrowObject`, after its idle deque handed the
  object over and before the woven call site records the take, so a reset made there was reported by
  `ATOMICITY_VIOLATIONS` against the last owner's writes, in every agent mode. The agent now weaves the
  entry of those two callbacks, and when the caller is a trusted pool's `borrowObject` the thread
  first acquires what was released with the object. Reproduced first (red, then green) with plain, keyed
  and validating factories in `OwnershipTransferWeavingTest`, and for a keyed factory, which the pool
  calls through javac's bridge, in `DefaultModePoolHandOffTest`; a throwaway run against commons-pool2
  itself, left unwoven, reported all three without the fix and none with it. The twin calls the same
  `activateObject` past the pool and must still be reported; it goes red without the caller check.
  Not covered, keeping the finding: a woven class written by a factory outside `includes=`. The cost
  is one volatile read per callback until an object went back to a confirmed pool in this JVM, and
  after that a stack walk to the callback's caller; its allocation was not measured.

- **The coroutine agent feeds hear steps on kotlinx's shared `Dispatchers.Default` and `IO` workers**
  (#2202). `KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY` (#2194) heard an `emit`, `send` or `close` only on a
  thread the run owned, so a producer launched on `Dispatchers.Default`, or two emits inside
  `withContext(Dispatchers.Default)`, reached no detector once the dispatcher's workers had been
  started outside the run. With `fields=true` the woven coroutine step now remembers, by the
  coroutine's own `Job`, the run it was first stepped in on a run's thread, and with
  `collections=true` also the run it was launched from (the launch and `runBlocking` hooks are
  woven only there). A step resumed on a worker no run owns is lent that run for its length, as a
  pool thread is lent the run that handed it a task: found through the coroutine, its nearest
  remembered ancestor (a child whose first step beats the launch hook), or, for a
  `runBlocking(Dispatchers.Default)` body, the run thread the block holds. A coroutine another run
  launched keeps its owner when a thread of a second run steps it, and nothing is lent once the
  owning run's analysis has started. Every feed that reads the run from the thread (cancellation
  swallowing, `Mutex` reentrancy, unstructured launches, coroutine field accesses) hears lent steps
  too, but only the flow-and-channel cases are tested on Default workers:
  `KotlinFlowAndChannelConcurrencyTest` gains both bug shapes on Default workers started, and
  asserted started, before any run, and three silent twins, one closing the channel inside
  `runBlocking(Dispatchers.Default)`. `IO` shares Default's workers.
- **The coroutine agent feeds hear coroutines kotlinx starts itself** (#2205). A `produce`, a
  `launchIn` or the producer of a `flowOn` that only ever ran on shared `Dispatchers.Default` or `IO`
  workers belonged to no run, since no `launch` or `async` of the caller's started it, and an
  unstructured `launch` whose first step beat the launch hook missed that step. With `fields=true` the
  agent now marks the entry of kotlinx's `AbstractCoroutine.start`, which every builder goes through
  before it dispatches, whatever `includes=` says. `KotlinFlowAndChannelConcurrencyTest` gains a
  `produce` nobody receives from and two overlapping emits upstream of a `flowOn`, each with its
  silent twin, and runs a second time with only its own package in `includes=`. A `LAZY` coroutine
  belongs to the run that built it. One started by a woven static initializer belongs to no run, and
  neither does what it starts, so a singleton's consumer, waiting in `receive` for the life of the
  process, is not reported as stuck or leaked by the first run that touches the class. With
  `collections=true` alone the leak feed skips a `launch` made inside an initializer too, but not
  what that coroutine launches later.
- **Flows merged into a slow collector are no longer a concurrent emit.** `merge` hands all its flows
  one collector of its own, whose `emit` is a channel's send, so flows written against `Flow`
  directly overlapped in it and drew `concurrentEmit` from `KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY`.
  That collector is exempt, as `MutableSharedFlow` is.

- **Gradle examples 01, 02 and 04 tested the released library instead of the working tree.** Their
  `repositories {}` listed `mavenCentral()` before `mavenLocal()`, unlike the other 162, so while the
  reactor version was already released Gradle took it from Central and never saw the build CI
  publishes locally. It showed on the 1.16.0 release PR, where Central answered 429 to the lookup of
  the unreleased version and the shards holding 01 and 04 failed. All three now look locally first,
  and `SatelliteVersionsTest.everySatelliteGradleBuildLooksLocallyBeforeCentral` fails on a build that
  does not (red on the three before the change, green after).

- **`rendezvous()` no longer fails a worker that a peer interrupts just as the meeting completes** (#2204).
  `Phaser` checks the phase before the interrupt flag, so when the last worker arrived and at once
  interrupted a peer, the peer's wait could throw `InterruptedException` for a meeting that had
  happened, and the round failed "Interrupted while waiting at the rendezvous; the round was
  cancelled". The runner releases a round's workers together, so they reach a rendezvous almost at
  once and the window is wide: the Ignite regression's twin (`InterruptedPutOfNewClassTest`), whose
  canceller interrupts the task it just met, failed 2 of 3 CI runs on PR #2203. The worker now asks
  whether the phase moved past its own and, if so, returns with its interrupt flag set; only a wait
  that did not complete still cancels the round. `RendezvousFailureE2eTest` runs that pattern for
  3,000 rounds: it failed 5 of 6 local runs before the fix and passed 6 of 6 after.

- **CI: the Locked Files Guard restores the Guardrail Drift job's Maven cache.** It read the shared
  entry, which holds no `maven-source-plugin`, so every run fetched that from Central, and on this
  release's pull request two 429s in an hour failed the guard before it had compared anything. From
  a repository filled only by the drift job's build, the guard's build passes offline.
  `WorkflowMavenCacheTest` fails when the two jobs' paths or keys differ.

- **CI: macOS is switched off** (owner's decision, 2026-12-15). The `OS-Sensitive Tests
  (macos-latest)` leg on PR #2196 waited 24 minutes for a runner, ran no step and was cancelled, a
  required check that could only be re-run, never fixed. Both `tests.yml` jobs that used macOS now
  run on Windows only, the manual dispatch included, and `OsSensitiveTestsBlockOnEveryOsTest` pins
  the Windows leg alone. The `OS-Sensitive Tests (macos-latest)` required check has to come off
  `main`'s branch protection with it, or every pull request waits for a check that never runs.

### Added

- **`CONCURRENT_CLOSE_RACE` follows a `Deflater` and an `Inflater` with the agent** (#2200). The #2180
  feed covered `ZipFile` and `JarFile` only, so an inflater one thread ended while another still
  called `inflate` (which then throws, a `NullPointerException` on JDK 21 and an
  `IllegalStateException` from JDK 25) reached the detector only through hand-written records. A
  woven call is substituted by one hook, and these types' calls already go to the `SHARED_DEFLATER`
  hooks, so those hooks now also bracket `setInput`, `deflate`, `inflate`, `finish` and `reset` as
  operations and `end()` as an idempotent close; JDK 25's `close()`, specified as `end()`, gets
  rows and hooks of its own. Only the two JDK classes are followed, never a subclass, whose `end()`
  may do anything. Findings on them are graded `OBSERVED`, as a zip's are. Since one woven call is
  now two records, a round that recorded a close keeps records past the 4,096 cap, up to 8,192, so
  a compress loop cannot drop the `end()` and the use after it. `InflaterEndRaceWeavingTest` fires
  on an `inflate` after another worker's `end()`; its twin, where both workers use the inflater and
  then both end it, stays silent; `AgentZlibCloseRaceHooksTest` runs every one of the 21 hooks.
  `Scanner` and most other closeables are still recording-only.

- **`CONCURRENT_CLOSE_RACE` hears a `RandomAccessFile` closed under its users** (#2206). With
  `collections=true` the agent brackets a `RandomAccessFile`'s reads, writes, `seek`,
  `getFilePointer`, `length` and `setLength`, and records `close()` as the idempotent close it is, so
  a file one thread closes while or before another uses it is reported; a subclass is not followed.
  Picked from the case the hunt met: QuickFIX/J's `FileStore.reset` closes its files while other
  threads send, and each write that meets one fails with an `IOException` the store logs, so the
  message is never stored (async-findings 90). `FileCloseRaceWeavingTest` was red first; its twin,
  where both workers store and then both close, stays silent; `AgentCloseHooksTest` runs all 19
  hooks. QuickFIX/J closes its files through a `close(Closeable)` helper, which no row for a JDK
  type matches, so the hook that already hears such a close for lock owners now records it for a
  `ZipFile`, `RandomAccessFile`, `Deflater` or `Inflater` too (`FileCloseThroughHelperWeavingTest`).
  Run against QuickFIX/J 3.0.2 with nothing recorded, the sends during a reset are reported and the
  same sends with no reset are not. Not woven, so never an operation: `readLine`, `skipBytes`, `writeBytes`, `writeChars`,
  the `boolean`, `byte`, `short`, `char`, `float` and `double` pairs, and anything through
  `getChannel()`. The 4,096-record cap could also invent a race: when it dropped the end of an
  operation whose start it had kept, that operation read as in flight for the rest of the round,
  and a later, correctly ordered close was reported against it. Such a thread now counts as inside
  no operation when the round's first close starts. The close of a `ZipFile` subclass that overrides
  `close()`, to count references for example, is no longer recorded.

- **A pooled object used through an ordinary method after its return is reported without
  `fields=true`** (#2207). Only getters, setters and, with `fields=true`, field accesses counted as
  uses, so `session.query(...)` on a session that had gone back to its pool was silent in the default
  mode and with `collections=true`. The agent now marks the entry of each non-private instance method
  in `includes=`. `toString`, `equals`, `hashCode`, `compareTo`, `finalize()` and `close()` are left out,
  since a caller may log, compare or close what it gave back, and a call the pool makes itself is
  still the pool's. A 1.3 ns method costs the same as before until a pool has lent an object in the
  JVM, and 2 to 4 ns more after that (5 forks each, Windows, 16 cores).
- **The agent's pool findings no longer depend on seeing every borrow and return** (#2207). A borrow
  through `pool::borrowObject`, in a class outside `includes=` or on a thread of no run was missed,
  and the next holder's use read as a use after return, or the next borrow as a dual lease. The
  library now asks the pool whether the object is back before it reports, and a commons-pool2 borrow
  of an object it thought lent starts a new lease. A use while another thread holds the next lease is
  not reported, by the previous returner either: that thread may have been handed the object. The
  pool's state is read without taking its locks, since 2.13 holds an object's lock for the whole of a
  return and waiting for it could deadlock. Checked by hand against commons-pool2 2.5.0 and 2.13.1;
  the tests use stand-ins with the same private tables. An object the pool destroyed on its return,
  past `maxIdle` for example, is not reported: no next borrower can get it.
- **`POOLED_OBJECT_USE_AFTER_RETURN` is proven in the agent's default mode** (#2201). The #2183 feed
  was tested only with `fields=true`, so the docs claimed that mode alone. The default mode weaves a
  commons-pool2 pool's `borrowObject` and `returnObject` (`PoolHandOffWeaver`) and every getter and
  setter, and both reach the same pool feed, so a connection read through its getter after it went
  back is reported there too, when the object's class is in `includes=`. `DefaultModeUseAfterReturnTest`
  pins the fire with no option set and, in the same JVM, the fix: a reader that reads before
  returning, while the pool resets the connection through its setter inside `returnObject`, stays
  silent. Another method call on the object is not a use in that mode, and a field read directly
  still needs `fields=true`. Catalog entry, attaching guide, weaving page and the detector's
  javadoc updated.

- **`VIRTUAL_THREAD_NATIVE_CARRIER_HOLD`: virtual threads holding their carrier in native calls** (#2168).
  A virtual thread blocked inside a JNI method or FFM downcall never parks, so it keeps its carrier
  for the whole call and no JFR pinning event is emitted. `VirtualThreadNativeCarrierHoldDetector`
  reports `longNativeHold` (MEDIUM) for calls on virtual threads of 10 ms or more, recurring in two
  rounds of a multi-round run, and `nativeCarrierExhaustion` (HIGH) when as many virtual threads had
  been held 10 ms or more at once as there are carriers. Platform threads are ignored, and fast calls
  never count toward exhaustion however many run at once. A third finding, `repeatedNativeHolds`
  (LOW), reports calls of 2 to 10 ms that recur ten times or more; the report grades each finding
  (`GradedFindings`, #2195): the exhaustion and the long holds are FACT, the repeated short holds
  ADVISORY, which is also the detector's tier as its weakest grade. Evidence `OBSERVED`: with the
  agent (`collections=true`, #2195) nothing needs recording. The new `NativeCallWeaver` turns
  every woven call to a method declared `native` (the class's own, or another's read from its class
  file; not the JDK's) into an `invokedynamic` whose bootstrap, `AgentNativeHooks.nativeCall`,
  links the same method wrapped in `MethodHandles.tryFinally`, and hands every `MethodHandle` a
  woven `Linker.downcallHandle` returns to `AgentNativeHooks.downcall`, which gives it back
  wrapped with the same type, so a call that throws ends its hold too. Not split by CPU time:
  `ThreadMXBean` answers -1 for a virtual thread's CPU time on JDK 21, 25 and 27, measured. Proven
  with the agent by `NativeCallWeavingTest` (the woven call site, read back), `NativeCallTimingTest`,
  `NativeDowncallWeavingTest` (kernel32 `Sleep` or libc `usleep` through FFM, JDK 22+) and the
  corpus agent pair `agent_jniCall_*` (a JNA direct-mapped sleep on the virtual worker fires, the
  same call on a platform pool is silent); JNA 5.19.1 is a new test-scope corpus dependency. Proven
  both ways in `DetectorAccuracyEvalTest` (a 15 ms call on a
  virtual thread fires, the same call offloaded to a platform thread is silent; two holders against
  two carriers fire, a Semaphore of one is silent on exhaustion), the corpus recording lane and the
  example 166. Catalog entry 163.

- **`KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY`: overlapping emit and stuck channel waiters** (#2172).
  Two coroutines emitting into one `FlowCollector` at once corrupt it and the operators after it,
  and a coroutine suspended in `send` or `receive` on a channel nobody closed hangs where no
  thread-based detector looks. `KotlinFlowAndChannelConcurrencyDetector` reports `concurrentEmit`
  (HIGH) when an emit starts while another emitter is inside one on the same collector
  (`MutableSharedFlow`/`MutableStateFlow` exempt by type name), and `stuckChannelWaiter` (HIGH)
  for open channels with senders or receivers still inside when the run ends, after a 200 ms grace.
  FACT on `OBSERVED`. With the agent (`fields=true`, #2194) nothing needs recording: the new
  `KotlinChannelWeaver` replaces each `FlowCollector.emit`, `send`, `receive`, `close` and
  `cancel` (and the `$default` bridges) with a hook that calls through a handle; a call that
  returns `COROUTINE_SUSPENDED` stays open until the woven coroutine step resumes its
  continuation, registered before the call so a resumption on another thread cannot overtake it.
  The Kotlin fixture `KotlinFlowAndChannelConcurrencyTest` fires on two launches sharing a
  collector and an abandoned sender, and stays silent on one emit at a time, `merge`, a
  `MutableSharedFlow`, a cancelled or closed channel and a consumed `produce`; it goes red
  both ways when suspensions are not followed, or not ended. Corpus agent pairs
  `agent_flowEmit_*` and `agent_channelSend_*`. Heard on the run's own threads only, as every
  agent feed. Proven both ways in `DetectorAccuracyEvalTest`
  (two producers emitting into one sink fire, funnelled through one collecting thread silent; a
  producer left in send fires, a consumer that closes silent), the corpus recording lane on real
  kotlinx collectors, `MutableSharedFlow` and channels, and the Kotlin example 165. Catalog entry 162.

- **`UNSTRUCTURED_COROUTINE_LEAK`: coroutines still running after the run ends** (#2171).
  A `GlobalScope.launch` or a fire-and-forget scope runs on kotlinx's shared dispatcher, so no
  thread or executor of the test's own leaks and nothing reported it. `UnstructuredCoroutineLeakDetector`
  reads each recorded `Job`'s public `isActive()` when the run ends and reports
  `coroutineOutlivedRun` (HIGH) per launch site for those still active after a 200 ms grace.
  Structured children and scopes cancelled before the run ends are silent; jobs are held weakly.
  FACT on `OBSERVED`. The verdict waits for the test's teardown (#2193), held by `ConcurrencyRunner`
  as the `THREAD_LEAKS` verdict is, so a scope cancelled in `@AfterEach` is silent and one
  cancelled in `@AfterAll` is a prompt until it has run (`CoroutineCancelledInTeardownTest`,
  whose three cases all fail with the hold removed). With the agent (`collections=true`, #2193)
  nothing needs recording: the new `CoroutineLaunchWeaver` hands every `launch` and `async`
  call's `Job` and call site to `AgentCoroutineHooks.coroutineLaunched` (corpus agent pair
  `agent_coroutineLaunch_*`: `GlobalScope.launch` fires, a `runBlocking` child stays silent).
  `Job()` and `SupervisorJob()` are deliberately not followed: they run nothing themselves.
  Proven both ways
  in `DetectorAccuracyEvalTest` (a fire-and-forget refresher left running fires; the same refresher
  stopped by its owner stays silent), the corpus recording lane on real `GlobalScope.launch`
  coroutines and the Kotlin example 164. Catalog entry 161.

- **`COROUTINE_CANCELLATION_SWALLOWING`: coroutines that catch their own cancellation and go on** (#2164).
  `catch (e: Exception)` and `runCatching` around a suspending call catch
  `CancellationException`, so a cancelled coroutine runs its next retry or write and a poll loop
  spins while `cancelAndJoin()` waits. `CoroutineCancellationSwallowingDetector` reports
  `swallowedCancellation` (HIGH) when a recorded catch of a `CancellationException`, made while
  the coroutine's own `Job` is cancelled, is followed by a recorded next step. The `Job` is read
  through its public `isCancelled()`, so there is no Kotlin dependency; a cancelled `Deferred`
  caught under an active `Job` is silent. FACT on `OBSERVED`. With the agent (`fields=true`,
  #2192) nothing needs recording: the new `CoroutineCatchWeaver` hands every suspend-function
  handler that can catch a `CancellationException`, `runCatching`'s inlined one included, to
  `AgentCoroutineHooks.coroutineCaught`, and the woven coroutine step settles the catch: a step
  that throws rethrew it, one that returns or catches again went on. kotlin's and kotlinx's own
  handlers are left unwoven. Proven by `KotlinCancellationSwallowingTest` on real kotlinc state
  machines (`catch (e: Exception)` and `runCatching` around `delay` fire; a rethrow and a
  cancelled child's `await` under an active parent stay silent) and the corpus agent pair
  `agent_coroutineCancel_*`.
  Proven both ways in `DetectorAccuracyEvalTest` (a poll loop catching `Exception` keeps turning
  after cancel and fires; the same loop rethrowing stays silent), the corpus recording lane on real
  kotlinx Jobs and the Kotlin example 163. Catalog entry 160.

- **`MAPPED_BYTE_BUFFER_LIFECYCLE_RACE`: mapped buffers used after unmap or past truncation** (#2174).
  A slice of a `MappedByteBuffer` used after `Unsafe.invokeCleaner` crashes the JVM or reads
  another mapping, and a truncate below a live mapping makes later accesses fault; neither is an
  exception a test can catch. `MappedByteBufferLifecycleRaceDetector` follows each mapping and its
  views (with their file regions) and judges each recorded call: `useAfterUnmap` and
  `accessPastTruncation` (CRITICAL), `truncatedUnderMapping` (HIGH). Concurrent reads of a live
  mapping and an unmap after the last use are silent. FACT on `ASSERTED` evidence. With the agent
  (`collections=true`) nothing needs recording (#2191): `FileChannel.map` and `truncate`, the
  `ByteBuffer` and `MappedByteBuffer` views, the `ByteBuffer` accessors and `force`, and
  `Unsafe.invokeCleaner` feed it; an accessor records only for a buffer it tracks and costs one
  volatile read before any mapping was woven. Woven unmaps are also judged for order:
  `unorderedUnmap` (CRITICAL) is an unmap with neither a happens-before edge nor a confirmed JVM
  lock in common with another thread's last use in the round, reported even when the use had
  finished in time. The evidence class moves from `ASSERTED` to `CONTEXTUAL` with it; the tier
  stays FACT. An unmap through a `MethodHandle` (netty, kafka) has no call site and still needs
  `recordUnmap`. Seen failing first: `MappedBufferUnmapWeavingTest` reported nothing without the
  `FileChannel.map` row. Proven both ways in `DetectorAccuracyEvalTest`
  on a real mapping (a reader passing a closed-flag check and reading after the unmap fires; the
  same pair under a read-write lock stays silent), the corpus recording lane and example 162.
  Catalog entry 159.

- **`NIO_ASYNC_CHANNEL_CONCURRENCY`: overlapping async socket operations and buffers in flight** (#2173).
  An `AsynchronousSocketChannel` allows one pending read and one pending write, and the proactor
  owns a buffer until its operation completes. `NioAsyncChannelConcurrencyDetector` tracks
  recorded submissions and completions: `pendingOverlap` (HIGH) for a second read or write while
  one is pending (not for `AsynchronousFileChannel`), `bufferInFlight` (CRITICAL) for a buffer used
  or resubmitted while leased, and `unshutdownGroup` (MEDIUM). Completion-chained writes and buffer
  reuse after completion are silent. FACT on `ASSERTED` evidence. With the agent
  (`collections=true`) nothing needs recording (#2190): the asynchronous channel reads and writes,
  the `AsynchronousChannelGroup` factories and the woven `ByteBuffer` calls feed it, a handler is
  wrapped inside the hook (the call site stays stack-neutral) to record its completion, and a
  returned `Future` is recorded as completed once it is done. Agent-fed submissions are also judged
  for order: `unorderedSubmission` (HIGH) is a second read or write on a channel from another
  thread with neither a happens-before edge nor a confirmed JVM lock in common, reported even when
  the two did not meet; a write chained from the handler is ordered because the handler's thread
  receives the submitter's clock. The evidence class moves from `ASSERTED` to `CONTEXTUAL` with it,
  since the detector now reads the lockset and the happens-before model; the tier stays FACT. Seen failing first: `NioAsyncChannelWeavingTest` reported nothing
  without the `AsynchronousByteChannel.write` row, and `NioAsyncChannelUnorderedWeavingTest`
  (staggered awaited writes that never meet) reported nothing with the order rule disabled. Proven both ways in `DetectorAccuracyEvalTest` on a
  real loopback socket (a writer clearing its buffer under a pending 4 MB write fires; the same
  writer waiting for the completion stays silent), the corpus recording lane and example 161.
  Catalog entry 158.

- **`NIO_SELECTOR_CONCURRENCY`: selector key sets used off the loop and registrations with no wakeup** (#2166).
  A `Selector`'s key sets are not thread-safe (off-loop iteration threw
  `ConcurrentModificationException` 795 times in 1.5 s on JDK 21), and a `register()` from
  another thread is not seen by a `select()` already in progress unless `wakeup()` follows (the
  loop slept 2.8 s of a 3 s timeout). `NioSelectorConcurrencyDetector` records selects, key-set
  uses, registrations, interest changes, wakeups and opens, and judges each round:
  `keySetRace` and `registerWithoutWakeup` (HIGH), `unclosedSelector` (MEDIUM). A selection counts
  as holding the selector and its selected-key set, so key-set use synchronized on that set is
  silent, as are single-threaded loops and the queue-plus-wakeup reactor. FACT on `CONTEXTUAL`
  evidence. With the agent (`collections=true`) nothing needs recording (#2189): `Selector.open`,
  `select`, `selectNow`, `selectedKeys`, `keys` and `wakeup`, `SelectableChannel.register` and the
  `SelectionKey.interestOps(int)`/`interestOpsOr`/`interestOpsAnd` calls are woven. Seen failing
  first: `NioSelectorWeavingTest` reported nothing with the `selectNow` and `selectedKeys` rows
  removed. Proven both ways in `DetectorAccuracyEvalTest`
  (a stats thread iterating the selected keys of a real selector fires; the same count run as a
  task on the loop stays silent), the corpus recording lane and example 160. Catalog entry 157.

- **`NIO_FILE_LOCK_CONCURRENCY`: FileLocks two threads of one JVM take on one file** (#2167).
  A `FileLock` belongs to the whole JVM, so two threads locking overlapping ranges of one file,
  even through two channels, throw `OverlappingFileLockException` whenever the holds meet.
  `NioFileLockConcurrencyDetector` records each attempt (`recordLockAttempt`,
  `recordLockAcquired`) with the JVM locks the thread holds, confirmed through `HeldLocks`, and
  judges each round: `unserializedFileLock` (HIGH) whether or not the holds met, and
  `leakedFileLock` (MEDIUM) for a lock still valid at round end. Disjoint ranges and spans
  serialized by a shared JVM lock are silent. FACT on `CONTEXTUAL` evidence. With the agent
  (`collections=true`) the attempts need no probe (#2188): the woven `FileChannel` and
  `AsynchronousFileChannel` `lock`/`tryLock` calls record the range and the returned lock, the file
  read from the channel's own `path` field (`sun.nio.ch` is opened to the library for it) or, for an
  asynchronous channel, remembered from the woven `open`. An asynchronous `lock` records only the
  attempt, since its lock arrives later. Seen failing first: `NioFileLockWeavingTest` reported
  nothing with the `FileChannel.lock` rows removed. Proven both ways in `DetectorAccuracyEvalTest` (two appenders locking one journal
  through their own channels fire; the same appenders under one `ReentrantLock` stay silent), the
  corpus recording lane and example 159. Catalog entry 156.

- **`ASYNC_CONTEXT_PROPAGATION_LOSS`: context a task finds missing or stale after an async
  hand-off** (#2175). A tenant in a `ThreadLocal` or `MDC` does not travel with
  `Executor.execute`, and an `InheritableThreadLocal` on a pre-started pool holds another
  request's value. `AsyncContextPropagationLossDetector` compares the submitter's value at
  `recordHandOff` with what the task sees at `recordRead` (`ThreadLocal` overloads read the
  real thread locals on each side): `contextLost` and `contextStale` (HIGH) per key, FACT on
  `OBSERVED`; a propagating wrapper stays silent, and no value is ever printed. With the agent the
  MDC, `InheritableThreadLocal` and `ScopedValue` shapes need no recording (#2187): a woven
  executor hand-off carries the submitter's MDC, the inheritable thread-locals it set and the
  scoped values it has bound through a woven `where`, and a woven `MDC.get`,
  `InheritableThreadLocal.get` or `ScopedValue` read inside the task is the read (`ScopedValue`
  from JDK 25, matched by name and read reflectively, since the library targets Java 21, where it is
  a preview API); a key the task writes itself first is
  no longer judged, and a plain `ThreadLocal` is left to the recording API, since a per-thread
  cache differs per thread by design. `AgentContextHooksTest`, `ContextPropagationLossWeavingTest`
  and `ScopedValueContextLossWeavingTest` prove it. Proven both ways in `DetectorAccuracyEvalTest` (two requests' audit tasks on a shared
  pool find no tenant; the propagating wrapper stays silent), the corpus recording lane and example
  158. Catalog entry 155.

- **`DEADLINE_OUTLIVED_MUTATION`: a timed-out attempt that still writes shared state**
  (#2169). `orTimeout` and a timed `get` bound only the caller's wait, so a retry and its zombie
  predecessor can both commit. `DeadlineOutlivedMutationDetector` watches an attempt's bounded
  future (`watch(future, attempt)`, or `recordDeadlineExpired(attempt)` after a timed `get`) and
  reports `recordMutation(attempt, target)` calls made after the deadline, read from the future
  at the write so the verdict does not depend on callback order: `mutationAfterDeadline` (HIGH)
  per target, FACT on `OBSERVED` (the bounded future is asked at each write). An attempt that checks its deadline and stops is silent. With
  the agent the common shape needs no recording (#2186): a woven `orTimeout`, `completeOnTimeout`
  or timed-out `get` puts the deadline on the task a woven `supplyAsync` or `runAsync` handed over,
  and its woven field writes and collection mutations afterwards are judged, but only on state it
  was handed (a static field, or an object its function captured or reaches within three
  references), so an object it allocates for itself is never judged. Seen failing first:
  `AgentDeadlineHooksTest` had three red cases before the write taps existed, and
  `DeadlineOutlivedMutationWeavingTest` reported nothing without the `orTimeout` row. Proven both ways in `DetectorAccuracyEvalTest` (a charge whose first
  attempt outlives `orTimeout` and writes beside its retry fires; the attempt that checks its
  bounded future stays silent), the corpus recording lane and example 157. Catalog entry 154.

- **`BLOCKING_IO_UNDER_LOCK`: blocking network, database, DNS or disk I/O made under a lock**
  (#2170). A cache that reads a file or calls a remote service inside its monitor makes every lookup
  wait for one caller's I/O; since JEP 491 the pinning detectors go quiet while the convoy stays.
  `BlockingIoUnderLockDetector.recordBlockingIo(target, operation)` walks the thread's
  `HeldLocks` set (declared locks, and with the agent every woven `synchronized` block and
  `Lock` call) and charges the call to the innermost lock it confirms against the lock itself, so
  the same probe outside the lock stays silent. `ioUnderSharedLock` (HIGH) needs two threads or a
  queued waiter, `ioUnderLock` (MEDIUM) one thread; in-memory streams and a stream's own lock are
  silent. FACT on `CONTEXTUAL` evidence. With the agent (`collections=true`) the I/O half needs no
  probe either (#2185): `AgentIoHooks` weaves `Files` reads and writes, `InetAddress` lookups of a
  host name, `HttpClient.send`, `Socket.connect`, `FileChannel` reads, writes and `force`,
  `DataSource.getConnection`, the `execute*` calls of `Statement` and `PreparedStatement`, and
  `InputStream`/`OutputStream` reads, writes and `flush` on a stream that is itself a file or socket
  stream. A call outside any lock costs one field read. Not woven: wrapped streams, `Reader` and
  `Writer`, and the caller-sensitive `DriverManager.getConnection`. Seen failing first: the agent
  test `BlockingIoUnderLockWeavingTest` reported nothing with the I/O table unwired; its silent twin
  and an agent-lane corpus pair stay as stated. The detector is agent-fed: 55 agent-fed, 103
  recording-only. Proven both ways in
  `DetectorAccuracyEvalTest` (two threads reading a real file inside a cache's monitor fire; the
  same reads outside it stay silent), the corpus recording lane and example 156. Catalog entry 153.

- **`ALIEN_CALL_UNDER_LOCK`: a callback run under its caller's lock that takes another lock,
  blocks or calls back in** (#2165). The open-call rule (JCiP 10.1.4, Effective Java Item 79): a
  listener that takes its own lock inside a notifier's monitor is a lock-order deadlock that
  `LOCK_ORDER` sees only when both orders run in one test. `AlienCallUnderLockDetector` brackets
  each callback (`enterCallback(lock, name)` / `exitCallback()`) and asks the lock itself whether
  it is held, so the open-call fix keeps the same probes and stays silent; `externalLock`,
  `blockingCall` and `reentry` are HIGH, FACT on `CONTEXTUAL` evidence. With the agent
  (`collections=true`) the common shape needs no recording (#2184): a `Runnable`, `Callable`,
  `Supplier`, `Consumer`, `Function` or `Predicate` (and their two-argument forms) called under a
  lock opens a frame when its target's class lies in another package than the dispatching class's
  (a nest was too narrow: Caffeine's maintenance tasks, other classes of its own package, re-take its
  eviction lock by design, and the corpus idiom lane flagged that; the dispatcher is the first frame
  outside the library's own `Agent*Hooks`, because Caffeine's `Runnable::run` executor runs the
  task from a hidden frame inside the woven `Executor.execute`), and the woven lock
  acquisitions and blocking waits inside it are charged to it; a callback through an interface of
  the code's own still needs the bracket. Seen failing first: `AlienCallWeavingTest` reported
  nothing without the `Consumer.accept` row, and `AlienCallWeavingSparesSamePackageTest` fired
  under the nest rule the package rule replaced. Proven both ways in `DetectorAccuracyEvalTest` (a listener taking the audit log's lock
  inside the notifier's monitor fires; the same listener called after a snapshot stays silent),
  the corpus recording lane and example 155. Catalog entry 152.

- **`POOLED_OBJECT_USE_AFTER_RETURN`: a pooled object used after return, returned twice, or lent
  twice** (#2163). A caller that releases a connection in both a `catch` and a `finally` leaves it
  in a queue-backed pool's idle queue twice, and the next two borrowers share it; a caller that
  reads a connection after releasing it interleaves with the next borrower.
  `PooledObjectUseAfterReturnDetector` keeps each object's lease (`recordBorrowed`,
  `recordReturned` once the pool accepted it, `recordUse`) and reports `dualActiveLease` and
  `doubleReturn` (CRITICAL) and `useAfterReturn` (HIGH), FACT on `ASSERTED`. A helper the holder
  hands the object to inside its lease, and a pool's own prefill, stay silent. With the agent and
  `fields=true`, commons-pool2 needs no recording (#2183): `AgentPoolHooks` turns the woven
  `borrowObject` into a borrow, the woven `returnObject` into a return while the object is lent
  (`recordPoolReturned`; the pool refuses a second one), and every woven field access into a use
  (`recordFieldUse`), except one made inside the pool's own call, such as a factory's
  `passivateObject` (#2141), which a stack check made only for a would-be finding excuses. Those
  uses are graded on `OBSERVED` evidence and recorded ones on `ASSERTED` (the report implements
  `GradedFindings`). Proven both ways in `DetectorAccuracyEvalTest` (a double release lends one
  connection to two borrowers; the pool that refuses an unlent release stays silent), the corpus
  recording lane, the agent lane (`agent_genericObjectPool_readAfterReturn` fires,
  `agent_genericObjectPool_readBeforeReturn`, whose factory resets the connection on return,
  stays silent; commons-pool2 2.13.1 joins the corpus as a test dependency),
  `PooledUseAfterReturnWeavingTest` and its twin, and example 154. Catalog entry 151.

- **`CONCURRENT_CLOSE_RACE`: a `close()` that races its own operations or a second `close()`**
  (#2162). A shared resource guarding its teardown with a plain `boolean closed` lets two
  closers both free what it owns (LmdbJava `Env.close()`, async-findings #1991), and lets a
  close land inside an operation another thread is running (Apache CXF, #1995) or before one it
  is about to start (Axon, #1893). `ConcurrentCloseRaceDetector` takes four records,
  `recordOperationStart/End` and `recordCloseStart/End`, numbers them from one sequence and
  replays each round in that order, so the verdict never reads a clock: `concurrentClose`,
  `doubleClose`, `useDuringClose` and `useAfterClose`, all HIGH, trust tier FACT. Records on
  one thread never pair, and neither do records from two rounds, so a close that flushes through
  its own operations, a thread closing twice and the loser of an `AtomicBoolean` gate stay
  silent. With the agent and `collections=true`, a `ZipFile` or `JarFile` needs no recording
  (#2180): `AgentCloseHooks` brackets every woven `getEntry`, `getInputStream`, `entries`,
  `stream`, `size`, `getComment`, `getJarEntry`, `getManifest` and `close()`, and records the
  close with the new `recordIdempotentCloseStart`, since a zip's close is idempotent by contract:
  its closes are judged against operations only. Those findings are graded on `OBSERVED`
  evidence and recorded ones on `ASSERTED` (the report implements `GradedFindings`). A resource
  of your own stays recording-only: a woven `close()` call site cannot tell a gated close from
  an unguarded one. Proven both ways: `DetectorAccuracyEvalTest` races a
  plain-flag handle against a compare-and-set twin and a read against a close with and without a
  read-write lock, the corpus recording lane pairs
  `recorded_closeRace_plainFlagLetsBothClosersTearDown` with
  `recorded_closeRace_compareAndSetGateLetsOneCloserThrough`, the agent lane pairs
  `agent_zipFile_readAfterAnotherWorkerClosedIt` with `agent_zipFile_everyReadEndsBeforeAnyClose`,
  `ZipCloseRaceWeavingTest` and its twin run the zip pair through the attached agent, and example 153 runs the guarded
  connection clean under `@AsyncTest`. Catalog entry 150, in the new
  `docs/detector-catalog/13-lifecycle-and-io.md`.

### Maintenance

- **`HeldAcks` also waits for the window's acknowledgements.** Holding a stalled publisher's
  acknowledgements until its first round was queued (1.15.3) was not enough: the abandoned-drain
  weaving tests reported 5 of 6 again on the 1.16.0 release PR's JDK 21 agent shard. The pass that
  fills the window can re-arm one more pass while the last publish returns, so the window's
  acknowledgements, which every publisher hands over after that re-arm, are now waited for too.

- **`ControlledScheduleEscapeTest` judges only rounds in which the turn never changed hands (#1860).**
  One worker interrupts another that waits for its turn. When the schedule took the turn from the
  first before its interrupt was out, seen blocked or past the 500 ms stall bound, the other ran
  under the schedule with no interrupt to see, and the test failed as if the schedule had lost it. A
  600 ms stall put there gives that failure, and so does blocking for 50 ms. The one CI failure took
  5.1 s, too short for the stall, so it was either the blocked case or a lost interrupt; its log does
  not say which. The test
  now interrupts only a worker it finds waiting, runs another round when the turn changed hands, and
  still fails when an interrupt sent to a waiting worker does not reach its body.

- **The SmallRye late-interrupt regression no longer waits for the race (#2075).**
  `TimeoutEdgeInterruptTest` spun each call to the timeout's median firing time and hoped the thread
  running the timeout stalled between winning its compare-and-set and interrupting the caller. Whole CI
  runs went by without it, one of 42,800 calls. Each call is now made by a thread whose `interrupt()`
  holds the timeout there until the action has returned and the caller has parked, and the defect shows
  in the first round. A new twin has the timeout win every call with its interrupt on time, so the two
  runs differ only in where the interrupt lands. Against the patched classes of report 143 the defect
  test fails with "nothing was thrown" and both twins pass.

- **Example 164 waits for its loop instead of 30 ms.** `PriceRefresherTest.ownScopeLoop_endsWithClose`
  slept 30 ms and expected the coroutine to have stored its first price by then. A busy CI runner had
  not started it yet (`expected: <42> but was: <0>`). The test now closes the refresher after the loop
  has loaded twice.

## [1.15.3] - 2026-12-14

### Upgrading

1.15.3 is a patch release carrying minor content: new public methods the agent and the runner call
(`AgentThreadHooks.interruptThroughAMethodReference`, `interruptThroughAnUnboundReference` and
`interruptCallProtected`; `TelemetryRegistry.ownershipOfferedToPool` and
`ownershipTakenFromPool`; round and emptiness hooks on `LockLeakDetector`,
`SemaphoreMisuseDetector`, `LockOrderValidator` and `NonAtomicConcurrentMapUpdateDetector`;
`AsyncTestContext.takeEndedSpawnedThreads`; none is test-author API) and new detections. These
can turn a green build red, on a real defect:

- With the agent, `MISSED_SIGNAL` follows more work-in-progress drains: a counter in a
  `volatile int` or `long` field moved by a field updater, an `AtomicLong`, a class extending
  `AtomicInteger`, a take through `compareAndSet`, `getAndSet`, an update form or a `set`, a
  drain scheduled with `submit` or an immediate `schedule`, and a fallback `execute` after a
  refused `*Async` stage (#2105, #2154).
- With the agent, the loop-stop rule follows a thread that sets its own flag through
  `self::interrupt`, an unbound `Thread::interrupt`, `super::interrupt`, `super.interrupt()`, a
  reference cast to a marker interface, or a `Thread` subclass's own `interrupt()` (#2118, #2146,
  #2150).
- With the agent and `collections=true`, an offer lost by `if (q.isEmpty()) map.remove(key, q)` is
  reported (#2115), and so is a member lost from a collection held in a `Hashtable` or a
  `synchronizedMap` (#2103).
- With `fields=true,collections=true`, a thread blocked entering a monitor a waiter holds through
  its wait is reported (#2099).
- A spinning worker on a loaded machine is a livelock candidate again (#2145).

These change a result or the shape of the output:

- `NonAtomicConcurrentMapUpdateDetector` grades a cache filled with new instances on a miss
  `PROMPT` instead of `VERDICT` when nothing changed the values after the put, and a multimap
  whose callers put equal empty lists and then add to them `VERDICT` instead of `PROMPT` (#1693).
- When a run times out, `LockLeakDetector` leaves out holds a still-alive worker opened in that
  round, and `SemaphoreMisuseDetector` now excuses only permits taken in that round, so a permit a
  pool worker leaked in an earlier round is reported again (#1849).
- A livelock report for a timed-out round arrives 200 ms later (#2145).
- On the console, near-identical lines that differ only in numbers, and numbered findings, are
  counted instead of repeated ("7 more"); listeners and report files still get every line (#1794).

Most Fixed entries below go the other way: pool hand-offs through the `ObjectPool` interface, keyed
and soft reference pools, pool subclasses and Tomcat's copy (#2121, #2140), a lock-free stack
(#2127, #1330), a drain backing off on a JDK executor (#2148), and an interrupt cleared in unwoven
code (#2117) no longer draw false positives.

### Fixed

- **CI: the pull-request Gradle examples shards restore main's examples cache** (#2159). setup-gradle
  keys the Gradle User Home by job id and main never runs `gradle-examples-pr`, so its restore fell
  through to the newest entry of any job, a 3 MB test-shard home without the Kotlin 2.5.0 plugin,
  and the shard fetched the plugin from Central, which answered 429. The job now keys its cache as
  `gradle-examples-full`; `WorkflowMavenCacheTest` fails for any pull-request-only Gradle job whose
  cache id no main-run job saves.

- **A `Thread::interrupt` reference cast to a marker interface is followed by the loop-stop rule**
  (#2146). javac links `(Runnable & Marker) self::interrupt` through
  `LambdaMetafactory.altMetafactory`, which the weaver left alone, so a dispatcher stopped by its
  own task through such a reference drew no finding. An `altMetafactory` link without
  `FLAG_SERIALIZABLE` is now retargeted like a `metafactory` one, bound or unbound. A
  serializable reference stays as javac linked it: retargeted, its class's `$deserializeLambda$`
  refuses it ("Invalid lambda deserialization", seen by breaking the check on purpose).
  `LoopStoppedByItsOwnInterruptTest` reports both marked dispatchers, stays silent on a marked
  reference used as an outside shutdown, and reads a serializable `Thread::interrupt` back and
  applies it.
- **A work-in-progress counter kept in a `volatile int` field and moved by an
  `AtomicIntegerFieldUpdater` gates its drain** (#2105). Hand-rolled drains keep their `WIP` this
  way, as Reactor's operators do (`WIP.getAndIncrement(this) == 0` schedules the drain,
  `WIP.addAndGet(this, -missed)` takes), and only an `AtomicInteger` was followed, so such a drain
  returning with work counted drew no finding. Reactor's own schedulers hand work over through
  `submit(Callable)` and `schedule(Callable)`, which open no gate, so its operators on them still
  draw none, and so does `Schedulers.fromExecutor` given an `ExecutorService`; given a plain
  `Executor`, an operator that completes while its counter is above 0 may be reported (#2157; read
  from bytecode, and a probe on Reactor 3.9.0 drew no finding). The object and the updater together are the counter,
  so two counter fields of one object stay two counters; the updater's add, swap and update forms
  count as an `AtomicInteger`'s do, also where the agent cannot read the updater's field.
  `AbandonedDrainSwapWeavingTest` reports each of two stalled field-counter publishers once (one
  taking through `addAndGet`, one through `updateAndGet`), and their twins, whose acknowledgement
  reschedules the drain, stay silent; `MissedSignalDrainTest` pins the take
  through `addAndGet`, a `compareAndSet` or `weakCompareAndSet` loop, `getAndSet` and
  `updateAndGet`, the swap that opens nothing, an add set aside for a schedule that threw coming
  back with its updater, and a take from another field that is no take. The library's own
  `agentTaskScheduled`, `agentWatch` and `agentScheduleRefused` keep their 1.15.2 signatures; the
  token forms sit beside them.
- **A work-in-progress counter kept in an `AtomicLong`, or in a `volatile long` field an
  `AtomicLongFieldUpdater` moves, gates its drain** (#2105). The drain gate followed only `int`
  counters, so a drain counting its work in a `long` returned with work counted and drew no
  finding. The same add, swap and update forms now reach the gate; it reads a `long` count clamped
  to the `int` range, which changes no verdict and caps only the count a finding prints.
  `AbandonedDrainSwapWeavingTest` reports a stalled `AtomicLong` publisher and a stalled
  `long`-field publisher once each, and their twins stay silent; `MissedSignalDrainTest` pins
  the take through `addAndGet`, a `compareAndSet` loop, `getAndSet` and `updateAndGet` on both,
  and a swap from 0 that opens no gate, and each of the 14 woven `AtomicLong` swap and update forms
  taking inside the drain. The plain `weakCompareAndSet` of `AtomicLong` (deprecated) and of
  `AtomicLongFieldUpdater` is woven for this, its hook releasing nothing, and a class that extends
  `AtomicLong` is followed through the `final` forms it inherits, as an `AtomicInteger` subclass is
  (`AbandonedDrainLongSubclassWeavingTest`; `SpinLockHookTableTest` pins that every form substituted
  through a subclass is `final`). A `long`
  demand counter (Reactive Streams `requested`) that schedules its emitter on the request that
  finds 0 may be reported when a source ends with demand left, as #2157 describes for a drain that
  terminates with its counter above 0.
- **A drain that takes its work off through `compareAndSet`, `getAndSet` or an update form is
  judged** (#2105). Only the add forms (`getAndIncrement`, `addAndGet` and the rest) reached the
  drain gate, so a drain opened by `getAndIncrement` that took through a `compareAndSet` loop or
  `updateAndGet` was never seen taking, stayed unjudged, and returned with work counted without a
  finding. On a counter an add form already gates, every `AtomicInteger` swap or update that
  lands now counts as the add it made: from `expected` to `update` for `compareAndSet`, its weak
  forms and `compareAndExchange`, from the replaced value for `getAndSet`, the update and the
  accumulate forms, with the difference taken in `long` so a swap to `Integer.MIN_VALUE` stays a
  take. A `set` and its ordered forms count from the value their hook reads just before the
  store, so a drain that takes with `wip.set(0)` alone is judged too: `set`, `lazySet`,
  `setPlain`, `setOpaque` and `setRelease` on `AtomicInteger` and `AtomicLong` (whose
  `setPlain` and `setOpaque` are woven for this, ordering nothing), and `set` and `lazySet` on
  both field updaters (`AbandonedDrainSwapWeavingTest`'s set-taking publisher). A direct write to
  the `volatile` field an updater moves (`this.wip = 0`) counts the same way once an add through
  that updater found the field at 0 (its direct-write publishers). A swap opens no gate and is not remembered for the schedule after it: a state machine
  moved by `compareAndSet` (NEW, SCHEDULED, RUNNING, DONE), a one-shot guard or a flag would
  otherwise have read as a drain and been reported, and a fresh guard per task would have evicted
  real drains from the 64 followed gates. `AbandonedDrainSwapWeavingTest` reports both stalled
  publishers once and finds nothing on twins whose acknowledgement reschedules the drain;
  `MissedSignalDrainTest` pins every form as a take on a gate, a swap from 0 opening nothing, the
  state machine and the guard staying silent, a failed swap moving nothing, and the sentinel.
  A counter only swaps move is still not followed.
- **On the JDK's own executors, a drain that backs off before taking anything is deferred up to
  2 s past the gate's last take or add from 0** (#2148; a back-off longer than that is still
  reported). A drain re-arming itself with a delay was deferred only when the
  delayed task was the gate's own object, or a task of its class scheduled right after the thread
  took from it. A pass that re-armed with a fresh lambda or `this::drain` before taking, or after
  handing its item to a gated downstream stage or scheduling a timeout of another class, matched
  neither, and after 2 s with work counted a correct drain was reported. Now the pass knows its
  gate: the task the woven `execute` or `submit(Runnable)` wraps on a JDK executor carries the
  gate's counter, and on the exact `ScheduledThreadPoolExecutor` (directly or behind `Executors`
  wrappers) so do an immediate `schedule` and every re-arm. A hand-off that opens no gate of its
  own,
  a timer handing the drain to a pool or a re-trigger while the counter is above 0, passes the
  running pass's gate on. A delayed schedule of a task of the drain's class made from inside that
  pass defers exactly that gate, taken or not; a sibling of the same class has a counter of its
  own, and a timeout of another class does not count. Limits: a timeout or heartbeat of the drain's
  own class cannot be told from a re-arm, so this deferral ends 2 s after the gate's last take or
  add from 0 (an abandoned drain beside a heartbeat is reported 4 s after its last take instead of
  2 s, and a correct drain backing off longer than that with nothing taken is reported as before,
  which #2148 keeps open); on those executors a pass's take window now also ends with the pass (a
  pass run inline inside another puts back the outer pass's window, or keeps its own take when both
  run for one gate), so a later task of the drain's class on the same pool thread is no re-arm;
  and on other executors, a Netty event loop for one, nothing changes (#2156). The scheduler queues
  its own futures, so the wrapper never shows in `getQueue()` or `shutdownNow()`, and the returned
  future prints the caller's task; a subclass (whose `decorateTask` would see the wrapper) and
  `ForkJoinPool` are not wrapped. `MissedSignalDrainTest` pins each shape: a new object each round,
  a gated hand-off or another class's timeout before the re-arm, a timeout alone (reported), a
  sibling (reported), the heartbeat bound, starts by execute, both submits and an immediate
  schedule, a timer handing the drain to a pool, nested `Executors` wrappers, a subclass's
  `decorateTask`, and a pass that ends with its task.
- **A refused `*Async` stage leaves the add for a fallback** (#2154). The JDK catches an executor's
  refusal in the `CompletableFuture` `*Async` stage forms and returns a stage already failed, so the
  hooks counted the call as answered and a fallback `execute` in the caller was not gated: a drain
  abandoned after the refusal went unreported. A stage that comes back failed by a
  `RejectedExecutionException` is now treated as a call that threw; the stage is probed only when an
  add was set aside, and never throws (a minimal stage from `completedStage` refuses the usual
  probe and is read through `toCompletableFuture`, which allocates a copy, and on a pending one
  also adds a relay to it). Two other calls read as refused and leave the add too: a stage task that
  itself failed with that exception before the call returned, and a stage whose upstream had already
  failed with it and that ends failed with it (`thenApply`, `thenAccept`, `thenRun`, `thenCompose`
  and the either-forms fail it without calling the executor; `whenComplete`, `handle`,
  `exceptionally`, `exceptionallyCompose` and the both-forms hand it to the executor first).
  `MissedSignalDrainTest` pins a refused `thenRunAsync`, a refused `runAsync` (which throws), an
  accepted stage, and the minimal
  stages.

- **A thread that sets its own flag through an unbound `Thread::interrupt` or `super::interrupt` is
  followed** (#2146). #2118 followed a bound `self::interrupt`; a dispatcher whose own task
  stopped it through `Consumer<Thread> stop = Thread::interrupt`, or a `Thread` subclass whose
  task was `super::interrupt` (or whose code called `super.interrupt()` on itself), still drew no
  loop-stop finding. An unbound reference now links to a hook that captures where it was made and
  takes the thread it is applied to; such a reference now captures a value, so each evaluation
  allocates one. `super.interrupt()`, and the `invokespecial` javac compiles `super::interrupt`
  to, take the receiver path a `self.interrupt()` takes, except inside an `interrupt()` override,
  whose caller is followed at its site when that site is woven: hooking it again took a restore
  that dispatched to an override ending in `super.interrupt()` for the thread's own set. An
  override reaching `super.interrupt()` through a helper or a lambda is told apart at run time
  (#2150): a thread interrupting itself records no own set while its own class's `interrupt()`
  override is on its stack. Another thread's override does not count, so a worker that
  interrupts itself inside its supervisor's `interrupt()` still made that set. Any override frame of a
  class the calling thread is an instance of still counts, so two threads of one overriding class,
  or of a class and its subclass, interrupting each other inside the override are taken for one. A thread whose
  class declares no override is answered without a walk. A reference to such an
  override, which javac names the subclass as the owner of, counts as `Thread::interrupt`.
  `LoopStoppedByItsOwnInterruptTest` reports an own set through an unbound reference,
  `super::interrupt`, a direct `super.interrupt()`, a reference to an override, an override with
  a helper or a lambda, and a worker, of a plain or an overriding class, whose task interrupts its
  supervisor's override, and stays silent for an unbound reference, `super.interrupt()` and an override, direct,
  through a helper, a lambda or `super::interrupt`, run from another thread.
  An `altMetafactory` link (a serializable or marker-interface reference) is still left alone.

- **A spinning worker on a loaded machine is a livelock candidate again** (#2145). A RUNNABLE
  worker whose CPU time grew by under 2 ms in the 50 ms sampling window was excused as a thread
  waiting in the kernel (#1960). A thread CPU clock that ticks coarsely, such as Windows' scheduler
  quantum, reads a spinner that got less than one tick as still, so a real livelock on a loaded
  machine could go unreported, and `LivelockDetectorTest.aSpinningWorkerIsStillALivelockCandidate`
  flaked. A still worker is now looked at again 200 ms later, which delays that timed-out round's
  report by 200 ms, and excused only if its CPU time is still unmoved then, under 2 ms (a `Selector.select()`, a wait for another thread's class initialisation: no
  progress); one whose time moved is a candidate, as is one whose second look an interrupt cut
  short. The spin test also waits until its worker runs. The coarse clock is pinned for a plain,
  a yielding and a native-polling spinner; `aSelectingWorkerIsExcusedUnderAStillClock` keeps the
  #1960 case silent and `aWorkerWaitingForAClassInitialisationMakesNoProgress` the class-initialisation wait.

- **A work-in-progress drain scheduled with `submit` or `schedule` is followed** (#2105). Only
  `Executor.execute` gated a drain, so the same stalled drain scheduled with
  `ExecutorService.submit(Runnable)` or `ScheduledExecutorService.schedule` drew no
  `MISSED_SIGNAL` finding. Both `submit(Runnable)` forms and a `schedule(Runnable, delay, unit)`
  with a delay of 0 or less now gate it ahead of the call and withdraw the gate when the call
  throws, as `execute` does. A positive delay gates nothing: a drain waiting out its delay is on
  no stack and would read as lost. It, a `Callable` submit or schedule, a periodic schedule,
  `runAsync`, `supplyAsync`, the `*Async` stage methods, `invokeAll` and `invokeAny` answer the
  add before them without opening, judging or withdrawing
  any gate once the call returned, so a later `execute` on the same thread is not taken as gated
  by that add (a call that throws answers nothing, for a fallback `execute`, except that an
  `invokeAll` or `invokeAny` throwing an `ExecutionException`, `TimeoutException` or
  `InterruptedException` had accepted its tasks and answers it; an `invokeAll` of no tasks, or a
  timed one whose timeout had already elapsed on `AbstractExecutorService`'s own `invokeAll`,
  accepted none and answers nothing; a stage method
  does not throw when its executor rejects the task), and a timeout
  scheduled after a publish neither evicts nor disqualifies the real drain's gate. A delayed
  `schedule` the scheduler accepted that re-arms a drain (its very task object, or a task declared
  in the drain's class after the scheduling thread took from that gate, with no add to a gated
  counter, gated schedule or other delayed schedule between) keeps that gate from being judged until the delay (at most 10 minutes) and the
  2 s stall have passed; sibling drains of the same class stay judged. A task an executor runs
  inline during any schedule that gates no drain cannot take the add before that schedule. `AbandonedDrainSubmitWeavingTest` runs the HiveMQ-shaped
  publisher through each call, red before the change, the fixed twins silent;
  `MissedSignalDrainTest` pins the delay rule.

- **A work-in-progress counter that extends `AtomicInteger` is followed** (#2105). A class
  that is its own counter (RxJava's `BasicIntQueueDisposable` and `BasicIntQueueSubscription` are)
  calls `getAndIncrement()` on itself, a call javac names by the subclass. The field weaver matched
  only the exact owner `AtomicInteger`, so such a drain's adds reached no hook and `MISSED_SIGNAL`
  stayed silent on a stalled drain. The weaver now resolves the owner through the type pool and
  substitutes the `final` forms the class inherits; `intValue` and `longValue`, which a subclass
  may override, stay unsubstituted. A store or update made this way takes the hook that makes no
  check-then-act claim, since the taint analysis has no verdict for it. RxJava's own operators
  schedule with `Worker.schedule`, which is still not followed. `AbandonedDrainSubclassWeavingTest`
  runs the HiveMQ-shaped publisher with the counter as the class itself: red before the change,
  the fixed twin silent, no other rule naming it, and an `intValue` override declared below the
  call's owner still runs.

- **A pooled object borrowed through the `ObjectPool` interface hands off as the pool does** (#2121).
  commons-dbcp2's `PoolingDataSource` borrows and its `PoolableConnection` returns a connection
  through commons-pool2's `ObjectPool` interface, and Tomcat's copy does the same, an
  `INVOKEINTERFACE` call the pool hand-off did not weave. Calls typed by `ObjectPool`,
  `KeyedObjectPool` or `BaseObjectPool` (or a subclass of it that declares neither method) are now
  woven in every mode, to two new hooks, `ownershipOfferedToPool` and `ownershipTakenFromPool`:
  such a call may reach any implementation, so they record the hand-off only when
  `HappensBefore.lendsAsAPool` finds that the pool's class is, or extends, one of the three pools
  and that no class on the way declares `borrowObject` or `returnObject`, an override that may
  lend without the pool's lock. A connection a plain pool lends through the interface is now quiet.
  A pool factory that writes the object in `activateObject` or `passivateObject`, as dbcp2's does,
  still reports those writes, through the interface as through the class: they fall outside the
  hand-off window (#2141). `DefaultModePoolHandOffTest` pins the quiet interface hand-off, red
  before the change, and a write after an interface return that still fires; `PoolHookChoiceTest`
  pins that both weavers pick the same hooks, which `FieldAccessWeaver` did not for a
  `BaseObjectPool` subclass until the review.

- **Retiring a round's threads no longer costs more the longer the run** (#2136). Since #1857 and
  #1861 the runner retires every ended virtual worker and every ended thread a body started, and
  each retirement copied and re-sorted every id the run had retired so far: 8 bytes per id per
  round, 16 when the new ids arrive out of order as the runner's do, so about 32 bytes per round
  per body execution with a helper per body, which passed
  invariant 15's 80,000-byte budget near round 2,500. The retired ids are now an insert-only
  open-addressing set that allocates only when it doubles, about 42 bytes per id over a run, and a
  lookup is a hash probe rather than a binary search. Measured in `HappensBeforeTest`: retiring 4 threads after 20,000 allocated
  176,032 bytes per round before, and under 512 now.

- **The interrupt probe's gate closes again** (#2139). The gate in front of the #2117 probe was a
  flag set by the first thread that set its own interrupt flag and never cleared, so from then on
  every probe of every polling loop in the build read a thread-local, and a virtual thread
  reaching one was given a thread-local map. It is now a count of the threads holding a record of
  a flag they set themselves, kept on every path that sets, takes or drops that record, and the end
  of each invocation drops the worker's record. The probe is back to one volatile read once every
  such record was taken by a woven catch or `Thread.interrupted()`, dropped by a probe on its own
  thread, or dropped when its invocation ended. Two records the count does not hear the end of keep
  it up for the rest of the JVM, which costs the thread-local read, never a wrong answer: one made
  outside a run on a thread that then ends, and one the JDK erases with a common-pool worker's
  thread-locals between tasks (JDK 25 and later). Measured by hand, not with JMH and not woven: on
  JDK 21 on one machine, a loop calling the probe through a `MethodHandle` beside a
  `ConcurrentLinkedQueue.poll()` of an empty queue (1.7 ns) took about 2 ns more per poll with the
  gate closed and 2.5 to 4 ns more with it open, an upper bound that includes the call overhead.
  `AgentInterruptHooksTest` pins that the gate closes after a take, a probe's drop and the end of
  a run, checks after every scenario that no record is still counted, and that 100,000 probes on a
  fresh thread with the gate closed allocate nothing; each went red when its part of the fix was
  broken (0 expected, 1 or 184 bytes found).
- **A pool class named as Tomcat's DBCP copy names it hands off as commons-pool2 does** (#2140).
  The pool hand-off (#1983, #2121) recognised a pool by the `commons/pool2/impl` tail of its class
  name, so Tomcat's repackaged copy, `org.apache.tomcat.dbcp.pool2.impl.GenericObjectPool`, had no
  match in the agent or the library. Both now match the `pool2/impl` tail, so a call site typed by
  that class or a subclass of it is woven. Tomcat's own `BasicDataSource` and commons-dbcp2 call
  the pool through the `ObjectPool` interface, which the entry for interface call sites above
  covers (#2121).
  `DefaultModePoolHandOffTest` pins the quiet hand-off and a write after the return that still fires.
- **A lock-free stack's correct pushes and pops could be reported as unordered** (#2127, #1331).
  A read of a swapped reference slot looks for the release that stored the object it returned,
  among the slot's last sixteen. A reader that lost its processor while more than sixteen other
  swaps completed found nothing and took nothing, so its use of a node another thread had
  initialised before publishing it was reported as a race. That is the likely cause of
  `AtomicityValidator` reporting a Treiber stack's `Node.next` once in the corpus idiom lane on a
  four-core runner (#2127); that run was not reproduced. A swapped slot now also keeps the last 32
  releases to leave its window, in a ring allocated once per slot, and the read finds its
  release there up to 48 completed swaps late.
- **A ninth thread swapping one reference slot at once went unannounced** (#1330). The table of
  threads in a swap held eight; a ninth swapped unlisted, so a read that returned its object
  before its release had nothing to wait for and took nothing. A full table now chains to
  another, made the first time more threads swap the slot at once than its tables hold and kept
  after, up to 32 tables (256 swappers).
- **A lock held by a stuck worker is no longer counted as a potential leak when a run times out**
  (#1849). `LockLeakDetector` reported `acquired 1 times but released only 0 times (1 potential
  leaks)` at FACT for a worker the runner stopped inside `lock(); try { ... } finally { unlock(); }`,
  as `SemaphoreMisuseDetector` did for permits before #1841. The runner now tells it the round
  timed out, and the holds that threads still alive opened in that round are left out of the
  count and named on a line of thread activity. The "currently held" line stays. A thread that
  ended holding a lock still leaked it, and so did a live one whose hold dates from an earlier,
  completed round; a re-entry keeps the round of the hold it re-enters. `SemaphoreMisuseDetector`
  had the same gap since #1841, excusing a pool worker's permit leaked in a completed round once
  the worker was stuck in a later one, and now excuses only permits taken in the round that
  timed out.
- **An offer lost by `if (q.isEmpty()) map.remove(key, q)` is reported** (#2115). The lost-member
  rule (#1955) excused every `remove(key, liveCollection)` as a discard on purpose, but a JDK
  queue other than `LinkedList` compares by identity, so that same-instance removal is the only
  way to drop an empty queue, and an offer landing between the check and the removal left the
  map with the queue. With the agent, a woven `isEmpty()` on `Queue`, `Deque` or a queue class
  that answered true, made by the removing thread after its last read of the entry, in the same
  round and with no `poll` or `peek` that returned an element and no add of its own since, now
  marks the removal as one that meant to drop an empty queue. A member added after the check is
  counted when it is still in the queue at analysis: at `HIGH` when its adder read the queue back,
  at `MEDIUM` ("lost unless rechecked", #2101) when it never did and never added under the key
  again. A drainer that runs what is left in the queue it dropped, a queue dropped without the
  check, and queues kept with `compute` and `computeIfPresent` stay silent
  (`LostQueuedJobWeavingTest`, `AgentMapCheckThenActHooksTest`). A `size() == 0`,
  `poll() == null` or `peek() == null` check, or an `isEmpty()` called on `Collection`, a set
  or a list, is still not seen.
- **A `Thread` subclass's own `interrupt()` and `interrupted()` are followed** (#2118). javac
  compiles `interrupt()` written inside `class W extends Thread`, or `w.interrupt()` on one, as
  a call owned by `W`, and the interrupt weaver matched only calls owned by `Thread`, so such a
  dispatcher set its own flag unseen. An `interrupt()`, `interrupted()` or `currentThread()`
  call with `Thread`'s own descriptor whose owner resolves, through the type pool and once per
  class, to a subclass of `Thread` now takes the same hooks; a static the subclass declares to hide
  `Thread`'s is left alone, and of the JDK's subclasses only `ForkJoinWorkerThread` is matched.
- **A thread that sets its own flag through `self::interrupt` is followed** (#2118). A method
  reference compiles to an `invokedynamic`, not a call, so the interrupt weaver never saw it, and a
  dispatcher that queued `self::interrupt` as a task and then stopped on its own flag drew no
  finding. A `LambdaMetafactory.metafactory` link whose target is `Thread.interrupt()`, with the
  thread (of any subclass) as its one captured value, now targets
  `AgentThreadHooks.interruptThroughAMethodReference` with the location captured beside it; the
  hook does the bookkeeping of a `self.interrupt()` and then interrupts the thread. A reference run
  on another thread, `dispatcher::interrupt` as a shutdown, stays the stop signal
  (`LoopStoppedByItsOwnInterruptTest`, `InterruptHandlerWeaverTest`, `AgentInterruptHooksTest`).
  An unbound `Thread::interrupt`, any `altMetafactory` link (a serializable reference or one with a
  marker interface) and `super::interrupt` are left alone.
- **A keyed pool, a soft reference pool and a call typed by a pool subclass hand an object off**
  (#2121). The commons-pool2 hand-off (#1983, #2057, #2058) recognised only calls whose owner was
  named `GenericObjectPool`, so a `GenericKeyedObjectPool` borrow or return, a
  `SoftReferenceObjectPool`, and a call typed by a subclass such as `class MyPool extends
  GenericObjectPool` (javac names the subclass as the owner) still reported a pooled object as
  raced. All three are now woven in every mode: the keyed forms `borrowObject(K)`,
  `(K, Duration)`, `(K, long)` and `returnObject(K, V)` with their own stack copies, a subclass
  owner resolved through the type pool unless the subclass declares the called method itself (an
  override may lend without the pool's lock), and `HappensBefore.publishesElements` accepting the
  keyed and soft reference pools. Tomcat's repackaged `org.apache.tomcat.dbcp.pool2` is matched
  too (#2140), and so is a call typed by the `ObjectPool` or `KeyedObjectPool` interface (above).
- **A class JaCoCo already rewrote with a wrapped type annotation range is woven** (#2120). #2024
  dropped a local variable type annotation whose range ends inside an instruction as the agent
  reads a class, but a class another ASM-based agent had already written that way (JaCoCo
  0.8.16's `-javaagent` ahead of this one, on Calcite 1.42.0's `SqlFunctions`) carries the range
  wrapped to end at 65536, and Byte Buddy's own first read failed with "Index 65536 out of bounds"
  before any visitor ran, leaving the class unwoven. The agent's class readers now cut such a
  local or resource variable annotation out of the bytes first, and so does the read of a
  supertype's class file for its waiting methods (#1607). A class whose constant pool names no type
  annotation attribute is handed on as it is after one constant pool walk; one that names one is
  walked once more without copying, and copied only when a range has to go. The cost of those walks
  on a large build was not measured.
- **A task's interrupt cleared in unwoven code no longer makes a later stop look like the loop's own**
  (#2117). `INTERRUPT_MISHANDLING` follows where a thread's interrupt flag came from only through
  woven code, so when a task set the flag and a library outside `includes=` cleared it, the
  record still said the flag was the thread's own, and a later stop from outside was reported as
  the loop stopping itself. The agent now inserts a probe before each call inside a range that a
  loop-leaving catch of `InterruptedException` protects. When the thread's own flag is no longer
  set there, the probe drops the stale record. A `finally` now takes an interrupt passing through it
  as a catch does, so a probe before the `unlock()` in `lock(); try { take(); } finally {
  unlock(); }` no longer drops the record the throw left; and the field and collection weavers step
  over the probe, so a predicate read through a call such as `isDone()` keeps its loop mark. While
  no thread holds a record of a flag it set itself the probe costs one volatile read per protected
  call (#2139).
- **Threads a test body starts are retired from the happens-before clocks once they end**
  (#1861). Since #1857 the runner retires its own workers at the next round's start. A body that
  started a new thread each time and passed a shared field or lock through it still made every
  clock gain an entry per body ever run, up to the 4,096 cap, which costs memory and time on each
  merge. With the agent, a thread a body started through `Thread.start` that had ended before a
  round opened is retired at that round's start, with the workers; one still running keeps its
  entry. On 60 rounds of 4 platform workers, each body starting one helper that passes a shared
  field along, the field's clock stays within the test's bound of 16 threads; with the retirement
  switched off it knew 245 (BodyStartedThreadRetirementTest).

### Changed

- **The usefulness page measures rdf4j's Windows-only finding #1922** (#2119). Its test is
  `@EnabledOnOs(WINDOWS)`, so every Linux leg of `findings-regressions.yml` skipped it and the page
  listed it as not measured, 66 of 67 findings. It ran three times per runner on Windows 11 (JDK
  25.0.5.1, against the 1.15.2 release): one thread 0/3, plain threads 3/3, `@AsyncTest` defaults
  0/3, as pinned 3/3. Defaults reads 0 because with virtual workers step 1 never committed: a
  thread dump shows the removal after the load waiting in `TripleStore.startTransaction`, report
  84's finding 3 in its never-returns form (also #1922), so the run stops there before step 2 can
  reach finding 2, which the test asserts (#2158). The twin stops on finding 3 there too, and its
  shutdown is now bounded so a whole-class run of that mode ends. `RegressionUsefulness` now reads a `<build>@<label>` row directory as
  the build measured on another host: it counts only for a finding or twin the build's own
  directory skipped or wrote no row for (rdf4j's leg wrote none for #1922), never one the leg ran or
  could not start, and the first such directory in name order wins, so no two hosts' runs are ever
  summed; the page names each host and lists the rows it did not count. Re-rendered from the CI
  artifacts plus these rows, the page changes only in #1922's rows, its bodies row, the summary and
  the host sentence, and loses its "Not measured" line; without them it re-renders byte-identical.

- **The precision table's four `@AfterAll`-thread rows are measured on the 1.15.2 release** (#2085).
  The jeromq, UnboundID, Ratis and Zipkin Reporter controls report `ThreadLeakDetector` as a
  `PROMPT` on 1.15.2, which carries #2084, so their wrong `VERDICT` rows drop out and the
  `VERDICT` "after" row is 16 of 30 right (53%) instead of 16 of 34 (47%). They ran against the
  release resolved from Maven Central into an empty local repository, since a repository holding a
  local install of this build serves that build under the same version. The Kafka Streams control
  gave no valid run with fields mode or the agent off (measured on Windows only), so its row keeps
  the earlier measurement.

- **A restore through a stored reference to the current thread counts on a retry path** (#2118).
  The #2009 retry walk took only `Thread.currentThread().interrupt()` as restoring the flag before a
  catch goes round its loop into the call again, so `Thread self = Thread.currentThread(); ...
  catch (InterruptedException e) { self.interrupt(); }` in a retry loop was not named. An
  `interrupt()` on a local counts now when its slot is not a parameter's and every store to that
  slot in the method is `Thread.currentThread()`, none of them reached from two places. The rule
  is per slot, so a slot javac reused for another variable, a cast or a chained assignment is not
  counted, which errs toward silence.
  `InterruptHandlerWeaverTest` pins the stored self, red before the change, and two twins: a local
  holding a peer, and one moved to a peer on a branch. A `self::interrupt` method reference is
  still not seen.

- **A member lost from a collection held in a `Hashtable` or a `synchronizedMap` is reported**
  (#2103). The lost-member rule of `CONCURRENT_MAP_CHECK_THEN_ACT` (#1955) followed collection
  values only on a JDK `ConcurrentMap`, because it reads the entry once before a conditional
  `remove(key, value)`, and a `get` on other maps can reorder or refresh. It now also follows the
  JDK's own `Hashtable` and a `Collections.synchronizedMap` wrapper over a `HashMap`, a `TreeMap`
  in natural order, an `EnumMap`, a `Hashtable` or a `LinkedHashMap` read to be in insertion order
  (an access-ordered one reorders on `get` and stays unfollowed; the order is read even when the
  library first asked for it before the agent attached) of the exact class, whose `get` only reads and
  whose keys `equals` tells apart, and takes that read under the map's monitor together with the
  removal. Against a removal that compares with an empty collection, a joiner's read-back there
  waits for the removal, so only a join that never rechecks loses its member (#2101); a removal
  after the remover's own emptiness check (#2115) loses a confirmed member as on a `ConcurrentMap`.
  `SynchronizedRoomMapHooksTest` (agent-attached, since the wrapper's backing map is a private
  field) and `AgentMapCheckThenActHooksTest` pin both maps, red before the change, that the read
  is made under the map's monitor, and that an access-ordered `LinkedHashMap` under a wrapper keeps
  its order and a `Hashtable` subclass gets no extra `get`.
  User `ConcurrentMap` classes and caches stay unfollowed.

- **A thread blocked entering a monitor a waiter holds through its wait is reported** (#2099).
  `LOCK_ORDER`'s lock-held-through-a-wait finding (#1972) kept only `ReentrantLock` and
  `ReentrantReadWriteLock` holds, so a waiter inside `synchronized (outer)` whose signaller blocks
  entering `outer` was silent. With `fields=true,collections=true` the waiter's monitors are kept
  (other than the one its `Object.wait` lets go), the hook the agent weaves before every
  `MONITORENTER` registers a thread about to enter one, and at the end of the wait the finding
  stands only when that thread is `BLOCKED` and its `ThreadInfo` names the monitor, by class and
  identity hash. A virtual thread, the runner's default worker, has no `ThreadInfo`; its `BLOCKED`
  state confirms it, since it registered right before entering the monitor the waiter still holds.
  Entering a `synchronized` method is still not seen. `WaitHoldingMonitorTest` pins the report,
  red before the change, and a twin that leaves the monitor before waiting; `LockOrderValidatorTest`
  pins a virtual blocked thread (red before the review fix), and that a thread blocked on another
  monitor or parked after registering is silent.

- **A cache filled with new instances on a miss is a prompt, not a verdict** (#1693).
  `NonAtomicConcurrentMapUpdateDetector` graded a round of fills after a miss `VERDICT` whenever
  the values were unequal, and a class with no `equals` of its own is always unequal: Avro's
  `RecordReader`, Ebean's `CQueryPlan`, CXF's `URITemplate`, MyBatis's OGNL parse and
  EclipseLink's cached update calls drew `VERDICT, HIGH` for building a cached object twice, 13 of
  the 54 determined `VERDICT` reports in the async-findings precision table (counted before the
  change, not rerun after it). Such a round is now `PROMPT` when the detector saw no change to the
  values after the put; it reads a JDK collection's or map's size, never an object's fields. It
  stays `VERDICT` when the values differ by their own `equals` or an array's content, when one is
  used after the put (a bare `Object` or a lock, an atomic, a future, a synchronizer, an
  `Appendable`), and when a JDK collection or map changed size after its put; the last is new, so
  the multimap whose callers put equal empty lists and then add to them is now a `VERDICT` rather
  than a `PROMPT`. The price: a user class such as `Counter { int n; }` whose loser goes on
  counting is graded `PROMPT`. A value class whose public signatures name a missing optional
  dependency keeps the `VERDICT` instead of failing the woven put. `NonAtomicConcurrentMapUpdateDetectorTest`
  pins each shape; the fresh-instance, unchanged-list and changed-list tests were red before the
  change.

- **Twenty more Error Prone checks fail the build, and main code compiles with no warning** (#2142).
  Error Prone printed 98 warnings over 20 checks on main code that no gate failed on, so the next
  one of each kind would have arrived unnoticed. Four javadoc links pointed at nothing (three at a
  renamed or moved member), five package-private overloads were dead, `JfrPinningStream` compared
  code-source URLs with `URL.equals`, which can resolve a host name, and 38 expressions mixing
  `&&` with `||`, a ternary, or shifts with bitwise operators now carry the parentheses that say
  how they group. Every site was fixed, or
  suppressed with its reason, and all twenty checks were promoted to `ERROR`. With the promotions
  and the source fixes stashed, the library failed to compile on each of the twenty checks.

- **Hook javadocs carry real `@param` and `@return` tags** (#2131). 121 javadocs in
  `AgentCollectionHooks`, `AgentLockHooks`, `AgentMonitorHooks` and `TelemetryRegistry`, 115 of
  them one-line, put the tags mid-line, where javadoc renders them as text. They are multi-line
  comments now, and the 53 `@param` descriptions that only restated the parameter's name, which the
  one-line form had hidden from `JavadocDescribesRatherThanRestatesTest`, say what the value is for.
  Error Prone's `InvalidInlineTag` now fails the build on a mid-line `@param`; it does not see a
  mid-line `@return`, `@throws` or `@since`, so `JavadocDescribesRatherThanRestatesTest` also
  refuses any block tag that is not at the start of its javadoc line in main sources (it found 21 in
  the old `AgentLockHooks`). Comments only; no hook signature changed. The other Error Prone
  warnings that still only print are #2142.
- **More near-identical console lines are counted instead of repeated** (#1794). A list of two or
  more names that differ only in numbers is one part when two lines are compared, so a race
  reported once with two threads and once with three is one line with a count. Findings numbered
  `[1]`, `[2]` (`UnboundedQueueDetector`, `SleepInLockDetector`, `ThreadLeakDetector`,
  `ThreadStarvationDetector`) are counted like the ones that start with a dash, so eight leaked
  pool threads print as one with "7 more". Listeners and report files still get every line. How
  often either shape appears in the corpus log was not counted.
- **CI runs the test suites side by side.** On PR #2122 the longest path through the checks was
  about 40 minutes: `Gradle Test Suite (21)` ran the whole suite in one 26-minute step, each
  `Test Suite` leg ran it in 15 to 22 minutes, and `Build Maven Project` waited for all four legs
  before starting. `tests.yml` now runs one `Test Shard (JDK, suite)` job per JDK and suite,
  `governance` on JDK 21 only, and the required `Test Suite (JDK, ubuntu-latest)` checks gather
  them: every shard must report success, the skipped-tests gate reads all of their reports, and on
  JDK 21 the shards' JaCoCo data is merged (`-P coverage-merge`) so the 70%/65% check still judges
  the whole suite. `Build Maven Project` runs the static gate chain and no longer waits.
  `gradle-tests.yml` splits the same way into four `Gradle Test Shard` jobs and `Gradle Build
  Checks (21)`, gathered by `Gradle Test Suite (21)`. Every required check keeps its name. A
  two-shard merge was run locally: each shard alone covered 5,342 and 2,374 lines, merged 5,824,
  and the check failed on the merged ratio. `CiRunsEverySuiteTest` fails if a suite drops out of
  a shard matrix or an aggregator stops waiting for one.

### Added

- **Test suites: `-Dsuite=core|detectors|agent|governance` in Maven, `-Psuite=` in Gradle.** The
  full suite is 744 classes and 1,057 s on a 16-core box under `-P fast,e2e`. A detector change
  needed all of it to get any answer, and CI could only run it as one job per JDK. The suites are
  `core` (241 classes, 390 s), `detectors` (238, 260 s), `agent` (201, 349 s) and `governance`
  (64, 251 s, the tests that read the repository rather than run the library). Every class is in
  exactly one: the four runs' class names equal the full run's with none repeated, and
  `TestSuitePartitionTest` fails if `core` stops being the complement of the others, if the
  Gradle twin drifts, or if a misspelt `-Dsuite` stops failing the build. Each suite skips the
  JaCoCo check, which a partial run cannot meet. Failsafe's `AgentJarPremainIT` runs in `agent`
  alone (`skipITs` in the others); before that it ran in every suite that builds the agent, and
  two CI shards uploading the same report path left a corrupt XML for the skipped-tests gate.
  See docs/BUILDING.md#test-suites.

### Maintenance

- **No workflow saves a Maven cache from a pull request** (#2128). Nine jobs (demo, guardrails,
  javadoc, license-e2e, mutation, publish, sbom, and tests.yml's OS-Sensitive and publish-docs) used
  setup-java's `cache: maven`, which saves in a post step on any branch whose pom hash has no
  entry, so every pom-changing pull request saved PR-scoped entries into the 10 GB quota that #2124
  reclaimed. They now restore one `maven-<os>-shared-` entry with `actions/cache/restore`; seven
  save it from main only, and publish (tags only) and the locked-files guard (pull requests only)
  restore without saving. `WorkflowMavenCacheTest.onlyMainSavesACache` fails on any `cache:` input
  of setup-java, however spelled, and was red on the workflows before the change; the #890 check
  also fails a job with a dependency set of its own that restores the shared entry.

- **A thread interrupting itself through a reference allocates nothing when the interrupt is
  ignored** (#2152). `interruptSetOnThread`, which runs before every woven `self.interrupt()`,
  `self::interrupt`, unbound `Thread::interrupt` and `super.interrupt()`, built its marked location
  before `interruptSetOnThisThread` returned early outside a run with nothing owed, or with the flag
  already set, and #2150's stack walk would have run there too. Those checks now come first, so
  after a thread's first call such a self-interrupt allocates nothing; one that pays back an
  interrupt a catch outside the run took still records, and still pays for the walk.
  `AgentInterruptHooksTest.anIgnoredSelfInterruptThroughAReferenceAllocatesNothing` measures
  100,000 such calls on a warmed thread: 93 MB before, 7.6 MB with only the concatenation moved back
  ahead of the checks, and under one byte a call after. `aClosedGateProbeAllocatesNothing` now
  asserts under 136 bytes instead of zero: the thread that first asks for a method to be compiled
  has the JIT resolve constants on it, once, a few dozen bytes that move with whatever
  `AgentThreadHooks` holds (48 here, 80 in the first attempt at this change, which is what stopped
  it), while the thread-local map a probe past the gate makes is 136 bytes (184 measured with the
  gate removed).

- **A restored Maven cache no longer carries a locally built copy of this library** (#2151). Every
  cache path listed `!~/.m2/repository/se/deversity` to keep a cached build of the library from
  standing in for the one built from the commit (#890), and the test pinned that line, but it
  excluded nothing: actions/cache globs with `implicitDescendants: false`, so `~/.m2/repository` is
  one match archived whole, and a negation removes only matches the glob itself yielded (reproduced
  with `@actions/cache`'s own `resolvePaths`; the 6.1.0 the workflows pin carries the same code as
  the 6.3.0 probed). Main's saved entries therefore held main's own build of the released version
  number, which after the next bump would have been japicmp's baseline. The step after each of the
  25 restores now runs `.github/scripts/drop-restored-library.sh` in bash, which deletes every
  version directory of the group whose `_remote.repositories` records a local install (`>=`), or
  that has no record; versions Maven downloaded stay cached. The paths stay as they are, since they
  are part of every entry's cache version and a change would make every job miss at once.
  `WorkflowMavenCacheTest` replaces the check on the inert line: `aRestoredCacheLosesTheLibrary`
  (red on the workflows before the change, and red on a step with an `if:` or without
  `shell: bash`), `theDropScriptDeletesWhatABuildInstalled`, which runs the script in bash on a
  temporary repository (red with its condition inverted), and
  `noCachedJobPublishesToMavenLocalWithGradle`, since Gradle's `publishToMavenLocal` writes no
  install record. `docs/DISTRIBUTION.md`'s
  cache-clearing command named a directory that does not exist (`se/deversity/asynctest`); it now
  names the group's.

- **InterruptInjectionTest no longer expects an interrupt in every round** (#2149): a round whose
  drawn delay lands in the body's last moments can end before the injector finds the worker
  waiting, as designed (1 run of 25 under CPU load). It asserts one per round at most, and at most
  one round missing. Its "no leak into the next round" check could not fail, since the pool clears
  a worker's flag between tasks; `InterruptInjectionFlagTest` now checks on the worker's own thread
  that the round's end clears a restored flag.

- **`MissedSignalDrainTest`'s heartbeat-limit test looks again when its first look lands on a beat.**
  On Windows its `Thread.sleep(300)` and the 25 ms heartbeat woke on the same timer tick, so the one
  `analyze()` caught the scheduler running a task of the drain's class, which excuses the drain as
  running, and the test failed in 3 of 4 runs of the class on JDK 21 (the 1.15.3 release verify
  among them). It now analyses again every few milliseconds for up to 2 s until a look falls
  between beats: 8 of 8 runs passed, and with the 200 ms limit raised 1,000-fold it still fails.

- **The abandoned-drain weaving tests hold a stalled publisher's acknowledgements until its first
  round is queued.** `AbandonedDrainLongSubclassWeavingTest` failed on the 1.15.3 release PR's
  `Gradle Test Shard (21, agent)` with 5 publishes timed out instead of 6: a first drain pass that
  ran before the round's later publishes were queued sent one, its acknowledgement reached the loop
  ahead of the re-armed pass and freed a slot, and a third publish went through. Forced in that
  order with a plain acknowledgement executor, 3 of 4 publishes completed; with `HeldAcks`, 2. The
  five tests built on the windowed publishers (`AbandonedDrainWeavingTest`, its subclass, long
  subclass, submit and swap variants) now give each stalled publisher a `HeldAcks`, so the window
  is full whenever a pass looks; the fixed twins keep plain executors.

- **Only main saves a CI cache; pull requests restore what main saved.** On 2026-12-12 the
  repository's Actions cache held 10.9 GB against GitHub's 10 GB quota. A cache saved by a pull
  request is readable by that pull request alone, and PR #2123 had saved 21 of them (6.5 GB); the
  findings regression matrix saved one entry per leg, 200 to 590 MB each, about 50 legs. GitHub
  evicts the least recently used entries past the quota, so main's entries went, the next pull
  request restored nothing, and every job fetched its whole dependency set from Central at once:
  the 429s that #1548's retries and #1570's per-job keys only softened. Every `actions/cache` step
  is now an `actions/cache/restore` step plus an `actions/cache/save` step that runs on main
  alone; Build Maven Project and the Dependabot regeneration restore only, and the findings
  regression legs restore the Test Suite's entry instead of saving their own. Without their own
  entries, eight legs at once drew 429s on three legs, so they run four at a time and resolve in a
  step of its own that retries twice with `-U`, so a red regression test is always a test.
  `WorkflowMavenCacheTest.onlyMainSavesACache` fails on an `actions/cache` step, on a save without
  the main-only condition, and on a save keyed per matrix leg.

## [1.15.2] - 2026-12-12

### Upgrading

1.15.2 is a patch release carrying minor content: new public API (`@AsyncTest(perturb)` and
`@AsyncTest(injectInterrupts)`, #2042, #2041; `RunOutcomes.recordAck`, `recordSubmission` and
`expectCallback`, #1938, #1939, #1970; `SequentialSpec.winners` and `cleanLoans`, #1940, #1941;
`OperationHistory.sequentialRuns()`, #2043) and new detections. These can turn a green build red,
on a real defect:

- With the agent and `collections=true`, a `get` then `Map.replace(k, v)` and a `getProperty`
  then `setProperty` are reported as a check-then-act (#2095); members added by `addAll`,
  `List.add(int, E)` or into a queue or deque held as a map's value count toward the lost-member
  rule (#2102); a value built on a miss that lost its `putIfAbsent` is a `MEDIUM` prompt (#2008);
  and a loop that stops on an interrupt its own thread set is reported, also when the thread set
  it through a stored `Thread` (#1964, #2098).
- With the agent, a handler that restores the interrupt flag and retries the call it caught from
  is reported (#2009), and the default mode reports a `synchronized (owner.field)` on a field
  reassigned under its users (#1976).
- Under `@Timeout(threadMode = SEPARATE_THREAD)`, a pool or thread left running past `@AfterEach`
  is now judged and can fail `failOn`, also when the timeout fires (#2087, #2089).

These change a result or the shape of the output:

- In a class that declares `@AfterAll`, itself or on an enclosing class of a `@Nested` test, a
  thread or pool still alive after `@AfterEach` is a `PROMPT` then and is judged again after
  `@AfterAll` (#2080, #2086).
- `runner.config` gains `interrupts=injected` or `interrupts=off` (#2079). A run whose lockset
  overflowed logs `runner.telemetry.lockset-overflow` at INFO and its atomicity report ends with a
  caveat line (#2065).
- On stderr, the first clean run in a JVM names the agent options it runs without (#2045), and an
  `includes=` entry that wove no class is named (#2044).
- A virtual thread older than the run that gets stuck in a static initializer during it is no
  longer reported (#1830).

Most Fixed entries below go the other way: false positives on correct code that are gone (#1986,
#2056, #2057, #2058).

### Added

- **A thread that interrupts itself through a stored `Thread` sets its own flag (#2098).** The
  loop-stop attribution of `INTERRUPT_MISHANDLING` (#1964) saw a thread set its own flag only through
  `Thread.currentThread().interrupt()`, so a task that called `self.interrupt()` on a reference it
  kept left the loop's stop unattributed and missed. `InterruptHandlerWeaver` now inserts a copy of
  the receiver and a call of `AgentThreadHooks.interruptSetOnThread` before every other
  `Thread.interrupt()`, which hands a receiver that is the calling thread to the same bookkeeping
  and costs one comparison for any other thread. `InterruptHandlerWeaverTest` pins the insertion
  (and that `currentThread().interrupt()` still calls only its own hook), `AgentInterruptHooksTest`
  that a stored self-interrupt is reported and an interrupt of another thread is not. Such a finding
  adds that a call through a reference may be the loop's own shutdown. A receiver chosen at a join,
  `(c ? other : Thread.currentThread()).interrupt()`, now goes to the receiver-checking hook, and
  `QueuePollAnalysis` no longer reads the hook's copy of a polled thread as a test of it. A clear in
  unwoven code is still not seen (#2117), nor an `interrupt()` owned by a `Thread` subclass or a
  `self::interrupt` (#2118).
- **The Gradle CI job attaches the agent jar the Gradle build packages (#2094).** `AgentJarPremainIT`
  attaches the shaded agent to a JVM with no Byte Buddy on the classpath and requires it to reach
  `main`. Gradle's `test` excludes `*IT`, and `gradle-tests.yml` ran only `./gradlew test`, so
  `agentJarIntegrationTest` existed and nothing ran it: the jar Gradle shades was never attached in
  CI. The workflow now runs it after the library tests (7 tests, about 6 s locally on JDK 21), and
  `GradleCiAttachesTheAgentJarTest` pins the step.
- **`Map.replace`, `putAll` and `Properties.getProperty`/`setProperty` are woven (#2095).** With
  `collections=true` the agent had no hook for them, so a `get` then `replace(k, v)` was no
  `perturb = true` window (#2072), was never reported as a check-then-act, and a value stored by any
  of them published nothing to the thread that read it back. `replace(k, v)` is now a window like
  `put` and, when it stored, the act half of a check-then-act; one that found no key stores and
  acts on nothing. `replace(k, old, new)` is a window, as `putIfAbsent` is, since its expected
  value was read before it, but never an act: it is the compare-and-swap that fixes a get-then-put,
  and one that went through consumes the thread's pending check. `putAll` is a write of the map and
  publishes every key and value it copies. `getProperty` and `setProperty` are observed as `get`
  and `put` on the `Hashtable` they are, so `if (props.getProperty(k) == null) props.setProperty(k, v)`
  from two threads is reported (both pairs are named with the `get-then-put` shape). On a map that
  may hold null values a `replace(k, v)` that returned `null` may have stored, so its release is
  kept; a `putAll` that throws part way withdraws the release of every entry the map does not hold;
  a `getProperty` that returned its default receives nothing. `AgentMapCheckThenActHooksTest` pins
  a get-then-replace and a getProperty-then-setProperty that are reported, a compare-and-replace
  retry loop, a replace of an absent key and racers setting one shared value that stay silent, and
  that a swap consumes only its own key's check; `AgentHappensBeforeFeedTest` the publication of
  `replace`, `putAll` and `setProperty` with unwoven and refused twins; `AgentHookExceptionPathsTest`
  a `putAll` that throws part way; `PerturbationMapKeyTest` the get-then-replace window.
- **A member added by `addAll`, `List.add(int, E)` or into a queue or deque held as a map's value
  is numbered (#2102).** The lost-member rule of `CONCURRENT_MAP_CHECK_THEN_ACT` (#1955) numbered
  only a `Collection.add` on a collection that is not a queue, so a list-valued map, or members
  added with `addAll`, were lost with no report. `List.add(int, E)`, a queue's `add`, `offer` and
  `put`, a deque's `offerFirst`, `offerLast`, `addFirst`, `addLast`, `putFirst`, `putLast`
  and `push`, `Stack.push`, and `addAll` (one mark, for its first element, read from the source
  only when the receiver is followed) are now numbered right before they store. A JDK queue or deque
  compares by identity, so it reaches the rule only through a compared value equal to it by
  content; the `isEmpty()`-then-`remove(key, sameQueue)` idiom stays unreported (#2115).
  `AgentMapCheckThenActHooksTest` pins each path with the lost-join interleaving the `Set.add` cases
  use, a list twin that rechecks and rejoins and stays silent, and that `addAll` reads nothing where
  no collection is followed.
- **A run says when a thread's lockset overflowed (#2065).** `HeldLocks` keeps at most 64 holds per
  thread (`HeldLocks.MAX_DEPTH`, now public): nested locks, re-entries and holds whose release was
  never seen all count. It used to drop an acquisition past that without a trace, so the accesses
  under it looked unguarded and a race reported among them could be a lost guard. Each dropped
  acquisition is now counted against the run, which logs
  `runner.telemetry.lockset-overflow test=... acquisitions=N max=64` at INFO when any was dropped,
  beside `runner.telemetry.arrays-untracked`, and an atomicity report with findings ends with a
  "Caveat" line giving the count. `ConcurrencyRunnerLogContractTest` pins the line for two workers
  nesting 65 locks each and its absence within the bound, `AtomicityValidatorTest` the caveat, and
  `HeldLocksTest` that a thread of no run overflows without throwing.
- **`runner.config` says whether interrupts are injected, and each round narrates its interrupt
  (#2079).** `runner.config` gains `interrupts=injected` or `interrupts=off`, and a run with
  `injectInterrupts = true` logs `runner.interrupt test=... round=... target=... delivered=... site="..."`
  at DEBUG once per round that opened an injection (`delivered=false site="none"` when the interrupt
  found no wait), so the narrative of a passing run shows which wait each interrupt reached. Both are
  pinned by `InterruptInjectionTest` and `ConcurrencyRunnerLogContractTest`.
- The usefulness comparison measures whether the printed replay seed replays the failing round of
  each corpus-eval async-finding (#1943). `async-findings/replay-compare.sh`, which
  `usefulness-compare.sh` now ends with, runs each defect once under `controlledSchedule = true`
  and, when a round failed, 10 times with every round on the printed seed and 10 times on other
  seeds, counting runs that catch the defect in round 1 and in any round. Of 24 defects, 7 printed
  a seed: #1877, #1879, #1880 and Spring Security #1890 replay their failing round 10 of 10 (other
  seeds 0 to 4 of 10); Agroal #1896 replays the catch only in a later round, 10 of 10 against 0,
  because its failure needs the state earlier rounds left and a replay runs every round on one seed
  (#2108); for Quartz #1882 (9 of 10 in round 1 against 0) and Dropwizard #1883 most other seeds catch
  it in some round too, so the runs cannot tell. 16 printed none: 9 are caught by a detector's report,
  with no failing round, and 7 by a check made after the run returns (#2106). Liquibase #1892 timed out
  under the schedule (#2107): two thread dumps 10 s apart show a slow round, every worker moving
  through scheduling points at H2's and Liquibase's field accesses (103 s for 20 rounds against 28 s
  free-running), not a stuck one, so the comparison now gives every defect test under the schedule
  a 480 s timeout instead of 120 s. Both runs that finished still missed it (#2112). Dropwizard
  #1883 needs its `putIfAbsent` loser switched out twice, a few points apart, in code with no
  lock, started thread or rendezvous, where the schedule's own switches (two priority drops and
  one every 1,000 steps a worker keeps the round) do not land; the 6 catches whose escapes were
  read all came in rounds with escapes (#2111).
  `docs/ASYNC_ASSERT.md` lists both costs. The corpus bodies that chose at random drew from `ThreadLocalRandom`,
  which no seed controls; they now draw from `LibraryDefectRuns.random()`, which the round's seed
  decides, and `AsyncFindingsUsefulnessTableTest` fails a defect test that draws otherwise or builds
  its config without `LibraryDefectRuns`. All five runners were remeasured on the new bodies: the
  counts move by at most 2 runs per cell. `ReplaySeedTapTest` pins that the seed line is read and that
  one round on it fails again (one round on another seed turns it red), and
  `ConcurrencyRunnerLogContractTest` the two phrases the measurement parses.
- `AsyncAssert.assertDeliveryRecovers` and `LoopbackLink` (experimental, #1948): a ready-made check for
  work queued on behalf of a connection that outlives it. `LoopbackLink` forwards connections on a
  loopback port and cuts them all at once; the check times one delivery before a disruption and one
  after it, and fails naming both times when either is over the bound. A new regression build,
  `async-findings/regressions/milo/`, pins Eclipse Milo 1.1.8 with it: the first event after a
  300 ms cut arrived after 10,135 to 10,251 ms in 6 of 6 runs, against 118 to 161 ms before the
  cut, because the server answers it on a Publish request of the dropped connection. Its twin,
  which opens a new session after the cut, passed 6 of 6.

- `MISSED_SIGNAL` reports a work-in-progress drain that returned with work still counted (#1950):
  with `fields=true,collections=true`, an `AtomicInteger` whose add from 0 is followed by an
  `Executor.execute` on the same thread gates that task, and a run whose threads added to the
  counter is told, at analysis, when the counter is above 0, nothing has taken from it and no add
  has found it at 0 for 2 s, and no thread is inside the task. The finding names the task, the
  executor, what is counted and where the drain was scheduled. On the HiveMQ MQTT client 1.4.2
  failover probe, where the outgoing handler stops at a smaller send window and its acknowledgement
  path reschedules it only while resends remain, three runs named `MqttOutgoingQosHandler` with 3
  publishes counted; with the acknowledgement rescheduling it while the counter is above 0, two runs
  completed 40 of 40 publishes and reported nothing. A counter first taken from outside the task,
  or one that schedules the same task from above 0, is not a gate. Graded PROMPT, as
  `MISSED_SIGNAL` is.

- `CONCURRENT_MAP_CHECK_THEN_ACT` reports a member lost when another thread unlinks the live
  collection holding it (#1955): with `collections=true`, a thread that adds to a collection it
  read out of a JDK concurrent map and reads it back from the map, and a conditional
  `remove(key, value)` that compared the collection without that member and then unlinked it with
  the member in it, are named with the map, the key, the member and both threads, one finding per
  map and key. That is netty-socketio 2.0.14's room join against a leave that drops the room with
  `remove(room, Collections.emptySet())`: three runs of the async-findings probe, which counts a
  join it finds missing right after joining or just before leaving, reported 4, 7 and 5 lost
  members where the probe measured 4, 7 and 7. With `compute` and `computeIfPresent`, the patched
  runs lost nothing and reported nothing. A removal compared with the live collection itself
  discards its members on purpose and stays silent. The removal makes one extra `get` of the entry
  first. Graded PROMPT at HIGH severity.

- `CONCURRENT_MAP_CHECK_THEN_ACT` also reports such a member when its adder never read the key
  again (#2101): `map.computeIfAbsent(k, ...).add(v)` with no recheck, against
  `remove(k, emptySet())`, loses the member the same way and no thread ever looks. Such a member is
  judged at analysis: it is reported unless its thread later added under the same key again, as a
  join that finds its collection gone and retries does. A thread that only reads the key again, as
  a leave does, is still reported. Graded PROMPT at MEDIUM severity, below the confirmed loss, as
  "member(s) lost unless rechecked". A map that orders its keys with a comparator is not judged
  this way. On the netty-socketio probe, whose join rechecks, the full
  probe run reported none of these (`RoomsSilentTest`, 4 threads, 200 rounds, 800 worker
  threads), while the confirmed losses were reported as before; `LostRoomMemberWeavingTest`
  reports all 10 joiners of its new no-recheck rounds and nothing on its retrying and
  `compute`/`computeIfPresent` twins.

- `ATOMIC_NON_ATOMIC_UPDATE` reports a state published by `compareAndSet` before the field its
  readers depend on (#1961): with `fields=true`, a thread that swaps an `AtomicReference` and then
  writes a volatile field of the object holding it, and another thread that saw the new state and
  read that field before the write, are named with the reference, the field and the stored value.
  On Sentinel 1.8.10's circuit breaker (`OPEN`, then `nextRetryTimestamp`), three runs of the
  async-findings probe (`EarlyTest`, 8 threads, 200 rounds) reported 9, 7 and 9 such reads, with 13,
  14 and 13 breakers half-opened early. With the timestamp written before the swap, two runs had no
  early half-open and reported nothing. A store or swap of the reference that the
  publisher makes next withdraws its writes since the swap, so `next = t; state.compareAndSet(..)`
  run twice stays silent; the update and accumulate forms, `set` and `getAndSet` are not
  publications. Graded PROMPT at HIGH severity.

- `LOCK_ORDER` reports a lock held through a wait that another thread blocked on (#1972): with
  `collections=true`, a thread that waits on a `Condition` or a monitor while holding another
  lock, and a thread that blocks in `lock()` or `lockInterruptibly()` on that lock until the wait
  ends, are named with the lock, what was waited on and how long the second thread blocked. That
  is the shape of sshj's SFTP reader, whose 30 s key-exchange wait timed out because the thread
  that would finish the exchange was blocked on the reader's stream lock: on the sshj 0.41.2
  probe (`RekeyTest`, 8 rounds) this build names the packet reader and the transport reader
  in five rounds, with blocks of 30,000 to 30,006 ms, and stays silent with the rekeys turned off (8 of 8
  downloads). A thread counts as blocked only when the lock still has it queued as the wait
  ends (or, for a wait still going on, when the run is analysed), and the blocked thread need
  not belong to any run. Graded PROMPT at HIGH severity, since whether the blocked thread would
  have signalled is not observed. `LockOrderValidator`'s report
  now grades its findings one by one: inversions and cycles stay VERDICT, and the detector's row
  moves to PROMPT, its weakest grade, as `ATOMIC_NON_ATOMIC_UPDATE`'s did (#1157).
  `INTERRUPT_MISHANDLING`'s row moves from FACT to PROMPT for the same reason: it already emitted
  PROMPT-graded findings under a FACT row.

- **A measured comparison against a test written without the library (#1936).** Each corpus-eval
  test that pins an async-findings defect now runs its body through `LibraryDefectRuns.run` and
  meets its peers through `LibraryDefectRuns.meet()`, so `async-findings/usefulness-compare.sh` can
  run the same body on one thread, under a fixed-pool test with no library (61 code lines since #2083), under
  `@AsyncTest` defaults with and without the agent, and as pinned. Over 10 runs of each on 16 cores,
  for the 24 defects: plain threads catch 7 every time and 1 sometimes, the defaults 14 and 1, the
  pinned settings all 24; no twin failed outside the one-thread mode, where 2 twins depend on their
  peers. The page also gives, per mode, the median bodies started when each defect was caught, over
  the runs that caught it (#2083): the pinned test catches #1880 within 12 (10 of 10 runs) where
  plain threads need 480 (8 of 10), and #1896 within 6 where the defaults need 282 in the 6 of 10
  runs that caught it; for #1892 plain threads are faster, 6 against 18. `docs/analysis/async-findings-usefulness.md` is generated, and
  `AsyncFindingsUsefulnessTableTest` fails a defect method left without its
  `@Tag("async-finding-N")`, a finding the page lacks, a summary that disagrees with the rows, and a
  bodies table whose dashes disagree with them. A "Test code per finding" section gives each defect's
  test method and class size in code lines and what a plain test would add (#2083): methods run 3 to 32
  lines, classes 29 to 209, and the gate fails a finding the section lacks. The two agent pairs, JGroups #1885 and MINA #1886, run through
  `AgentPairLibraryDefectTest`: 10 of 10 as pinned and 0 of 10 in every other mode. Both are
  detector findings, which plain threads cannot report and the agent-off modes cannot see, so their
  rows measure the detector, not whether a hand-written check would catch the defect. The
  regression builds are #2083. They are wired for it: each of the 48 now runs its bodies through
  `Usefulness.run` and meets through `Usefulness.meet()` (`async-findings/usefulness-support/`,
  compiled in by `build-helper-maven-plugin`), which with no mode set is exactly
  `AsyncTestRunner.run` and `rendezvous()`. The plain runner (both copies) now fails every peer of a
  worker that fails, for the rest of the round, as the library's rendezvous does: `reset()` released
  only the peers already waiting, so a peer meeting later waited out the round and the comparison read
  a timeout where the test's own check had failed (`PlainRunnerTest`, 20 s to 0.3 s), and a zero-time
  await alone would release peers already waiting as if they had met. A timed-out round keeps a
  recorded failure, a worker a timed-out run left behind can no longer join the next run's barrier,
  and `AsyncFindingsUsefulnessTableTest` keeps the two copies line for line. The page counts the plain
  runner's code lines without comments, as it counts the tests'. The two regression tests that assert a
  hang (rdf4j `LmdbCommitHangTest`, shardingsphere `ConcurrentDdlTest`) also accept the plain
  runner's timeout. The 74 methods that pin a defect in the 68 regression test classes now carry
  `@Tag("async-finding-N")`, the line after their `@Test`; `AsyncFindingsUsefulnessTableTest` wants at
  least one per caught-by line there (corpus-eval: exactly one), so the comparison can tell a defect's
  test from its twin. smallrye's `TimeoutEdgeInterruptTest` gets 150 rounds instead of 60: with 60 it
  missed the race in 3 of 23 CI runs. The regression builds can now be measured: dispatching
  `findings-regressions.yml` with `usefulness-runs` runs each build under four runners
  (`async-findings/usefulness-regressions.sh`, rows written by the opt-in `UsefulnessRecorder`
  extension) and uploads the rows, which `usefulness-compare.sh` (`REGRESSION_ROWS`) renders as a
  regression section of the page. The page now carries it: over 3 CI runs per mode (Linux, 4 cores),
  of 66 findings in 49 builds the pinned settings caught all 66 in every run, the defaults 64 (solr
  #1996 and dubbo #2012 need their pinned settings), plain threads 53 every run and 3 in some (the 10
  they never catch are SPEC findings, which have no check without the library), and one thread 20.
  Twins failed 0 of 222 runs as pinned, 9 under the defaults, 6 under plain threads and 162 on one
  thread. rdf4j's #1922 is not measured: its test runs only on Windows, and the legs run on Linux. `AsyncFindingsUsefulnessTableTest` holds the section to the tagged regression tests: each
  finding has a row or a not-measured entry naming its build, the kinds match the caught-by lines, the
  bodies table's dashes match the rows, and the summary is its rows.

- **`@AsyncTest(injectInterrupts = true)` checks that a body passes an interrupt on (#2041).**
  Each round interrupts one worker, picked by the seed, the first time it waits in its body's own
  code after a seeded delay, and fails the round when the body returns normally with the
  interrupt flag cleared, naming the call it waited in. Any exception, an error carrying
  `InterruptedException`, or a flag still set passes; a run that interrupted nobody fails. At
  least nine async-findings defects were interrupt races that needed a hand-written interrupter.
  On two of those probes, with the interrupter removed: Solr's commit lost the interrupt in
  `FutureTask.get` from `DirectUpdateHandler2.commit` (#1996) and Dubbo 3.3's
  `ActiveLimitFilter` in `Object.wait` (#2012), each in round 0; the patched
  `ActiveLimitFilter` passed 10 rounds. `InterruptInjectionTest` covers swallowing (fails),
  restoring, rethrowing and wrapping (pass), a rendezvous (never interrupted), and a body that
  never waits (fails). The Solr and Dubbo regression builds now use it in place of their
  hand-built interrupters (#2081), each caught in 5 of 5 local runs with its twin green 5 of 5;
  the attribution scorecard counts them as `SPEC injectInterrupts`. Neo4j's (#1990) cannot move:
  its `beginTx()` throws a timeout with the flag cleared, which passes as an exception (#2078).
  Dubbo's test fixes each worker's role from its first arrival, because starting the injector
  delayed its target, so roles taken by arrival order handed the target the same role every
  round (fixed since, #2092).
- **`@AsyncTest(perturb = true)` pauses a worker inside a race window (#2042).** A window is a
  woven write to a field of an object whose same field the worker read earlier in its body, or an
  `AsyncTestContext.schedulePoint()`. Up to 3 pauses of 20 µs to 1 ms per body, drawn by the
  round's seed over the windows bodies met in the previous round, one worker at a time, ending
  early once the other workers have finished. Several async-findings defects reproduced only after
  a probe widened the window by hand. A woven `count = count + 1` that one worker reaches 5 to
  100 µs after the other lost an update in 3 to 11 of 100 rounds plain and 99 to 100 perturbed
  (`PerturbationWeavingTest`); a `schedulePoint()` check-then-act 2 plain, 99 perturbed
  (`PerturbationTest`). The seed does not replay an interleaving; `controlledSchedule` does, and
  the two cannot be combined. `runner.config` logs `schedule=perturbed`.
- **`perturb = true` pauses threads and pool tasks the body starts, not only the workers (#2073).**
  With the agent weaving the start or the submit (`collections=true`), a thread a worker starts
  joins the round at its first window and a task it hands to an executor where it runs, each with
  windows of its own, drawn over what recent adoptees met; a thread or task they start in turn joins
  too. They share a budget of 3 pauses per worker per round: without it, 1,000 one-window tasks took
  1.5 s of pauses (`PerturbationLifecycleTest`). The r2dbc-pool (#2016) and
  Angus Mail `IdleManager` (#2027) races sit in such threads. A `count = count + 1` handed to a
  started thread lost an update in 11 to 23 of 100 rounds plain and 100 perturbed, handed to a pool
  task 2 to 6 plain and 99 to 100 perturbed (`PerturbationAdoptionTest`, 3 runs each, Windows,
  where `parkNanos` stretches every pause to the 1 ms timer tick; on Linux a short pause stays
  short, and CI's JDK 21 leg measured 39 against 2 once); before this change, perturbed was no
  better than plain (7 against 17, 3 against 2).
- **`CONCURRENT_MAP_CHECK_THEN_ACT` names a value built on a miss that lost its `putIfAbsent`
  (#2008).** With `collections=true`, a `get` or `containsKey` that found the key absent and a
  refused `putIfAbsent` of that key on the same thread is a `MEDIUM` prompt, one per map, naming
  the keys, the losing threads and the number of builds that lost. Micronaut 5.3.0's
  `RefreshScope.getOrCreate` built 16 beans for 16 threads this way, and no detector said anything.
  A refusal of the instance the map already holds, of the key itself (an interner) or of a box or an
  enum constant (a claim) built nothing and is not counted, and one thread refused by its own earlier
  entry is no race (`AgentMapCheckThenActHooksTest`). A fixture racing two workers per round is
  reported and its `computeIfAbsent` twin is not (`CheckThenActWeavingEndToEndTest`). The
  detector's advice for a fill on a miss now says `computeIfAbsent`, which builds once.
- **`INTERRUPT_MISHANDLING` names a handler that restores the flag and retries the call it caught
  from (#2009).** With the agent, a `catch (InterruptedException e)` that restores the flag and goes
  round its loop back into that call, with no `break`, `return`, `throw` or read of the flag,
  is a prompt when its method runs, and a fact when the handler restores the flag twice in one call:
  the retried call threw at once and the loop went on without that element. ShardingSphere 5.5.3 returned 20 of
  40 rows this way, and no detector said anything under any agent configuration. A fixture loop of 3
  `Semaphore.acquire()` calls interrupted once took 0 permits and was reported as a fact through the
  real agent (`InterruptFeedWeavingTest`); the worker-loop idiom that checks the flag in its loop
  condition, a local stop flag the handler sets, a restore followed by `break` or `throw`, and a
  call that only names an interrupt or interrupts another thread are not named, and a multi-catch
  counts only the runs that restored (`InterruptHandlerWeaverTest`).
- **`INTERRUPT_MISHANDLING` reports a loop that stops on an interrupt its own thread set (#1964).**
  With `collections=true`, a `catch (InterruptedException e)` that leaves the loop around the call
  it caught from is reported, as a prompt, when the interrupt it took was set by the same thread,
  in code the loop ran, rather than sent from outside. MBassador 1.3.2's dispatcher takes any
  interrupt from `take()` as shutdown, so a handler that restores the flag ended both dispatchers
  and 0 of 100 later messages were delivered; 1.15.0 reported nothing under any agent
  configuration, and this build names the dispatcher's catch and the handler line that set the flag
  (probe `async-findings/probes/mbassador`, JDK 21; its control, where only `bus.shutdown()`
  interrupts, stays silent). The agent follows where each thread's flag came from:
  `Thread.currentThread().interrupt()` on a clear flag sets it there, a catch of
  `InterruptedException`, `Exception` or `Throwable` that takes an interrupt clears it, and so does
  a `Thread.interrupted()` that returned true. A restore keeps the taken interrupt's origin while the
  frame that called the method taking it is still on the stack, a restore of a flag already set
  changes nothing, and one exception caught twice, as try-with-resources rethrows it, keeps its
  origin. Dispatchers stopped from outside, by an interrupt restored twice on the way, by one saved
  with `Thread.interrupted()` and restored, and one that clears the flag after each task stay silent
  (`LoopStoppedByItsOwnInterruptTest`, `AgentInterruptHooksTest`). It is a prompt because a clear in
  code the agent does not weave is not seen, so a stop from outside after one reads as the thread's
  own (#2117).
- **The agent's unchecked-poll and derived-store analyses compute their own stack size (#1964).** They
  read a method before the class writer recomputes `max_stack`, so the two values the interrupt
  hook now inserts at a catch's start made ASM's analyzer fail on a method javac had given a
  `max_stack` of 2 or less, and the analysis fell back: an unchecked poll inside a
  `catch (InterruptedException e)` went unreported (`UncheckedPollWeavingEndToEndTest`, red before),
  and a derived store could be reported again.
- **`perturb = true` treats a map key read then written by one worker as a race window (#2072).**
  With `collections=true`, a `put`, `putIfAbsent`, `remove`, `compute` or `merge` of a key after
  the same worker's `get`, `getOrDefault` or `containsKey` of it in the same map may pause, as a
  field's write after its read does. A woven get-then-put on a `ConcurrentHashMap`, one worker
  200 µs behind the other, built two values in 1 to 7 of 100 rounds plain and 95 to 99 perturbed
  (`PerturbationMapKeyTest`, 3 runs; 0 against 1 before). The Micronaut `RefreshScope` reproduction
  (#2008) needed a hand-placed `Thread.sleep(1)` at exactly this spot. A key is matched by equality
  when it is a `String`, a boxed primitive or a `UUID`, and by identity otherwise, so the hook never
  runs a `hashCode()` of the program's own. A `computeIfAbsent` or `remove(key, value)` on a
  `ConcurrentMap` checks and acts in one step and is no window. When the last round adopted more
  threads and tasks than the budget, each is admitted to one pause with the chance that spreads the
  budget over all of them, so the thousandth task can pause, not only the first three.
- **`RunOutcomes` asserts acknowledged means applied (#1938).** `recordAck(effect, Ack)` with
  what each caller was told (`ACKED`, `FAILED`, `UNKNOWN`), and `assertAcknowledgedApplied(found)`
  with what a final read returned, names each acknowledged effect that is missing, each failed
  effect that is present, and each effect present more than once. Eleven async-findings defects
  break this contract and each probe kept its own ledger; three regression tests now use the
  check: Apache Ignite 3.1.0 (a commit after the timeout returns, the write is gone), Qpid Broker-J
  10.1.1 (a commit returns, the rejected credit is lost; the twin's rolled back transfers deliver
  nothing) and OrientDB 3.2.58 (a committed update of a deleted record is discarded).
  `RunOutcomesTest` races a store whose read-copy-write loses an acknowledged append: reported,
  and the locked twin is not.
- **`RunOutcomes` asserts at most once per submission (#1939).** `recordSubmission(id, accepted)`
  where a job, listener call or event is submitted, `recordRun(id)` wherever it runs, on any
  thread, and `assertRunAtMostOnce()` names each id that ran twice, each accepted id that never
  ran, and each id that ran although every submission was refused. Four async-findings regression
  tests kept these counts by hand and now use it: Spring Batch 6.1.0 and JBeret 3.2.0.Final
  (concurrent restarts both run the job), Spring Modulith 2.2.0 (an overlapping resubmission
  handles a publication twice) and Spring Statemachine 4.0.2 (both callers told `ACCEPTED`, one
  event dropped). `RunOutcomesTest` races a deduplicating executor whose jobs run on a thread of
  their own: the check-then-claim one is reported, the atomic one is not.
- **`RunOutcomes` asserts one callback per call (#1970, #1967).** `expectCallback(call)` when a
  request is sent, `recordCallback(call, outcome)` from its listener, and `assertCalledBackOnce()`
  after the run names each call answered twice (SNMP4J 3.13.2 told 53 of 20,000 requests both
  the response and a timeout; async-http-client 3.0.15 called `onThrowable` after
  `onCompleted`) and each call never answered (Californium 3.14.0 left 3 of 4 handlers silent).
  No detector can know which object must be called back; the test says so. `RunOutcomesTest`
  races a receiver and a timer over one call per round: reported, and the guarded twin is not.
- **`SequentialSpec.cleanLoans(limit)`: a pool lends only clean items (#1941).** `loans` caught
  an item lent twice, not an item lent dirty: Vibur DBCP 26.0 lent a connection with an abandoned
  transfer's debit still open, and Agroal 3.3 committed that debit on close. Record `borrow`
  returning `new SequentialSpec.Lent(item, clean)`, with `clean` from the test's own probe at
  the lend. `ConnectionPoolLibraryDefectTest` now probes whether the balances add up through each
  borrowed connection and checks `cleanLoans(1)`: Agroal and Vibur are reported, HikariCP 7.1.0
  (which rolls back) is not. With the clean flag ignored, 2 cases of
  `LinearizabilityReadyMadeSpecTest` fail.
- **`SequentialSpec.winners(limit)`: at most `limit` callers hold one key at once (#1940).** An
  insert-if-absent, a compare-and-swap, a dedup id and a per-user limit share this rule, and six
  hunt probes (Commons JCS, JGit, SOFAJRaft RheaKV, Artemis, RDF4J, Spring Security) each kept a
  per-key win count by hand. Record `claim` with the key, returning `true` or a new id for a
  win and `false` or `null` for a loss, and `release` with the key. A loss is always accepted:
  the rule checks only that no key has too many winners. `CommonsJcsLibraryDefectTest` and
  `JGitLibraryDefectTest` now use it in place of their counts and still fail on the library and
  pass on the locked twin; `LinearizabilityReadyMadeSpecTest` runs a check-then-put map both ways,
  and with the limit removed 4 of its cases fail.
- **`OperationHistory.sequentialRuns()`: the object under test as its own model (#2043).** Four
  async-findings defects (a Coherence lost update, Geode's `remove(key, value)` returning true to
  every racer, an Arrow allocation refused, a Jedis subscription losing commands) were wrong results
  of a documented-atomic operation that only a hand-written count caught. `sequentialRuns()` is a
  `SequentialSpec` that needs no model: to learn what an operation may return, it builds a fresh
  object, replays the operations before it one at a time with the declared actions, then runs it.
  Use it with `assertLinearizable`, `verifiedAgainst` or `assertLinearizableForAllScenarios`.
  `LinearizabilitySequentialRunsTest` pins both directions: a counter whose increment reads, meets
  its peer, then writes is reported in a run, a locked one is not, and Geode's history of two
  successful removes after one create has no explanation against a `ConcurrentHashMap`. With the
  replay of earlier operations removed, 4 of its 5 cases fail. On Geode 2.0.4 itself (a LOCAL
  region as its own model, 8 workers drawing 2 of `putIfAbsent`/`remove(k, v)` per round, agent
  off) round 1 was already reported: 2 creates and 3 successful removes. The same test over a
  `ConcurrentHashMap` passed all 50 rounds. Cost there: the Geode check built 5,820 throwaway
  regions and took 61 s with the shrink attempt; the map check 6.6 s.

- **Detector precision on real libraries is measured (#1942).** `docs/analysis/async-findings-precision.md`
  has one row for each of the 98 `VERDICT` and `FACT` reports the async-findings write-ups judged, with the
  issue behind each wrong one, and reruns the controls on this build: a `VERDICT` was right in 16 of 54
  settled reports on 1.15.0 and 16 of 34 now, a `FACT` in 22 of 30 and 23 of 24.
  `AsyncFindingsPrecisionTableTest` derives the summary from the rows. The rerun found one false `VERDICT`
  still on this build, a thread a class-scoped fixture stops in `@AfterAll` (#2080).

- **Each pinned async-findings test says how it catches its defect (#1937).** A `// caught-by #N: KIND`
  line in 85 test files: of 91 pinned findings a detector reports 9, a ready-made check fails 13, an
  assertion the test author wrote 65 (15 and 63 since #2081), the library throwing 4, and one is a recorded miss.
  `AsyncFindingsAttributionTest` fails a pinned test without the line and derives
  `docs/analysis/async-findings-attribution.md` from the lines; the README now says how few were
  detector findings.

### Changed

- **One thread dump per analysis pass, none at construction (#1830).** `StaticInitDeadlockDetector`
  took a JSON thread dump (3 to 6 ms) when built, to baseline virtual threads already stuck in an
  initializer, and the end-of-run sweep took two, one for it and one for `DeadlockDetector`. It now
  notes the next thread id at construction, as `DeadlockDetector` does since #1682, and leaves out any
  virtual thread older than that; platform threads keep the stack-walk baseline. `DetectorRegistry`
  opens a `ThreadDumpSweep` around its analysis, so both detectors read one dump; the static-init
  detector's second sample, which must be later than the first, still takes its own. A virtual thread
  older than the run that gets stuck during it is no longer reported, nor a wedge between it and one of
  the run's threads, where `DeadlockDetector` keeps a cycle with any new member. `DeadlockDetectorTest` pins
  zero dumps at construction and one per sweep, `AnalysisSweepThreadDumpTest` the whole pass.
- **`common-license-lib` 0.6.0 to 0.7.0 (#2071).** A release-pipeline release: its changelog
  says the jar is built from the same sources. Checked: 24 of its 26 classes are byte-identical,
  and in `KeygenValidator` and `LemonSqueezyValidator` the only difference `javap -c -v` shows
  is one extra line-number entry, with the same instructions. The 92 licence and version-sync
  tests pass on 0.7.0.

### Fixed

- **A pooled object borrowed with a wait is taken like one borrowed without (#2058).** The
  commons-pool2 hand-off (#1983, #2057) recognised only the no-argument `borrowObject()`, so an
  object lent by `borrowObject(Duration)` or `borrowObject(long)` and used unlocked by its
  borrower was reported as written by several threads with no order. `PoolHandOffWeaver` and
  `FieldAccessWeaver` now weave both, with the copy of the pool put under the wait argument by a
  branch-free shuffle (three instructions for a `Duration`, five for the two-slot `long`).
  `OwnershipTransferWeavingTest` (with `fields=true`) and `DefaultModePoolHandOffTest` (the default
  mode) borrow through each form and failed before the change, and a twin through the timed borrows
  that writes after giving the object back still fires. Keyed pools, `SoftReferenceObjectPool`,
  `ObjectPool` interface call sites and call sites typed by a subclass of the pool are still not
  recognised (#2121).
- **A class with a method that weaving grows past 32 KB is woven (#1992).** With `fields=true` the
  agent printed `Failed to instrument
  org.neo4j.cypher.internal.plandescription.LogicalPlan2PlanDescription: LimitExceededException: Too
  many operations` and left the class unwoven, so every field access in it was invisible. A jump
  that no longer fits in 16 bits makes ASM rewrite the method with wide jumps and recompute its
  frames, and ASM 9.11 caps that at 100 million operations and 10 MB per method; the 29,500-byte
  Scala method needed between 1 and 2 billion operations and between 64 and 256 MB. The agent's class
  writer and the two weavers' buffers now allow 10 billion operations and 1 GiB per method, about
  five times that. Weaving the class takes about 0.5 s longer than the failed attempt took, and the
  woven class links and initializes. `LargeWovenMethodTest` builds a method with 200 int locals and
  branching field reads under one jump, weaves it through the agent's writer and, after a
  transformer padded it, through the field weaver's buffer and the collection tables' buffer, and
  runs the woven class: each case failed with the same exception without its part of the change,
  and a source scan keeps every `ClassWriter` of the agent on the raised limits. A method that
  grows past 64 KB still stays unwoven.
- **A class whose local variable type annotation ends inside an instruction is woven (#2024).** With
  `fields=true` or `collections=true` the agent printed `Failed to instrument
  org.apache.calcite.runtime.SqlFunctions: java.lang.ArrayIndexOutOfBoundsException: Index 65536`
  and left Calcite's 153,415-byte class unwoven: javac attached two `@Nullable` local variable
  annotations of a lambda to its `<clinit>`, ranges 8 to 63 and 54 to 63, where 54 and 63 are each
  inside a `putstatic`. ASM never places a label there and writes it as offset 0, so the weavers
  that buffer a class and read it back could not read their own buffer, and the default mode and
  `arrays=true` handed the JVM a class that loads but no later ASM reader (JaCoCo second, another
  agent) can read. The agent's Byte Buddy now reads every class through `StrayCodeLabels`, which
  drops such an annotation; no reflection API returns one. `StrayCodeLabelWeavingTest` builds the
  Calcite shape (a stray end, both ends stray, a stray start) and weaves it with the field weaver, the
  collection tables and the default pair, then reads, defines and invokes the result: all three red
  before. A class an earlier ASM agent already wrote that way still fails in Byte Buddy's first read
  (#2120).
- A controlled schedule no longer counts an escape when a worker blocks entering a `synchronized`
  method that a peer paused at a scheduling point holds (#2112). The method takes its monitor from
  its access flag, before the first woven call, so no point could hold the worker back, and the
  round's printed seed stopped promising a replay: 2 of 20 seeds in a two-worker library test and
  5 of 20 in a three-worker woven one escaped this way. The schedule now records the worker as
  waiting on that monitor, hands it the monitor at the holder's release, and lets it run only at
  its turn. What the JVM decides is still counted as an escape: several workers blocked on one
  monitor, a worker entering it again before the waiter wakes, a monitor its holder let go by an
  exception, a waiter that got the monitor in code nobody wove. A virtual thread the body starts escapes as before. Liquibase #1892 still does not replay: its six workers enter the root `Scope`'s
  `getSingleton` back to back, so about 200 escapes a round remain, now counted at the hand-over
  (about 55% re-entries, 45% several waiters) instead of at the block. Run alone it was caught in 2
  of 10 runs under the schedule before and 4 of 10 with the change, against 10 of 10 free-running;
  the replay harness, which timed out on it before, now catches it in round 7 with 228 escapes.

- **A lock released by closing its owner is no longer reported as leaked (#1986).** Chronicle Map's
  query context hands out a write lock and releases it in its own `close()`; nothing calls
  `unlock()`, so `LockLeakDetector` reported 3,000 leaks per worker, and every lock "currently
  held", on a probe whose 24,000 updates were all correct. The agent now weaves each `close()` call
  outside the JDK (`LockOwnerCloseWeaver`, hook `AgentLockHooks.lockOwnerClosing`), and the
  detector ends the closing thread's holds of every lock from outside the JDK whose class is
  declared in the closed object's class or a superclass; an `unlock()` that follows counts as the
  same release. A lock whose context is never closed is still reported, and a JDK lock or a
  `ReentrantLock` is never released this way (`LockOwnerCloseWeavingTest`,
  `LockOwnerCloseWeaverTest`, `LockLeakDetectorTest`). The weaver is the innermost one, so a
  polled job that is then closed is still judged an unchecked poll. The same close ends the hold
  in `HeldLocks` and `LockOrderValidator` too (#2097), and so does closing the lock itself: kept,
  a lock shared across threads made a write after the close look guarded, which hid the race, and
  nested the next lock taken, which invented an inversion (`LockOwnerCloseLocksetWeavingTest`,
  red on both before the fix; `HeldLocksTest`, `LockOrderValidatorTest`). A close the agent does
  not see still keeps the hold there, and the access inside `close()` itself now reads as
  unguarded; both are in `docs/agent/attaching.md`.
- **The agent loads `ThreadLocalRandom` before its transformer can run (#2093).** A first load of
  `ThreadLocalRandom` runs the transformer on the loading thread, and Byte Buddy's circularity lock is
  a `ConcurrentHashMap` whose counter, under contention, resolves `ThreadLocalRandom`, the class still
  being loaded. That resolution failed with `ClassCircularityError`, and the JVM caches a failed
  resolution, so every contended `ConcurrentHashMap` in the JVM threw from then on: 139 of 173 corpus
  agent pairs in one JDK 27 run. `ConcurrentHashMap`'s `ForwardingNode`, `TreeBin` and `TreeNode`,
  which a resize or a long bin resolves the same way, are loaded with it. `AgentJarPremainIT` requires
  all four loaded before the transformer's class; it failed before the fix.
- **`injectInterrupts` no longer delays the worker it targets (#2092).** The injector thread was
  started on the target worker after the round's barrier, right before its body, so the target reached
  its body about 100 microseconds after its peers. A body that hands out roles by arrival (a shared
  counter, a first-come latch) then gave the target the same role in nearly every round, and the other
  role was never interrupted: Dubbo's twin interrupted its waiter in 10 of 10 rounds in 3 of 5 runs.
  The injector now starts when the round opens, before the workers are released, and polls until the
  target publishes when its body started, so the target pays two volatile writes and its peers
  nothing. `InterruptInjectionTest` hands two roles out by arrival over 60 rounds and requires each
  to be interrupted at least 10 times: the first arrival got 0 of 60 in 3 of 3 runs before, and 24 to
  35 in 6 runs after. Opening the round's injection moved inside the try whose finally closes it, so a
  thread that fails to start still runs the round's after-hooks. A target still in its body when its
  round timed out no longer spins forever in its cleanup: it waited for an interrupt the closed
  injection would never deliver (a new test found it still spinning 3 s later).

- **A thread a class-scoped fixture stops in `@AfterAll` is no longer a `VERDICT` (#2080).**
  `ThreadLeakDetector`, `DaemonThreadHygieneDetector` and `ExecutorShutdownDetector` judged
  what the body started once the test's `@AfterEach` had run, so a server or client started once
  per class and closed in `@AfterAll` was "started but never terminated" at `VERDICT`/`HIGH`
  and failed `failOn = HIGH`. In a class that declares `@AfterAll`, itself or, for a
  `@Nested` test, on an enclosing class (see #2086 for both), including a class
  template such as `@ParameterizedClass`, what is alive
  after `@AfterEach` is now reported then as a `PROMPT` that never gates, and does not trip
  `StrictModeListener` either (which fails the class on the judgement after `@AfterAll` instead,
  even if the class unregistered it there), so an `@AfterAll` that asserts on `AsyncFindings` still sees it.
  It is judged again after those `@AfterAll` methods, when JUnit closes that class's extension
  store: only what is alive then is reported at the detector's tier and gated, failing the class,
  so a real leak reaches listeners twice, as the prompt and at the detector's tier. The three
  detectors' messages now say "after the test's teardown", which holds for both checks, and an
  `@AfterEach` on an enclosing class now also holds the judgement, as the class's own does. On this build the jeromq, UnboundID LDAP SDK,
  Apache Ratis and Zipkin Reporter probes behind four of the five wrong rows in the precision table
  report `PROMPT` instead of `VERDICT`; the Kafka Streams probe timed out under fields mode
  without reporting the detector at all, so its row is not determined. The store value implements
  both `AutoCloseable` and the deprecated `Store.CloseableResource`, because Jupiter before 5.13
  closes only the latter; `ConsumerClassTeardownTest` in the consumer fixture, which the
  compatibility matrix runs on every Jupiter from 5.9.3 to 6.1, went red on 5.9.3, 5.12.2 and
  5.13.4 without that, and `Store.computeIfAbsent(key, fn, type)`, which exists only from 6.0, threw
  `NoSuchMethodError` there. `ThreadStoppedInTeardownTest` and `ExecutorClosedInTeardownTest` pin
  both directions; each detector's new teardown test went red with the old single-shot check.
  `ExecutorShutdownDetector`'s teardown check also waits up to 200 ms in all, as the thread
  detectors do, for a pool teardown shut down without `awaitTermination` to terminate: a pool
  winding down at that moment read as "its tasks outlive the test" (red once on CI's JDK 21 leg,
  and in `aPoolWhoseLastTaskEndsWithinTheGraceIsNotStillRunning` before the change).

- **A thread an enclosing class's `@AfterAll` stops no longer fails a `@Nested` class that declares
  its own (#2086).** Since #2080 a thread or pool the body left running was judged, and gated,
  after the nearest class's `@AfterAll`, so one the enclosing class's `@AfterAll` stops failed
  `failOn` in between. It is now judged after every class around the test that declares
  `@AfterAll`. A judgement while an enclosing one is still to run stays at the detector's tier, so
  an enclosing `@AfterAll` that asserts on findings still sees it (the `ConsumerClassTeardownTest`
  shape), but its report ends in a note that an enclosing class also declares `@AfterAll`, it gates
  nothing, and `StrictModeListener` fails only on the judgement after the outermost class.
  `HeldTeardown.deferUntilAfterAll(int)` returns one judgement per such class.
  `ThreadStoppedInTeardownTest` pins both directions: the enclosing-stops shape failed the nested
  class before the change, and a leak no `@AfterAll` stops now fails the outermost class.

- **A leak held for teardown is reported under `@Timeout(threadMode = SEPARATE_THREAD)` (#2087).**
  The "never shut down" and "still alive" verdicts of `ExecutorShutdownDetector`,
  `ThreadLeakDetector` and `DaemonThreadHygieneDetector`, which wait for `@AfterEach` (and for
  `@AfterAll`, #2080), were kept on the thread that ran the test. That timeout mode runs the test
  on a thread of its own and `@AfterEach` on the test's, so the verdict was never made: the leak
  went unreported and `failOn` passed. The extension now takes the held judgement off the running
  thread with the new `ConcurrencyRunner.takeTeardown()` and keeps it in the invocation's
  extension store until `afterEach`. `ExecutorClosedInTeardownTest` pins both directions: a pool
  left open under that timeout fails `failOn = MEDIUM` (it passed before the fix), and one
  `@AfterEach` shuts down fails nothing. A run nested on the test's thread, as the
  linearizability shrink's probes are, no longer holds a teardown judgement of its own: it replaced
  the outer run's whenever the outer run then failed, and the outer leak went unreported
  (`aNestedRunDoesNotTakeTheHeldVerdict`, red before).

- **A leak held for teardown is still reported when a `SEPARATE_THREAD` timeout fires (#2089).**
  JUnit then fails the test and runs `@AfterEach` without waiting for the thread it abandoned, so
  the run had not handed its judgement over yet: `afterEach` found none, and the run's later
  hand-off went into a store JUnit had already closed, where nobody saw it fail. The extension now
  puts a hand-off into the invocation's store before the run starts. `afterEach` waits for the run
  to end for as long as the runner takes to unwind stuck workers (twice
  `async-test.quiesce.grace.ms` plus 1 s, 5 s by default) and 2 s more, and judges; past that the
  run judges itself when it ends, so the verdict is still printed. Exactly one side judges. The cost:
  a fired timeout over a body stuck past it adds that wait, about 7 s by default, to the test's
  teardown. The limit: a verdict the run judges itself is final even when the class declares
  `@AfterAll`, which may still stop what it names, and it goes to the listeners registered when the
  run ends. `HandoffTest` pins both orders; `ExecutorClosedInTeardownTest` pins the whole path
  with a 2 s timeout over a body that runs until `@AfterEach` and leaves a pool open.

- **A worker a rendezvous released is not failed by a peer throwing right after it.** A peer that
  threw immediately after a rendezvous broke it while a worker the meeting had already released
  could still be waking from its park; that worker read the terminated phase and failed "the
  rendezvous was broken". With `injectInterrupts = true` this failed a round whose body passed the
  interrupt on correctly (seen once on PR #2070's Gradle JDK 21 run); otherwise it added a false
  second failure to a round that was failing anyway. `awaitRendezvous` now accepts a terminated
  phase past its own as a completed meeting. `RendezvousFailureE2eTest` reproduced it on the first
  of 30 runs before the fix.

- **A wait loop with two jumps back is judged as a whole (#1733).** With `collections=true`, the
  weaver decided whether a loop around `wait` reads its predicate at the first jump back to the
  loop's head. With a `continue` before the rest of the body, a test after the wait that jumped
  forward into that rest looked like a way out, so a loop that waits again after its condition is
  set was taken for a correct one and its missed signal could go unreported. The dry replay now
  settles each loop at its last jump back and every jump to that head gets the same answer.
  `MissedSignalBackEdgeWeavingTest` pins the shape (marked before the fix, unmarked after) and a
  correct twin with the same two jumps back, which keeps both marks.
- **A field whose name reads like an accessor keeps its name in findings (#1858).** With
  `fields=true`, a field called `isDeleted`, `getCount` or `setUp` was reported under the
  property an accessor of that name would mean (`deleted`), a field that does not exist, and two
  fields `isDeleted` and `deleted` in one class would have been judged as one. The accessor folding
  now asks the declaring class first, through the event's receiver: a field of the literal name
  keeps it, and getter and setter pairs still fold into their field.
  `TelemetryBridgeFieldIdentifierTest` sends both through the bridge; before the fix the finding
  named `Element.deleted`.

- **A one-shot state flag is no longer taken for a spinlock held forever (#2056).** With
  `fields=true`, a won `compareAndSet(obj, 0, 1)` on an `int` flag declares a spinlock, held while
  the flag reads 1. Armeria flips `subscribed`, `initializationTriggered` and its request-log
  `flags` from 0 to 1 once per request and never back, so each event loop collected these
  "locks" until its lockset held 41 to 64 of them: every plain reference load then searched all of
  them for a guarded hand-off, every access on the thread looked guarded by them, and past 64 a
  real lock the thread took was not recorded. A flag field swapped 32 times with no release of it
  ever observed is now treated as a one-shot flag: its swaps declare nothing, and the holds already
  declared drop at the next re-check. A field released even once stays a spinlock. The Armeria
  probe (8 workers x 200 rounds, `fields=true`) went from 110 s to 70 to 72 s, against 85 s on
  1.15.0. `SpinLocksTest` pins both directions: the one-shot case failed before the fix, and the
  released-spinlock twin fails when release bookkeeping is broken.
- **A clean run says what the agent's mode did not analyse (#2045).** In eight libraries (Solr,
  Dubbo, Neo4j, Helidon, Feign, Kafka Streams, JSch, Armeria) the default agent reported nothing
  for a defect that `fields=true` or `collections=true` named at FACT, and the silence read as
  "nothing there". The agent now tells the library which of the two it runs without, and the first
  run in a JVM with no findings prints one stderr line naming them and what each would analyse.
  `AgentFeedsDetectorEndToEndTest` (default mode) fails when the agent does not report its
  options; the Jedis probe prints the line in the default mode and nothing with both options set.
- **An agent `includes=` entry that weaves nothing is now named (#2044).** Two async-findings
  probes ran with an entry that did not name the library under test, a sed rename and a copied pom,
  and both runs were clean and silent. The agent now counts the classes it weaves per entry, and at
  the end of a run the runner prints `[AsyncTest] After <test> the agent has woven no class under
  includes=<entry>` on stderr, once per entry per JVM, for each entry still at zero. On stderr
  beside the reports, not as a log event: the Jedis probe binds `slf4j-nop`, which hid the first
  version of the line (#2066). `IncludesUnmatchedTest` (an agent attached with a misspelt entry)
  failed before the change; the Jedis probe with `includes=redis.clients.jediss` prints the line
  with `slf4j-nop` bound, and with the correct entry prints nothing.
- **A one-shot `AtomicBoolean` or `AtomicInteger` flag no longer crowds real locks out of a
  thread's lockset (#2063).** The #2056 fix judges a flag field by its swaps across objects, but
  every atomic object is keyed under one pooled key, so a `closed.compareAndSet(false, true)` never
  set back still declared a lock its winner held for as long as the object lived. A thread winning
  200 of them filled its lockset, and a real lock it then took was not recorded at all. A thread
  now holds at most 16 atomic-object locks at once; past that its oldest hold is taken for a
  one-shot flag and leaves the set without publishing anything. `SpinLocksTest` pins both
  directions: the crowded-out lock failed before the change, and 16 atomic spinlocks held together
  all stay held.
- **The agent's default mode now sees a commons-pool2 hand-off (#2057).** 1.15.1 taught the agent
  that an object a `GenericObjectPool` lends goes to one borrower at a time (#1983), but only
  `FieldAccessWeaver` wove the `returnObject` and `borrowObject()` call sites, and it runs only
  with `fields=true`, `collections=true` or `arrays=true`. With no option a `JedisPool` of 2
  still reported `Jedis.dataSource: written by 8 threads with no lock and no order between the
  stores` at PROMPT. A new `PoolHandOffWeaver` weaves those two call sites, and nothing else, in
  the default mode. The Jedis probe (`SmallPoolTwinTest`) went from that finding on 1.15.0 to none
  (4 of 4 runs). `DefaultModePoolHandOffTest` failed before the change; its twin, a connection
  written after it went back, still fires.
- **The agent's default mode now reports a lock field reassigned under its users (#1976).**
  `SynchronizedNonFinalDetector` learns which instance a `synchronized (owner.field)` monitor was
  read from at the woven monitor entry (#793), and only `FieldAccessWeaver` wove it, so with no
  agent option tinylog 2.8.1's `RollingFileWriter`, which synchronizes on a `writer` field it
  replaces at every rollover, was reported only with `fields=true`. A new `MonitorFieldWeaver`
  weaves that entry, and nothing else, in the default mode. The tinylog probe (`RollingTest`,
  default agent, `includes=com.example;org.tinylog`) went from nothing to `RollingFileWriter.writer:
  one instance synchronized on at least 16 different objects` at VERDICT.
  `DefaultModeMonitorFieldTest` failed before the change; its twin, a lock per instance never
  replaced, stays silent.

### Tests

- **The Ignite regression test for #2014 puts a class of its own in each round (#2082).** Once a put
  had registered the one shared class, later puts no longer waited for the registration, so only the
  rounds before it could reach the failure handler: 3 of 5 rounds did locally in each of 3 runs, and
  5 of 5 with a class per round. That narrows the test but is not shown to be why the leg failed on
  CI three times (PR #2070, PR #2088, main on 2026-12-10): there the single node missed in round 0,
  before anything was registered, and 405 local rounds under load never missed, so #2082 stays open
  for a loop on CI. A run in which no round reaches the handler now names, for each round, what the
  put did, its cause chain, and whether the interrupt was still set. The test node's discovery now
  binds one port and lists only that address, so a second Ignite JVM on the same host can no longer
  join it.

## [1.15.1] - 2026-12-07

### Upgrading

1.15.1 is a patch release carrying minor content: new public API (`SequentialSpec.latestWrite`,
`SequentialSpec.loans`, `SequentialSpec.accepts`, `Partition.byKey()`, #1719, #1737) and new
detections. These can turn a green build red, on a real defect:

- With the agent and `collections=true`, a `CompletableFuture` a JDK map still holds, pending, when
  the run ends is reported (#1803), and so is a future a method builds, returns and never
  completes, even when the test never waits for it (#1741).

These change a result or the shape of a report:

- A `NonAtomicConcurrentMapUpdateDetector` finding now ends the map's label with
  `(first used at ...)` and, with the agent, `(checked at ...)` (#1993). A per-finding baseline
  entry recorded for such a finding before 1.15.1 no longer matches it, so the finding fails the
  build again; record the baseline again. A detector-wide entry still matches.
- A newly written baseline file is format version 3 (#1580). 1.15.0 reads it; earlier releases
  refuse it.
- The console prints report lines that differ only in numbers once (#1722).

Most Fixed entries below go the other way: false positives on correct code that are gone.

### Added

- **One regression test per light async-findings defect (#1874..#1883).** Eight confirmed third-party
  defects (HdrHistogram, Eclipse Collections, Netty `HashedWheelTimer`, Commons JCS, Commons
  Configuration, Prometheus client_java, Quartz and Dropwizard Metrics' registry) now run in `corpus-eval`
  on every PR. Each fails under `@AsyncTest` the way its report describes, beside a twin that stays green.
  Every public finding has a GitHub issue with label `async-finding`. A second batch (#1889..#1914) pins
  eight more: MINA SSHD and Flyway dropping interrupts, Liquibase leaving changelog locks held, Agroal
  and Vibur DBCP closing connections with open transactions (HikariCP as the twin) or breaking under a
  concurrent close, Velocity's unlocked `DuckType` caches and Camel's route counters. A third (#1890,
  #1908, #1928) adds Spring Security's session limit, JGit's reftable compare-and-swap and Hollow's
  sparse set under deltas. The heavier defects get isolated builds under `async-findings/regressions/`,
  run nightly by `findings-regressions.yml`: Cojen Tupl 1.9.1 on JDK 25 (#1933, #1934) and TinkerPop
  3.8.3's `TinkerTransactionGraph` (#1930..#1932), each pinned on purpose to the version its report found.
  Seven more builds follow: Spring Statemachine (#1907), OrientDB (#1915), Axon (#1893), Moquette (#1911),
  JanusGraph (#1926, #1927) and RDF4J 6.1.0 and 6.2.0-M4 (#1923..#1925). Ten more pin brokers, ORMs and
  batch runtimes: Artemis (#1894), Qpid Broker-J (#1929), OpenJPA (#1897), Ebean (#1903), Spring
  Integration JDBC (#1900, #1901), Spring Modulith (#1902), Spring Batch and DataNucleus on embedded
  PostgreSQL (#1899, #1906), JBeret (#1904) and Cayenne (#1905). Seven more cover storage engines and clusters: Paimon (#1919),
  Ignite 3 (#1917), SOFAJRaft RheaKV (#1916), RDF4J's LmdbStore (#1921, #1922), and, Linux only,
  Hudi (#1920), Delta Kernel (#1909) and RocketMQ (#1918). Fourteen more cover servers, frameworks and
  clients: Thrift (#2037..#2039), ShardingSphere JDBC (#2005..#2007), Helidon on JDK 27 (#2002..#2004),
  Micronaut on JDK 25 (#2000, #2001), Quarkus ArC (#2011), SmallRye Fault Tolerance (#2018, #2019),
  OpenFeign (#2025, #2026), r2dbc-pool (#2016, #2017), Dubbo (#2012), Angus Mail (#2027), Jersey
  (#2029), Geode (#2030), OpenNLP (#2031) and Arrow (#2035). Nine more cover stores and clients: Jedis
  (#1988), Neo4j (#1990), lmdbjava (#1991), Coherence (#1994), CXF (#1995), Calcite (#2020), Solr
  (#1996), Ignite 2 (#2014) and Dropwizard Metrics (#1875).
- **Ready-made rules for `OperationHistory` (#1719).** `SequentialSpec.latestWrite` checks that a cache or
  shared loader never returns a value older than the last finished write. `SequentialSpec.loans` checks
  that a pool lends nothing twice and never more than its limit. `Partition.byKey()` checks each key alone.
- **A spec may accept more than one answer (#1737).** Override `SequentialSpec.accepts`, for example for
  a cache that may return old values for a while.
- **Five more detectors say where in the code the problem started (#1727).**
  - `ExecutorShutdownDetector` names the line that created the executor.
  - `ThreadPoolMonitor` names the line of the first task a pool refused.
  - `BlockingQueueDetector` names the line of the first `offer` that dropped an element.
  - `MissedSignalDetector` names the first `wait` that started after a lost `notify`.
  - `ConditionVariableDetector` does the same for a lost `signal` and the `await` after it.

  Each reads the call stack at most once per executor, pool, queue or monitor. A refused task's place
  comes from the exception the pool throws, so it reads no extra stack.
- **Three more detectors say where in the code the object was used (#1727).** `StringBuilderDetector`,
  `SimpleDateFormatDetector` and, for what the agent sees, `AtomicNonAtomicUpdateDetector` now print the
  `accessed at:` line described in the next entry, under the same limits.
- **A `SharedCollectionDetector` finding says where in the code the collection was used (#1721).** An
  `accessed at:` line below the finding names up to two accesses that can race, on the console and
  in SARIF. A stack is read only for a collection already shared without a lock, and at most about
  twice. Baseline files keep matching, because that line is not compared.

### Changed

- **Each `@AsyncTest` method starts about 14 ms faster on JDK 25 (#1682).** Before each run, the
  deadlock detector wrote the JVM's whole thread dump to a temp file and read it back, to note
  deadlocks left over from earlier tests. It did this even with every other detector off. Now it
  notes the next thread id instead: thread ids only go up, so a deadlock counts as new only when one
  of its threads started after the run began. On JDK 21 to 24 the end-of-run dump is skipped too,
  because those JDKs' dumps cannot show a deadlock between virtual threads. Measured with
  `DetectorLifecycleBenchmark` on JDK 25: building the detectors with all of them off went from
  13,967 to 150 µs. One case is no longer reported: a deadlock that forms during a run only between
  threads that existed before it. The run's own workers, and every thread the test starts, are newer.
- **The agent docs now warn that the agent can hide a race your own test checks catch (#1842).** On
  Eclipse RDF4J, a race that a test's assertions caught 52 times in 100 rounds without the agent was
  caught 2 or 3 times with `fields=true` on RDF4J's classes. Weaving every field access shifts the
  timing. [Agent limitations](agent/limitations.md) has the measurements and the advice: for a test
  that checks results, also run it once without the agent, or keep `includes=` to your own code.
- **The console shows repeated report lines once (#1722).** Lines that differ only in numbers, such as a
  thread or object number, are shown as the first one and `... and 9 more like it, different only in
  numbers`. Lines that name different places in the code stay apart. `-Dasync-test.report.full=true`
  shows every line. Listeners, report files and baseline files are unchanged.

- **Code that mostly reads fields runs faster under `fields=true` (#1729).** A thread's read is no longer
  sent to the detectors when it repeats the thread's previous read and nothing changed in between; they
  dropped such reads already. A Spring Security BCrypt hash went from about 1,100 to about 150 ms. Your
  own consumer of agent events sees fewer reads. A timeout after more than 5 million tracked accesses
  now says that the test may be slow and not stuck. New: `TelemetryRegistry.trackedAccesses()`.

### Fixed

- **An object lent by a commons-pool2 `GenericObjectPool` is no longer reported as raced between
  its borrowers (#1983).** Jedis's `JedisPool` lends one connection to one thread at a time and
  takes it back through the pool's idle `LinkedBlockingDeque`, which orders each borrower after
  the last. That deque sits inside commons-pool2, which a user rarely weaves, so with
  `fields=true;collections=true` the connection's streams and fields read as written concurrently.
  The agent now treats a `returnObject` call site as the offer and a no-argument `borrowObject` as
  the take of a hand-off, on the concrete `GenericObjectPool` or a shaded copy, and the library
  orders the borrower after the returning thread. The Jedis probe with a pool of 2 went from PROMPT
  findings on six fields to none (2 of 2 runs). `OwnershipTransferWeavingTest` fails 2 of 2 with
  the weave off and once with the library edge off (a part reached through the pooled object), and
  passes 4 of 4 with both. Its twin writes a chunk after giving it back and is reported on every run.
  The default agent mode has no call-site weaving and still reports a forced hand-off (#2057). Timed
  and keyed borrows and `ObjectPool` interface calls are not recognised (#2058).

- **A round no longer waits for the telemetry drain when there is nothing to drain (#2054).** The
  runner flushes telemetry before every round, and a flush handed a task to the drain thread and
  waited for it even when nothing had been published, as with the agent off. That wait was 0.2 to
  0.3 ms of every round on Windows, a third to a half of an empty body's round. A flush now returns
  at once when the drain has already consumed and settled everything published. Measured with
  two empty-body `@AsyncTest` methods of 8 threads x 5,000 rounds, agent off, Windows 11, JDK 27:
  the flush took 2,686 ms of 10,000 rounds before and 2 to 5 ms after, and the two methods ran in
  3.4 to 3.5 s instead of 6.1 to 7.1 s (2 runs each). The new `TelemetryRegistryTest` case fails
  without the change. The Wisp probe from the issue, at 3 to 15 ms a round, was not rerun.

- **A lock with many guarded fields finds each one by hash (part of #1973).** Under `fields=true`
  every plain reference load under a lock looks its field up among the fields stored under that
  lock, a list walked from the newest. A lock held around a library's work collects every field
  stored under it: ClassGraph's `ScanTest` put 43 on one and made 4.7 billion lookups in 250 s,
  walking 11 fields each and hashing the field name again on every one, 38% of the profile
  samples. A list that a lookup has walked 8 fields of now gets an index by name hash, which later
  lookups use for every field older than the index, and a thread keeps the hash of the last field
  name it looked up. Lookups fell to 7% of the samples, and `ScanTest` finished its 200 scans in
  3 of 3 runs, where the build before timed out at 184 of 200. It finishes with little margin: the
  rest is worker threads waiting for room in the event ring (36% of samples) and
  `HeldLocks.dropRevoked` (11%). Draining the ring again at once while it stays busy made that
  worse (144 and 168 scans), so it is not in this change. The new `HappensBeforeTest` case, 20
  fields under one lock plus one added after the index, fails when the index finds nothing.

- **`fields=true` no longer re-merges the same lock release on every guarded load (part of #1973).**
  A plain reference load under a lock merges what the lock's last release published into the
  loading thread's clock. A stamp keeps up to 4096 threads, and a ClassGraph scan starts new
  threads for every scan, so each load walked a stamp of thousands of entries only to find nothing
  new: 41% of the profile samples of the issue's `ScanTest` under `fields=true`. A thread now
  skips a stamp it merged among its last four, which merging again could not change, since a
  thread's clock only grows. `ScanTest` got through 176 of its 200 scans in its 250 s budget, up
  from 104 (2 runs each), and still times out; the rest of the cost is the drain thread falling
  behind (26%) and the per-lock field lookup (#2056). The new `HappensBeforeTest` case, a thread
  that merged one release still taking a later one, fails when the cache counts any earlier merge
  as a hit.

- **`fields=true` costs less under a lock again (part of #2056).** Since #1754 every plain reference
  load gets the guarded hand-off call, and under a held lock that call re-confirmed every revocable
  lock twice per held lock, then compared the field's name against every field released under the
  lock. Each call now confirms the locks once, and a name whose last segment hashes differently is
  rejected without a string comparison. The Armeria probe (`fields=true`, 8 threads x 200 rounds)
  timed out at 56 of 200 rounds on main and now passes, 1600 of 1600 in 189 s, against 99 s on
  1.15.0. The rest of the gap is #2056.

- **Armeria's shaded Guava is woven instead of printing `Failed to instrument` on every start (#1985).**
  Byte Buddy built the full inherited-method graph of each class before the weavers ran, and that
  resolves every supertype's generic signature. A shaded or minimized library can leave a signature
  that passes type arguments to a supertype that no longer declares them, and
  `MapMakerInternalMap$WeakKeyStrongValueEntry` failed with `MalformedParameterizedTypeException`.
  No weaver overrides or implements a method, so the agent now describes only the methods a class
  declares, in both attach modes. A hand-built class of that shape failed in both modes before the
  change and is woven after; the agent's 819 tests pass.
- **`collections=true` no longer breaks a shrunk method whose frame dropped `this` (#2055).** A
  queue call in an instance method hands its hook the enclosing monitor, `ALOAD 0`. A shrinker may
  mark local 0 dead (TOP) in a frame where javac never would, and Armeria's shaded Guava
  `Splitter.splitToList` then failed with `VerifyError: Bad local variable type` from
  `Server.builder()`. The weaver now follows the frames, as #1984 does for constructors, and passes
  no monitor there. The Armeria probe now starts and runs with every agent mode.

- **A buffer filled before publication and then used under another lock is no longer a race (#1966).**
  `SharedByteBufferDetector` gave a VERDICT on Californium's `BlockwiseStatus.buf`: the creator fills the buffer
  under one monitor, publishes it, and goes on reading it under the owner's monitor, which every other thread
  also takes. The other threads are ordered after the fill but not after the creator's latest read, so the window
  was shared and its lockset held both monitors' accesses, which have no lock in common. `SelfGuard` now keeps the
  locks of each clock the owner of an unshared window had; a thread ordered after one of them hands the instance
  over there, as at any ordered hand-off, and only the accesses since count. This applies to every detector of
  the lock-aware `Shared*` family. Verified: a new `SharedByteBufferDetectorTest` case failed before the change
  and passes after it, and its two twins (no acquire, no lock on the user) still report. With the agent
  (`fields=true;collections=true`), the issue's `BufferTwinTest` and `BufferTwinCtorTest` went from
  findings on 1.15.0 to none, while a copy of the twin without `synchronized` on `next()` still reports.

- **A `NonAtomicConcurrentMapUpdateDetector` finding says where the map was first used (#1993).**
  The text named the map as `ConcurrentHashMap@2` and nothing else, so a reader could not tell which of a library's
  maps it was. It now ends the map's label with `(first used at Class.method(File.java:42))`, the first frame outside
  the framework when the (map, key) pair was first seen. That is the first use, not the creation site, and it is
  captured once per pair, off the hot path. With the agent the pair is first seen at its `put` or `remove`, and
  the label also says `(checked at ...)`, where the `get` or `containsKey` ran: a check on a map with a recorded
  pair reads one stack, once per map, and a check on any other map reads none. `SharedCollectionDetector`, which
  the issue also names, prints its own `accessed at:` line since #1721.

- **`LivelockDetector` no longer calls a thread waiting in a native select a livelock candidate (#1960).**
  A worker in `Selector.select()` or a socket read is `RUNNABLE` to Java but uses no CPU. A timed-out worker that was
  `RUNNABLE` is now a candidate only when its CPU time rose by 2 ms or more over the 50 ms sampling window; one that
  stood still is reported as no progress. When CPU time cannot be read (a virtual thread) the old rule applies.
  `LivelockDetectorTest` pins the select case and a spinning twin.

- **`LockLeakDetector` grades a leak on a lock class from outside the JDK as a prompt, not a fact (#1986).**
  Chronicle Map releases its entry locks when the query context closes, which no recorded `unlock()` shows, so the
  report said "released only 0 times" at FACT and HIGH on a correct run. A JDK lock, or any lock the lock itself
  confirms, keeps its grade. A foreign lock that really leaks is still reported, as a prompt. `LockLeakDetectorTest`
  pins both.

- **A work-in-progress drain loop no longer reports the fields it guards (#1952).**
  The caller that raises an `AtomicInteger` or `AtomicLong` counter from zero is alone in the loop until it lowers
  it to zero again (Reactor, RxJava). A lowering to zero now releases the counter and a raise from zero acquires
  it, so the owners form one chain and `AtomicityValidator` stops reporting the fields they touch. A thread that
  skips the counter is still reported. Only the zero crossing orders: a bump from a non-zero value acquires nothing
  (#1317). `AtomicWipOwnershipTest` pins both directions plus a contended 8-thread chain. The same now holds
  for a count kept through an `AtomicIntegerFieldUpdater` (Reactor's `WIP.getAndIncrement(this)`) or an
  `AtomicLongFieldUpdater`, including rsocket-java's compare-and-set loop that keeps the count in the low 32 bits
  of a `long` under flags: a won swap that clears the low half releases the field's own clock, and one that raises
  it from zero acquires it. Verified with the agent (`fields=true;collections=true`): the rsocket probe's
  `WipStoreTest` gave an `AtomicityValidator` and a `SharedCollectionDetector` prompt on 1.15.0 and is silent now,
  while a copy whose `add` writes the deque without the counter every fifth call still gets both.

- **`ThreadLeakDetector` grades a daemon thread a static initializer started as a prompt, not a verdict (#1963).**
  A clock, flusher or I/O thread started when a class loads belongs to the class and lives for the JVM by design
  (Sentinel, JeroMQ, Dubbo); it read as "the code is wrong" because the test happened to load the class first.
  The finding stays, as a prompt that says why. A non-daemon thread, and a daemon a test body starts, remain
  verdicts. A lazily built singleton that starts a daemon outside a static initializer is a prompt too: the
  detector now counts rounds, and a creation site that started all its threads in one round of a run of two or
  more was a first use, where a body leaking a thread per call starts one at the same site in every round. A
  run of one round cannot tell the two apart and keeps the verdict. Verified with the agent
  (`fields=true;collections=true`): okio's `Okio Watchdog` (`TimeoutTest`) and Californium's four UDP threads
  (`LargeTest`) went from VERDICT on 1.15.0 to PROMPT, and a body starting a daemon per call (2 threads x 5
  invocations) still gives 10 verdicts. `ThreadLeakDetectorTest` pins the twins; the first-use test fails when
  the round rule is switched off. Not covered: SmallRye's timer, which inherits a non-daemon flag and stays a
  verdict, and Californium's `AsyncGetTest`, a single round.

- **`fields=true` no longer runs out of heap on a shared object that stays alive (#1987).** `AtomicityValidator`
  kept one `FieldAccessRecord` per distinct access for the whole run: 36 million of them (2.9 GB) on a Chronicle
  Map loop. It now keeps at most 4,000,000 and counts the rest; the report says how many accesses were not
  recorded, as it does for array elements past the tracked bound. `AtomicityValidatorRecordCapTest` pins the bound.

- **`fields=true` no longer throws `InternalError` into the application for a `VarHandle` on an inherited field (#1979).**
  `VarHandle.describeConstable()` throws an `Error` for such a handle on JDK 21 and 25 (Disruptor's
  `Sequence`), and `ReferenceSlots.describe` caught only `RuntimeException`, so the first `compareAndSet`
  killed the calling thread. The handle is now unresolved, as its comment says. `ReferenceSlotsInheritedFieldTest`
  failed with the `InternalError` on JDK 21 before the change.

- **`collections=true` no longer breaks a constructor whose last stack map frame has no locals (#1984).**
  `ConstructionWeaver` inserted `ALOAD 0` before each constructor `RETURN`, which reads a TOP local when a
  chop or full frame has dropped `this` (Armeria 1.43.1 builds such constructors) and failed with a
  `VerifyError`. The visitor now follows the frames and skips the hook where local 0 is not `this`.
  `ConstructionWeaverTest` builds the shape by hand: it failed with the `VerifyError` before the change.

- **The default agent no longer reports a setter on a per-thread object as shared (#1871).** The getter and
  setter advice recorded no receiver, so every instance of a class landed under one identity-0 key and a
  bean each thread built for itself read as written by every thread. The advice now hands over the
  receiver, keying each access per object. `AgentFeedsDetectorEndToEndTest` pins four threads using one
  bean each (reported before, silent now) beside the shared-bean control. The advice `enter` methods take
  the receiver as a second parameter.

- **Setters called from a static initializer are no longer reported as races with `fields=true`
  (#1616).** Lucene's `StringField` sets up two `FieldType` objects in its static initializer by
  calling `setOmitNorms` and `freeze`. The JVM makes every other thread wait until that
  initializer has finished, so those writes are safe, but `AtomicityValidator` reported
  `FieldType.omitNorms` and `FieldType.frozen` in 2 of 3 runs of the Lucene probe. The agent now
  calls new `ClassInitHooks.entered()` and `exited()` at the start and end of each woven static
  initializer, and field accesses made in between are not recorded. An agent paired with an older
  library that lacks `ClassInitHooks` leaves classes unwoven and says so, instead of failing
  inside a static initializer.
- **An `AtomicityValidator` finding no longer claims "no lock" when the agent could not see locks
  (#1866).** Lock calls such as `ReentrantLock.lock()` are woven only with `collections=true`. With
  `fields=true` alone, or the default options, a setter called only under a `ReentrantLock` was
  reported as "written by 8 threads with no lock". The finding is still reported, since the agent
  cannot tell, but it now ends with a note that the agent ran without `collections=true` and did
  not see such locks. New `AgentThreadHooks.lockCallsUnseen()` says when that is the case.
- **`AtomicityValidator` no longer keeps analysing long after a large `fields=true` run ends (#1865).**
  To excuse a field read without a lock, the checker looks for a later read under the write lock by
  the same thread in the same round. It searched the rest of the field's history once for every such
  read, so the time grew with reads times history: on Cojen Tupl the analysis ran about 420 s past a
  240 s `timeoutMs`. It now finds every confirmation in one backward pass. Which fields are excused
  is unchanged.
- **`fields=true` on virtual workers no longer runs out of memory on long runs (#1857).** Virtual
  workers, the default, start a new thread for every body. The library tracks which thread saw which
  write with one entry per thread, so a volatile field every body touched gained an entry per body
  ever run. 8 threads and 200 rounds with 40,000 kept objects used 1,611 MB, against 110 MB on platform
  threads, and a TinkerPop test ran out of memory. The runner now retires each ended worker of a
  finished round at the next round's start. The detectors only compare accesses within one round, so
  nothing they compare is lost. The same run now uses 124 MB, and the TinkerPop test finishes in 26 s.
- **A future left pending in a map is reported, even if nothing waits for it (#1803).** With the agent
  and `collections=true`, code like `pending.put(id, new CompletableFuture<>())` whose reply never comes
  went unreported unless the test waited for that future. Anyone who looks it up later waits forever.
  Now a future the agent saw being built counts when a `put`, `putIfAbsent` or `computeIfAbsent`
  stored it in a JDK map, and that map still holds it, pending, when the run ends. A future taken back
  out of the map, replaced, completed, or kept in a field (a request's reply future) stays silent.
- **Reading a large atomic array under `fields=true` is fast again (#1848).** With the agent's
  `fields=true`, reading every element of an `AtomicReferenceArray`, `AtomicIntegerArray` or
  `AtomicLongArray` took time that grew with the square of its length: 80,000 elements took 77
  seconds, on every scan, even outside an `@AsyncTest`. A Netflix Hollow index of 524,288
  buckets built in `@BeforeAll` never finished. The agent kept each element's record in a list it
  searched from the start on every read. It now looks elements up by index, so the same scan
  takes milliseconds.
- **Permits held by a stuck worker are no longer reported as leaked when a run times out (#1841).**
  A worker that takes a permit and then hangs inside `try { ... } finally { release(); }` never
  reaches its `finally`. When the run timed out, `SemaphoreMisuseDetector` reported those
  permits as "potentially leaked" at VERDICT, the highest trust level. Found on RDF4J, whose
  threads hung while holding reader slots. The runner now tells the detector when a round timed
  out, and the detector leaves out permits held by threads that are still running. A thread that
  ended while holding a permit is still reported.
- **A retry inside an interrupt handler is no longer reported as swallowing the interrupt (#1843).**
  RDF4J's `SailSourceBranch` catches `InterruptedException`, sets `interrupted = true`, and
  tries again inside the catch. The retry has its own catch, and an outer `finally` restores the
  interrupt when the flag is set. `InterruptMonitor` and `InterruptSwallowingDetector` reported
  the inner catch as a FACT, because the agent judged it as if the flag might not be set. The
  inner catch only runs after the outer one set it. The agent now starts each catch's check with
  what every path into it has already set.
- **A worker stuck past a timeout is now shown with its stack on virtual threads too (#1840).**
  When a worker ignores the interrupt after a timeout, the runner logs
  `runner.quiesce.stuck-worker` with the worker's stack. It found the workers in the JVM's list
  of all threads, which leaves out virtual threads. Virtual workers are the default, so the line
  never appeared, and the timeout's thread dump showed only carrier threads. Nothing in the output
  named the line of code where the run hung. The runner now keeps its own list of the workers it
  starts, and asks each one for its stack. A stack whose first 12 lines are all JDK code now goes
  on to the first line of your own code.

  On JDK 21 the runner also did not wait for stuck virtual workers at all. That JDK's
  virtual-thread executor stops counting a worker once its task is cancelled, even while the
  thread keeps running. So the runner moved on at once and read results a stuck worker was still
  writing. The runner now also waits for the threads on its own list, within the same grace
  (`-Dasync-test.quiesce.grace.ms`, default 2000).
- **A table a static initializer fills through a private helper is no longer reported (#1616).**
  FreeMarker fills a plain `HashMap` in its static initializer by calling a private helper,
  `putBI`. With `collections=true`, `SharedCollectionDetector` reported it as "written by 1
  thread, read by 6 threads". The JVM runs a static initializer once, before any other thread can
  use the class, so this is safe. The agent already left the initializer itself alone. Now it also
  leaves alone a private helper that only the initializer calls. A helper that anything else can
  call is still checked.
- **The agent no longer breaks classes from a class loader that cannot see the library (#1833).**
  Plugin hosts and code generators often load classes through a loader that hides the
  application class path, such as Apache Paimon's `ComponentClassLoader`. The agent wove those
  classes anyway, so they failed with `NoClassDefFoundError: .../TelemetryRegistry` or
  `.../AgentConstructionHooks`. That happened even with no agent options, and it looked like a bug
  in the program under test. Now the agent checks each class loader once and leaves the classes of
  one that cannot find the library unwoven. Their accesses are not recorded, and the agent says so
  once on `System.err`. The old workaround, `excludes=` for the isolated package, is no longer
  needed.
- **A `catch` that passes the interrupt to a helper that throws it is no longer reported (#1821).**
  SOFAJRaft catches `InterruptedException` and calls `ThrowUtil.throwException(e)`, which always throws
  `e` again. `InterruptMonitor` and `InterruptSwallowingDetector` reported it as a swallowed interrupt,
  because the agent looked only at the method with the `catch` and did not know the helper never
  returns. Now a call that takes the exception and is named to throw it (`throwException`,
  `sneakyThrow`, `rethrow`) counts as a throw. `throwIfUnchecked(e)` and `logThrowable(e)` still
  count as swallowing, because they return.
- **A list changed in place under a lock, then taken out of its field, no longer reads as raced
  (#1814).** Netty's promise adds each listener to a list that sits in one of its fields, under the
  promise's lock. To notify, it takes the list out of the field under the same lock, leaving `null`,
  and reads it after letting go. Every add came before the take, because an add can only find the
  list in the field, but `AtomicityValidator` reported `DefaultFutureListeners.size` and `.listeners`.
  The library now remembers which objects a thread loaded from a field under a lock, publishes what the
  thread did when it lets go, and orders a later take of the same object after all of it. A thread that
  reads the list and leaves it in the field, or changes it after letting go, is still reported.
- **A method that returns a future it never completes is reported again, even if the test ignores it
  (#1741).** With the agent and `collections=true`, a future built and returned by the same method now
  counts when it stays pending. Since #1735 it counted only when something waited for it. A future that a
  getter returns, or one that lost a `putIfAbsent`, stays silent.
- **A correct `Condition` loop that gives up at its deadline is no longer reported (#1732).** With the agent
  and `collections=true`, `while (!ready) { cond.await(..); if (late()) return; work(); }` was reported as a
  lost signal by `ConditionVariableDetector`. An `await` behind an `if` is still reported.
- **A test that spins on virtual threads no longer makes every later test time out (#1786).** Its threads
  keep the few real threads that virtual threads run on, for the rest of the JVM. The next runs now use
  platform threads while that lasts, and a `runner.carriers.held` warning names the test to fix. A
  timeout also names an earlier test whose threads are still running. The spinning test itself still
  times out: set `useVirtualThreads = false` on it. Runs of more than 256 threads do not switch.
- **The corpus eval no longer loses most of a lane to one starved round.** Its Surefire forks run with 16
  virtual-thread carriers, more than the 6 threads of a row, because rows that spin until a peer publishes
  could hold all four carriers of a CI runner: 86 of 253 idiom rows timed out on one run. The same thing
  can happen to a user's test and is open as #1786.
- **`CountDownLatchDetector` no longer calls extra `countDown()` calls a bug for certain (#1771).** It now
  follows the rule of #1767: nothing for a latch that starts at one, and `PROMPT` and HIGH for a larger
  one. This only affects latches a test registers by hand. An `await()` that timed out on a latch above
  zero keeps `VERDICT` and CRITICAL, but `DetectorTrust` now rates the detector as a whole `PROMPT`.
- **Long runs no longer get slower every round (#1768).** With the agent, `AtomicityValidator` read its
  whole history at the start of each round to find dropped objects, and deleted their records one at a
  time. Now it looks only when enough has changed, and deletes them all at once. With eight threads, a
  run of 800 rounds went from 254 to 17 seconds, and one of 400 rounds from 20 to 8.
- **Opening a `Semaphore` for good is no longer reported as releasing too much (#1763).** Code that
  closes down may take a few permits and then release a huge number in one call, to let every waiter
  through. `SemaphoreMisuseDetector` ignores such a call if it returns at least 500 permits more than
  the thread holds, and at least 100 times everything the run has taken so far. A smaller extra release
  is still reported, and a semaphore registered with its permit count is still held to it.
- **Calling `countDown()` more often than needed is no longer called a bug for certain (#1767).** At zero
  the call does nothing, and Apache ActiveMQ relies on that. `LatchMisuseDetector` now says nothing
  about a latch that starts at one, which cannot open too early. For a larger latch it still reports the
  extra calls, as `PROMPT` and HIGH instead of `VERDICT` and CRITICAL. So a gate with
  `failOn = CRITICAL` or `minTrust = VERDICT` no longer fails on them. A missing `countDown()` keeps
  `VERDICT` and CRITICAL, but `DetectorTrust` now rates the detector as a whole `PROMPT`, its weakest
  finding.
- **A catch that wraps and rethrows an `InterruptedException` is no longer reported as losing it
  (#1761).** With an outer `catch` of an unrelated type around it (Apache Artemis),
  `InterruptSwallowingDetector` and `InterruptMonitor` reported it as a fact. The same was true when
  the catch logged something before it threw or restored the flag. A wrapper that the outer `catch`
  really takes is still reported.
- **A `Semaphore.release(n)` with a huge `n` no longer hangs the test (#1760).** With the agent, the
  permits were counted one at a time, so a release of `Integer.MAX_VALUE / 2` (Apache Artemis does
  this when a session closes) took about 50 seconds and the test failed as a possible deadlock. The
  count is now added once, for acquire, release and drain alike.
- **`InterruptMonitor` no longer says an interrupt was caught when none arrived (#1757).** With the
  agent it read a catch in the code and reported "InterruptedException caught at". It now says that the
  catch would ignore an interrupt, under its own heading. What is reported, and when, is the same. A
  saved baseline with the old text needs to be written again for these findings.
- **An object pool guarded by a `ReentrantLock` no longer reads as raced (#1723).** A field or array
  read and written under one `java.util.concurrent` lock now hands its object over, as it already did
  under `synchronized`. Alibaba Druid's `DruidConnectionHolder.useCount` was reported this way. Taking
  the object under another lock or no lock, or using it after giving it back, is still reported.
- **A value built inside `computeIfAbsent` and then read by every thread no longer reads as raced (#1755,
  #1817).** One thread fills a list while it builds a value, puts the value in a `ConcurrentHashMap`,
  and then reads the list itself. Other threads get the value from the map and read the list too. The
  map makes sure they see the finished list, but the detectors that track which threads use an object
  (`SharedCollectionDetector`, `AtomicityValidator` and about 35 others) only checked whether a reader came after the builder's latest use, which was a read. They now also
  check whether it came after the latest write: if so, only reads overlap, and reads cannot race. A
  write that overlaps those reads is still reported. This removes the list reports in Pebble's template
  cache and Thymeleaf's attribute list.
- **A helper that runs inside its caller's `synchronized` block no longer reads as raced (#1754).**
  With `fields=true`, the agent only watched object hand-offs in methods that visibly lock. A
  helper in another class that takes or returns a pooled object inside its caller's `synchronized`
  block has no visible lock, so `AtomicityValidator` reported correct code. Every plain reference
  field load now gets the hand-off call. It returns at once under no lock; on a BCrypt hash, a loop of
  such loads, it cost about 5%. Array elements are still watched only where a lock is visible.
- **A busy pool under one lock no longer reads as raced (#1753).** A lock remembered only its last
  four put-backs, so in a pool of more than four objects, an object taken again after other
  put-backs had no hand-off to find, and `AtomicityValidator` reported correct code. An object now
  keeps its own put-back once it leaves that window. Seen on Apache HttpClient 4.5.14's connection
  pool, which is now silent.
- **A pool kept in a plain list or map under one lock no longer reads as raced (#1752).** With the agent,
  an object put into an `ArrayList`, `LinkedList` or `HashMap` under a lock and taken out under the
  same lock now counts as handed over, as #1723 did for fields and arrays. The agent now also sees
  `List.remove(int)` and `List.add(int, E)`, and a plain `ArrayDeque` or `LinkedList` used as a queue
  under a lock works the same way. Taking the object under another lock or no lock, or using it
  after giving it back, is still reported. This also clears the holder pool of #747: a pool that hands
  out a wrapper around a `MessageDigest` under its monitor no longer needs
  `AsyncTestContext.ownershipTaken` to stay silent.
- **An object whose `toString()` returns `null` or throws no longer breaks a detector (#1704).**
  `NonAtomicConcurrentMapUpdateDetector` was skipped for the whole run on such a map key (seen on
  Apache Derby) while the test passed. `ConcurrentMapComputeRecursionDetector`,
  `LazyCollectionMisuseDetector`, `LazyConstantMisuseDetector` and
  `CompletableFutureCompletionRaceDetector` failed on such objects too, the first three inside the
  caller's own code. The report now names the object by its class.
- **`SharedCollectionDetector` no longer reports two thread-safe shapes.** A class that extends a
  `java.util.concurrent` collection (#1685, gRPC's `ThreadlessExecutor`), and a
  `Collections.newSetFromMap` set over a concurrent or synchronized map (#1690, Hibernate
  Validator). A subclass of `ArrayList` and a set over a `HashMap` are still reported.
- **`SpuriousWakeupDetector` no longer reports a correct wait loop that ends with its deadline check
  (#1725).** `if (done) return; for (;;) { wait(t); if (done) return; if (late) return; }`, as in Apache
  MINA SSHD's `DefaultSshFuture.await0`, was reported as a wait outside a loop. Swapping the two
  checks made it silent. The agent now sees that `done` is read before the first wait and after each
  one. A wait behind an `if` in an unrelated loop is still reported.
- **`CompletableFutureCompletionLeakDetector` no longer reports futures nobody can be stuck on (#1735).**
  Code that builds a future, loses `putIfAbsent` and drops it was reported once per drop: 31,790 times
  in one clean Jdbi run. A future the agent saw being built is now reported only when something waits
  for it, or when the method that built it returns it (#1741).
- **A new baseline file tells `slot1` from `slot2` (#1580, contract step).** It is written in format
  version 3, which 1.15.0 already reads. An entry for a race on `slot1` used to accept a new race on
  `slot2`. An existing file keeps its version and accepts what it accepted before; delete it and
  record again to move it. Releases before 1.15.0 refuse a version-3 file. Version 3 also no longer
  keeps repeat counts (`(x3)`) and JVM-assigned numbers (`$Proxy12`, `$$Lambda$14`), which would have
  made the same finding read differently on the next run.

### Tests

- **`ControlledScheduleLockTest` no longer fails on one round that fell back for a real hold (#2048).** The
  three stale-hold tests required every one of 20 rounds to grant without a fallback. A worker that blocks for a
  moment while it holds the lock, before it reaches its wait, is escaped by `watch()` still holding it, and the
  grant to its peer is then a correct fallback. That reproduces the one CI failure's signature exactly (seed 1,
  `steps=4 switches=1 escapes=1 fallbacks=1`). The tests now allow one such round: with `releasingForWait`
  switched off, 16 of 20 rounds fall back and both wait tests still fail.

- **`OperationHistory` is shown to catch two library bugs that no detector reports (#1718).** MyBatis'
  second-level cache keeps an old row after a newer write, and nimbus-jose-jwt's key cache answers
  from a fetch older than the lookup. With the bad timing forced, each was reported in 20 of 20 runs,
  and the same code without the cache in none.
- **Three confirmed third-party defects are pinned in the corpus eval (#1707).** JGroups'
  `NAKACK2.num_messages_sent` (`AtomicityValidator` must name the field) and MINA's
  `TextLineEncoder` (`SharedCharsetCoderDetector`) are agent pairs; DataSketches' `compact()` is a
  recorded miss in `LibraryDefectKnownMissTest`, which fails when a detector starts to report it.

## [1.15.0] - 2026-12-01

> **The first release on Maven Central since 1.14.3.** 1.14.4 was tagged, but Central refused its
> deployment once the organization's monthly release limit was reached (#1391), so no 1.14.4
> artifact can be resolved and 1.14.4 is marked yanked. Everything under 1.14.4 below ships in
> 1.15.0. Upgrading from 1.14.3: read the 1.14.4 Upgrading section as well. The japicmp baseline
> stays 1.14.3, the newest version on Central.

### Upgrading

1.15.0 is a minor release. Besides the 1.14.4 changes, these can turn a green build red, on a
real defect:

- With the agent and `collections=true`, one `Iterator` stepped by several threads is reported
  (#1309), and so is a check followed by a `poll()` whose result is dereferenced without a null
  test (#1278).
- With the agent, the accesses of a `java.util.Timer` task (#1351) and of the lambdas of a parallel
  pipeline ended by `spliterator()` (#1240) are attributed to the run, so a race inside them is no
  longer dropped.
- With `fields=true`, a lost update between two coroutines across a suspension is reported (#1007).

These change a result or the shape of a report:

- A failed assumption in an `@AsyncTest` body or invocation hook aborts the test instead of failing
  it (#1578).
- A blind write moves from `AtomicityReport.totcouRaces` to the new `unorderedWrites` (structured
  kind `unorderedWrites`, #1300). Code that reads the old list for these findings must read the
  new one.
- Baseline files in format version 3 are read; the writer still writes version 2, so an existing
  baseline keeps its meaning (#1580).

Most Fixed entries below go the other way: false positives on correct code that are gone.

### Added

- **A lost update between coroutines across a suspension is reported (#1007).** With
  `fields=true`, the agent weaves the one call in kotlin stdlib that runs every coroutine step
  (`BaseContinuationImpl.resumeWith` calling `invokeSuspend`) and so knows which coroutine each
  recorded field access is made in. `AtomicityValidator` reports a coroutine that read a field,
  suspended, and wrote it after another coroutine wrote it in between, the race two coroutines on
  one `runBlocking` event loop or single-threaded dispatcher make and that every thread-keyed rule
  saw as one owner. A `Mutex` held across the suspension, and one coroutine updating its own state
  across dispatcher threads, stay silent. Measured in `consumer-fixture-langs/kotlin` with real
  kotlinx 1.11: the lost update was unreported before and is reported after, both twins silent.

### Changed

- **Blind writes are reported as what they are (#1300).** A plain field several threads write in
  one round with no lock and no order between the stores, and nobody reads, is now listed under
  `AtomicityValidator`'s new "Unordered writes" section (`AtomicityReport.unorderedWrites`,
  structured kind `unorderedWrites`) instead of as a "check/use window" in `totcouRaces`: with
  no read there is no check and no use. The finding and its severity are unchanged; a field that is
  also read keeps its TOCTOU line.

### Fixed

- **A Kotlin `Mutex.tryLock` in a non-suspend helper names its coroutine (#1236).** The agent names
  the coroutine behind a `tryLock` from the continuation of the function the call is written in,
  and an ordinary function a coroutine calls has none, so `fun takeIfFree(m: Mutex) = m.tryLock()`
  followed by a relock of the same mutex by that coroutine hung with nothing reported. With
  `fields=true`, `AgentCoroutineHooks.coroutineStep` (which runs every coroutine step) now also marks
  the running continuation on the thread, and the `tryLock` and `select` watches fall back on it when
  the call site has none. `KotlinMutexReentrancyAfterHelperTryLockTest` in
  `consumer-fixture-langs/kotlin` pins both directions in its `coroutine-fields` execution: the
  relock after a helper's `tryLock` is reported (silent before), and a lock after the helper's
  `tryLock` was released is not. Without `fields=true` nothing changes.

- **A parallel pipeline ended by `spliterator()` lends its lambdas the run (#1240).** Its lambdas ran
  on the common pool's workers unattributed, so a race inside them was dropped. The four woven
  `spliterator()` forms now return a spliterator whose `tryAdvance`, `forEachRemaining` and
  `trySplit`, and those of every split, lend the woven stages a fresh operation and join it, as
  `iterator()` does since #1172; the action is ordered after the helpers before each element reaches
  it, since it runs inside the call. A split's traversal may run on another thread, and two at once
  would share one lent operation that orders the helpers after only the first caller, so while
  calls on one pipeline overlap the stages are lent to nobody: a miss, never a false race. Four new
  `AgentParallelStreamHooksTest` tests (two failed before the action joined and `trySplit` lent).

- **A `java.util.Timer` task's accesses are attributed to the run that scheduled it (#1351).** A
  timer runs its tasks on a thread the JDK starts in the `Timer` constructor, which no woven call
  hands a task to, so the thread's accesses were dropped and shared state a timer task updates
  with no lock drew no finding (two misses in the probe batch of #1348). A task cannot be wrapped
  the way an executor's is, so the six woven `Timer.schedule` and `scheduleAtFixedRate` forms
  record the task with the scheduler's clock and a task token, and a new `TimerTaskWeaver`
  brackets the `run()` of each woven `TimerTask` subclass with `timerTaskStarting` and
  `timerTaskEnded`: on a timer thread, for a recorded task, the thread receives the scheduler's
  clock and is attributed to its run until the task returns; a periodic task publishes a fresh
  token for its next run. A `run()` called anywhere else changes nothing. A task class outside
  `includes=` is not woven and stays unattributed. `TimerTaskWeavingEndToEndTest` pins both
  directions (one worker and a timer task bumping a counter: reported unguarded, silent under one
  lock), `TimerTaskHooksTest` the hooks, `TimerTaskWeaverTest` the woven shape.

- **A check, then a `poll()` used without a null test, is reported like a check then `remove()`
  (#1278).** `if (!queue.isEmpty()) queue.poll().run();` relies on the check as `remove()` does:
  when another consumer takes between the two, it uses a job its check never saw, or dereferences
  `null` on the last one. Every woven `poll` after a check was treated as the safe take. The agent
  now reads each class's bytes for its `poll()` calls (`QueuePollAnalysis`): a result that is
  dereferenced and never reaches a null test, a comparison, an `instanceof`, a call argument, a
  return or a store takes a new `Unchecked` twin of the hook (`queuePollUnchecked` for a
  `Queue`-typed call site, `pollUnchecked` for a `BlockingQueue`-typed one), which
  `BlockingQueueDetector` judges as `isEmpty-then-poll`. Every doubt reads as checked, so the
  documented fix stays silent. `UncheckedPollWeavingEndToEndTest` pins both directions through
  both weaver tables, `QueuePollAnalysisTest` the shapes, and the corpus idiom pair
  `idiom_takeOneJob_isEmptyThenCheckedPoll` / `isEmptyThenUncheckedPoll` the same in the lane.

- **A happens-before clock comparison no longer binary-searches per thread (#1643).**
  `HappensBefore.Stamp.covers`, which every release and acquire runs through `join`, looked up each
  of the other stamp's threads with a binary search. Both thread arrays are sorted, so it now walks
  them together once. Same-machine A/B on the H2 2.5.252 probe: the clock frames (`covers`,
  `binarySearch0`, `join`) fell from 2,075 JFR samples (41.7%) to 267 (5.6%). The commons-pool2
  lease probe went from 4.28 s and 4.23 s to 3.41 s and 3.27 s. The H2 probe's wall time stayed at
  about 21.5 s, because it is now bound by `TelemetryEventBuffer.publish` waiting on a full buffer
  (#1658). `HappensBeforeTest` checks `covers` against a per-thread comparison on 20,000 random
  stamp pairs.

- **The same holds for a counter in a field bumped through an updater or a `VarHandle` (#1654).**
  #1611's rule now also judges the increments, decrements and adds of an
  `AtomicIntegerFieldUpdater` and an `AtomicLongFieldUpdater`, and an `int` or `long` instance-field
  `VarHandle` `getAndAdd` in each ordering, which have fed the check-then-update rule since #1275:
  one no read of its method decides takes an `...Unrelated` twin that ends the thread's read of the
  field as a swap and then runs the hook it twins. An updater `get` and a `VarHandle` read now count
  as reads in the taint pass. The atomic arrays never fed this rule, so nothing changes for them.
  `AtomicUpdateVerdictsWeavingTest` reads both directions off woven bytes, and
  `SequenceNumberIncrementWeavingEndToEndTest` now also bumps the counters through two updaters and a
  `VarHandle` (reported before, silent now).

- **An increment no read decides is not the act half of a check-then-act (#1611).** HttpCore 5.5's
  `LaxConnPool` reads its `releaseSeqNum` in `lease` to notice a release that raced it, and bumps it
  with `incrementAndGet()` on every path of `release`. The woven rule of #1249 paired every lease's
  read with the same thread's next bump, so the pool drew hundreds of check-then-update sequences at
  `HIGH`. The agent's taint pass over each class's bytes (#1187) now also judges the arithmetic
  updates on `AtomicInteger` and `AtomicLong` (`incrementAndGet`, `getAndIncrement`, the
  decrements, `addAndGet`, `getAndAdd`): one in a method where no conditional jump or switch tests a
  value an atomic read reached takes a new `...Unrelated` twin hook in `TelemetryRegistry`, which ends
  the thread's pending read as a swap does. A read that decides a branch keeps the old hook, also
  through a helper of the same class that no subclass can replace, whose result now counts as built
  from a read when a read decides one of its branches; `intValue` and `longValue` now count as reads,
  as the weaver already recorded them (#1317). A check made in a caller's frame is not seen, so an
  update it decides no longer fires (#1653). `SequenceNumberIncrementWeavingEndToEndTest` pins the HttpCore shape (reported
  before), `AtomicUpdateVerdictsWeavingTest` and `AtomicStoreTaintAnalysisTest` both directions,
  and the corpus row `idiom_boundedAdmission_checkThenIncrement` keeps firing.

- **A thread that used a synchronized wrapper before its first iteration counts (#1632).** Since
  #1608 an unguarded iteration is reported only when a second thread was seen using the wrapper or
  the map its view locks, but the detector learned about threads only once it tracked the wrapper,
  at its first iteration, check or add. A writer that filled the map earlier in the same one-round
  run was missed, and the iteration read as one thread's. The first two threads to use an
  untracked wrapper or `Hashtable` are now remembered, weakly and for at most 4,096 objects, and
  count once the wrapper is tracked. `AgentSynchronizedIterationHooksTest` pins the case (silent
  before); the confined cases stay silent.

- **A `do`/`while` wait behind an entry guard is a predicate loop (#1605).** cache2k 2.6.1.Final's
  `Entry.waitForProcessing` returns when the entry is not processing and then waits in
  `do { wait(); } while (isProcessing())`, reading the predicate before the first wait and after
  every wakeup. The agent marks a `do`/`while` only when an exit test stands between its head and
  the wait (#707, #1551), so this drew a `SpuriousWakeupDetector` FACT at HIGH naming every worker.
  `CollectionAccessWeaver` now also marks a conditional back-edge when the conditional jump right in
  front of the loop is a guard on the loop's own predicate: it lands on the loop, through
  straight-line code only, on the same condition the back-edge repeats, with a return or throw on
  the path that falls through it (`if (ready) return;`), or it jumps past the whole loop on the
  opposite condition (`if (!ready) { do ... }`). An `if` that falls into the loop either way, a
  guard on another condition, and the unguarded `do`/`while` (#707) stay unmarked and reported.
  `SpuriousWakeupDetector`'s message also names five threads and counts the rest: 1,500 virtual
  workers made one 35,000-character line; the structured finding keeps them all.
  `MissedSignalBackEdgeWeavingTest` pins the three guarded shapes marked, red before, and both
  unguarded twins unmarked; `SpuriousWakeupDetectorTest` pins the cap.

- **A memoizing cache filled on a miss is a prompt, not a verdict (#1604).** With
  `collections=true`, `NonAtomicConcurrentMapUpdateDetector` graded every woven `get`-then-`put` or
  `containsKey`-then-`put` race VERDICT at HIGH ("concurrent callers lose updates"), and the probe
  hunt drew it on plain miss-only caches in 7 clean libraries (Commons JEXL, Joda-Time, XStream,
  fastjson2, EventBus, Hystrix, Commons Logging): `v = cache.get(k); if (v == null) { v =
  compute(k); cache.put(k, v); }`, where the race costs a second computation of an equal value. A
  round whose every pair followed a check that found the key absent, and whose callers all put
  equal values (`Objects.equals`, so a recomputed `Boolean` or `String` counts), is now graded
  PROMPT with wording that names both readings: harmless memoization, or work the check decided
  done twice, which the agent cannot see. Callers each putting their own unequal instance (two
  sessions for one user), a `get` that found a value and put one derived from it, and a
  hand-recorded `recordCheckThenAct` stay VERDICT. The finding still reports, so `failOn` at the
  default `minTrust` still fails on it; `minTrust = VERDICT` now passes it.
  `NonAtomicConcurrentMapUpdateDetectorTest` pins both miss shapes at PROMPT, red before, and the
  unequal-instance, read-modify-write, mixed and hand-recorded rounds at VERDICT;
  `AgentMapCheckThenActHooksTest` still holds its keyed VERDICT.

- **`SharedIteratorDetector` no longer reports an iterator written to be shared (#1602).** Vert.x
  5.2.3's `ConcurrentCyclicSequence` is an `Iterator` whose `next()` advances a final
  `AtomicInteger` over a final array, documented as safe to advance from several threads without
  locking, and `EventBusImpl` drives it on every send; with `collections=true` that was a VERDICT
  at HIGH and failed `failOn = HIGH`. An iterator class outside the JDK with an atomic or volatile
  instance field, and no instance field that is neither final nor volatile, is now excused. A JDK
  iterator is always judged, and so is a custom one with a plain cursor, or with no atomic or
  volatile field at all (a cursor in a final `int[]`). `SharedIteratorDetectorTest` pins the
  atomic and the volatile shapes silent, red before, and the plain, the array and three JDK
  iterators firing.


- **A SARIF location carries its package path (#1593, part).** Reports print a site with its short
  class name, so the site parsed back for SARIF had none and its `uri` was the bare file name, which
  GitHub may not match to a file in the repository. `SiteCapture.Site.render()` now remembers which
  class each short name it printed came from (at most 4,096 names, and none that two packages
  share), and the parser restores it. Whether GitHub accepts a result with an empty `locations`
  array is still to be verified with a real upload. `AsyncTestListenerRegistryTest` pins the
  restored name (red before) and the ambiguous short name staying short.
- **The JSON report and the strict-mode assertion carry no ANSI colour codes (#1586).** #1577
  stripped a severity marker's colour from the JUnit XML file; `JsonReportListener` still kept it in
  each finding's `report` text, which a dashboard shows as escape noise, and `StrictModeListener`
  in its `AssertionError` message, which IDE and CI annotation views show raw. Both now strip it
  with the one helper the XML listener uses. `JsonReportListenerTest` and `StrictModeListenerTest`
  each check a real coloured marker (red before).

- **A detector name in a JUnit XML failure message is escaped once (#1587).**
  `JUnitXmlReportListener` escaped the name into the message and then escaped the whole message
  into the attribute, so `Detector<A>` read `Detector&lt;A&gt;` in a CI dashboard. Only an SPI
  detector whose name holds `&`, `<`, `>` or `"` showed it. `JUnitXmlReportListenerTest` now
  parses the file and checks the message holds the name verbatim (red before).

- **A field managed by an atomic updater or a `VarHandle` is forgotten once, not on every access
  (#1630).** The H2 2.5.252 probe ran about 330 ms per body under the agent and did not finish its
  200 rounds in 300 s. JFR put 73% of the samples in `TelemetryEventBuffer.publish`, producers
  spinning on a full buffer, because the one drain thread spent its time in
  `AtomicityValidator.forgetField`: the telemetry bridge drops every access of such a field and
  forgets the field each time, and each forget scanned the per-instance lock map. A field already
  forgotten, with nothing recorded about it since, now returns at once. The probe runs its 200
  rounds in 24 s. The remaining cost, happens-before clock joins, is
  [#1643](https://github.com/PIsberg/async-test-lib/issues/1643). `ForgetFieldCostTest` pins one
  scan for a thousand repeat forgets (1,001 before) and a field recorded again being forgotten again.

- **A swallowed interrupt on a thread a library started for itself is a prompt, not a fact
  (#1612).** Netty 4.2.21's `HashedWheelTimer$Worker.waitForNextTick` and OkHttp 5.5.1's
  `TaskRunner.awaitTaskToRun` take an interrupt on their own thread as the command to stop, and
  both `InterruptSwallowingDetector` and `InterruptMonitor` reported them at FACT beside the real
  defects the same hunt found, where a caller's flag was lost (Netty's `HashedWheelTimer.start`).
  The handler hook now says whether the thread is one of the run's workers; a handler only a
  non-worker entered is graded PROMPT and worded as a possible stop command, and a location a
  worker entered stays FACT. Both reports now grade each finding. `InterruptSwallowingDetectorTest`
  and `InterruptMonitorTest` pin the two grades and the worker-wins rule; on the Netty timer probe
  `start:372` stays FACT and `waitForNextTick:613` is PROMPT, where main has both at FACT.

- **A map behind `Collections.synchronizedMap` that forwards to a map of its own is guarded by the
  wrapper's mutex (#1610).** XStream 1.4.21's `StringConverter` caches in
  `Collections.synchronizedMap(new WeakCache())`, and `WeakCache` forwards to its own
  `WeakHashMap`. The wrapper enters its mutex inside `java.util`, where nothing is woven, so the
  inner map's writes looked unguarded: "WeakHashMap: write operations from 6 threads ... DATA
  CORRUPTION RISK". A woven call on a `Collections.synchronized*` wrapper now tells
  `SharedCollectionDetector` which mutex its thread is about to enter, and an access recorded while
  the thread really holds that mutex (`Thread.holdsLock`) is recorded with it as a held lock; a
  stale one changes nothing. `SynchronizedWrapperForwardingTest` pins the wrapped map (silent, red
  before) and the same map unwrapped (reported); the probe hunt's E17 control is silent and E18
  stays silent.

- **Guarded writes beside lock-free reads are a visibility risk, not concurrent writes (#1609).**
  OGNL 3.4.17's `HashMapCache` writes its `HashMap` only under `synchronized (cache)` and reads it
  first without the lock. `SharedCollectionDetector` reported "write operations from 5 threads ...
  DATA CORRUPTION RISK", because any unguarded access, a read included, put more than one writer
  in that category. It now keeps the locks every write of a round held, and reports concurrent
  writes only when some round's writers shared none; guarded writers beside unguarded readers get
  the visibility finding whatever their number. `SharedCollectionDetectorTest` pins OGNL's shape
  (red before), the unguarded-writers twin (still concurrent writes) and the all-locked shape
  (silent); the probe hunt's E15 control now reads "VISIBILITY RISK" and E16 stays silent.

- **A thread's run of reads of one object keeps only its first and its latest read (#1629).** After
  #1620 the Commons VFS `ram://` probe still ran out of heap at `-Xmx1g`, after 5:07: reads that
  differed only in their ordering clock were all kept (9.1 million records at 262 s).
  `AtomicityValidator` now lets a read that agrees with its thread's previous reads of the same
  object in that round, in everything but the clock and with no write between, take the place of
  the run's previous latest read once the run has a first. The clock only grows, so a write before
  the run that a middle read does not know of is unknown to the first too, and a write after it
  that knows the latest knows the middle ones. The probe no longer runs out of memory (6.5 million
  records at 220 s); it ends on its 300 s budget instead, at 233 of 300 rounds. What still grows is
  one record per thread, round and object read, which
  [#1637](https://github.com/PIsberg/async-test-lib/issues/1637) tracks.
  `AtomicityValidatorRetentionTest` pins a 1,000-read run kept as two reads (1,001 before) and a race
  between a moving-clock run and a write still reported.

- **A handler that keeps an `InterruptedException` and restores or rethrows it after cleanup is no
  longer reported as swallowing it (#1606).** tomcat-jdbc 11.0.29's `FairBlockingQueue.poll` stores
  the exception in a local, finishes under its lock, and then calls `interrupt()` or throws it
  inside `if (null != interruptedException)`; `InterruptSwallowingDetector` and `InterruptMonitor`
  reported it at FACT, as the probe hunt's E20 control did. `InterruptHandlerWeaver`'s path walk
  only knew which `int` locals held a non-zero constant, so it also followed the branch where the
  local is null, which no path from the handler can take, to a return. It now treats the local the
  handler stores the exception in, and a copy of it (javac goes through a temporary), as non-null,
  so an `IFNULL` or `IFNONNULL` on it takes one branch. `InterruptHandlerWeaverTest` pins the
  stored-then-restored-or-rethrown shape (silent, red before) and the stored-then-logged twin
  (still named). E20 is silent on this build and still reported on main.

- **A loop around a wait helper a subclass inherits is a wait loop again (#1607).** commons-pool2
  2.13.1's `GenericObjectPool.create(Duration)` loops `while (create == null)` around
  `wait(makeObjectCountLock, remaining)`, which `BaseGenericObjectPool` declares and the bytecode
  calls under `GenericObjectPool`'s name; `SpuriousWakeupDetector` reported it at FACT as a wait
  outside any loop. The weaver read a call on the class's own name as a call to a method the class
  declares, so a method that waited only through such a helper was not known to wait, and the
  subclass, which the JVM always defines before its superclass, was never woven again: under
  `-javaagent` the transformer cannot retransform. Now a call to a method the class does not declare
  is resolved through its supertypes, a subclass woven first is handed over to be woven again once
  the superclass registers, and the weaver reads the declaring superclass's class file through the
  woven class's loader when no woven class has registered it yet. `InheritedWaitHelperWeavingTest`
  covers the three paths and the twins (an `if` around the helper, and a loop around an inherited
  helper that never waits, stay unmarked); each new case was red before. The pool2 probe no longer
  reports the wait on this build and still does on main, in back-to-back runs.

- **A synchronized wrapper only one thread used is no longer reported for being iterated without
  its lock (#1608).** Typesafe Config 1.4.10 copies `System.getProperties()` under the right lock
  and then walks its private copy without one; `ConfigFactory.load()` from 6 threads drew 12 FACT
  findings, one per load's copy, and the probe hunt's E27 control (each body iterating its own
  `Properties`) fired the same way. Under the agent, `SynchronizedCollectionIterationDetector`
  now records which threads use each wrapper it tracks and the map its views lock: an iteration,
  a `contains`, an `add`, and any woven call on a `Collections.synchronized*` wrapper or a
  `Hashtable`. An unguarded iteration is reported only when a thread other than the iterating one
  was seen. A thread that used the wrapper only before its first iteration is not seen, which can
  hide a race in a one-round run ([#1632](https://github.com/PIsberg/async-test-lib/issues/1632)). A wrapper a test declares with `recordWrapperCreated` is reported
  as before. `AgentSynchronizedIterationHooksTest` pins the confined list and map view (silent, red
  before) and a view iterated while another thread writes its map (reported); E27 is silent and
  E25 still silent on the probe build.

- **A shared object read again and again no longer costs one atomicity record per read, and a
  collection one thread used and dropped no longer keeps a state (#1620).** Re-running the
  Commons VFS 2.10.0 `ram://` probe from #1595 showed it still ran out of heap at `-Xmx1g`
  after 1:34, with 10.6 million `AtomicityValidator` records (847 MB) at 113 s. They belonged
  to objects that stay alive and shared, `VFS.uriStyle` alone read 2.1 million times, which
  #1595's release of collected owners cannot reach; after 90 rounds 3.9 of 5.6 million records
  were exact repeats. `AtomicityValidator` now skips a read that repeats, in every recorded
  respect (thread, round, locks, phase, generation and ordering clock), one of the same thread's
  among the last 16 records of the field, with no write to that object between: it is ordered,
  guarded and excused against every write like the read it repeats, and the rules count threads,
  not accesses. `SharedCollectionDetector` lets go of a collected collection's state when no
  round saw two writers on it or a writer beside a reader, and counts it on one activity line.
  The probe now lasts 5:07 before the same error: reads that differ only in their clock still
  pile up, which [#1629](https://github.com/PIsberg/async-test-lib/issues/1629) tracks; the H2
  probe's time per body, about 330 ms, is [#1630](https://github.com/PIsberg/async-test-lib/issues/1630).
  `AtomicityValidatorRetentionTest` and `SharedCollectionDetectorTest` pin both, and a race
  between a thread's 500 repeated reads and another's write is still reported.

- **An object handed over through a pool array under its monitor is no longer reported as written
  concurrently (#1596).** greenrobot EventBus 3.3.1's `FIND_STATE_POOL` drew AtomicityValidator
  and SharedCollectionDetector findings on its pooled `FindState`, and the same shape explains
  signals on Apache Velocity's `SimplePool`: each owner takes the object from an array under the
  array's monitor, the monitor the last owner put it back under, so every write of the last owner
  precedes the next. #1247 made that hand-off an edge through a field; a pool keeps its objects in
  an array, which compiles to `AASTORE` and `AALOAD`, and those were not woven for it. With
  `fields=true`, a reference element store in a `synchronized` method, or after a
  `synchronized` block has begun in its method, now releases what the thread did to a load of an
  element of the same array under the same lock that returns that very object, through the new
  `TelemetryRegistry.guardedElementStore` and `guardedElementLoad` hooks. Stack-neutral, so the
  store and the load are unchanged and `arrays=true`'s own weaving of them still applies. An
  object used again after it went back to the pool, and an element read with no monitor held, still
  report. `GuardedArrayHandOffWeavingTest` failed on its positive case before and passes after,
  with both twins firing throughout; `PooledHandOffAsyncTest` runs the issue's reproduction under
  `@AsyncTest` with every detector on and was red before; both go red with the weaving disabled.
  Two corpus idiom rows pin the pool and its use-after-return twin.

- **A non-daemon thread the test stops in `@AfterEach` is no longer a daemon-hygiene finding
  (#1601).** `DaemonThreadHygieneDetector` judged threads at analysis, which runs before JUnit calls
  `@AfterEach`, so every non-daemon worker of a fixture-owned pool or timer that teardown stops was
  a VERDICT at MEDIUM ("non-daemon and still alive at analysis time") and failed `failOn = MEDIUM`.
  The issue measured 8 findings on Jetty 12.1.15's `QueuedThreadPool` with 0 threads alive after
  `stop()`, and the same on Netty 4.2.21's `HashedWheelTimer`. The finding now waits on the path
  #1576 built for `ThreadLeakDetector`: held while JUnit's teardown is to follow, judged again by
  `ConcurrencyRunner.afterTeardown` after up to 200 ms for the thread to finish, and gated then.
  `AsyncTestRunner.run` has no teardown and keeps judging at analysis. Both detectors' held lists
  are now replaced, not appended to, by each analysis, so analysing twice while holding no longer
  reports a thread twice. `DaemonThreadStoppedInTeardownTest` (stopped in `@AfterEach`: silent and
  passing under `failOn = MEDIUM`; never stopped: reported, and failing the gate) was red on the
  silent case before, and `ThreadStoppedInTeardownWeavingTest` now runs the woven path under
  `failOn = MEDIUM` with this detector on; both go red with the runner's hold disabled.

- **`ABAProblemDetector` no longer reports a VERDICT on an enum state machine whose constants have
  bodies (#1600).** ConcurrentLinkedHashMap 1.4.2's `drainStatus`, an `AtomicReference` holding an
  enum whose constants override a method, drew `CAS succeeded despite ABA (expected PROCESSING, set to
  IDLE)` at HIGH under the agent on correct code. Two defects had to meet. Such a constant's class is an
  anonymous subclass, for which `Class.isEnum()` is false, so it was judged able to carry state; it is
  now a value like any enum constant. And a worker's own `set`, `lazySet`, `setRelease` or
  `getAndSet` left its earlier read standing, so its later `compareAndSet` was judged against a read
  its own stores had superseded; a thread's own store now retires its read. `AbaEnumDrainStatusWeavingTest`
  runs the state machine woven on 6 threads: silent now, and with both fixes reverted it reports the
  issue's exact finding. A real A-B-A through the same woven calls is still reported
  (`AbaAgentFeedWeavingTest`, `AbaSlotFeedWeavingTest`).

- **Objects a body makes and drops on one thread no longer stay in the detectors (#1595).** Under
  the agent, every woven access to a fresh object kept a record, a per-instance state and, through
  `SelfGuard`'s hand-off counters, the object itself, to the end of the run. The issue's body (2,000
  short-lived holders and `StringBuilder`s per call, 6 threads, 300 rounds) ran the test JVM out of
  heap at `-Xmx512m` and at `-Xmx3g`; the same shape hits parsers, file systems and ORMs under
  test (Commons VFS, H2). A histogram at round 140 showed 4.3 million access records, 2.15 million
  `BuilderState`s and 2.15 million live `StringBuilder`s. Now `SelfGuard`'s hand-off counters
  hold their instances weakly; `AbstractInstanceDetector` lets go of a collected instance's state
  when the detector says nothing is left in it (`StringBuilderDetector`: one writer, no error, no
  finding, counted on one activity line); and `AtomicityValidator` lets go of a collected owner's
  records, per-instance lock state, publication state and takers when no round saw two threads on
  it, at the next round's start or once 8,192 are pending. Anything that could still be part of a
  finding stays, and a finding outlives its object. `ConfinedChurnRetentionTest` runs the issue's
  body for 150 rounds in a child JVM at `-Xmx256m`: it finishes in about 20 s, and with the
  releases disabled it dies with `OutOfMemoryError: Java heap space`. `AtomicityValidatorRetentionTest`
  and `StringBuilderDetectorTest` pin each release and that a raced object keeps its finding.

- **The agent no longer calls `peek()` on a queue whose `isEmpty()` it weaves, unless the queue is
  the JDK's (#1598).** With `collections=true`, on by default under the runtime self-attach, a woven
  `Queue.isEmpty()` on a non-empty `BlockingQueue` also called `peek()` to note the head for the
  check-then-act rule (#1249), a call the user's code never made. tomcat-jdbc 11.0.29's
  `FairBlockingQueue`, its pool's default idle queue, documents `peek()` as unsupported, so
  `DataSource.getConnection()` threw `UnsupportedOperationException` under the agent (15 borrows in
  the issue's 200-round pool probe). The head is now read only from a JDK queue; another queue's
  `isEmpty` notes no check, so a check-then-act through `isEmpty` on it is no longer judged.
  `AgentQueueCheckThenActHooksTest.isEmptyNeverCallsAPeekTheUserDidNot` was red with that
  exception and now passes, with `peek()` called 0 times; the JDK-queue cases beside it still
  report and stay silent as before.

- **A SARIF result carries the site its report printed (#1582).** Every `Violation` a listener or
  `AsyncFindings` received was built with no sites, so `SarifFormatter` wrote `"locations": []`
  for every result, though GitHub's SARIF reference lists `locations` as required and the race
  report names the line it was first written at. The `Violation` now carries the frames the report
  printed (`Class.method(File.java:42)`), distinct, in report order, at most ten, with this
  library's and the JDK's left out. A report that printed no frame still gives an empty
  `locations` array; what GitHub does with one is not verified with an upload, and a site printed
  with a short class name gives a `uri` of the file name alone (#1593). `SarifRealReportTest` runs
  a real race finding to a located SARIF result, and two `AsyncTestListenerRegistryTest` cases pin
  what is and is not taken; all were red before.

- **Report listeners in several test classes write one complete file (#1581).** Each
  `JUnitXmlReportListener` and `JsonReportListener` had its own findings list and shutdown hook, and
  all of them wrote the same path, so with the documented `@BeforeAll` registration in two classes
  the last hook to run won: the issue measured a file with 1 finding where the first listener held 3.
  Every listener for one file now shares one sink, JVM-wide, with one shutdown hook; a finding the
  registry delivers to two listeners for the file is written once, and the same text handed twice to
  one listener is still two findings. `flush()` still writes once, now for every listener of the
  file, so with listeners in several classes the docs say to leave it to the shutdown hook.
  `JUnitXmlReportListenerTest` pins the shared report, the repeated finding and separate
  directories, and `JUnitXmlRealReportTest` the dedup through the real registry; the shared-report
  case was red before, and removing the dedup turned it red again (4 findings for 3).

- **Baseline files can tell `slot1` from `slot2`: format version 3 is read (#1580, expand step).**
  A baseline fingerprint turns every run of digits into `#`, the ones inside a name too, so an entry
  recorded for a race on `slot1` also accepted a new race on `slot2` (`lock1`/`lock2`,
  `field1`/`field2`). Version 3 keeps the line shape and changes only the fingerprint: a digit
  run directly after a letter, a digit, `_` or `$` is kept, and counts, ids and line numbers
  (`Thread-7`, `Foo.java:42`, `# threads`) still become `#`. This release reads version 3
  (`Baseline.fingerprintsOf`, `fingerprintOf`, new) and still writes version 2, as the
  expand-contract rule in docs/SUPPORT_POLICY.md asks; update mode appends to a version-3 file in
  version 3. A version-2 file means what it meant, so upgrading changes no verdict. The writer
  moves to version 3 in a later release, which #1580 stays open for.
  `BaselineTest.aVersionThreeEntryForSlot1DoesNotAcceptSlot2` (red before: a version-3 file was
  refused) and `aVersionTwoFileKeepsItsMeaning` pin both versions.

- **`StrictModeListener` no longer cuts report delivery short or replaces a run's own failure
  (#1579).** Its `AssertionError` left the loop that delivers a run's reports, so listeners
  registered after it got nothing, and only the first detector's report reached anyone: with the
  documented `JUnitXmlReportListener` beside it, the XML held 1 finding of 2, or none in the other
  order. On a failed run the strict error replaced the body's own exception, and on a timed-out run
  the timeout error. The runner now holds a listener's `AssertionError` while it delivers a run's
  reports (`AsyncTestListenerRegistry.holdListenerAssertions`, internal), then throws it once:
  the first with the rest suppressed on a passing run, suppressed on the `failOn` gate's error when
  the gate trips, and suppressed on the run's own failure, timeout or abort otherwise. A direct
  `fireDetectorReport` call outside a run still throws at once. `StrictModeDeliveryTest` pins
  delivery with a listener on each side, a failing body and a timed-out body, all three red before;
  `AsyncTestListenerRegistryTest` pins the hold, its absence and nesting.

- **A failed assumption in an `@AsyncTest` aborts the test instead of failing it (#1578).**
  `Assumptions.assumeTrue(false)` in a body made each worker's `TestAbortedException` one more
  failure, wrapped in `AssertionError: 2 concurrent thread(s) failed`, so a test guarded by
  `assumeTrue(isLinux())` went red on the machines the assumption was written for. A round whose
  every failure is an abort now rethrows it unwrapped and JUnit reports the test as aborted; one
  that mixes an abort with a real failure still fails. An assumption in a
  `@BeforeEachInvocation` or `@AfterEachInvocation` hook, which the runner wrapped in a
  `RuntimeException`, aborts too. An aborted run prints no replay seed and fires no
  `onTestFailed`; findings from earlier rounds are printed report-only. `AsyncTestRunner.run`
  throws the same `TestAbortedException`. `AssumptionAbortsTest` pins the body, the hook, the
  mixed round, the listener and the programmatic runner; three of its cases were red before.

- **`JUnitXmlReportListener` writes a file an XML parser accepts (#1577).** A severity marker is
  printed in ANSI colour, and its ESC character is not legal XML 1.0 anywhere, CDATA included, so
  any report carrying one (`RaceConditionDetector`'s among 18 detectors) made the whole file
  unparseable: `An invalid XML character (Unicode: 0x1b) was found in the CDATA section`. The
  listener now strips ANSI SGR sequences and writes every character XML does not allow, in the
  report text and in the attributes, as U+FFFD; tab, newline and characters outside the BMP are
  kept. `JUnitXmlRealReportTest` runs a real race finding through the listener and parses the
  file, and failed with that message before the change; `JUnitXmlReportListenerTest` adds a
  coloured marker with a control character, and a control character in a detector name.

- **A thread the test stops in `@AfterEach` is no longer reported as a leak (#1576).** With the
  agent attached every woven `Thread.start` in a body is recorded, and `ThreadLeakDetector`
  reported each thread still alive at analysis, which runs before the test class's `@AfterEach`.
  A worker of a fixture-owned pool started from the body and stopped in teardown was therefore a
  VERDICT leak at HIGH and failed a correct test under `failOn = HIGH` (`THREAD_LEAKS` is in
  the default ESSENTIALS preset); the issue measured it on Jetty's `QueuedThreadPool` too. The
  "still alive" verdict now waits for `@AfterEach` on the path #996 built for executors
  (`ConcurrencyRunner.afterTeardown`), is judged again after up to 200 ms for the thread to
  finish, keeps its VERDICT grade, and is gated then when the run passed its own gate.
  `ThreadStoppedInTeardownTest` pins both directions and the gate,
  `ThreadStoppedInTeardownWeavingTest` the woven path, and both went red with the hold disabled.
  `AsyncTestRunner.run` has no teardown and keeps today's timing.

- **The coroutine lost-update rule no longer reports kotlinx's own event-loop clock (#1574).**
  With `fields=true` and kotlinx in `includes=`, two coroutines that only `delay` drew a
  PROMPT lost update on `EventLoopImplBase$DelayedTaskQueue.timeNow`: kotlinx reads and stores
  it only inside `synchronized` on the queue, and a later step's first access stores a fresh
  clock value. The thread-based rules excuse a field whose conflicting accesses all hold one lock,
  and the coroutine rule (#1007) now does the same: a read, a later write and every other
  coroutine's write between them that all held the field owner's monitor, sampled with
  `Thread.holdsLock` on the coroutine's thread, are not reported. Like the thread-based excuse it
  judges each pair, so a read-modify-write split by a suspension with both halves locked
  separately is excused too. `AtomicityValidatorCoroutineTest` pins the excuse and its two
  twins (an unlocked read, an unlocked foreign write); the Kotlin fixture's new
  `twoCoroutinesOnlyDelay` drew two `timeNow` findings before the change and none after, and
  `LostBox.n` is still reported.

- **The agent weaves kotlinc's generic value classes under `-javaagent` (#1467).** `premain` let
  Byte Buddy rebase each woven class, which describes every method generically before any visitor
  runs. kotlinc gives a generic value class static `-impl` methods whose signatures name the
  class's own type variable, which Byte Buddy cannot resolve from a static method, so the class
  failed with `Cannot resolve S` and was left unwoven: kotlinx.coroutines'
  `internal.SegmentOrClosed` under `fields=true` with kotlinx in `includes=`. Every weaver is
  a visitor and none intercepts or adds a method, so `premain` now decorates instead
  (`TypeStrategy.Default.DECORATE`); a dynamic attach already redefined and was not affected.
  `PremainValueClassWeavingTest` loads a class of that shape through `premain` and failed with
  the same message before the change; `AgentmainValueClassWeavingTest` pins the dynamic attach.
  The Kotlin consumer fixture's `coroutine-fields` run now prints no `Failed to instrument`.

- **Coroutine steps are marked where kotlin stdlib is a named module (#1468).** With
  `fields=true` the agent routes `BaseContinuationImpl.resumeWith`'s `invokeSuspend` call
  through a hook that names the running coroutine, so `AtomicityValidator` can report a lost
  update between two coroutines on one thread (#1007). The hook opens the protected
  `invokeSuspend`, which `kotlin.stdlib` on a module path does not allow, so the agent left the
  class unwoven there and such a lost update went unreported. It now gives the module a read edge to
  the library and opens `kotlin.coroutines.jvm.internal` to the library's module alone, and weaves
  only when both are in place: weaving without the opening, tried as a break-check, failed every
  step with `InaccessibleObjectException`. `NamedModuleCoroutineStepTest` runs a step through an
  explicit stdlib-shaped module built in the test; it failed before the change.

- **`LockOrderValidator` treats a writer that downgraded to its read lock as a reader (#1510).**
  Each hold carries a mode since #1496, and a re-entered hold that was ever exclusive stayed
  exclusive. A downgrade, write lock then read lock then the write lock released, left the thread
  holding only the read lock under an exclusive mark, so another reader's inverted nesting under the
  same lock was kept apart and missed. Holds now count their exclusive acquisitions, a release can
  say which side it gave back (`recordLockRelease(lock, shared)`, new), and the agent's unlock hook
  passes the view's mode. The one-argument release keeps a hold exclusive while it can be.
  `LockOrderValidatorTest` and `LockDowngradeHookTest` were red with the release mode ignored;
  a writer that also reads and releases the read side is still a writer.

- **A timeout's thread dump no longer claims a deadlock it did not find (#1491).** The dump printed
  `CRITICAL: Application threads are deadlocked` before asking the JVM, so every timed-out run
  opened its dump that way, a slow but correct body included, and contradicted both the run's
  timeout headline and the dump's own "No circular deadlocks detected". The CRITICAL line now appears
  only when `findDeadlockedThreads()` reports a cycle. `DeadlockDetector.printThreadDump()` is also
  split into the sections it prints, under a new test that pins its output for both cases.
- **`LockLeakDetector` times a re-entered hold as one hold (#1505).** Re-entering a `ReentrantLock`
  overwrote the outer acquire's start time, so a lock held for seconds across a re-entry read
  `max hold: 0ms` and never drew the long-hold finding. A hold is now timed from the outermost
  acquire to the release that ends it. `analyze()` is also split into one lock's checks.
- **`OperationHistory.assertLinearizableForAllScenarios` no longer passes what it did not check
  (#1493).** A scenario whose run threw (the object crashed or hung, or the licence gate refused
  the run) and one the search could not decide both counted as linearizable, and a scenario only
  one worker runs was skipped, so `workers = 1` checked nothing. Each now fails, naming the
  scenario and its seed; a lone worker's scenario runs once. The enumeration is also split into its
  steps.
- **`LockOrderValidator` keeps a lock taken back after `Condition.await()` and no longer lets a
  read lock order two readers (#1496).** A `ReentrantLock` reacquired by `await()` was confirmed
  with `Thread.holdsLock`, which cannot see it, and dropped at the next acquisition, so a gate held
  through the wait guarded nothing (a CRITICAL false positive) and a lock held after it nested
  nothing (a missed inversion). And every hold counted as exclusive, so two readers' inverted
  nesting under one `readLock()` was suppressed. Holds are now confirmed by their type and carry
  a mode; a reader still keeps out a writer. New `recordLockAcquisition(lock, blocking, shared)`.
- **A class using a `long` `VarHandle` read-modify-write as a statement loads under `fields=true`
  again (#1494).** The weaver drops the value its hook returns where the call site declared no
  result, and dropped a two-slot `long` with a one-slot `POP`, so such a class failed verification
  with `VerifyError: Bad type on operand stack` as it loaded. It now uses `POP2` for a `long`.
- **A controlled round no longer hangs on a task or thread that escaped, and a timed `Future.get` keeps
  its timeout (#1495, part 2).** A worker waiting for an adopted task or child was held until that
  slot was done, and one that escaped (a task its executor never started, a child blocked before its
  first point) is never done inside the schedule, so the round hung until it timed out. The worker
  now follows it out. And a timed `get` waited for the task like an untimed one, so on every seed
  a get that should have timed out returned the value; it is now a plain scheduling point.
- **A worker interrupted as the controlled schedule hands it the round gives the round back
  (#1495, part 1).** An interrupt that ended its wait for a turn in the same instant `grant()` picked
  it left the round with a worker that never took it, so its peers stalled until that worker's body
  ended, for good when the body waited on a peer, and kept a lock hold the worker never took. The
  turn is now handed on and the hold given back.
- **A pool thread reused across controlled rounds runs each round's tasks under that round's
  schedule (#1495, part 3).** An adopted thread never leaves its round, so a pool thread a woven
  thread factory built in one round carried that round's worker into the next, took itself for a
  caller-runs thread there, and ran the task uncontrolled while the round counted no escape.
- **`Semaphore.acquireUninterruptibly` and `drainPermits` are woven (#1501, part 3).** Neither was
  in the agent's coordination table, so the release that returned such a permit was recorded with
  no acquisition before it. On a thread that had acquired before, `SemaphoreMisuseDetector` read
  that as a HIGH over-release, and the acquire's happens-before edge was missing. Both
  `acquireUninterruptibly` overloads now record what `acquire` records. Permits a drain took are
  held by the draining thread: a release that returns them is no over-release, and since they are
  not counted as acquisitions, a pool drained to close it is no leak. New
  `SemaphoreMisuseDetector.recordDrain`.
- **A new deadlock between unnamed virtual threads is reported after an earlier one, and a parked
  static initializer is the finding of the run it belongs to (#1503).** `DeadlockDetector`
  remembered the virtual-thread cycles present when its scan started by their members' names.
  Unnamed virtual threads are all named `""`, so once one deadlock between two of them leaked in a
  reused JVM, every later one between two others looked preexisting and was not reported, CRITICAL
  silenced. Cycles are now remembered by name and thread id. `StaticInitDeadlockDetector`'s live
  sample walked every thread in the JVM, so under parallel test execution one class's slow or
  deadlocked `<clinit>` was a HIGH finding in every overlapping test. It is now attributed to the
  run whose threads are parked, as `DeadlockDetector`'s cycles are since #1385.
- **`AsyncAssert` reports one exception per failed future, and an interrupted condition stops
  polling (#1502).** `FutureCapture` recorded a failure twice: the completion callback stored the
  `CompletionException` a `supplyAsync` stage wraps its failure in, and `awaitDone` stored the
  unwrapped cause. So `getError()` was one or the other depending on timing, and
  `assertInstanceOf(IllegalStateException.class, capture.getError())` was flaky. The callback now
  records it once, unwrapped, and `isFailed()` waits for completion. `awaitUntil` treated an
  `InterruptedException` from the condition as "not yet true" with its interrupt status already
  cleared, so a worker the round cancelled polled on until the timeout. It now restores the status
  and fails at once.
- **A wait loop that leaves after its deadline test, past the `goto` that closes it, is not a lost
  signal (#1555).** `while (!done) { monitor.wait(t); if (late) return; work(); }` is marked as a
  loop, but the wakeup that ends it leaves by the `return` and never reaches the back-edge call, so
  that last wait was judged as an `if`: 20 HIGH findings in the new `HandledWaitExitWeavingTest`
  body. The weaver now replays each waiting method once into nothing to learn which waits a marked
  back-edge encloses, and puts `AgentMonitorHooks.loopWaitReturned()` right after each, which
  records what the back-edge records. `MissedSignalBackEdgeWeavingTest` counts those calls per
  shape: one in every marked loop, none in the do/while, continue, endless, break and `if` shapes.
  The cost is a second replay of each waiting method when its class is woven.
- **A timed `Object.wait` loop that returns at its deadline is not a lost signal (#1551).** javac
  compiles `while (!done) { monitor.wait(t); if (late) return; }` with the deadline test jumping
  straight back to the loop head, no `goto`, so the weaver never marked the loop and every wait in
  it was judged as an `if`: 40 HIGH findings in `HandledWaitExitWeavingTest`'s new deadline body.
  A conditional back-edge now marks the loop when a conditional jump before the wait leaves past
  the back-edge, which is the `while`'s own exit test; a `do`/`while` has none, and an `if`
  inside one jumps within its body, so `DoWhileMissedSignalWeavingTest` and the mark gates keep
  their findings. `WaitLoopShapesSample.deadlineLoop` pins the mark.
- **A `ConcurrentHashMap` remapping function is ordered after the store it reads (#1540).** A
  `compute`, `computeIfPresent` or `merge` function that read the value it was handed, after
  another thread's `put` of it, read it unordered, so `AtomicityValidator` and
  `RaceConditionDetector` reported correct code. Every woven store to a key now releases the key's
  stand-in lock (`AtomicMapUpdateTokens`), and the function acquires it before it runs. The slot,
  not the value, orders: acquiring the value itself, tried in #1539, let one value stored under
  two keys order a real race away, and `oneValueUnderTwoKeysFires` still fires, five runs of five.
  A map with no stand-in (an overriding subclass, past 4,096 keys) orders nothing this way. The
  cost is a token lookup on each woven store to such a map, and a retained key per stored key up
  to that limit; `RunnerAllocationBudgetTest` stays within its budget.
- **A budget that runs out at a round's start barrier is reported as the timeout it is (#1507).**
  When one worker's `CyclicBarrier` wait ran out before its peer arrived, the peer got a
  `BrokenBarrierException`, both finished before the runner's own wait for the round began, and the
  run failed with "2 concurrent thread(s) failed: TimeoutException, BrokenBarrierException" instead
  of the budget headline. A barrier timeout or break now marks the round as timed out, and the
  timeout message says how many workers never got past the barrier. It flaked
  `RoundTimeoutProgressTest` on CI; `aBudgetThatRunsOutAtTheStartBarrierIsATimeoutNotWorkerFailures`
  reproduces it deterministically through a test-only barrier and was red with that exact message.
- **Every `@AfterEachInvocation` hook runs, a named run keeps its name through a shrink, and an
  interrupted spin-barrier arrival is taken back (#1504).** A throwing after-hook skipped every
  hook after it, and subclass hooks run first, so a subclass teardown that threw left the
  superclass teardown that closes a pool unrun; each hook now runs, and later failures are
  attached as suppressed, as JUnit does for `@AfterEach`. `AsyncTestRunner.run("name", ...)`
  with a failing `OperationHistory.verifiedAgainst` history shrinks the scenario through nested
  runs on the same thread, and each removed the outer run's display name when it ended, so the
  `failOn` gate and the baseline key read `#run`; the runner now saves and restores the name
  and the code-under-test class. `SpinContentionBarrier` (`-Dasync-test.spin-barrier.enabled`)
  kept an interrupted thread's arrival, so the thread's next await was taken for the last one
  and released alone while its peer spun on; the phase and the arrivals now share one
  `AtomicLong`, and an interrupted thread takes its arrival back while its phase is open.
  Each fix has a test that was red before it.
- **A predicate loop that leaves on an interrupt or on a timeout it tests is not a lost signal
  (#1501, part 1).** With the agent attached, `MissedSignalDetector` and
  `ConditionVariableDetector` reported HIGH "SIGNAL LOST" for a correct `while (!done)` loop after
  a signal nobody heard whenever the loop ended without reaching its back-edge: on an
  `InterruptedException` from `wait` or `await`, whose wakeup the hook recorded from a
  `finally`, or on `if (!ready.await(t, unit)) return;`, the shape `ConditionVariableDetector`'s own
  javadoc recommends. An interrupted wait is now dropped unjudged
  (`recordObservedWaitInterrupted`), and the weaver puts `conditionAwaitResultTested` in front of
  the `IFNE` that tests a timed `await` or `awaitUntil`, confirming the loop as a back-edge would
  (`recordObservedTimeoutHandled`). A notify lost in an earlier round no longer counts against an
  observed wait. `HandledWaitExitWeavingTest` was red on the old code with 20 findings for each of
  its three shapes; the `if` twins in `MissedSignalWeavingTest` and `ConditionSignalWeavingTest`
  still fire. `Object.wait(timeout)` has no result to test, so a deadline check after it is still
  read as an `if`.
- **A timed latch await whose timeout the caller reads is not a finding (#1501, part 2).** With the
  agent attached, every `CountDownLatch.await(timeout, unit)` that returned `false` was a CRITICAL
  "await() timed out" in `CountDownLatchDetector` and an await against the latch in
  `LatchMisuseDetector`, so a stop-latch poll such as `while (!stop.await(1, MILLISECONDS))`
  failed the build though it handles every timeout. When the instruction after a timed await is an
  `IFNE`, whose fall-through is the caller's own code for a `false` (`if (!latch.await(..))`, a
  `while (!stop.await(..))` loop), the weaver now puts `awaitResultTested` in front of the jump,
  and the timeout that await recorded is withdrawn. `if (latch.await(..)) { work }` jumps with an
  `IFEQ`, dropping the work on a timeout, and is still reported, as is a result that is popped,
  stored, returned or passed on, so `latch.await(t, unit);` as a statement is still reported, and
  so is Guava's `awaitUninterruptibly`, which returns the result to its caller.
  `CountDownLatchDetector.recordTimeoutHandled` and `LatchMisuseDetector.recordTimedAwaitHandled`
  withdraw one timeout or await each. `HandledLatchTimeoutWeavingTest` was red on the old code
  with the CRITICAL finding.
- **A latch that reached zero is not missing a countDown(), and a permit returned by another thread
  is not an over-release (#1501, parts 2 and 3).** A timed `await` that returned `false` was
  cleared only by a later successful await, so a poll that came too early on a latch that then
  reached zero was a CRITICAL "await() timed out" in `CountDownLatchDetector`. Countdowns the
  agent did not see were a CRITICAL "missing countDown()" in `LatchMisuseDetector` too. Both now
  read the latch: at zero, every countDown() came. And without a registered capacity,
  `SemaphoreMisuseDetector` reported a thread that returned a permit another thread acquired as
  HIGH over-release, because the returning thread held none itself, although the run's
  acquisitions and releases balanced. It now also needs more releases than acquisitions in all.
- **Locked writes after a published set-up are not a race, in `RaceConditionDetector` and in
  `AtomicityValidator`'s owner-aware API (#1500).** `RaceConditionDetector`'s concurrent-writes line
  (default in `Preset.ESSENTIALS`) asked, separately, whether one lock covered every write and
  whether every write pair was ordered. An unlocked set-up published through a latch, followed by
  writers sharing a monitor, failed both, so it was reported though no pair raced. It now reports
  only a pair that shares no lock and is not ordered. `AtomicityValidator.recordFieldAccessOn`
  records the locks it probes at the access, but the per-pair excuses read only the agent's
  fingerprint, which that path leaves empty, so workers updating under the owner's monitor
  followed by a joined unlocked read were reported. The excuses now read the probed locks.
- **A write ordered after concurrent readers takes the instance over instead of sharing it
  (#1499, part 2).** Two threads reading a non-thread-safe instance at once made its round window
  shared, which was not a finding since reads alone cannot race. But a shared window never looked
  for a hand-off again, so a write ordered after both readers, as after a `CyclicBarrier` they
  passed, joined it and was reported by `SharedCollectionDetector` and the other `Shared*`
  detectors. The window now keeps each reader's clock while it has only been read, up to eight
  readers, and an access ordered after all of them starts it again. A reader that reads again
  without being ordered after the write is still reported.
- **`compute`, `computeIfPresent`, `computeIfAbsent` and `merge` on a plain `HashMap` are
  recorded (#1499, part 4).** The four woven calls delegated without recording, so two threads
  running `HashMap.merge` or `computeIfAbsent` at once were invisible to `SharedCollectionDetector`.
  They are now recorded as writes, as `put` is. A remapping function's reads of the value it is
  handed are still unordered after the `put` that stored it; that needs a per-slot release and is
  #1540.
- **A `Phaser` that terminates as its phase completes orders that phase, and a declared take on
  a pool or spawned thread splits the owners (#1499, parts 1 and 3).** When a phaser's last party
  deregistered, or `onAdvance` returned `true`, a waiting party was returned the next phase with
  the termination bit set. The hooks read every negative phase as a forced termination, so
  `awaitAdvance`, `awaitAdvanceInterruptibly` and `arriveAndAwaitAdvance` acquired nothing, and
  a coordinator reading what fork-join workers wrote before `arriveAndDeregister` was reported. A
  termination forced mid-phase, which returns the phase itself, still orders nothing. Separately,
  `ownershipTaken` counted a take only on a worker thread, so a declared or woven checkout from a
  pool on an executor thread, or on a thread a worker started, was no hand-off, and two such
  threads taking a `MessageDigest` in turn were reported as sharing it.
- **Lock views the agent did not see hand out are judged by their lock and mode, and remembering
  a view no longer keeps its lock alive (#1498, part 4).** A `ReentrantReadWriteLock` read or
  write view obtained before the attach, or inside unwoven code, was recorded as an exclusive lock
  of its own. Two writers under the read view then looked guarded by it, and a reader and a writer
  never shared a lock. Such a view now keeps its mode and resolves, through the `Sync` both views
  share, to its owner. `StampedLock.asReadWriteLock()` is woven, so its read view meets the write
  stamps. And the map of remembered views held each owner strongly from its values, which kept
  every woven lock reachable for the life of the JVM. It now holds the owner weakly.
- **Copying fields into a result holder before `StampedLock.validate` keeps the reads validated
  (#1498, part 2).** Any write the thread recorded during an optimistic read ended it and
  delivered the reads made so far as unvalidated. The common `out.x = this.x; out.y = this.y;
  if (!lock.validate(stamp)) ...` was therefore reported in `AtomicityValidator` although the
  validate held. A write now ends the speculation only when it goes to a field of an object the
  speculation has read, the one case where its reads could be reordered against it.
- **An optimistic `StampedLock` read upgraded with `tryConvertToWriteLock` is a read under the
  lock, and a setter under a read lock is not guarded by it (#1498, parts 1 and 3).** The
  conversion hooks never answered the speculation they ended. After `tryConvertToWriteLock` or
  `tryConvertToReadLock` succeeded, the reads before it were delivered unvalidated, a false
  positive in `AtomicityValidator` on the upgrade idiom in `StampedLock`'s own javadoc. After a
  failed conversion, the reads the caller discarded were delivered too. A conversion of an
  optimistic stamp now counts as its `validate`. Separately, the getter and setter path the agent
  weaves with `fields=false` took every access's locks as for a read. Two threads calling a
  setter while holding only a read lock then looked guarded by that read lock. A write now leaves
  shared holds out, as the field path already did.
- **`ConcurrentModificationDetector` judges concurrent mutations per round, and a read lock guards
  no write (#1497).** The finding counted every thread that mutated the collection across the
  whole run and compared one fingerprint of all held locks. So a sequential
  `@AsyncTest(threads = 1, invocations = 2)` on default virtual threads, which gives each round a
  fresh thread, was reported as two threads racing. Writers that shared one lock but nested or
  re-entered another were reported as unguarded. And two writers holding only a read lock looked
  guarded by it. The mutations now have their own per-round, happens-before-aware verdict, the one
  the iteration finding already used, and the report counts the racing round's threads.
- **An adopted thread's first woven call does its own work, and no grant is made while workers come
  back from a rendezvous (#1495, part 4).** A child thread whose first woven call was a join, a
  `Future.get`, a thread start or the entry of a `synchronized` method joined its round and then
  skipped the call itself: the join or get blocked outside the schedule (an escape on some seeds),
  the grandchild ran unadopted beside it with no escape counted, and the monitor it held went
  unrecorded, so a peer's acquire of it was granted and blocked. And after a rendezvous released
  every worker, an adopted task ending or a child thread ending could grant the round to whichever
  worker was back first. The task ending showed this in a new test on every seed. The guard covers
  only that return window: a worker still waiting at the rendezvous does not stop the round being
  handed on, since its peers need turns to reach it.

- **A round's `@AfterEachInvocation` hooks run when its `@BeforeEachInvocation` hook throws
  (#1477).** The before-hooks ran ahead of the round's failure handling, so their exception skipped
  the after-hooks, and a before-hook that opened a resource and then failed left it open, against
  `@AfterEachInvocation`'s own javadoc and JUnit's `@AfterEach` rule. The round now fails with the
  before-hook's exception, starts no worker, and runs its after-hooks. Both annotations' javadoc
  also stops saying a hook "must be non-private": private hooks always ran (#1478).

- **One `Iterator` stepped by several threads is reported (#1309).** With the agent
  (`collections=true`), `Iterator.hasNext`, `next` and `remove` in woven classes, every for-each
  included, record on `SharedIteratorDetector`, as `StringTokenizer` already did. A `hasNext`
  that answers `false` is not recorded: Jackson, Guava and `Collections.emptyIterator()` hand one
  stateless empty iterator to every caller, which the corpus reported at VERDICT until this rule.
  Cost, measured by `IteratorHookAllocationTest`: about 1.1 KB per woven for-each for the
  iterator's detector state, nothing per element. Corpus idiom pair: the shared iterator was silent
  before and fires at VERDICT/HIGH; one per thread stays silent.
- **A `FutureTask` run by `new Thread(group, task, name, stackSize, inheritThreadLocals)` is
  ordered before its `get` (#1442, first part).** The agent hands a new thread's target to the
  library for every `Thread` constructor taking a `Runnable`, but this one put the task five
  slots deep, out of reach of a stack instruction, so `AtomicityValidator` reported the callable's
  writes against the readers that got its result. The woven code now sets the boolean aside
  through a hook, hands the task over, and takes the boolean back, with no local and no branch.
  Measured: corpus idiom row `idiom_futureTask_runByAThreadInheritingNothing` reported PROMPT/HIGH
  before and is silent after; its twin fires. A subclass of an unwoven `Thread` subclass is still
  not handed over (#1442 stays open for it).

- **A static volatile on a package-private base, reached through two public subclasses, is one
  field (#1396).** Where a woven class cannot load the declaring class as a constant, the agent
  hands the field's hooks the subclass the call site named; a write through one subclass and a
  read through another then had two owners, so the read acquired nothing and the data it published
  read as raced. The library now maps such an owner to the class the field's identifier names.
  `VolatileEdgeWeavingTest` pins both directions (red before the fix).


- **An object handed over through a monitor-guarded field no longer reads as raced (#1247).** With
  `fields=true`, a reference stored into a field under an exclusive lock and loaded from the same
  field of the same object under the same lock, returning that very object, is now a
  happens-before edge, so a receiver that uses the object's plain fields outside the monitor is
  ordered after what the giver wrote before the store. `AtomicityValidator` reported that shape
  at `PROMPT`/`HIGH`. The load is observed in a `synchronized` method or after a
  `synchronized` block has begun in its method; a load under no lock or another lock, a store
  under a read lock, and a write of the object after the hand-off still report. Owner decision
  2026-11-22. Measured in the corpus idiom lane: both new correct rows reported before the fix
  and are silent after it, and both broken twins fire.

### Documentation

- **The famous-OSS probe hunt now lives in the repository, under `async-findings/`.** Its 25 reports
  (the results index and one report per signal) and the 104 probe builds' own POMs and sources
  were in a directory outside the repo, so the issues filed from it (#1576 onwards) cited paths
  nobody else could open. Run logs, downloaded third-party sources and the patched third-party
  classes the `-fix` probes compile stay local, as `async-findings/README.md` explains.

- **`arrays=true` stays a separate opt-in, now with its measured cost (#1263).** An array-heavy body
  (800,000 element accesses a run) took about 340 ms with `fields=true` and about 845 ms with
  `arrays=true` added, roughly 0.6 microseconds per element access, while the corpus agent-pair
  lane showed no difference (43.9 s against 43.8 s, medians of three) and no changed outcome.
  `docs/agent/attaching.md` records the numbers and why `fields=true` does not imply it.


- A pool kept in a static and shared across `@AsyncTest` methods needs the agent for a later
  run's uncaught failure on its thread to reach that run: without it the death is attributed to the
  run that built the thread and dropped. The README's fail-gates section and
  `docs/architecture/execution-flow.md` now say so and name the agent as the answer (#1378).

### Maintenance

- **Dependabot bumps pmd-core and pmd-java in one PR.** Both take `pmd.version`, so the
  per-dependency grouping opened two PRs with the same one-line change (#1673, #1674), and the
  second conflicts once the first is merged. A `pmd` group now comes before `per-dependency`.

- **The Test Suite's macOS legs are left out for now (#1668).** They failed
  `LateBodyThreadDeathWeavingTest` on 6 of 12 runs after #1351 (0 of 5 before it), and a second
  grace-window test failed there too; the cause is still open, and the legs come back once a
  dispatched run shows them green. The OS-Sensitive Tests job still runs on
  macOS.

- **Four more CI jobs keep a Maven cache of their own, and the diagram script names its plugin in
  full.** When Dependabot opened or rebased several bumps at once, about 300 jobs fetched from Maven
  Central together and Central answered 429. The jobs on setup-java's shared cache entry, which is
  saved by whichever light job finishes first, kept failing on plugins only they use: Regenerate
  guardrails and Jazzer on `maven-source-plugin` 3.4.0, and Architecture Diagram Drift for 33
  minutes on the `dependency:` prefix lookup. Guardrail Drift, the Dependabot regeneration,
  Architecture Diagram Drift and Jazzer now keep their own keys, as the Test Suite, consumer-fixture
  and junit-compat jobs have since #1570, and `tools/generate-architecture-diagrams.sh` calls
  `maven-dependency-plugin` by its full coordinates, at the version `versions/pom.xml` pins, so
  no prefix or version metadata is fetched before it starts.

- **The module diagram is drawn from the build files git tracks, not the whole tree (#1627).**
  code-karta switches to `module-info.java` as soon as it finds one, and a local checkout keeps the
  probe hunt's ignored `async-findings/src-cache/`, whose third-party sources carry their own. A local
  `tools/generate-architecture-diagrams.sh` then redrew `modules-diagram.svg` as those libraries'
  modules, a 1,394-line diff. The script now copies the tracked and untracked-but-not-ignored
  `pom.xml`, Gradle and `module-info.java` files to a temporary directory and draws from there.
  Checked with a fake ignored `module-info.java`: the old command drew only that module, the
  script now keeps the committed structure (`tools/diagram-structure.sh`, no difference).

- **The Test Suite and Build Maven Project jobs cache their Maven dependencies under a key of their
  own (#1570).** They restored setup-java's shared `cache: maven` entry, one per OS and pom hash,
  saved once by whichever job missed first: on 2026-11-24 a light job saved it, 42 MB against 167 to
  699 MB for the full builds that already have keys of their own. The plugins only a full build runs
  were in no restored entry, so every leg fetched `cyclonedx-maven-plugin` from Central at once and
  a 429 failed five legs in two days, through #1558's six retries. They now restore
  `maven-<os>-tests-`, saved by a Test Suite leg after its full install, with the coverage leg's
  JaCoCo kept in an entry of its own, as consumer-fixture (#890) and junit-compat (#1405) do.
  `WorkflowMavenCacheTest` fails if either job goes back to the shared entry.

- **`LockLeakDetector` times a thread's holds again after a release it never saw (#1511).** It
  times a hold from the outermost acquire to the release that brings the thread's depth back to
  zero (#1505), so one acquire whose release was not recorded left the depth at 1 for good and none
  of that thread's later holds of the lock was timed: a long hold drew no finding. At a recorded
  acquire, a `ReentrantLock` whose hold count is 1 now starts a fresh hold whatever the recorded
  depth; a real re-entry counts 2 and stays one hold. `LockLeakDetectorTest` read "max hold: 0ms"
  for a 300 ms hold after such a release before the change, and a nested hold still times as one.

- **The two other ways an enumerated scenario's run fails have tests of their own (#1512).**
  #1508 made a scenario whose run throws fail as "failed to run", pinned for an operation that
  throws. A licence refusal and a timed-out round reached the same catch only by construction.
  `LinearizabilityScenarioLicenceDenialTest` (`@E2E`, it clears `license.mock.mode` for one
  enumeration) and `LinearizabilityScenarioTimeoutTest` now pin both; each fails if a run that
  throws passes again. The probe's ten-second budget is a package-private field per history, so the
  timeout test runs in about a second.

- **A `get` or `join` on a future that is already done no longer waits for its task under a
  controlled schedule (#1514).** The task of a future cancelled while queued, or completed by hand,
  is skipped by its executor, so the woven wait for it lasted the 500 ms stall bound and counted an
  escape, which ends the seed's exact replay. A done future's wait is now a plain point, and its
  task, if it has not started, is dropped from the round as a rejected one is. Making it a plain
  point alone was not enough: the seed then handed the round to the task's slot, which waited the
  same bound. `HandedTask` claims its start or its abandonment by compare-and-set, so a task the
  executor runs after all runs outside the round instead of joining a slot that is done.
  `DoneFutureWaitTest` counts the escapes: 1 before, 0 after, for a cancelled `submit` and a
  hand-completed `supplyAsync`.
- **The Test Suite job stops a hung test after 75 minutes, not 360 (#1516).** Neither the job nor
  its test step set `timeout-minutes`, so a hang would hold a runner for GitHub's default six hours
  before its log could be read. The step now stops at 75 minutes and the job at 90: the step's
  normal time is 11 to 30 minutes across the twelve last green runs, and the slowest correct run
  seen, a starved runner on PR #1515, took 59. `TestSuiteTimeoutTest` pins both bounds between 60
  and 360 minutes. See [quality-gates/ci-coverage.md](quality-gates/ci-coverage.md).

- **A controlled schedule hands a returned round on while a worker waits at a rendezvous (#1530).**
  When an interrupt ended a worker's wait in the instant `grant()` picked it, the worker handed the
  round back but granted it on only if nobody was outside. A peer still waiting at a rendezvous for
  the others counted as outside, so the ready worker was never granted, never reached the
  rendezvous, and the waiting one timed out. That path, and `leave()`'s, now hold the grant back only
  while the workers come back from a rendezvous (`returning`), as every other grant path does since
  #1495. A new `ControlledScheduleInterruptTest` case, three workers with one outside, stalled on all
  four aimed seeds before the change (two never ended, two ran 9 s) and passes after it. The
  `leave()` path has no sequence known to reach it with a worker outside, so it is unpinned.

- **`DetectorAnalysisUnderConcurrentWritesTest` counts reachability in calls, not milliseconds
  (#1533).** Each detector had a fixed 120 ms window that also paid for starting the three
  threads, so on a loaded machine whole windows passed before a call was accepted and the floor of
  100 reached detectors failed with 84, then 24. The window now opens once the threads run, and each
  writer tries every recording method at least four times however long that takes. With the window
  set to 0 ms the old harness reached 0 detectors and the new one clears the floor.

- **The corpus quiet-window gate leaves the JVM's finalizer and cleaner threads out (#1546).**
  `Corpus Eval (Java 21)` went red on 2026-11-27 with 232 events in the window, every one from the
  `Finalizer` thread: a finalizer ran woven code after the subjects ended, on the garbage
  collector's schedule, and the gate blamed a subject for leaving something running.
  `QuietWindowPublishers` now counts what `Finalizer`, `Reference Handler` and `Common-Cleaner`
  published, recognised by name and by the JVM's own thread group so a subject's thread of the
  same name still counts, and the gate leaves that out. `corpus.quiet_window` prints it as
  `jvm_owned=`. `CorpusGatesTest` pins that the real `Finalizer` is recognised and a daemon
  named "Finalizer" in `main`, or a leaked timer, is not.

- **A 429 from Maven Central is retried six times, under the name each resolver reads (#1548).**
  Four CI jobs failed on 2026-11-27 in their first minute resolving `cyclonedx-maven-plugin`
  2.9.3: Central answered 429 Too Many Requests to the parallel matrix, and the restored cache
  lacked the plugin. `.mvn/maven.config` now sets `retryHandler.count=6`, 105 s of backoff on a
  429 or 503 instead of 30 s, as `aether.transport.http.*` for resolver 2 (Maven 3.10) and
  `aether.connector.http.*` for resolver 1.9 (Maven 3.9). Measured against a local server that
  always answers 429: Maven 3.10.1 made 4 attempts per resource with the old name alone and 7 with
  the file in place. `MavenTransferRetryTest` pins both lines.

- **The corpus quiet-window gate names the threads that published (#1480).** A trip used to name
  whichever thread was runnable outside platform code, and twice that was Surefire's command reader
  blocked in a native read of stdin, which is unwoven and publishes nothing. The window now counts
  events per publishing thread through a drain callback of its own, prints them as
  `corpus.quiet_window ... published_by=` on every run, and the sampler skips threads whose top frame
  is a native method.

- **Pull requests are held to SonarQube's agentic-AI quality gate (#1482).** New code must be at
  least 80% covered (Codecov's `patch` status, now blocking) and at most 3% duplicated
  (`.github/scripts/duplication_gate.py` over PMD CPD's report), and `dependency-review` refuses a
  new dependency risk of severity Low, not only High. Coverage is now measured over the library and
  the agent together: the agent's tests exercise the library's agent hooks, and that coverage never
  reached Codecov, so agent pull requests read 48% to 77%. SonarQube Cloud analysis is wired in and
  runs once the `SONAR_TOKEN` secret exists. [quality-gates/new-code-gate.md](quality-gates/new-code-gate.md)
  maps each condition to its gate.

- **`TelemetryBridge.onEvent` dispatches instead of doing everything (131 to 47 lines).** The
  StampedLock speculation steps and the ownership take, offer and drain events are methods of their
  own; the drain thread's handling of every agent-captured access is otherwise unchanged, which a
  golden master of the atomicity verdicts and reports confirmed across 50 test classes.

- **`AtomicityValidator.analyzeAtomicity()` reads as its rules (236 to 17 lines).** The per-field
  analysis is a `FieldAnalysis` whose lock rule, per-receiver excuses, ordering excuses and volatile
  rules are methods of their own, asked in the same order; a golden master of every verdict and
  report the validator's 44 test classes produce matched before and after. Three more
  `verdictCounts()` labels and the order of the rules are now pinned by tests.

- **A round-scoped detector registers by implementing `RoundScoped` (#698).** The round start was
  fanned out by hand: 32 `if (x != null) x.markInvocationStart()` lines in `AsyncTestContext` and
  three more in `ConcurrencyRunner`, and a detector missing from both compiled, ran and paired
  events across rounds with only a source-scanning test to say so. Now the 35 round-scoped detectors
  implement the new internal `RoundScoped` interface and the context notifies every registry
  instance that does, in one loop. `RoundStartFanOutIsCompleteTest` checks at runtime that every
  such detector is a registry instance and implements the interface, and a new context-level test
  shows the loop separating rounds for `ConditionVariableDetector`.

- **What a run reports is its own class: `RunReporter` (2,396 to 1,897 lines in
  `ConcurrencyRunner`).** The detector reports, the trust banner and console folding, the `failOn`
  gate on a passing run, and the report and error a failing or timed-out run ends with moved out
  of the execution engine unchanged, 464 lines with `Phase2Analysis`. Every `runner.*` log event
  still goes to the `ConcurrencyRunner` logger, which builds configure by name.

- **A round is an object now, not a ten-parameter method.** `ConcurrencyRunner`'s round code
  moved into `RoundRunner` (what is fixed for a run, built once) and `Round` (what one round's
  workers share), and the worker lambda that captured thirteen variables is three named methods.
  Statement order is unchanged on every path. A new end-to-end test pins the "every worker still in
  the body was blocked or waiting with no timeout" headline (#1393), which nothing asserted directly.

- **`ConcurrencyRunner.execute()` reads as its steps (597 to 316 lines).** Setup, the round-start fan-out, the after-hook merge and the cleanup `finally` are
  named methods now, with every log event and the per-step cleanup guards unchanged. One ordering
  moved: the `TelemetryBridge` is activated immediately before the `try` that detaches it, like
  the JFR stream and the uncaught-exception handler, so a setup failure can no longer leave a
  finished run's bridge registered as the JVM-wide drain callback. Two new log-contract tests pin
  `runner.telemetry.unattributed` and `runner.telemetry.arrays-untracked`, which nothing asserted.

- **A release is one Maven Central deployment, not two (#1463).** `async-test-maven-plugin` went up
  as a bundle of its own after the reactor's, and Central counts every deployment against the
  organization's monthly release limit, which November 2026 reached. The release profile now adds
  the plugin to the reactor, so `publish.yml`'s one `clean deploy -P release` bundles all four
  artifacts. Verified on a locally built `central-bundle.zip`: one bundle with the plugin's jar,
  sources, javadoc and its flattened pom beside the library's.

- **A release should send Maven Central 84 files instead of 150 (#1391; counted in the issue,
  first confirmed at the next publish).** `central-publishing-maven-plugin`
  now uploads only the MD5 and SHA-1 checksums Central requires, not also SHA-256 and SHA-512, and
  only the JSON SBOM is attached to the deployment (the XML is still generated, signed and attached
  to the GitHub release). Central's monthly file and release limits are shared by every project of
  the organization, and 1.14.4 was refused once they were reached. `CentralPublishingBudgetTest`
  pins both settings.


- **CI builds and tests on JDK 27 (#1410).** `tests.yml` (the test suite and the build job), the
  e2e consumer fixture and the corpus now run a `27` leg beside 21, 25 and 26, with the same
  download-and-retry handling 26 has, since neither is on the runner image. 26 keeps its legs.

### Verified before release

Measured on 2026-12-01, JDK 27.0.1, 16 CPUs, Windows 11. The release commit was built and
installed locally as `1.15.0-SWEEP`; 1.14.3 is the jar from Maven Central (sha1 checked).

- **Downstream regression sweep:** 5 suites, 0 failures. Each consumer ran at its own `main`, and
  its dependency tree showed `1.15.0-SWEEP`.
  - blindbean, `./mvnw -pl blindbean-tests -am test`: 270 tests, 4 skipped.
  - vibetags, Maven, `mvn test -Pe2e`: 5405 + 9 tests, 10 skipped.
  - vibetags, Gradle, `./gradlew test -Pe2e`: 5414 tests, 10 skipped.
  - skill3, `./gradlew test`: 225 tests, 2 skipped.
  - nanometer-api, `mvn -pl nanometer-api -am test`: 11 tests.
- **Load test:** 1.14.3 against 1.15.0, back to back on one machine. No difference stands out
  from the run-to-run noise.
  - `./gradlew -p load-tests test`, 10 alternating runs each: median round time within 0 to
    2.5 ms on every row (4 to 11 ms without detectors, 43 to 48 ms with all of them).
  - All-detector allocation at 4 threads: medians -2% to +4% at 10 to 100 invocations, +6% at
    500 (10,949 KB to 11,602 KB). The 500-invocation runs are bimodal in both versions, 10.1
    to 13.2 MB for 1.14.3 and 9.4 to 17.0 MB for 1.15.0, so +6% is within the spread. The same
    +6% was measured on JDK 25 earlier the same day. `RunnerAllocationBudgetTest`, the
    allocation gate, passes on JDK 21, 25, 26 and 27.
  - JMH `DetectorLifecycleBenchmark`, two passes each: equal within error, for example
    `contextConstruction_allDetectors` 36,791 ± 4,086 and 35,759 ± 3,841 us/op for 1.14.3
    against 34,149 ± 4,170 and 37,998 ± 5,907 for 1.15.0.
  - JMH `AsyncTestBenchmark`: all detectors 92 to 96 ms/op against 105 to 125 for 1.14.3, no
    detectors 1.6 to 2.6 ms/op for both. The error bars (±6.5 to ±52) overlap, so neither
    direction is a measured change.
  - Two pre-existing load-test findings were filed: #1682 (per-test detector construction
    costs about 17 ms, far more than `load-tests/README.md` states, and 1.14.3 measures the
    same) and #1683 (`-PjmhIncludes` with two classes matches no benchmark).

## [1.14.4] - 2026-11-21 [YANKED]

> **Never on Maven Central.** The tag exists, but Central refused the deployment (the
> organization's monthly release limit, #1391), so no 1.14.4 artifact can be resolved; use 1.15.0.
> The entries below are part of 1.15.0. The japicmp gate does not count a yanked version as a
> release (`JapicmpBaselineFreshnessTest`).

### Upgrading

Like 1.14.1 to 1.14.3, this patch carries what [SUPPORT_POLICY.md](SUPPORT_POLICY.md) calls
minor: two new public overloads, a behaviour change in the runner, and detectors that now fire on
cases they missed. The owner asked for 1.14.4 on 2026-11-21. Each change below can turn a green
build red, on a real defect:

- An `AssertionError` on a thread the test body started now fails the test, and any other
  uncaught throwable on such a thread is an `UncaughtExceptionHandlerDetector` finding (#1253,
  #1379). Suites whose body-started threads have been failing assertions unnoticed will go red.
- A `ReentrantLock` deadlock between virtual threads is reported on JDK 25 and later (#1384).
- With the agent attached, more code is observed: atomic field updaters, `int` and `long`
  instance-field `VarHandle`s, `AtomicIntegerArray` and `AtomicLongArray` elements and the rest of
  the `AtomicLong` and reference-slot forms publish (#1275, #1317, #1336), a check-then-increment
  through an `AtomicIntegerFieldUpdater` is reported (#1275), and a shared `StringTokenizer`,
  `BreakIterator` (#1322) or `StringJoiner` (#1309), a `Mac`, `Signature` or `Cipher` used only to
  re-key, reset, wrap or unwrap (#1324), and a dropped one-shot `schedule` whose task threw (#1281)
  are reported.
- A timeout message now says whether the budget ran out or a round hung (#1386, #1393). The test
  still fails either way.

Most of the Fixed entries below go the other way: false positives on correct code that are gone,
among them a deadlock that belonged to another run in progress at the same time (#1385).

### Changed (behaviour)

- **A timeout says whether the budget ran out or a round hung (#1386).** `timeoutMs` covers the
  whole run, and a correct body that kept completing rounds until the budget ran out failed with
  "Possible deadlock, starvation, or visibility issue" and a cause saying a thread "may be stuck
  before the test body (e.g. broken barrier)". The message now says "the budget ran out while the
  run was making progress, R of N rounds completed in E ms ... raise it or lower invocations" when
  the last round had less than four average rounds' worth of budget left, and keeps "Possible
  deadlock" (with "R of N rounds completed") for a round that had more and still did not finish.
  The round's cause reads its completed count before the workers are cancelled (read after, a
  hung round reported "2/2 threads completed", since a cancelled worker counts down too), says so
  when every worker finished just after the deadline, and gives the broken-barrier hint only when
  a worker never got past the start barrier. `RoundTimeoutMessageTest`, `RoundTimeoutProgressTest`.

- **`DeadlockDetector` no longer reports a deadlock that belongs to another run in progress at
  the same time (#1385).** A cycle that forms during a run is visible JVM-wide, so with test
  classes executing in parallel a clean test under `failOn = CRITICAL` failed on another test's
  deadlock ("Circular lock dependency found between JVM threads", naming none of its threads). A
  new cycle is now reported when one of its members is a worker of the run or a thread the run
  started (with the agent, through a woven `Thread.start`), or when no other run was in progress
  at any moment of this one, which keeps a deadlock between threads the body starts reported with
  the agent off. Not reported: such a deadlock with the agent off while another run overlapped; the
  deadlocking run cannot tell it from the other run's. A detector created by hand reports every
  new cycle, as before. `DeadlockAttributionTest`, `DeadlockDetectorTest`.

- **An `AssertionError` on a thread the test body started now fails the test (#1253).** A body
  that started a thread, had it assert and joined it passed, with only the JVM's stack trace on
  stderr: the most familiar way an asynchronous test lies, and no detector saw it. For the duration
  of a run the runner now makes its own handler the JVM-wide default uncaught exception handler
  (counted across runs that overlap, and restored to what it found by the last one), and a thread
  that dies of an uncaught `AssertionError` fails the round it dies in with that error as the
  cause, whatever `failOn` or the detector selection say. One that dies after its round, before
  analysis, fails the run. Any other uncaught throwable becomes an
  `UncaughtExceptionHandlerDetector` finding at `HIGH` (the detector is in the default
  `ESSENTIALS` preset; with the default `failOn = NONE` it is reported, not thrown), so the
  detector moves from recording-only to zero-config (5 zero-config, 91 recording-only) with
  `OBSERVED` evidence. A thread is the body's when a worker constructed it or a thread that was
  (an inheritable thread-local, so no agent is needed), or, with the agent, when a worker started
  it through a woven `Thread.start`, or when a task a worker handed over through a woven `execute`
  killed it, whichever run built the pool thread. Unchanged: a thread with a handler of its own is
  that handler's (not wrapped, so `getUncaughtExceptionHandler()` returns what the test set), a
  JVM-wide default handler the suite set still receives every death and still covers a thread for
  the detector (#758), and every death is still printed or handed on, never swallowed. Not
  reported: a thread that dies after its run's analysis has started (never blamed on a later
  test), and, without the agent, a pool kept in a static whose thread an earlier run built.
  Existing suites whose body-started threads have been failing assertions unnoticed will go red.

### Added

- **`ScopeConfigurationMisuseDetector` takes the timeout as a `Duration` too (#1363).**
  `recordScopeOpened(String, String, Duration, Object, Thread)` and
  `recordEffectiveConfiguration(String, String, Duration)`, `null` meaning no timeout. The `long`
  forms use `NO_TIMEOUT = 0` for none, so they cannot record `withTimeout(Duration.ZERO)`, a
  deadline that expires at once; the `Duration` forms report it as a non-positive timeout. A
  positive timeout under a millisecond is kept positive rather than truncated to zero.

### Fixed

- **A `long` instance-field `VarHandle` publishes and feeds the check-then-act rule (#1275,
  #1317, part).** No `long` `VarHandle` call was woven: a field published through
  `setVolatile`, a won swap or `getAndAdd` and read through `getVolatile` (or directly) was
  reported as an unordered publication on correct code, and a `getVolatile` then `getAndAdd`
  check-then-increment was silent. The 29 `long` forms are now woven and modelled as the `int`
  ones (per access mode, under the field's own slot), without the spinlock rules, since a `long`
  is never a spinlock flag. Corpus idiom pair `idiom_longHandleAdmission_*`,
  `AtomicFlagPublicationWeavingTest`.

- **An `AtomicIntegerArray` or `AtomicLongArray` element publishes (#1317, part).** With the agent
  attached, neither atomic array was woven, so a field published through an element's `set`,
  `lazySet`, `setRelease`, won swap, `getAndSet` or arithmetic and update forms and read after a
  `get` or `getAcquire` of that element that saw the value was reported as an unordered
  publication on correct code. Each element is now a slot of its own (named by its index, as a
  reference array's elements are), modelled as an `AtomicInteger`: stores release, reads and
  volatile or acquire witnesses acquire, the arithmetic and update forms run as a releasing
  compare-and-set loop, and the plain, opaque and acquire-only stores stay unwoven.
  `AtomicFlagPublicationWeavingTest`.

- **An `int` instance-field `VarHandle` publishes and feeds the check-then-act rule (#1275,
  #1317, part).** With the agent attached, the woven `int` handle calls only did the spinlock
  bookkeeping and `getVolatile`/`getAcquire` were not woven, so a field published through a
  handle's `setVolatile`, `setRelease`, won swap or `getAndAdd` and read through `getVolatile` (or
  directly) was reported as an unordered publication on correct code, and a `getVolatile` then
  `getAndAdd` check-then-increment was silent. The hooks now release, acquire and report their
  check-then-act role per access mode under the field's own slot, the add and bitwise forms run as
  a releasing compare-and-set loop, and the two reads are woven. A plain `set` still publishes
  nothing. Corpus idiom pair `idiom_handleAdmission_*`, `AtomicFlagPublicationWeavingTest`.

- **An `AtomicLongFieldUpdater` publishes and feeds the check-then-act rule, as the int updater
  does (#1275, #1317, part).** With the agent attached, nothing an `AtomicLongFieldUpdater` did was
  woven: a field published through its stores and read after its `get` (or a direct volatile read)
  was reported as an unordered publication on correct code, and a check-then-increment through it
  was silent. Its 15 forms that order or check something are now woven, publishing under the
  field's own slot and keyed per object and field for `AtomicNonAtomicUpdateDetector`; the field
  is resolved from the JDK's implementation as the int updater's is, and
  `JdkUpdaterShapeCanaryTest` now pins that shape too. Corpus idiom pair
  `idiom_longUpdaterAdmission_*`, `AtomicFlagPublicationWeavingTest`.

- **An `AtomicIntegerFieldUpdater` publishes, under the same slot as its field (#1317, part).**
  With the agent attached, a field published through an updater's `set`, `lazySet`, won
  `compareAndSet`, `getAndSet` or arithmetic and update forms and read after the updater's `get`
  (or a direct volatile read of the field) saw the value was reported by `AtomicityValidator` as
  an unordered publication on correct code, and so was a direct volatile write read through the
  updater: updater calls released and acquired nothing. They now release and acquire under the
  field's own name (`DeclaringClass.field`), the slot a direct volatile access of the field uses.
  The arithmetic and update forms run as a releasing compare-and-set loop that withdraws a lost
  attempt, and the value they return acquires nothing (`AtomicCounterClockTest`'s reason).
  `AtomicFlagPublicationWeavingTest`.

- **A check-then-increment through an `AtomicIntegerFieldUpdater` is reported (#1275, part).**
  `if (UPDATER.get(o) < LIMIT) UPDATER.incrementAndGet(o)` admits past the limit when another
  thread's update lands between the check and the increment, as the same code on an
  `AtomicInteger` does, and `AtomicNonAtomicUpdateDetector` reported only the latter: its rule is
  keyed by the atomic object, and an updater names a field of an owner. With the agent attached,
  every woven `AtomicIntegerFieldUpdater` call now reaches the rule under a key per object and
  field (`HappensBefore.fieldKey`), named `DeclaringClass.field` in the finding, and the updater's
  `get`, `incrementAndGet` and `getAndIncrement`, which were not woven, are. A get and
  compareAndSet loop stays silent. `AtomicLongFieldUpdater` and `VarHandle` stay open on #1275.
  Corpus idiom pair `idiom_updaterAdmission_*`, `AtomicNonAtomicUpdateDetectorTest`.

- **An `AtomicLong` publishes through every swap and update form `AtomicInteger` does (#1317,
  part).** With the agent attached, a field published through `AtomicLong.getAndSet`, a won
  `compareAndExchange` or `compareAndExchangeRelease`, a won `weakCompareAndSetRelease`, or
  `updateAndGet` and the other update and accumulate forms, and read after a `get` that saw the
  value, was reported by `AtomicityValidator` as an unordered publication on correct code: the
  weaver did not substitute those forms on `AtomicLong`. The previous value of a `getAndSet` and
  the witness of a `compareAndExchange` or `compareAndExchangeAcquire` now acquire too. Ten new
  hooks, modelled on `AtomicInteger`'s. `AtomicFlagPublicationWeavingTest`.

- **`getAcquire`, `intValue` and `longValue` on a primitive atomic acquire like `get` (#1317,
  part).** With the agent attached, a field published through a store into an `AtomicBoolean`,
  `AtomicInteger` or `AtomicLong` and read after `getAcquire()`, `intValue()` or `longValue()`
  saw the stored value was reported by `AtomicityValidator` as an unordered publication on
  correct code: only `get` acquired. All seven reads are now woven and acquire what the store of
  the value they returned published; the `AtomicInteger` and `AtomicLong` ones are also the check
  half of a check-then-act, as `get` is. `AtomicFlagPublicationWeavingTest`.

- **An object published through an `AtomicReferenceArray` or `AtomicReferenceFieldUpdater`
  update function is ordered (#1336, part).** With the agent attached, an element replaced by a
  successor built inside `AtomicReferenceArray.updateAndGet` (or `getAndUpdate`,
  `accumulateAndGet`, `getAndAccumulate`, `compareAndExchange`, `weakCompareAndSetVolatile`),
  or a field replaced through an `AtomicReferenceFieldUpdater`'s update or accumulate forms, was
  reported by `AtomicityValidator` at PROMPT when another thread read the successor's state
  through the slot: these forms stored with a volatile write that released nothing. Both new
  must-stay-silent corpus idiom rows were reported before. Each form now runs as the woven `get`
  and the woven `compareAndSet`, as `AtomicReference`'s have since #1334. So do a reference
  `VarHandle`'s `compareAndExchange` and `weakCompareAndSet` (volatile on a handle), on an
  instance field, a static field or an array element, which a third idiom row measured as
  reported before. The one-sided acquire and release flavours stay open on #1336.
  `TelemetryRegistryHooksMatchTheJdkTest`, `SpinLockHookTableTest`.

- **A lost attempt of an atomic increment, add or update withdraws the release it made (#1316,
  part).** The woven arithmetic and update forms of `AtomicInteger` and `AtomicLong` release the
  value they are about to store before each compare-and-set attempt. An attempt that lost to
  another thread storing the same value left its release as the atomic's latest, so a `get` that
  saw the winner's value was ordered after the loser's earlier writes too, an edge the program
  does not have, which could hide a race on them. The attempt now withdraws its release
  (`HappensBefore.withdrawVolatile`) while it is still the latest. When the winner released after
  the loser, the winner's release has already folded the loser's in; that order stays open on
  #1316. `AgentHappensBeforeFeedTest`.

- **An `addAll` into a concurrent set or other non-queue collection publishes only what went in
  (#1425).** The woven `addAll` released every element before the call and, outside queues,
  withdrew nothing, so an element a set refused (an equal one was already there) or that a call
  throwing part way never added stayed published, and a thread that reached it some other way was
  ordered after the producer by a hand-off that never happened, which could hide a race. The
  single-slot `HappensBefore.retract` could not have helped: it keeps only the last release and
  forgets it at the next stamped access, which an element's own `equals` makes inside the call.
  Each element's release is now handed back (`HappensBefore.releaseWithdrawable`) and withdrawn
  for every element when the call returns `false`, and for every element the collection does not
  hold by identity when it throws. `AgentHappensBeforeFeedTest`.

- **The rest of the store forms of an `AtomicBoolean`, `AtomicInteger` or `AtomicLong` publish (#1317, part).**
  Since #1315 `set`, `getAndSet`, `compareAndSet` and the arithmetic forms released and `get`
  acquired. A field published through `lazySet`, `setRelease`, `updateAndGet` and the other
  update and accumulate forms, or a won `compareAndExchange` or volatile or release weak
  compare-and-set, and read after a `get` that saw the value, was reported as an unordered
  publication on correct code. Those forms release now, and the value `getAndSet` returns and a
  `compareAndExchange` witness acquire. The value an add or update returns deliberately acquires
  nothing: a counter every thread bumps collects every bumper's clock, and handing it to each
  bumper filled a 2 GB heap within seconds in the corpus idioms lane (`AtomicCounterClockTest`).
  The plain and opaque forms still order nothing, as the memory model says.
  `AtomicFlagPublicationWeavingTest`.
- **A `FutureTask` run by a `ThreadGroup` or stack-size `Thread` constructor, or by a `Thread`
  subclass's `super(task)`, is ordered before its `get` (#1401).** Since #1350 the agent handed
  over the target of `new Thread(task)` and `new Thread(task, name)` only, so the same task run
  through `new Thread(group, task[, name[, stackSize]])` or a subclass constructor left the read
  with an `AtomicityValidator` finding on correct code. Not followed yet: the constructor that
  also takes `inheritThreadLocals`, and a subclass whose `Thread` ancestor is not woven.
  `ThreadConstructionWeaverTest`.

- **A shared `Mac`, `Signature` or `Cipher` that threads only re-key, reset, wrap or unwrap with is
  reported (#1324).** With the agent, `SharedStatefulCryptoDetector` saw only `update`, `doFinal`,
  `sign`, `verify` and `updateAAD`, so a `Cipher` used only to wrap keys, or a primitive
  several threads re-initialised, was silent. Every `init` overload, `initSign`, `initVerify`,
  `Mac.reset`, `Cipher.wrap` and `Cipher.unwrap` is woven now; the hooks pass keys,
  certificates and parameters through and keep none. A primitive handed between threads through
  a pool stays silent. `AgentCryptoHooksTest`, `SharedCryptoWeavingTest`.

- **A `StringTokenizer` or `BreakIterator` shared by several threads is reported (#1322).** Both
  hold a cursor every call moves or reads, and a shared one drew nothing. With the agent
  (`collections=true`) every `StringTokenizer` call (`hasMoreTokens`, `nextToken`, `countTokens`,
  `hasMoreElements`, `nextElement`) and every `BreakIterator` call (`setText`, `first`, `last`,
  `next`, `previous`, `following`, `preceding`, `current`, `isBoundary`, `getText`) is
  recorded on `SharedIteratorDetector`, which is now agent-fed (54 of the detectors). A plain
  `Iterator` is still recorded by hand (#1309). `AgentSharedInstanceHooksTest`; corpus idiom pair
  `idiom_stringTokenizer_onePerThread` / `idiom_stringTokenizer_sharedByEveryThread`.

- **A `StringJoiner` shared by several threads is reported (#1309, part).** With the agent
  (`collections=true`), one `StringJoiner` every thread added to drew nothing, while a shared
  `StringBuilder` doing the same is reported: a joiner appends to an internal array with no lock.
  Its `add`, `merge`, `setEmptyValue`, `toString` and `length` are woven and recorded on the
  `STRING_BUILDER` detector, which gains `recordJoinerAppend` and `recordJoinerRead` for
  recording by hand. A shared `Iterator` advanced by several threads is still silent.
  `AgentSharedInstanceHooksTest`; corpus idiom pair `idiom_stringJoiner_onePerThread` /
  `idiom_stringJoiner_sharedByEveryThread`.

- **The rest of `ConcurrentHashMap`'s bulk reads order what they read after the put that published
  it (#1375).** With `collections=true`, an object built by one thread, put into a
  `ConcurrentHashMap` and read back by another through `searchValues`, `searchKeys`,
  `searchEntries`, `reduce`, `reduceKeys` or `reduceEntries` (either form), or inside the
  action or transformer of a threshold `forEach`, `forEachKey`, `forEachValue` or
  `forEachEntry`, drew an `ATOMICITY` PROMPT finding: the map orders the build before each
  read, and the model never heard of the read. Those calls are woven now, as `search` and
  `reduceValues` were (#1294). `AgentHappensBeforeFeedTest`; corpus idiom pair
  `idiom_concurrentMap_valueReadThroughSearchValues` / `idiom_concurrentMap_searchValuesValueFilledInLate`.

- **`SemaphoreMisuseDetector` reports an over-release only when a thread returns more permits than
  it took (#1292).** Without a registered permit count, a signal semaphore that started with
  permits and was acquired first (a waiter takes one, a thread that holds none releases three) was
  reported as an over-release at VERDICT trust, since only the semaphore's first event decided
  whether it was a signal. Each thread's acquisitions and releases are now counted in its own
  program order: a release while holding nothing, by a thread that never acquired, is a signal or a
  hand-off and is not reported; one after the thread has returned everything it took is. A
  registered semaphore is still held to its declared count. `SemaphoreMisuseDetectorTest`; corpus
  idiom pair `idiom_semaphore_signalWithStartingPermits` / `idiom_semaphore_holderReturnsItsPermitTwice`.

- **A thread the body started and left running fails the run when it fails just after the last
  round (#1379).** With the agent, an `AssertionError` on such a thread that came after the run's
  last check was handed to the default handler and never failed the test. The runner now joins
  the run's still-running started threads before that check, for at most 100 ms in all; a body
  that leaves a thread running on purpose pays that once per run. Without the agent the runner
  has no list of the threads to wait for, and the window stays. `LateBodyThreadDeathWeavingTest`.

- **A round that hangs late in a long run is called a possible deadlock (#1393).** Since #1386 a
  timeout whose last round had less than four average rounds' worth of budget left said the budget
  ran out, so a deadlock in round 21 of 40 read as a slow body. The runner now samples the workers
  still in the body when a round runs out, before interrupting them, and when every one is BLOCKED
  or WAITING with no timeout in each sample, the message says "Possible deadlock" and that every
  worker was parked, however much budget was left. `RoundTimeoutProgressTest`; docs/TROUBLESHOOTING.md.

- **A `FutureTask` handed to a `ThreadFactory` is ordered before a `get` on it (#1401, part).**
  With the agent, `factory.newThread(task).start()` then `task.get()` left the read unordered,
  so a field the task set and the caller then read drew an `AtomicityValidator` finding on
  correct code; `new Thread(task)` was already handled (#1350). The `Thread` constructors that
  also take a `ThreadGroup` or a stack size, and a `Thread` subclass built around the task, are
  still unordered. `AgentThreadHooksTest`.

- **Virtual-thread deadlocks and the static-initializer sample work on JDK 27 again (#1410).**
  JDK 27's thread dump (format version 2) writes `"tid"` and a park blocker's `"owner"` as JSON
  numbers where JDK 21 to 26 wrote strings, and the dump reader accepted only strings, so on JDK 27 it
  found no thread at all: a `ReentrantLock` or monitor deadlock between virtual workers timed out
  with "No enabled detector produced a finding", and `StaticInitDeadlockDetector`'s live sample was
  empty. Both forms are read now. `VirtualThreadLockGraphTest` pins a captured JDK 27 dump.

- **Five detectors keep their state where it belongs, and a teardown finding gates at its worst
  severity (#1419).** `ConstructorSafetyValidator` took a superclass constructor's frame for an
  object whose start was recorded there, so the first helper the subclass then built closed the
  construction and a later unsafe publication went unreported. `NestedMonitorLockoutDetector`
  counted a monitor entered twice as two, and reported a CRITICAL lockout for a plain `wait()`.
  `ThreadStarvationDetector` reported `executionTimeMs` as the negated `nanoTime` origin; it is 0,
  since the event is recorded as the task starts. `StructuredTaskScopeMisuseDetector` could hand a
  thread with no scope of its own an earlier round's closed, joined scope, and report its fork as
  fork-after-join. `ScopedValueMisuseDetector` carried a binding a round left open into the next
  round on a pooled platform worker and reported its own binding there as a rebind; it now resets
  each round (`markInvocationStart`). And `ConcurrencyRunner.afterTeardown` takes the most severe
  `ExecutorShutdown` finding rather than the first. `ConstructorSafetyValidatorTest`,
  `NestedMonitorLockoutDetectorTest`, `ThreadStarvationDetectorTest`,
  `StructuredTaskScopeMisuseDetectorTest`, `ScopedValueMisuseDetectorTest`.

- **A woven call that throws leaves the bookkeeping as the call left the object (#1418).** With
  the agent, a `Map.put` or `Map.merge` that threw (`ConcurrentHashMap.put(null, v)`, a remapping
  function that throws) and an untimed `offer`, `offerFirst` or `offerLast` that threw
  (`ClassCastException` from a priority queue) kept the value published, so a later hand-off of
  that object read as ordered and could hide a race; each now withdraws it. A `FutureTask` handed
  to a `new Thread(task, ...)` whose constructor threw was paired with the next thread built
  there; a construction around another target now clears it. An `unlock` of a
  `ReentrantLock`, a read-write view or a `StampedLock` stamp this thread does not hold stripped a
  hold it did have (the read hold, when the write view was unlocked by mistake); it now records no
  release, and still reaches the try-lock detector. And an interrupted `lockInterruptibly` under a
  controlled schedule gave back a hold the schedule never granted, leaving its table saying a lock
  the worker held was free. `AgentHookExceptionPathsTest`, `ControlledScheduleAbandonedAcquireTest`.

- **A handler that restores the interrupt flag inside an outer `catch` is no longer reported as
  swallowing it (#1417).** With `collections=true`, the interrupt-handler walk followed an edge to
  every enclosing handler from every instruction its range covered, so in
  `try { try { sleep(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }
  catch (RuntimeException ex) { ... }` the handler's first instruction, before `interrupt()`, led
  to the outer catch and its return. Only a call, other than `Thread.currentThread()`, now
  reaches an enclosing handler; an empty handler inside an outer catch is still reported.
  `InterruptHandlerWeaverTest`.

- **The field weaver's memory of earlier instructions follows the path an access runs on (#1416).**
  A constant pushed for something else tagged the next field write as an idempotent constant
  write (`array = new Object[1]` tagged with the length 1; `a = 1; b = c;` tagged `b` with 1),
  which could excuse a racing write. A plain write on a path that returned before a volatile
  write was still reported published by it, and a plain read was reported ordered by a volatile
  read made only on a path that had already returned, both of which excused a real race. Labels
  now meet the paths that reach them (writes by union, volatile reads by intersection), and any
  instruction that is not a constant push ends the constant. A `synchronized` instance method
  whose bytecode stores into local 0, and a `Thread` subclass constructor that stores a
  primitive there, failed to load once woven (`VerifyError`) or handed the wrong monitor on; the
  first is now woven without its method-monitor hooks, the second without the construction
  mark. `FieldWeavingFlowTest`.

- **A woven stream, `ConcurrentHashMap.forEach*` or `Arrays.parallelSetAll` call throws for a null
  callback again, as the JDK call does (#1415).** Inside a run the hooks wrapped the callback in a
  lambda of their own before calling the JDK, which then saw a non-null argument: `stream.map(null)`
  threw only when an element ran it, and `Stream.empty().parallel().forEach(null)`,
  `new ConcurrentHashMap<>().forEach(1, null)` or `Arrays.parallelSetAll(new int[0], null)` did
  not throw at all. All 97 such hooks now check their callbacks on entry. And a pool task's
  `invokeAll(null)` or `invokeAny(null)` failed with the hook's own `NullPointerException` (from
  `tasks.size()`) instead of the pool's. `AgentConcurrencyUtilHooksNullCallbackTest`,
  `AgentExecutorHooksTest`.

- **`LivelockDetector` no longer reports an idle pooled worker as starved, and its starvation
  rule reads the window it documents (#1414).** With platform workers, a worker that had finished
  its body parked in its pool, WAITING with flat CPU time, and a peer's `captureSnapshot()` in a
  later body recorded it there, which could read as CRITICAL starvation; a worker the runner has
  marked in a body is now sampled only while it is in one. The rule compared CPU time with the
  thread's first snapshot rather than the first of the latest five, so work done before a wait hid
  a wait that lasted every recent sample, and fewer than five snapshots could qualify; it now needs
  five, BLOCKED or WAITING, with CPU flat across exactly those. Analysis reads a copy of each
  history taken under its lock. `LivelockDetectorTest`.

- **The controlled schedule no longer hangs a round, takes away a turn, or counts a false escape
  around an executor task (#1413).** Three transitions: an adopted task that escaped and then ended
  while its submitter waited in `get` left nobody holding the round, and the submitter waited until
  the round timed out (its `leave()` now grants when no one runs and no worker is outside a
  rendezvous); a submitter interrupted at the point before its `get` was made ready again, took
  the round from whoever held it, and was counted escaped twice (a freed or escaped worker now skips
  the join wait, and the interrupt path clears its pending lock and join); and a pool thread
  adopted at its start that ran an adopted task before reaching any point left its own slot ready
  with nobody to fill it, which a grant then counted as an escape (the thread's slot is now done
  when it starts the task). `ControlledScheduleTaskTransitionTest`.

- **A constructor that builds an object before its superclass call loads again with
  `fields=true` (#1412).** The field weaver took the first `INVOKESPECIAL <init>` in a
  constructor for the superclass call, so a helper's `new Object()` in the arguments of
  `super(...)` or in a prologue before it (JEP 513, Kotlin, generated code) ended the
  uninitialised-`this` window early, and a volatile write of a field of `this` after it was
  woven with a hook that received `uninitializedThis`: the class failed to load with
  `VerifyError: Bad type on operand stack`. Only an `<init>` call with no `NEW` of its own
  still open now counts. `FieldWeavingBeforeSuperCallTest`.

- **The rest of `BitSet`'s reads are woven (#1306).** With `collections=true`, a `BitSet` one
  thread wrote while the others read it only through `previousSetBit`, `previousClearBit`,
  `intersects`, `size`, `stream`, `toLongArray`, `toByteArray`, `equals`, `hashCode` or `clone`
  drew nothing from `SHARED_COLLECTIONS`, and neither did one that was only the argument of `and`,
  `or`, `xor` or `andNot`. All of those now record a read. `AgentCollectionHooksTest`, corpus idiom
  pair `idiom_bitSet_scannedWhileSet` (silent with the new weaver row removed, fires with it) /
  `idiom_bitSet_scannedUnderItsOwnMonitor`.

- **A one-shot `schedule` whose future is dropped and whose task threw is reported (#1281).** With
  the agent, `pool.submit(failingTask)` with the future dropped drew `FUTURE_IGNORED`, but the same
  task given to `ScheduledExecutorService.schedule(Runnable|Callable, long, TimeUnit)` drew nothing,
  because neither call was woven. Both now are, with `collections=true`: the task is scheduled
  unchanged and the `POP` of its future becomes `scheduleResultDiscarded`, reported as "Future
  returned by ScheduledExecutorService.schedule was discarded" when the task failed. A task still
  pending at analysis draws nothing, as for `submit`. `AgentExecutorHooksTest`,
  `ExecutorFeedWeavingTest`, corpus agent pair `agent_future_failingScheduleDiscarded` /
  `agent_future_failingScheduleInspected`.

- **`arrays=true` says when it did not look (#1262).** The agent records the first 256 elements of
  an array and drops an access past them, which can only hide a race. #1250 asked for the report to
  say so and it did not. A run now counts those accesses per run, logs
  `runner.telemetry.arrays-untracked test=... accesses=N` at INFO when there were any, and an
  `AtomicityValidator` report with findings ends with "Not checked: N accesses to array elements
  past the first 256 were not checked". `AtomicityValidatorTest`, `ArrayElementWeavingTest`.

- **A thread the test body starts can use the static detector accessors (#1388).** Recording by
  hand from a child thread, the shape `docs/usage/other-ways-to-run.md` shows with
  `HappensBefore.fork` and `join`, threw `IllegalStateException: AsyncTestContext is not active`
  as soon as the child called `AsyncTestContext.raceConditionDetector()`, so the child died and its
  write was never recorded. The accessors now also resolve the run a thread was constructed under
  (the inheritable attribution #1253 added), or the run that started it through a woven
  `Thread.start` or lent it a task, while that run's analysis has not started. A thread outliving
  its run still gets the exception. `ChildThreadAccessorTest`.

- **One deadlock is one finding (#1387).** At a round timeout `LivelockDetector` called every
  worker BLOCKED or WAITING in all its samples starved, so a lock-order deadlock between platform
  workers drew `DeadlockDetector`'s cycle and a second CRITICAL "Starved Threads" finding for the
  same two threads, with advice (a fair lock, a randomised back-off) that does not fix it, and the
  timeout counted "2 detector finding(s)". When deadlock detection is enabled too, a worker in a
  cycle `DeadlockDetector` reports is now left to it; with deadlock detection off the starvation
  entry stays, since it is then the only signal. `LivelockDetectorTest`, `DeadlockAttributionTest`.

- **A `FutureTask` run by `new Thread(task)` orders its callable before a `get` (#1350).** The
  thread runs the task from `Thread.run`, inside the JDK, so neither an executor submission nor a
  woven `run()` (#1307) told the happens-before model about it, and `AtomicityValidator` reported
  the caller's read of the result as an unordered publication. With the agent, a woven class now
  hands the `Runnable` of a `new Thread(task)` or `new Thread(task, name)` to the library before
  the constructor runs, a woven `Thread.Builder` `start`/`unstarted` or `startVirtualThread` notes
  the task it was given, and a woven `get` that observed such a task complete waits briefly for its
  thread to end and joins it. Not covered: the `Thread` constructors with a `ThreadGroup` or a
  stack size, and a `Thread` subclass constructed around the task.
  `AgentHappensBeforeFeedTest`, `ThreadConstructionWeaverTest`, corpus idiom pair
  `idiom_futureTask_runByAThreadOfItsOwn` / `idiom_futureTask_readWithoutTheGet`.

- **A static field reached through a subclass is one field to the agent (#1362).** javac names a
  static field instruction by its qualifying type, so a static volatile declared on `Base`,
  written as `Base.f` and read as `Sub.f`, gave the volatile store one class and the load
  another: the read acquired nothing, and the guarded data drew a false race finding. The same
  split made one plain static field look like two objects, hiding a real race between an access
  through the declaring class and one through a subclass. With `fields=true` the weaver now names
  the declaring class in a static field's hooks, except where the woven class cannot load it as a
  constant (a package-private class in another package), where it keeps the instruction's owner as
  before. `VolatilePublicationWeavingTest`.

- **Five detector defects from one review (#1363, #1364, #1365, #1366, #1367).**
  `ScopeConfigurationMisuseDetector`'s duplicate-name finding counted every scope that ever had
  the name ("was on 3 scopes alive at the same time" for two that were); it now counts the ones
  alive together. `InterruptMonitor.reset()` kept the handler locations the agent had handed
  over, so a reused monitor never reported them again. `VirtualThreadLockGraph` read
  `"blockedOn": null` as the next string in the object, and took a key's name inside another
  field's value for the key; a key is now a quoted string followed by a colon, and a value that is
  not a string reads as absent. `LockUpgradeDeadlockDetector`'s blocking-upgrade finding put the
  `AtomicReference` holding the lock name in its `lockName` attribute instead of the name, or the
  lock's label when it had none, which is what the JSON and SARIF reports print.
  `MemoryModelValidator`'s synchronization check counted a pass on its reading thread, which can
  outlive the join that the caller then reads the result after; it now counts on the calling thread
  like the other checks, and a reader still running is recorded as a timeout.

- **A `ReentrantLock` deadlock between virtual threads is reported on JDK 25 and later (#1384).**
  Virtual workers are the default and `ReentrantLock` the common lock, yet two workers taking two
  locks in opposite orders drew no `DeadlockDetector` finding: the timeout said "No enabled detector
  produced a finding", or `LivelockDetector` called it starvation. The JVM's JSON thread dump names
  a parked thread's lock and that lock's owner (`parkBlocker.owner`) on JDK 25 and 26, measured
  (JDK 21 writes no `parkBlocker`), and the virtual-thread scan now follows that edge next to the
  monitor one, so a mixed cycle (one thread blocked on a monitor, the other parked on a lock) closes
  too. Only an untimed park counts: a `tryLock(timeout)` back-off parks the same way and gives up
  on its own. A deadlock among virtual threads the body starts is reported the same way.
  `DeadlockAttributionTest`, `VirtualThreadLockGraphTest` (a captured JDK 26 dump).

- **A reference `compareAndSet` that threw left its swap announced (#1356).** The seven woven
  reference compare-and-set hooks (`AtomicReference`, its field updater and array,
  `AtomicStampedReference`, and instance, static and array `VarHandle`s) announce a swap before it
  so a read in the window before its release waits for it (#1328), and ended the announcement only
  when the swap returned. A swap that threw (a `VarHandle` cast, an array index out of bounds)
  kept it until its thread's next swap, or for good once the thread ended. A later read that
  returned the same object from the same slot, with no release recording how it got there, was
  then ordered after the throwing thread, hiding a race on that object. The announcement now
  ends in a `finally`.
- **`COMPLETABLE_FUTURE_COMBINATOR_MISUSE` reported a correct `anyOf` (#1357).** Both HIGH rules
  compared the constituents completed against the combinator's arity whatever its kind, so an
  `anyOf(a, b, c).getNow(...)` or `isDone()` after its first constituent completed read as
  "proceeded on a group still running", and so did an unawaited `anyOf` whose winner was in. An
  `anyOf` is complete once one constituent is: both rules now need one for `anyOf` and every
  constituent for the rest. An `anyOf` read before any constituent completed is still HIGH.
- **`ATOMICITY` reported a field read under a `ReentrantReadWriteLock`'s read lock beside a writer
  under its write lock (#1358).** `recordFieldAccessOn(owner, ...)` probed the held locks as if
  every access were a write, and a write does not count a lock held in shared mode (#500). A
  read under the read lock therefore counted as unguarded, and the textbook read-write idiom drew
  an unsafe-access finding. The probe now passes the access's kind, as `RaceConditionDetector`
  already did: a read lock guards a read and still guards no write.
- **`COMPLETABLEFUTURE_CHAIN`: a handler on one future silenced unrelated futures (#1359).**
  `recordExceptionally` and `recordHandle` marked as handled and joined every tracked future whose
  name started with the handled chain's first name. Futures named `op` and `op2`, every worker
  recording the same name, or a future named `""` were all one chain, so a handler on one hid an
  unjoined future in another. Chain membership is now the identity `recordChainOperation`
  records, and a handler still accounts for every future of its own chain. A result recorded with
  `recordFutureCreated` before it was chained now joins the chain too.
- **A disabled `ATOMICITY` detector still fed its lock and volatility state (#1361).** The
  agent-fed `recordFieldAccessUnderLocks` overloads marked a field volatile, noted its locks, its
  written constant and its receiver's construction phase before `record` reached the `enabled`
  check. An access drained while the detector was disabled therefore left a volatile mark that a
  later enabled run read as safe publication, which silenced double-checked locking on a plain
  field. Every recording entry point now returns before touching any state when disabled.
- **A task submission that threw anything but a rejection stalled a controlled round (#1360).**
  The woven `submit`, `execute`, `supplyAsync(..., executor)` and `runAsync(..., executor)` adopt
  the task into the controlled schedule before handing it over, and released the adoption only on
  a `RejectedExecutionException`. A `null` executor, or a rejection handler that throws its own
  exception, left the slot waiting for a task that never ran, until the stall bound counted it an
  escape: the round was slower and its seed no longer replayed. Every throw now releases it, and
  the exception still propagates unchanged.
- **An object read back from a thread-safe container through `listIterator()`, `elements()`,
  `ConcurrentHashMap.search` or `reduceValues`, or drained into a set, read as unordered (#1294).**
  With the agent attached, a value built by one thread, put into a `CopyOnWriteArrayList`, a
  `Hashtable` or a `ConcurrentHashMap` and read by another through one of those calls drew an
  `ATOMICITY` PROMPT finding: the container orders the build before the read, and the model never
  heard of the read, because the agent wove none of those calls. Seven more calls are now woven:
  both `List.listIterator` forms (receiving on `next` and `previous`), `elements()` on a
  `ConcurrentHashMap` or a `Hashtable`, `ConcurrentHashMap.search(long, BiFunction)` and both
  `reduceValues` forms, which receive what they return. A `BlockingQueue.drainTo` into a
  collection that is not a `List` now receives each element it moved, once the drain has returned.
  Corpus pairs `idiom_copyOnWriteList_*ListIterat*`, `idiom_hashtable_*` and
  `idiom_concurrentMap_*Search*`.
- **An object published as a map key read as unordered (#1294).** A concurrent map's `put`,
  `putIfAbsent`, `compute`, `computeIfAbsent` and `merge` released the value they stored and not
  the key, so an object built by one thread, put into a `ConcurrentHashMap` as the key and read by
  another through a `keySet()` for-each drew an `ATOMICITY` PROMPT finding. They now release the
  key too, and the `keys()` enumeration of a `ConcurrentHashMap` or `Hashtable` is woven to receive
  it. A key whose class the bootstrap loader defined (a `String`, a boxed number) or an enum
  constant is not released: it is one object shared by unrelated code, and a release on it would
  order a thread that read the same constant out of another map, hiding a race. Corpus pair
  `idiom_concurrentMap_objectPublishedAsKey`.

## [1.14.3] - 2026-11-14

### Upgrading

Like 1.14.1 and 1.14.2, this patch carries what [SUPPORT_POLICY.md](SUPPORT_POLICY.md) calls
minor: a new agent option, and detectors that now fire on cases they missed. The owner chose on
2026-11-14 to keep the patch number. Each change below can turn a green build red, on a real
defect:

- Check-then-act on concurrent types is reported: a `get` then an increment on an atomic, an
  `isEmpty` or `peek` then a `remove` on a concurrent queue, a `size` or `isEmpty` then a `put` on
  a concurrent map (#1249).
- With the agent attached, more code is observed: a parallel `ConcurrentHashMap.forEach` and
  `Arrays.parallelSetAll`, the rest of a parallel stream pipeline (#1172), a `ThreadPoolExecutor`
  subclass with `beforeExecute` or `afterExecute` and a pool with its own rejection handler
  (#1173), a task on `Executors.newSingleThreadExecutor()` (#1269), and threads the test body
  started (#1339). A race or misuse there is now reported.
- New agent feeds report without the recording API: a shared `Mac`, `Signature` or `Cipher`
  (#1321), `format(Object)`, `parseObject` and `MessageFormat` (#1319), a shared `BitSet` (#1297),
  `EnumMap.put`, a lost `Condition` signal, an `if`-guarded `wait` and a read-write lock upgrade
  (#1255), a periodic task that throws (#1254), and lock-order inversions on `synchronized` (#1243)
  and behind a reentrant hold (#1244).
- `arrays=true` is new and off by default; it is not implied by `fields=true` (#1250).

Most of the Fixed entries below go the other way: false positives on correct code that are gone.

### Added

- **`arrays=true`: races on plain array elements (#1250).** No array instruction was woven, so a
  lost update on `counter[0]` or a `long[]` histogram bucket drew nothing while the same update on a
  field was reported, and moving a counter into an array silenced the library. The new agent option
  weaves every element load and store (`ArrayAccessWeaver`) and records each as an access of the
  array named `int[3]`, judged per element by the lockset and happens-before rules a field gets. Off
  by default and not implied by `fields=true`; only the first 256 indices of an array are observed.
  Test first in `ArrayElementWeavingTest`, whose two race rows were silent before the change, with
  idiom pairs in the corpus, whose idioms lane now runs with `arrays=true`.

### Fixed

- **A run that built many small objects could spend minutes in analysis after the body had
  finished.** A body that updates a field of each element of a list in a parallel stream, or of
  each value in a `ConcurrentHashMap.forEach`, leaves one field with tens of thousands of
  receivers. `AtomicityValidator`'s per-receiver checks each walked the field's whole history, so
  the cost was records times receivers. Measured on 56 probe bodies through the corpus idioms
  lane: two of three runs were killed after 280 s with the test thread inside the analysis, and
  with the fix the same class finishes in 87 to 101 s. Each check now reads only its own
  receiver's records. No finding changes: the checks skipped every other receiver's records
  already.
- **A tally bumped with no lock from a parallel `ConcurrentHashMap.forEach` or an
  `Arrays.parallelSetAll` drew no finding.** The common pool's workers ran the action or generator
  in JDK code nothing woven hands work to, so they ran unattributed, and with one caller there was
  only one thread to see. A `forEach`, `forEachKey`, `forEachValue` or `forEachEntry` given a
  parallelism threshold, with or without a transformer, and each `parallelSetAll` overload, now
  lend the run to the workers as a
  parallel stream's `forEach` does (#1156): each call ordered after the caller's writes, and the
  caller after every call once the operation returns. Two of the four misses PR #1348 left
  behind. Test first in `AgentParallelBulkHooksTest`, with two corpus idiom pairs whose locked
  twins stay silent.
- **Unguarded puts into an `EnumMap` were not seen, and a table filled by a static initializer
  was reported.** `EnumMap.put` narrows its key to `Enum`, so a call compiled against `EnumMap`
  matched no `Map.put` row under `collections=true`: a run recorded the gets and no write, and a
  map nobody wrote had nothing to report. It has a row of its own now. In the other direction, the
  collection calls of a `<clinit>` were woven, so a static `ArrayList` filled in its initializer
  and only read afterwards was reported as shared and mutated. The JVM runs an initializer once,
  under the class's initialization lock, before another thread can read the list, so the
  collection weaving now leaves it alone, as field weaving always has. Two of the six wrong answers
  the previous entry left behind. Test first in `CollectionWeavingEndToEndTest`: each assertion
  red with its half of the change removed. Corpus idiom pairs pin both, and their twins (the same
  puts with no lock, the same adds moved into the body) still fire.
- **Four false positives on correct code that learns a task has finished without `get` or
  `join` on its own future.** A caller that polled `Future.isDone()` until it answered `true`, or
  joined `CompletableFuture.anyOf(...)` or a `copy()`, and then read what the task wrote, was
  reported by `AtomicityValidator`: none of the three calls was woven, so nothing ordered the read
  after the task. An `isDone` that answered `true` now orders its caller as a returned `get`
  does, a join of a copy observes the future copied, and a join of an `anyOf` observes the
  children that are done when it returns. An `isDone` that answered `false` still orders nothing.
  Found by probing 56 bodies through the corpus idioms lane, where these were four of ten wrong
  answers; the other six are not fixed here. Test first in `AgentHappensBeforeFeedTest` (three
  tests, red with each hook made a pass-through), with three corpus idiom pairs whose broken
  twins still fire.
- **Two false positives on correct code: an object passed through `thenCompose`, and state filled
  by `forEachOrdered`.** Found by probing 63 correct and broken bodies through the corpus idioms
  lane; these two were the only wrong answers.
  - A stage builds an object, `thenCompose` hands it to a second `supplyAsync` that updates it, and
    the caller reads it after `join()`. `AtomicityValidator` reported the read against the inner
    task's write. The composed stage's join observed only what a woven `complete` released to the
    inner future; the task behind a `supplyAsync` completes its future in JDK code, and the
    record of it is kept per thread, on the thread that ran the function. The stage now carries
    that work, and a join of the composed stage, or a stage registered on it, receives it.
  - `parallel().forEachOrdered(list::add)`, or the same summing into a plain field, was reported
    by `SharedCollectionDetector` or `AtomicityValidator`: the actions were modelled as
    `forEach`'s, unordered. `forEachOrdered` promises that the action for one element
    happens-before the action for the next, so each action now receives the clock of the one
    before it. `forEach` is unchanged and still reported.

  Test first: `composedTasksPublish` and `aStageAfterAComposedTaskIsOrdered` in
  `AgentHappensBeforeFeedTest` and `orderedActionsFollowOneAnother` in
  `AgentParallelStreamHooksTest` were red before the change; `unorderedActionsStillRace` pins the
  other direction. Corpus pairs `idiom_thenCompose_innerTaskUpdatesTheResult`,
  `idiom_forEachOrdered_fillsAnArrayList` and `idiom_forEachOrdered_sumsIntoAPlainField` with
  broken twins: the three correct rows were reported against the previous jar.

- **A signal nobody was waiting for and a latch nobody counted down are reported on a thread the
  test body started (#1339).** `MissedSignalDetector`, `ConditionVariableDetector` and
  `LatchMisuseDetector` read only the worker's own thread, so a `notify`, `signal` or `countDown`
  on a started thread or in a submitted task was dropped, and so was a wait there. Two things
  followed: a wait on such a thread that began after its signal was lost went unreported, and a
  worker's wait was judged without the notifies a helper thread made. They are now recorded
  wherever they run. A helper thread's wait is judged only once the thread has ended or idles in
  its pool, its loop's back-edge counts in whichever round it comes, and one still blocked at
  analysis is left unjudged, as is a helper thread still blocked in `CountDownLatch.await`: such
  a thread may outlive the run. Test first: four tests in `SpawnedWorkEventFeedTest` red before
  the change, and a control with the thread still running that goes red when the guard is
  removed (checked). Corpus pairs `idiom_helperThread_notifiesThenWaitsOnce`,
  `_signalsThenAwaitsOnce` and `_awaitsALatchNobodyCounts` with their correct twins: the three
  broken rows were silent against the previous jar. This closes the seven misses on #1339.

- **A lock never released, a `wait` outside a loop and a timed-out latch await are reported on a
  thread the test body started (#1339).** These three were silent there for the same reason as the
  six below, and two of them could not simply follow the thread, because a started thread may
  outlive the run. `LockLeakDetector` keeps such a thread's holds apart from the workers' and
  reports one only for a `ReentrantLock` that is still locked and names a holder that has ended or
  idles in its pool. `SpuriousWakeupDetector` settles such a thread's wakeup as an `if`'s only
  when the thread waits again, has ended or idles in its pool; one still working at analysis
  is dropped unjudged.
  `CountDownLatchDetector` reports an await that timed out during the run on whichever thread
  waited. Test first: three tests in `SpawnedWorkEventFeedTest` red before the change, and a
  control with the thread still running at analysis that goes red when either guard is removed
  (checked by removing each). Corpus pairs `idiom_helperThread_endsHoldingTheLock`,
  `_waitsUnderAnIf` and `_awaitsALatchOneCountShort` with their correct twins: the three broken
  rows were silent against the previous jar.

- **Six detectors now report a bug that runs on a thread the test body started (#1339).** With
  the agent attached, `System.gc()`, a `Thread.sleep` under a lock, an `unlock()` after a
  `tryLock()` that returned `false`, a read-to-write upgrade of a `ReentrantReadWriteLock`, an
  `obtrudeValue` and a reassigned monitor field were reported on a worker and silent one
  `new Thread(...).start()` or one `executor.submit(...)` away: their hooks read the worker's own
  thread-local and dropped everything else. They now follow the thread to the run it works for,
  as the shared-instance hooks have since #834. Each of these detectors judges one event on the
  thread it happens on, so a thread that outlives the run adds nothing after the analysis.
  Found by 30 probe bodies whose bug runs only on a started thread: 21 fired, 7 were real
  misses, and this fixes 3 of those 7 plus three detectors the probes did not cover; the entry
  above takes three more. Test first: `SpawnedWorkEventFeedTest`, six tests red
  before the change, each through a started thread and a submitted task, each with a correct
  twin that stays silent. Corpus pairs `idiom_helperThread_*` (sleep, tryLock, gc): all three
  broken rows were silent against the previous jar.

- **An object published with `AtomicReference.updateAndGet` is ordered before the read that
  reaches it (#1334).** With the agent attached, a thread that built an object inside
  `updateAndGet`, `getAndUpdate`, `accumulateAndGet` or `getAndAccumulate`, or swapped one in
  with `compareAndExchange` or `weakCompareAndSetVolatile`, and set a field on it after
  construction, was reported by `AtomicityValidator` at `PROMPT` trust when another thread read
  the field through the reference. The agent wove `set`, `compareAndSet`, `getAndSet` and `get`
  only, so these six stored with a volatile write that released nothing. Each now runs as the
  woven `get` and the woven `compareAndSet` (`updateAndGetAtomicReference` and five more hooks
  on `TelemetryRegistry`), which is the loop the JDK runs inside them. An exchange that loses
  publishes nothing. `weakCompareAndSetPlain` and the deprecated `weakCompareAndSet` have plain
  memory semantics and stay unwoven. New idiom rows
  `idiom_updateAndGet_buildsTheSuccessorInTheFunction` and
  `idiom_compareAndExchange_retriesFromTheWitness` must stay silent, and their plain-field
  twins must fire; both silent rows failed the idioms lane with the six weaver entries removed. `AtomicReferenceArray`, `AtomicReferenceFieldUpdater`
  and `VarHandle` slots still have the gap (#1336).

- **A semaphore released by a pool task, a callback or a started thread is no longer a leaked
  permit (#1333).** With the agent attached, a body that waits on a `Semaphore` for a helper
  thread, `done.acquire()` after `pool.execute(done::release)`, `CompletableFuture.runAsync` or
  a `new Thread` it started, was reported by `SemaphoreMisuseDetector` as `acquired 1 times but
  released only 0 times`, at `VERDICT` trust, on every execution: five of five measured
  variants. The woven hooks looked the detector up for the run's own worker threads only, so
  the helper's release was dropped while the worker's acquisition was counted. What such a
  thread takes and returns is now counted apart (`recordHelperAcquire`, `recordHelperRelease`):
  a release beyond what helper threads took themselves balances a worker's acquisition, and
  an acquisition beyond what they returned balances a worker's release. What a helper thread
  does alone is never a finding, so one that outlives the run holding a permit is still not
  the run's leak. The new idiom pair `idiom_semaphore_signalledByAThreadTheBodyStarted` and
  `idiom_semaphore_helperNeverReturnsThePermit` pins both directions; the correct row failed
  the idioms lane with the helper lookup disabled.

- **An object read out of an atomic right after the `compareAndSet` that stored it is ordered
  (#1328).** With the agent attached, `ref.compareAndSet(null, created)` followed by another
  thread's `ref.get().field` could be reported by `AtomicityValidator` and
  `RaceConditionDetector` as an unordered read of what the first thread wrote before the swap:
  2,952 of 3,000 rounds when the reader spins on the atomic, and a lock-free stack's
  `Node.next` in every run of 200 rounds on six threads. A successful swap is released after it,
  because a failed one must publish nothing (#742), and a `get` that ran in between found no
  release to take. The swap is now announced beforehand, and a read whose value no release
  stored waits for an announced swap of that very object to end, for at most a millisecond,
  then looks again. A read also looks among the releases the slot had made before it ran, and a
  slot that has been swapped keeps sixteen releases instead of four, which costs 1,289 to
  1,743 bytes for a slot written that often against 426 to 576. A read still takes only a
  release that stored the object it returned, through the slot it read, so a failed swap
  publishes nothing, as before. Covers `AtomicReference`, `AtomicReferenceArray`,
  `AtomicReferenceFieldUpdater`, `AtomicStampedReference` and reference `VarHandle` swaps.
  A swapping thread that loses its processor for more than that millisecond between its store
  and its release no longer leaves its reader unordered (#1334): the read takes the clock of the
  thread whose swap of that object is still announced. On four cores this was one report in
  about eight runs of a 40-round, six-thread row, and it failed the Java 26 corpus job once.
  What is left is in the limits of `HappensBefore`: a ninth thread swapping one slot at once,
  and sixteen completed swaps between a read and its lookup.

- **A lock-free stack that allocates a node per push is no longer reported as an ABA (#1325).**
  With the agent attached, a thread that read the head, saw another thread push a node on top and
  pop it again, and then swapped the head drew `CAS succeeded despite ABA` at `VERDICT`: 26
  findings in one run of the stack from *Java Concurrency in Practice* listing 15.6. The head did
  leave and come back, but the node is never pushed twice and its `next` is never rewritten, so
  the swap is right. `ABAProblemDetector` now reads the expected value's own mutable fields when
  a thread reads it and again when that thread's compare-and-set finds it back, and reports only
  when they differ or cannot be compared (an array, a JDK collection, a value of final fields
  reaching mutable state, a reused stamp). A stack that pushes a popped node back over a
  different `next` is still reported. What this gives up: a node pushed back over the same
  `next` is now silent, and so is a compare-and-set whose new value was derived two references
  away. The hand-recorded path (`recordRead`, `recordCASAttempt`) is unchanged.

- **A shared `Mac`, `Signature` or `Cipher` is now reported with the agent attached (#1321).**
  `SharedStatefulCryptoDetector` had no agent feed, so it fired only when the test body called
  the recording API. A static `Mac` used by 6 threads threw `ArrayIndexOutOfBoundsException` from
  inside the provider and nothing named the cause. The agent now weaves every overload of
  `update`, `doFinal`, `sign`, `verify` and `updateAAD` on the three types (30 call shapes), and
  the detector moves from recording-only to agent-fed (53 agent-fed, 92 recording-only). `init`,
  `reset`, `wrap` and `unwrap` are not woven. The hooks pass key material, plaintext and
  signatures straight through and keep none of it. Test first: `SharedCryptoWeavingTest` missed
  all 7 call sites before the change; `SharedCryptoWeavingSparesConfinedUseTest` holds per-call,
  per-thread and monitor-guarded primitives silent; `AgentCryptoHooksTest` checks each of the
  30 hooks against a tag, signature or plaintext computed without it.

- **A shared `DecimalFormat` or `SimpleDateFormat` reached through `format(Object)` or
  `parseObject(String)`, and a shared `MessageFormat`, are now reported (#1319).** The agent wove
  `format(double)`, `format(long)` and `format(Date)` only, so `MONEY.format(12.5)` on a static
  `DecimalFormat` was a VERDICT and `MONEY.format(new BigDecimal("12.50"))`, the ordinary call in
  money code, drew nothing. One entry on `java.text.Format` now covers `format(Object)` and
  `parseObject(String)` whatever the receiver is typed as, and its hook records a `NumberFormat`
  or a `SimpleDateFormat` with the detector it already had. A `MessageFormat` (`format(Object)`,
  `parse(String)`) is reported by `SharedDecimalFormatDetector`, worded as a `MessageFormat`.
  Any other `Format`, the immutable view of a `DateTimeFormatter` among them, is called and not
  recorded. Test first: `FormatObjectWeavingTest` missed all 7 call sites before the change;
  `FormatObjectWeavingSparesConfinedUseTest` holds per-call, immutable and monitor-guarded
  formats silent. Corpus pairs `idiom_sharedFormat_formatsABigDecimal` and `idiom_sharedMessageFormat_formats`.

- **An `AtomicBoolean`, `AtomicInteger` or `AtomicLong` used as a completion flag now orders what
  was written before it (#1315).** A thread that wrote a plain field and then called
  `done.set(true)`, and another that spun on `done.get()` and then read the field, drew an
  `AtomicityValidator` PROMPT finding ("no lock and no happens-before edge"), while the same code
  with a `volatile boolean` or an `AtomicReference` was silent: only those two fed the
  happens-before model. A woven `set`, `getAndSet`, `compareAndSet`, increment, decrement or add
  on a primitive atomic now releases the atomic before the store, and a woven `get` acquires what
  the store whose value it returned published; `AtomicBoolean.get` is woven for this
  (`fields=true`). A flag set before the field is written still reports, and a `compareAndSet`
  that loses publishes nothing. Test first:
  `AtomicFlagPublicationWeavingTest` (8 of its 11 cases failed before the change), and the corpus
  pair `idiom_atomicFlag_publishesPlainData` / `idiom_atomicFlag_setBeforeTheData`.
- **A `FutureTask` the caller runs itself now orders its callable before `get()` (#1307).** One
  thread calling `task.run()` and the others reading what `task.get()` returned, the Memoizer
  idiom, drew an `AtomicityValidator` PROMPT finding ("no lock and no happens-before edge"),
  because only a task an executor runs was wrapped. A woven `FutureTask.run()` now releases to
  the task when the run ends and a woven `Future.get` acquires it. A `run()` the JDK calls, a
  `super.run()` and `runAndReset()` are not woven. Test first:
  `AgentHappensBeforeFeedTest.aDirectlyRunFutureTaskPublishes`, and the corpus pair
  `idiom_futureTask_runByOneThreadAndGotByTheRest` / `idiom_futureTask_resultWrittenAfterTheRun`,
  whose correct row was reported before the change.

- **A shared `java.util.BitSet` mutated from several threads is now reported (#1297).** `BitSet`
  is neither a `Collection` nor a `Map`, so no woven call reached a detector and six threads
  calling `set` on one instance with no lock drew nothing, although `set` is a read-modify-write
  of one `long` word and loses a bit. Twenty new `CollectionAccessWeaver` entries cover every
  overload of `set`, `clear`, `flip`, `get`, and `and`, `or`, `xor`, `andNot`, `cardinality`,
  `nextSetBit`, `nextClearBit`, `length` and `isEmpty`, recorded against the instance for
  `SHARED_COLLECTIONS`; accesses under the `BitSet`'s own monitor count as guarded. Not woven:
  `previousSetBit`, `previousClearBit`, `intersects`, `size`, `stream`, `toLongArray` and
  `toByteArray`, all reads. Test first: the corpus pair `idiom_bitSet_setByEveryThread` /
  `idiom_bitSet_setUnderItsOwnMonitor` failed the idioms lane before the change because the
  unlocked row was silent.

- **An object published through a concurrent collection is no longer reported as an unordered
  publication on its most common routes (#1294).** The happens-before model heard about
  `Map.put`/`get` and the queue offer and take forms only, so a value built inside
  `ConcurrentHashMap.computeIfAbsent` and read by every caller, or a listener added to a
  `CopyOnWriteArrayList` and read in a for-each, drew "set to one constant by one thread and read
  by another with no lock and no happens-before edge" from `ATOMICITY_VIOLATIONS`. The existing
  hooks now release an element before `Collection.add`, `addAll` and `List.set`, and the value a
  `compute`, `computeIfAbsent`, `computeIfPresent` or `merge` function returns before the map
  stores it; and acquire on `List.get`, `Queue.peek`, `Queue.element`, each element of a for-each,
  and the value a `compute`-family call returns. Only for containers whose contract orders the
  hand-off (`HappensBefore.publishesElements`): an `ArrayList` or a `HashMap` still orders
  nothing, and a set's refused `add` withdraws its release. A for-each over such a container now
  gets a delegating iterator, not the container's own class. A second change covers
  `stream()` (each element is received as the pipeline reaches it) and six calls the agent did
  not weave before: `Iterable.forEach`, `Map.forEach`, `Map.getOrDefault`, `Map.putIfAbsent`
  (a refused one withdraws its release, and the value already there is received),
  `Deque.peekFirst` and `Deque.peekLast`. A third slice covers the values of an iterated
  `entrySet()` (the entry's key and value are received with it, through a for-each, `forEach`
  or `stream()`) and eight `NavigableMap` calls the agent did not weave before: `firstEntry`,
  `lastEntry`, `floorEntry`, `ceilingEntry`, `lowerEntry`, `higherEntry`, `pollFirstEntry` and
  `pollLastEntry`; corpus pairs `idiom_skipListMap_*` and `idiom_concurrentHashMap_*EntrySet`/
  `*entryValue*`, both correct rows red against the previous jar. A fourth slice, found by
  28 probes of which 19 were reported, covers 23 more calls the agent did not weave:
  `Vector.elementAt`, `firstElement` and `lastElement`; `Stack.push` (which now publishes),
  `peek` and `pop`; `getFirst` and `getLast` on a `Deque` or a `List`;
  `Deque.descendingIterator`; `SortedSet.first` and `last`; `NavigableSet.floor`, `ceiling`,
  `lower`, `higher`, `pollFirst` and `pollLast`; the three `Collection.toArray` forms, which receive
  every element they hand out; and `parallelStream()`, received on the thread whose part of the
  pipeline reaches the element. Corpus pairs `idiom_vector_*`, `idiom_stack_*`,
  `idiom_skipListSet_*` and `idiom_copyOnWriteList_element*`, all four correct rows red against
  the previous jar. Not covered yet and still open on #1294: an object published as a map
  **key**, `listIterator()`, the `elements()` and `keys()` enumerations, `ConcurrentHashMap`'s
  `search` and `reduce` forms, and `drainTo` into a non-list. Test first in `AgentHappensBeforeFeedTest`, eight tests red
  before the changes, each row with a twin that keeps its finding. New corpus idiom pairs
  `idiom_computeIfAbsent_*`, `idiom_copyOnWriteListeners_*` and `idiom_putIfAbsent_*`: every
  correct row failed the idioms lane against the previous jar.

- **A volatile field that threads only write no longer draws a TOCTOU window (#1296).** Six
  threads each storing their own value into one `volatile` field, with nothing reading it, drew
  "state changed between check/use windows on 6 threads" from `ATOMICITY_VIOLATIONS`: the line
  asked only for a write, where the compound-access line beside it asks for a read and a write. A
  blind store makes no check, so a round that only wrote a volatile field is now cleared, under
  the new verdict key `volatileBlindWrites`. A volatile field read and then written by two threads
  (volatile `count++`) still reports, and so does a plain field several threads only write, whose
  stores nothing orders. Test first in `AtomicityVerdictCountsTest`, red before the change, with
  both of those pinned beside it. New corpus idiom pair `idiom_volatileStatus_lastWriterWins` /
  `idiom_volatileStatus_countsWithReadThenWrite`: the correct row failed the idioms lane against
  the previous jar.

- **An object handed over through `BlockingQueue.drainTo` is no longer reported as raced (#1295).**
  A woven `take` or `poll` acquired what the element's `put` published, but a drain names no
  element, so it acquired nothing: an order built by one thread, put on a queue, drained into a
  list by another and updated there drew "mixed read/write compound access across 2 threads" from
  `ATOMICITY_VIOLATIONS`. Both `drainTo` forms now acquire each element they moved when the target
  is a `List`, where a drain appends and the moved elements are the last ones. A drain into any
  other collection still orders nothing. Test first in `AgentHappensBeforeFeedTest`, red before the
  change, with the unwoven drain as the twin that keeps its finding. New corpus idiom pair
  `idiom_drainTo_handsOffAMutableObject` / `idiom_drainTo_producerKeepsWritingAfterThePut`: the
  correct row failed the idioms lane against the previous jar.

- **A semaphore used as a signal is no longer reported as a permit leak.** `SEMAPHORE` counted a
  release only against a semaphore an acquisition had already registered, so releases recorded
  before the first acquisition were dropped. That is the order a signal produces: one thread
  releases, another acquires. A `Semaphore(0)` released five times and then acquired five times was
  reported at `VERDICT` trust as "acquired 5 times but released only 0 times". A release now
  registers the semaphore like an acquisition does. A semaphore the run released before it ever
  acquired it is treated as a signal, so a signal nobody has awaited yet is not an over-release;
  a semaphore registered with `registerSemaphore` is still held to its declared permits, and a
  holder that returns its permit twice is still reported. A release by a thread that acquired
  nothing, on a semaphore nothing has acquired yet, was dropped before and is not concluded now.
  Tests first in `SemaphoreMisuseDetectorTest`: three were red before the change. New corpus idiom
  pair `idiom_semaphore_signalsItsWaiters` / `idiom_semaphore_takesWhatNobodySends`; the correct
  row drew the finding in a probe before the change.

- **A woven `awaitTermination` or `close` is recorded by `EXECUTOR_SHUTDOWN` (#1271).** With
  `collections=true` both calls were woven for the happens-before model (#1266), but the shutdown
  detector learned of a wait only through the recording API. A pool shut down, awaited too briefly
  and still running at analysis was reported without the note that `awaitTermination()` was
  called and timed out, so the finding read like a pool nobody waited for. Only the wording
  changes: the detector judges by the pool's own `isShutdown()` and `isTerminated()`, so no verdict
  can flip, and a pool the run did not create is still ignored. Test first in
  `AgentExecutorHooksTest`: the timed-out wait lacked the note before the change; a pool closed
  through the woven `close` stays silent.

- **A `ConcurrentHashMap` subclass that overrides none of the per-key updates is guarded like
  the map (#1259).** Since #1245 only a map whose class was exactly `ConcurrentHashMap` got the
  per-key stand-in lock, so a value mutated inside `compute` on a subclass was still reported. A
  subclass now gets it when no class below `ConcurrentHashMap` declares `compute`,
  `computeIfPresent`, `computeIfAbsent` or `merge`, checked once per class with a `ClassValue`. One
  that overrides any of them, at any depth, still gets none, since its update may run the function
  outside the map's lock. Test first in `AtomicMapUpdateWeavingTest`: the non-overriding subclass
  was reported before the change; an overriding one and a class below it still fire. The new
  `AtomicMapUpdateTokensTest` covers each of the four methods in the fast tier.

- **A `Condition.await` lets its lock go for `LOCK_ORDER` (#1256).** With the agent attached, the
  validator kept a condition's lock held through the await, so a thread that awaited it while
  holding another lock took it back inside that lock without recording the edge. Two threads
  doing that can deadlock, and nothing was reported. The five woven `await` forms now hand the
  lock's holds back to the validator for the wait and take them again after, as `Object.wait` has
  since #1243; the validator finds the lock among its recorded holds
  (`LockOrderValidator.heldLockOf`, a `ReentrantLock`, or a `ReentrantReadWriteLock` for its write
  lock's conditions). `ControlledSchedule.lockOf` could not be reused: it answers only while a
  controlled schedule is open. Test first in `ConditionAwaitFeedsLockOrderTest`: the inversion was
  silent before the change; the twin, awaiting the innermost lock, stays silent.

- **The JVM's own call-site linkage no longer reports a virtual-thread pin (#1248).** On correct code
  that takes no lock, `VIRTUAL_THREAD_PINNING` intermittently reported FACT/MEDIUM for
  `Native or VM frame on stack (Contended monitor enter)` in `ConcurrentHashMap.putVal` under
  `ReferencedKeyMap.internKey`: the JDK interning a `MethodType` while it linked a method reference
  on first use, so a `failOn = MEDIUM` build flaked. That reason on a JDK lock, with no native
  method outside the JDK on the stack, is now withheld and counted at DEBUG in
  `runner.pinning.vm-upcall`; a native method the code declared still makes it the code's pin. The
  stream keeps a JFR `Native` frame as a native `StackTraceElement` to tell them apart (`Native` on
  JDK 21.0.9, 24.0.1, 25.0.5 and 26, checked with a JFR probe). Test first in
  `JfrPinningStreamTest`: the linkage stack failed before the rule; two twins, a contended enter and
  a park under a user's native method, still report, and neutralizing the native check reddened the
  first.
  A pin's report also printed only its top three frames, which for a pin inside JDK code are all the
  JDK's; it now ends on the first frame outside the JDK, after a count of the JDK frames between
  (`VirtualThreadPinningDetectorTest.observedPin_printsTheFirstFrameOutsideTheJdk`, red first).

- **A lost `Condition` signal is reported with the agent attached (#1255).** `CONDITION_VARIABLES`
  reported only a waiter the lock shows parked, so `signalAll()` before anyone waits followed by
  `if (!ready) condition.await(30, MILLISECONDS)` was silent. The five `Condition.await` forms moved
  from the agent's lock table to its monitor table, which also gains `signal` and `signalAll`, so
  an await carries the loop back-edge `Object.wait` does, and the woven awaits and signals are
  judged by `MissedSignalDetector`'s rule inside `ConditionVariableDetector`. The new finding is
  graded PROMPT, so the detector's tier fell from VERDICT to PROMPT (catalog split now 36 VERDICT,
  77 PROMPT) and its corpus VERDICT registration was removed; the stuck waiter is still graded
  VERDICT, so a `minTrust = VERDICT` gate still fails on it. `CONDITION_VARIABLES` is now agent-fed
  (52 agent-fed, 56 that see unmodified code). Test first: two `AgentMonitorHooksTest` cases and
  the e2e pair `ConditionSignalWeavingTest` / `ConditionSignalWeavingSparesLoopTest`; dropping the
  `await` back-edge turned the loop twin red, and dropping the `signalAll` entry turned the firing
  test red. New corpus pair `agent_condition_awaitedOnce` / `agent_condition_awaitedInALoop`.

- **An `if`-guarded `Object.wait` is reported with the agent attached (#1255).**
  `SPURIOUS_WAKEUP_HAZARD` reported a wait outside a condition loop only when the body recorded
  it with `recordWait`. It now reads the woven `wait` and the loop back-edge the weaver already
  marks for `MISSED_SIGNAL`, with its own record of each thread's latest wakeup, so it works with
  `MISSED_SIGNAL` off: a wait that returned and whose thread waited again, or whose round ended,
  with no back-edge in between was an `if`'s. A wait that ends in `InterruptedException` is not
  judged. Known limits, documented in the catalog: a loop in one method around a bare `wait()`
  in another, and a timed `wait` used as a delay, are reported; `Condition.await` is still
  recording-only. `SPURIOUS_WAKEUP_HAZARD` is now agent-fed (51 agent-fed, 55 that see
  unmodified code). Test first: two new `AgentMonitorHooksTest` cases failed before the hook;
  recording the wakeup from a `finally` turned the interrupt twin red, and skipping the
  round-start settle turned the round case red. New corpus pair `agent_wait_gateCheckedOnce` /
  `agent_wait_gateRecheckedInALoop`.

- **A read-write lock upgrade is reported with the agent attached (#1255).** A write acquire made
  while the same thread holds the `ReentrantReadWriteLock`'s read lock never succeeds, and
  `LOCK_UPGRADE_DEADLOCK` reported it only when the body recorded both locks by hand. The woven
  lock hooks now ask the lock, before each write acquire, whether the calling thread holds its
  read lock and not its write lock. A blocking `lock()` or `lockInterruptibly()` is reported as
  the deadlock, recorded before it hangs; a `tryLock()`, timed or not, as an upgrade that always
  fails, since the code it guards never runs (also `HIGH`, new `recordWriteLockTryAttempt`). The
  javadoc's release-then-acquire order, a writer re-entering under its own downgrade, and a try
  that fails on another thread's read lock stay silent. `LOCK_UPGRADE_DEADLOCK` is now agent-fed
  (50 agent-fed, 54 that see unmodified code). Test first: three new `AgentLockHooksTest` cases
  failed before the hook, went red again with the hook dropped, and the silent twin went red with
  the write-holder exemption removed. New corpus pair `agent_readWriteLock_upgradedUnderRead` /
  `agent_readWriteLock_releasedBeforeWriting`.

- **A periodic scheduled task that throws is reported (#1254).** A task given to
  `scheduleAtFixedRate` or `scheduleWithFixedDelay` that throws is cancelled for good by its
  executor, and the exception goes into a `ScheduledFuture` nobody reads, because nobody reads a
  periodic task's future: the heartbeat stops and the test passes. The agent now substitutes both
  calls, schedules the task unchanged and hands its future to `FUTURE_IGNORED`, which reports it
  when the future has failed at analysis, unless a woven `get` threw that failure into the body.
  A periodic task still scheduled, or cancelled, draws nothing. Same tier and severity as the
  discarded-submit finding (`HIGH`). A one-shot `schedule(...)` whose future is dropped is not
  woven and still draws nothing (#1281). Test first: the two firing cases in
  `AgentExecutorHooksTest` failed with the periodic findings dropped, the read twin failed with the
  read excuse removed, and `ExecutorFeedWeavingTest` failed with the `scheduleAtFixedRate` weaver
  row removed. New corpus pair `agent_future_periodicTaskThrows` / `agent_future_periodicTaskCatches`.

- **`FutureCapture.awaitDone` no longer throws for a cancelled future (#1251).** It called
  `future.get` and caught only the checked exceptions, so the unchecked `CancellationException`
  that `get` reports for a cancelled future escaped, and a test that cancelled a future and then
  inspected the capture died in `awaitDone` before its assertions. The javadoc promises a return
  once the future completes, with `AssertionError` as the only throw, and a cancelled future has
  completed. It now returns with the capture failed and `getError()` the `CancellationException`,
  as the completion callback had already recorded. No signature changes; the behaviour now matches
  the documented one. A dependent stage cancelled through its source keeps capturing the unwrapped
  `CancellationException`, and `awaitAsync` keeps rethrowing it; both are now pinned by tests.
  Test first: `AsyncAssertTest.awaitDone_onACancelledFuture_returnsAndCapturesTheCancellation`
  failed with the `CancellationException` before the fix.

- **A check then an increment on an atomic is reported (#1249).** `if (n.get() < LIMIT)
  n.incrementAndGet()` admits past the limit when two threads pass the check together, and drew
  nothing: `ATOMIC_NON_ATOMIC_UPDATE` paired a read only with a plain `set`, and `incrementAndGet` was
  not woven at all. The agent now substitutes `incrementAndGet` and `getAndIncrement` on
  `AtomicInteger`, and the increments, decrements, `addAndGet` and `getAndAdd` on `AtomicLong`; the
  `AtomicInteger` decrement and add forms it already substituted now feed the detector too. A thread's
  `get` followed by its own arithmetic update is reported when another thread's update of the atomic
  landed between the two and no lock was held across them, graded `PROMPT` on `HEURISTIC` evidence,
  since the agent cannot see that the update depended on the check. A standalone increment, a `get`
  then `compareAndSet` loop and `updateAndGet` stay silent. Test first: the new
  `AtomicNonAtomicUpdateDetectorTest` row failed before the rule, and the corpus idiom row
  `idiom_boundedAdmission_checkThenIncrement` was silent before the weaving, beside its
  compare-and-set twin, which stays silent.
- **An isEmpty or peek check then a remove on a concurrent queue is reported (#1249).**
  `if (!queue.isEmpty()) queue.remove()` on a `ConcurrentLinkedQueue` or a `BlockingQueue` throws
  `NoSuchElementException` when another consumer takes the last element in between, and takes a job
  the check never saw when there are more, and drew nothing. The agent now substitutes
  `Queue.isEmpty` and `Queue.element`; a non-empty `isEmpty` or a `peek` notes the head, and the
  thread's next `remove()` or `element()` on that queue in the same round is reported by
  `BLOCKING_QUEUE` when it returned another element, or threw, and the noted head has left the
  queue. A head still in the queue was passed by an insertion ahead of it and stays silent, and a
  `poll` or `take` after the check is the safe form and consumes it. Graded `PROMPT` on `HEURISTIC`
  evidence at `HIGH` severity; the detector was already `PROMPT`, so no tier moves. Test first: the
  five firing cases of `AgentQueueCheckThenActHooksTest` failed before the rule; breaking the
  insertion guard turned the priority-queue twin red, and dropping the `isEmpty` weaver row turned
  `CheckThenActWeavingEndToEndTest` red. The corpus idiom row `idiom_takeOneJob_isEmptyThenRemove`
  fires, beside its `poll` twin, which stays silent.
- **A size or isEmpty check then a put on a concurrent map is reported (#1249).** `if (map.size() <
  LIMIT) map.put(k, v)` on a `ConcurrentHashMap` overfills the map when two threads pass the check
  together, and drew nothing: `CONCURRENT_MAP_CHECK_THEN_ACT` paired only a keyed check with a put
  of the same key, and `size` and `isEmpty` were not woven. The agent now substitutes `Map.size` and
  `Map.isEmpty`, and on a `ConcurrentMap`, `Hashtable` or `Collections.synchronizedMap` the
  thread's next `put` or `remove` on that map in the same round completes the pair. It is reported
  when another thread's `put` or `remove` on the map landed between the two and no lock was held
  from the check through the act, graded `PROMPT` on `HEURISTIC` evidence, since the agent cannot
  see that the act depended on the check. **Tier change:** the report now grades each finding, so
  `CONCURRENT_MAP_CHECK_THEN_ACT`'s detector-wide tier is `PROMPT`, its weaker path, and its
  corpus pair moved to the commented section of `verdict-evidence-corpus`. A keyed pair is still
  graded `VERDICT` and still trips a `minTrust = VERDICT` gate; what changes is the `trustTier`
  attribute a listener sees on the detector's report, and the catalog split, now 37 VERDICT and
  76 PROMPT. Test first: the new `AgentMapCheckThenActHooksTest` rows failed before the rule;
  breaking the lock excuse turned the monitor twin red, and dropping the `size` weaver row turned
  `CheckThenActWeavingEndToEndTest` red. The corpus idiom row `idiom_boundedMembership_sizeThenPut`
  fires, beside its monitor-guarded twin, which stays silent.

- **A `CyclicBarrier`'s barrier action is ordered with the parties (#1267).** The `await` edge
  from #1246 ordered each party's arrival before every return, but the barrier action runs on the
  party that trips the barrier, inside its `await`, after that party's release and before any
  acquire. So a party's write before `await` read by the action, and the action's write read by a
  party after `await`, each kept an `AtomicityValidator` finding on correct code. The tripping
  party, seen under the barrier's lock as the last to arrive, now acquires the generation before
  its `await`, and releases again before giving up the lock once `await` returns 0, which no other
  party can return without. Test first in `BarrierEdgeWeavingTest`: two new cases, one for each
  direction, failed before the change, and a third, a write the action makes and a thread that
  never awaited reads, keeps its finding. Idiom pair `idiom_cyclicBarrier_actionTotalsTheResults`
  / `idiom_cyclicBarrier_partyTotalsAfterTheAwait`.

- **A task executed on `Executors.newSingleThreadExecutor()` is part of the run (#1269).** On
  JDK 21+ that factory returns a delegating wrapper the JDK builds itself, and the woven `execute`
  looked through such a wrapper only when a woven `unconfigurable*` call had made it (#1107), so
  the task ran unwrapped, its pool thread was never attributed to the run and every access it made
  was dropped: a race between a test body and the task was never reported. With
  `collections=true` the executor behind any JDK-built wrapper is now read from its own field and
  judged as if called directly. Test first in `SpawnedWorkAttributionWeavingTest`, whose two new
  cases failed before the change (the race was silent, the ordered case dropped the task's
  write), with the idiom pair `idiom_singleThreadExecute_readsAfterAwaitTermination` /
  `idiom_singleThreadExecute_readsBeforeAwaitTermination`.

- **Correct `Phaser` code is no longer reported as a race (#1265).** A phase advance was not an
  edge in the happens-before model, so a worker that wrote a plain field, called
  `arriveAndAwaitAdvance` and then read what the other parties wrote was reported by
  `AtomicityValidator` at `PROMPT`/`HIGH`. With `collections=true`, `arrive`,
  `arriveAndDeregister` and `arriveAndAwaitAdvance` now release into the phase they arrive in, and
  `arriveAndAwaitAdvance`, `awaitAdvance` and both `awaitAdvanceInterruptibly` overloads acquire it
  once the phaser has moved past it. The phase is keyed by the root phaser, so children of one
  tiered phaser order each other, and a terminated phaser orders nothing. Test first in
  `PhaserEdgeWeavingTest`, whose five ordered cases were reported before the change; keying every
  phase alike turns its next-phase twin red. Idiom pair `idiom_phaser_readsAfterTheAdvance`, whose
  silent row reports again with the weave removed.

- **Reading what a pool's tasks wrote after the pool terminated is no longer reported (#1266).**
  `awaitTermination` and `ExecutorService.close` were not edges in the happens-before model, so a
  submitter that read its tasks' results after `awaitTermination` returned `true`, or after a
  `try (var pool = Executors.newVirtualThreadPerTaskExecutor()) { ... }` block, was reported by
  `AtomicityValidator` as a race. With `collections=true` each task a woven `submit` or `execute`
  wraps now releases into its executor as it ends, and both calls are woven to acquire it once the
  executor reports itself terminated. An `awaitTermination` that returned `false` orders nothing,
  and so does `close` on the common pool, which waits for nothing. Test first in
  `TerminationEdgeWeavingTest`, whose three ordered cases reported before the change, with two
  idiom pairs in the corpus.
- **Correct `CyclicBarrier` code is no longer reported as a race (#1246).** `await` was not an
  edge in the happens-before model, so threads that each wrote their own field, met at a barrier
  and then read every field were reported by `AtomicityValidator` with the text a real race gets.
  With `collections=true` the agent now weaves both `await` overloads: each releases into the
  generation it arrives in and acquires it on a normal return. The generation is read under the
  barrier's own lock inside the hold the arrival takes, so a party already arriving for the next
  generation cannot publish into the one a slower party is returning from; a broken barrier, a
  timeout or an interrupt orders nothing. The agent opens `java.util.concurrent` to the library
  under `collections=true` for this read. A barrier action's own writes are still not ordered, and
  a `Phaser` is still not an edge (#1265). Test first in
  `BarrierEdgeWeavingTest`, whose two barrier rows reported before the change, with an idiom pair
  in the corpus.
- **A value mutated inside `ConcurrentHashMap.compute` is no longer reported (#1245).** The map
  runs `compute`, `computeIfPresent`, `computeIfAbsent` and `merge` atomically for the key under a
  lock inside the JDK the lockset cannot see, so `AtomicityValidator` reported a value bumped inside
  the function with the same text as the broken twin that bumps it after a `get`. With
  `collections=true` the four calls are now woven, and on a `ConcurrentHashMap` the hook holds a
  per-(map, key) stand-in lock for the call (`AtomicMapUpdateTokens`). Two keys sharing one value,
  `ConcurrentSkipListMap.compute` and every other map get no stand-in and still report. Test first
  in `AtomicMapUpdateWeavingTest`, which failed on the three correct shapes before the change, with
  an idiom pair in the corpus.

- **`LockOrderValidator` no longer reports lock orders that cannot deadlock (#1242).** It unioned
  every thread's nesting edges and reported any pair seen both ways round, at `VERDICT` tier and
  `CRITICAL` severity, so a correct build failed under `failOn = CRITICAL, minTrust = VERDICT` for
  three deadlock-free shapes: both orders taken inside one outer gate lock, the `tryLock` back-off
  (JCIP listing 13.3), and one thread taking both orders in turn. Each edge now keeps the thread
  that made it and the other locks it held, and a pair or cycle is reported only when its edges
  come from different threads with no lock in common. A successful `tryLock` counts as held but is
  never the waiting side, and `recordLockAcquisition(Object, boolean)` lets a hand-recorded test say
  the same. The agent-fed fixture `LockOrderInversionBean` was itself the back-off shape and now
  blocks on both locks. Tests first in `LockOrderValidatorTest`, with idiom rows for the gate lock
  and the back-off and a broken twin for each.

- **A lock-order inversion behind a reentrant hold is reported (#1244).** The validator kept the
  locks a thread held as a set, so the first release of a lock taken twice dropped it while it was
  still held, and the inversion behind it went unreported. Holds are now counted, and re-entering a
  held lock, which cannot block, records no edge.

- **A lock-order inversion on `synchronized` is reported (#1243).** With the agent attached and
  `fields=true`, woven `synchronized` blocks and methods fed the lockset and the controlled schedule
  and stopped there, so nested `synchronized` taken both ways round drew nothing while the same
  shape on two `ReentrantLock`s was reported. They now reach `LockOrderValidator` too. A
  synchronized method's hold is re-confirmed with `Thread.holdsLock`, since no exit is woven when an
  exception leaves it, and `Object.wait` gives the monitor back for the wait. Verified by
  `MonitorWeavingFeedsLockOrderTest`, which goes red with the delivery removed, and by an agent pair
  in the corpus. The corpus pair lane's `ORDER_GUARD` was a monitor that relied on monitors not
  being seen, and is now a semaphore.

- **The rest of a parallel stream pipeline is lent the run (#1172).** A `mapMulti` lambda, boxed
  or primitive, and a stage behind a primitive stream's `unordered()` or any stream's `onClose`, ran
  on the common pool's workers unattributed, and so did a `Collector`'s own supplier, accumulator
  and combiner. A race inside them was dropped as noise. Each is now woven like the other stages. A
  pipeline ended by `iterator()` lends its stages the run inside each `hasNext` and `next`, and
  orders the caller after them when the call returns, so reading what an element wrote is not
  reported. Tests first in `AgentParallelStreamHooksTest`. A pipeline ended by `spliterator()`
  stays unattributed (#1240).

- **A `ThreadPoolExecutor` subclass with a `beforeExecute` or `afterExecute`, or a pool with a
  rejection handler class of its own, is observed (#1173).** A woven `execute` wraps a task inside a
  run so the task is ordered after the call and its thread attributed to the run (#1155). A pool
  whose own methods would have been handed that wrapper kept its tasks unwrapped, so a race inside
  them was dropped as noise. The new `PoolTaskWeaver` rewrites those overrides and a handler's
  `rejectedExecution` to be handed the caller's own task, and tells the library which classes it
  rewrote, so such a pool is wrapped for like a plain one. A woven `getQueue()` now holds the
  caller's tasks too. It finds and removes them by those tasks, and a task taken out of the queue
  is told to the controlled schedule as never going to run, as `shutdownNow` and `remove` already
  did. `PoolTaskOverrideWeavingTest` failed before the change with the task left unwrapped. A pool
  overriding `execute`, `remove` or `shutdownNow`, and a lambda or method-reference handler, stay
  unwrapped (#1238).

- **`KOTLIN_MUTEX_REENTRANCY` names the coroutine behind `select { mutex.onLock { } }` (#1220).**
  A mutex taken through a `select` clause held no owner token of the agent's, so a coroutine that
  then locked it again from a `coroutineScope` or `supervisorScope` block hung exactly like the
  reported case and nothing was reported (`Findings were: []` in the new fixture before the change).
  `select` is inline, so its clauses are registered in the caller with `SelectBuilder.invoke`; the
  agent now replaces the two `SelectClause2` registrations with hooks that also take the enclosing
  coroutine's continuation. A `Mutex`'s `onLock` clause is registered with the agent's owner token
  where it had none, kept with the caller's `Job`, and counts only once the mutex says the clause
  won. Every other clause is registered unchanged. Proven against real kotlinx 1.11 in
  `consumer-fixture-langs/kotlin`, with a silent twin for a clause that lost and one released
  before the relock. A `tryLock` outside any suspend function still names no coroutine (#1236).

## [1.14.2] - 2026-11-08

### Upgrading

Like 1.14.1, this patch carries what [SUPPORT_POLICY.md](SUPPORT_POLICY.md) calls minor: a new
detector, and detectors that now fire on cases they missed. The owner chose on 2026-11-08 to keep
the patch number. Each change below can turn a green build red, on a real defect or on a test that
never ran:

- A `@TestTemplate` method in a class annotated `@AsyncTest` that is `private`, `static` or returns
  a value now fails discovery (#1149). It never ran; declare it `void`, package-private or wider,
  on an instance.
- With the agent attached, more code is observed: the lambdas of a parallel `Stream`, `IntStream`,
  `LongStream` or `DoubleStream` beyond `forEach` (#1172), tasks given to `execute` on a
  `ThreadPoolExecutor` subclass that overrides none of the methods handed the run's wrapper (#1173),
  and `Runtime.getRuntime().gc()` (#1179). A race or an explicit collection there is now reported.
- `AtomicityValidator` no longer excuses a lost update on an object handed between threads as a
  settled cache (#1133). It was excused unless the race landed in the last two rounds.
- `KOTLIN_MUTEX_REENTRANCY` is new. A bare `@AsyncTest` runs `Preset.ESSENTIALS` and not this
  detector; it runs under `detectAll = true` or `includes=`, and needs the agent with
  `collections=true`.

Two changes remove findings: the woven `log(gauge.get()); gauge.set(queue.size());` false positive
1.14.1 shipped (#1187), so the `ATOMIC_NON_ATOMIC_UPDATE` exclusion its Upgrading note suggested can
go, and the livelock snapshot rule that reported a correct `SynchronousQueue` hand-off (#1180).


### Added

- `KOTLIN_MUTEX_REENTRANCY` (149th detector): a Kotlin coroutine `Mutex` locked again by the
  coroutine that holds it (#1007). kotlinx `Mutex` is not reentrant, so a `withLock` inside a
  `withContext`, `coroutineScope` or `withTimeout` block of the same `withLock` waits for an unlock
  that never comes, and the coroutine hangs. With the agent (`collections=true`), `KotlinMutexWeaver`
  substitutes each `lock`, `unlock` and `tryLock` call site, the ones an inlined `withLock` compiles
  to included, matched by owner, name and descriptor, since kotlinx may not be on the agent's class
  path. A lock called without an owner is made with a fresh owner token of the agent's, which
  kotlinx compares by identity and so treats exactly as no owner; the hook keeps it with the calling
  coroutine's `Job`, read from the continuation. A lock that waits while the mutex's own `holdsLock`
  says the caller's token, or that of a coroutine suspended for its scope, holds it is reported, so
  an unlock the agent does not see cannot leave a stale holder (#1221), and a lock that had to wait
  counts once it is granted (#1220). A `tryLock` takes no continuation, so the agent passes the one
  of the suspend function or lambda it is called in, and a mutex it takes holds the caller's token
  too (#1220). It errs toward silence: a coroutine that took the mutex with `select`, with a
  `tryLock` outside any suspend function, or with a lock outside `includes=` holds no token, and a
  `launch` or `async` child
  is not part of its parent. `VERDICT`, backed by a corpus pair in both directions. Proven against real kotlinx 1.11 in `consumer-fixture-langs/kotlin`, red with the weaver
  off, with a silent twin.

- **The silent hand-off corpus row now names the rule that cleared it (#1133).** Three CI
  occurrences of `agent_jctoolsHandOff_offererWritesAfterTheOffer` going silent showed the takes
  reaching `AtomicityValidator` and every round still clearing, with nothing saying which of its
  rules did it. `AtomicityValidator.verdictCounts(fieldSuffix)` (internal API) counts, per field,
  which rule decided each multi-thread group in the last analysis: `reported`, a lockset answer, a
  per-instance excuse, a happens-before rule or the volatile single-writer rule. The analysis and
  its findings are unchanged; it only names the branch it already took. The hand-off rows print the
  counts, and how many findings landed with no subject, next to their existing evidence, so the
  next occurrence separates an excuse inside the validator from a finding credited to nobody.
  `AtomicityVerdictCountsTest` pins the counts.

### Changed

- Dependencies bumped to their latest stable releases: error-prone 2.50.0 to 2.52.0 (with NullAway 0.14.2 to 0.14.3), PMD 7.28.0 to 7.29.0, Checkstyle 14.3.0 to 14.4.0, Guava 33.7.2 to 33.8.0, Netty 4.2.19 to 4.2.20, Spring 7.0.9 to 7.0.10, Byte Buddy 1.18.16 to 1.18.17, Pitest 1.30.1 to 1.30.2, japicmp plugin 0.26.5 to 0.27.0, vibetags 1.4.0 to 1.4.1, the Gradle plugin pins (errorprone 5.2.0, JMH 0.7.4, IntelliJ platform 2.20.0, logback 1.6.6), the Copilot CLI 1.0.105, and the GitHub Actions SHAs (harden-runner 2.22.3, gradle actions 6.4.1, CodeQL 4.39.1, setup-java 6.2.0, cosign-installer 4.1.3, claude-code-action).

### Fixed

- `CompletableFutureObtrudeDetector` and `ThreadPoolDeadlockDetector` no longer fail analysis while
  a worker is still recording, which dropped the run's whole report (#1212). The first put a future's
  thread name into its violation before `recordObtrude` had set it, a `NullPointerException`; a future
  registered but not yet counted is now left out. The second listed the pools, then read its risk total
  afterwards, so a submission recorded in between reported an issue with no structured violation; the
  total now comes from the pools the same pass lists.
- `AtomicNonAtomicUpdate` no longer reports a plain store whose value was never built from the
  atomic read it followed. `gauge.get()` used for a log line, then `gauge.set(queue.size())`, lost no
  update, and was reported as one (#1187). The agent now analyses each class's bytes, decides per store
  whether the stored value was derived from a read in the same method, and weaves a store that was not
  through a hook that reports it as an update with no read before it. Covers `set`, `lazySet`,
  `setPlain`, `setOpaque` and `setRelease` on `AtomicInteger`, and `set`, `lazySet` and `setRelease` on
  `AtomicLong`. A store the analysis cannot read keeps the old finding. Applies with `fields=true`.
- The same analysis follows a call into a helper of the same class that no subclass can replace
  (static, private, final, or in a final class): `gauge.set(sizeAfterNoting(gauge.get()))`, where the
  helper logs its argument and returns `queue.size()`, is no longer reported, while
  `gauge.set(plusOne(gauge.get()))` still is, and so is `gauge.set(current() + 1)` with the read inside
  `current()`, which the per-method pass missed (#1190). A call into another class, or into a method a
  subclass may override, still counts its arguments as reaching its result.
- The verdicts come from the bytes the weaver is handed, buffered whole before any method is woven,
  not from a second copy of the class file read from its loader. When an earlier transformer had
  added an atomic store to a method, the loader's copy matched its verdicts to the wrong stores by
  ordinal, and a real `set(get() + 1)` could be woven as an unrelated store and go unreported (#1191).
  The analysis also skips a class whose constant pool names neither `AtomicInteger` nor `AtomicLong`,
  and summarises only the helpers a storing method can reach. Measured on JDK 26 over Guava 33.7.2
  (1964 classes, 18 naming an atomic): the buffering adds 24.7 µs per class, about one more pass of
  the weave Byte Buddy already makes (23.3 µs), and the analysis 6.0 µs; the loader re-read it
  replaces cost 23.5 µs plus a 14.7 µs tree parse of every class (#1192). Applies with `fields=true`.
- `ExplicitGcDetector` now hears `Runtime.getRuntime().gc()` with the agent attached
  (`collections=true`), as it already heard `System.gc()`. Its javadoc and the catalog said it
  detected both, but only the static call was woven, so the same full collection was reported or not
  depending on how it was spelled (#1179).
- A `@TestTemplate` method in a class annotated `@AsyncTest` now fails discovery when it is
  `private`, `static` or returns a value, as an `@AsyncTest` method already did. It takes the class's
  settings and JUnit skips it with only a warning, so the build passed with nothing run (#1149). A
  template that is only meta-annotated `@TestTemplate`, such as `@ParameterizedTest`, belongs to
  another extension and keeps JUnit's warning.
- `LivelockDetector` no longer reports a thread as a livelock candidate from five state changes in
  ten `captureSnapshot()` samples. A correct `SynchronousQueue` hand-off between two workers, sampled
  by a watcher, swings each between RUNNABLE and WAITING the same way and was reported at `CRITICAL`
  in 12 of 50 runs (#1180). A livelock that never finishes is still reported when its round times
  out, and the snapshot starvation and no-progress rules are unchanged.
- With the agent attached, a task given to `execute` on a `ThreadPoolExecutor` subclass is now
  observed when the subclass overrides none of `beforeExecute`, `afterExecute`, `execute`, `remove`
  and `shutdownNow`, the methods that would be handed the wrapper the run queues. A pool that only
  names its threads or overrides `terminated` drew nothing before (#1173). A subclass that does
  override one is still left alone.
- A custom `RejectedExecutionHandler` is no longer handed that wrapper in place of the task it
  rejected: a pool whose handler is not one of the JDK's four policies has its tasks left unwrapped,
  so a handler that re-queues or matches on its own task type gets it back (#1173).
- With the agent attached, the lambdas of a parallel `Stream` are now observed on the common pool's
  workers, not only `forEach`'s action (#1172). A lambda given to `map`, `filter` or `peek` runs for
  the run while the terminal operation does, and so do the lambdas of `forEachOrdered`, `collect`,
  `reduce`, `min`, `max` and the matches; `toList`, `toArray`, `count` and the finds end a pipeline
  the same way. A plain counter or a shared `ArrayList` in a parallel `map` drew a finding only from
  the caller's own elements before. A combiner, a `reduce` operator or a comparator is ordered after
  the subtasks that built what it merges, so a correct three-argument `collect` stays silent.
  `IntStream`, `LongStream` and `DoubleStream` are followed the same way: `map`, `filter`, `peek` and
  `mapToObj`, and the terminal operations `forEachOrdered`, `reduce`, `collect`, the matches, `sum`,
  `count`, `average`, `min`, `max`, `summaryStatistics`, `toArray` and the finds. A pipeline stays
  followed across `Stream.mapToInt`, `mapToLong` and `mapToDouble`, a primitive stream's `mapToObj`
  and `boxed`, so `list.parallelStream().mapToInt(...).sum()` reaches the workers. A pipeline stays
  followed through `sorted`, `distinct`, `limit`, `skip`, `parallel()`, `sequential()`,
  `unordered()`, `asLongStream` and `asDoubleStream`, so `list.stream().map(...).parallel().sorted()`
  is followed too, and the lambdas of `flatMap`, `takeWhile`, `dropWhile` and the remaining
  primitive-to-primitive maps run for the run. A `sorted` comparator is ordered like a combiner. A
  `mapMulti` lambda, a pipeline ended by `iterator()` and a `Collector`'s own functions are still not
  followed.
- A happens-before clock past its 4,096-thread cap now drops the entries of threads that have ended
  before those of running ones (#1172). It dropped the lowest ids first, and a long run starts
  thousands of workers after the common pool's threads, so the pool threads, still working, went
  first. A suite that had started more than 4,096 threads then reported a correct parallel
  `collect` as a race (the corpus row `idiom_parallelCollect_containerPerSubtask`, on JDK 25 and
  26), and could report the read of a parallel `forEach`'s result the same way. Dropping an entry
  still only ever loses an edge.
- A thread whose thread-locals are cleared now keeps its happens-before clock (#1172). From JDK 24
  the common pool's workers clear their thread-locals every time they go idle and wake up again,
  often partway through one parallel stream, and the clock lived in one. The worker then started a
  fresh clock that no longer covered its own earlier accesses or what it had acquired, so a combine
  that merged a container the same worker had filled read as a race. This is what kept the corpus
  row `idiom_parallelCollect_containerPerSubtask` red on JDK 25 and 26 after the cap fix above.
- `AtomicityValidator` no longer excuses a lost update on an object nobody touched after its round
  as a settled single-check cache. The rule accepts the run going on as proof that a once-raced
  field converged, which is right for a lazily created value such as Jackson's view field, where each
  thread stores at most once. An object one thread incremented, handed to another that incremented
  it, and incremented again was excused the same way unless the race landed in the last two rounds, so
  the corpus row `agent_jctoolsHandOff_offererWritesAfterTheOffer` fired on about 10 of 240 rounds and
  went silent when none of those raced (#1133). That clause now needs every writer to have stored
  once; a field that keeps being read settles as before.


## [1.14.1] - 2026-11-04

### Upgrading

Read this before taking 1.14.1 as a routine patch. It carries what
[SUPPORT_POLICY.md](SUPPORT_POLICY.md) calls minor: detectors that now fire on cases they missed
(see Fixed), any of which can fail a build gating on that severity. Of the changes below, one removes
a finding, and four can turn a green build red, on purpose: each names a test that never ran, a check
that never failed, a key that was never verified, or an update that can be lost. The owner chose on
2026-11-04 to keep the patch number.

`DeprecatedThreadApiDetector.recordApiUse` now reports only the names in `DEPRECATED_APIS`, as it always
documented (see Fixed). A wrapper passing another name, or one spelled with parentheses such as
`"Thread.getId()"`, stops drawing a finding: pass `"Thread.getId"`, which joined the list.

`failOnBenchmarkRegression = true` now fails the test it is set on (see Fixed). A build that sets
it, has benchmarking enabled, and keeps its baseline store between runs can go red after upgrading
where it was green: those builds were logging `BENCHMARK REGRESSION DETECTED` and passing. A
`mvn clean` build cannot be affected, because the default store lives under `target/` and every
such run is a first run. To keep the old log-only behaviour, set the option to `false`.

A CI build that sets `license.key` with `-Dlicense.provider=lemonsqueezy` but no `ls.store.id` now
fails with `LICENSE MISCONFIGURED` (see Fixed). It was auto-mocked and granted without the key being
checked; set `-Dls.store.id`, or drop the key to run auto-mocked as before.

An `@AsyncTest` method that returns a value, or is `private` or `static`, now fails discovery
(see Fixed). Such a method never ran, so a build that goes red here was passing without testing it;
declare the method `void`, and package-private or wider, on an instance.

With the agent attached, two threads of a round that each read an `AtomicInteger` or `AtomicLong` and
then set it, with no lock held across both, are now a `PROMPT`/`HIGH` finding (see Fixed). A build
that fails on `HIGH` below `VERDICT` can go red where it was green. Use `updateAndGet` or a
compare-and-set loop. The check sees calls and not values, so it also reports a correct
`log(gauge.get()); gauge.set(queue.size());` (#1187); exclude `ATOMIC_NON_ATOMIC_UPDATE` on such a test,
which also drops the check for real lost updates in it. A recorded get and set is still `VERDICT`, as a finding rather than through the detector's
tier, which is now `PROMPT`.

### Fixed

- **`LIVELOCKS` no longer reports healthy code, and now reports a real spin.** On platform workers it
  reported `CRITICAL` on a body that only increments a counter, because each worker sampled itself
  `RUNNABLE` and its finished peers `WAITING`, and on the default virtual workers it saw nothing. It now
  classifies the workers still in their bodies when a round times out, through `Thread.getState()`, on
  both kinds of worker. The `runner.detector.inert detector=LivelockDetector` event is gone, and so is a
  `dumpAllThreads` per body execution.
- **`DEPRECATED_THREAD_API` reads its own list.** A name off `DEPRECATED_APIS`, such as the
  `Thread.interrupt` a wrapper around every thread call might pass, was reported at `HIGH`. The list also
  gains `Thread.getId`, deprecated since JDK 19, which a consumer fixture was already recording.
- **`VIRTUAL_THREAD_CPU_BOUND` keeps the longest segment.** It measured the one after the last yield, so
  a yield just before the end excused all the computing before it.
- **`COMPLETABLE_FUTURE_OBTRUDE_ABUSE` is agent-fed.** The agent wove `obtrudeValue` and
  `obtrudeException` and told the detector nothing, so a woven call needed a hand-written record as well.
  Its evidence class moves from `ASSERTED` to `OBSERVED`; its tier stays `PROMPT`, because a recovery path
  uses `obtrudeValue` correctly and draws the same finding.
- **Every detector has a corpus pair.** All 148 now have a row that must fire and a twin that must stay
  silent, the list of refusals is gone, and a detector with no pair fails the build. Seven agent-fed
  detectors that had only a hand-recorded pair also have a woven one (#1161, #1162, #1163). The corpus
  module no longer depends on `slf4j-nop`.
- **Waiting on your own full pool is reported through `join`, `invokeAll` and `invokeAny` too (#1175).** A task
  joining a future `supplyAsync` gave to its own pool, or calling `invokeAll` or `invokeAny` on it, makes
  the wait #1160 reports for `Future.get`.
- **`ref.set(f(ref.get()))` on an `AtomicReference` is reported without a record call (#1174).** As for
  the numeric atomics, two threads of a round are needed with no lock held across both. Storing an enum, a
  `Boolean` or `null` ends the read instead, since it builds on nothing the read returned: `AtomicReference`
  was left out at first because Jackson's `drainStatus`, a status set to a constant, was reported.
- **A spinlock flag's own reads and release are no longer reported (#1171).** A `volatile` flag taken with
  a compare-and-swap from 0 to 1 and released by writing 0 drew `PROMPT`/`HIGH` from `AtomicityValidator`
  when threads overlapped on it, intermittently on Caffeine's `StripedBuffer.tableBusy`. Once a receiver's
  flag has been won that way, its accesses are not published as data. A flag checked and set with no swap
  excludes nobody and still reports. `idiom_spinLockFlag_*` is the pair.
- **A read after `CompletableFuture.allOf(...).join()` is no longer reported.** `allOf` was not woven,
  so a join on its future ordered nothing, and correct code that read a result after it drew
  `AtomicityValidator`. A woven `allOf` now remembers its children, and observing its completion observes
  theirs, whether by a join or by a callback chained on it. A thread now remembers up to 1,024 of its
  submissions rather than 16, so getting more than 16 futures and then reading a result is ordered too
  (#1176).
- **Locked writes followed by a plain read after a join are no longer reported.** Workers writing a
  field under one lock, then a thread that joined them reading it with none, is correct and common.
  `AtomicityValidator` reported it: no lock covered the round, and a lock is no clock edge, so neither of
  its rules cleared the group. It now clears a group when each conflicting pair is covered by an edge or
  a common lock. Writes under two locks before the join, and a read with no join, still report.
- **A parallel stream's `forEach` is observed with one caller (#1156).** The common pool's workers were
  never attributed to the run, so `parallel().forEach(list::add)` threw from the race and no detector named
  it, and a plain counter published 160,229 events and drew nothing. A woven `forEach` on `Stream`,
  `IntStream`, `LongStream` and `DoubleStream` now lends the run to each worker for each element, and
  orders the caller after them when it returns, since a terminal operation has joined its tasks. Other
  lambdas in the pipeline stay unattributed (#1172). `idiom_parallelForEach_*` are the pairs.
- **Contains-then-add on a `synchronizedList` is reported (#1159).** Each call on the wrapper is safe
  and the pair is not, and nothing said so. `SYNCHRONIZED_COLLECTION_ITERATION` now also hears the woven
  `contains` and `add`, and reports two threads of a round that each saw one element absent and then
  added it with no lock held across both. It needs a real overlap, so a second thread that arrives
  after the add reports nothing, and a `Set` is left out because adding twice loses nothing.
  `idiom_synchronizedList_containsThenAdd*` is the pair.
- **A task waiting on its own full pool is reported (#1160).** `EXECUTOR_DEADLOCK` was recording-fed,
  so a task that submits to its own single-thread pool and waits drew nothing from any detector; an
  untimed wait failed the test on timeout without naming why. It is agent-fed now: a woven `Future.get`
  on a task of the pool the caller is running on is reported when every thread that pool can run is
  waiting that way with work queued. Another pool, a pool with a thread free and a cached pool stay
  silent, and so does a `ForkJoinPool`, whose waiting worker runs other tasks.
  `agent_executor_taskWaits*` is the pair.
- **Tasks given to a `ThreadPoolExecutor`'s `execute` are observed (#1155).** A plain counter in
  such tasks drew nothing while the same tasks through `submit` were reported, and
  `Executors.newFixedThreadPool` builds exactly this class. Inside a run the woven `execute` now
  wraps the task, as it already did on the other JDK pools, so the pool thread works for the run
  while it runs it and the task is ordered after the call. The pool used to be left alone because it
  hands the task back; the woven `shutdownNow` and `remove` now give back and find your own task.
  `getQueue()` still shows the wrapper to code that looks at the elements, and a subclass is left
  alone because its `beforeExecute` would see it. `idiom_poolExecute_*` is the pair.
- **`AtomicInteger.set(get() + 1)` is reported without a record call (#1157).**
  `ATOMIC_NON_ATOMIC_UPDATE` was recording-fed, so the mistake it names drew nothing from ordinary
  code. It is agent-fed now through the woven `AtomicInteger` and `AtomicLong` calls. A get then set
  is reported once two threads of a round have each done it with no lock held across both; one
  writer among readers stays silent and a compare-and-set spends the read. It sees calls and not
  values, so a woven pair is graded `PROMPT`/`HIGH`; a recorded pair stays `VERDICT`. The corpus shaped
  all of this: the first draft drew `VERDICT` findings on Spring's and Jackson's documented-safe
  caches, one because it judged the whole atomic rather than each pair, and one on a status flag in
  an `AtomicReference`. `agent_atomicInteger_*` and `agent_atomicLong_*` are the pairs.
- **Double-checked locking without `volatile` is reported (#1154).** `AtomicityValidator`'s excuse
  for a plain hint reread under the write lock (#311) never looked at what the field held, so the
  textbook broken form drew no finding from any detector. A reader that finds a plain reference
  non-null skips the recheck and may see a partly built object, so a non-volatile field whose
  writes store a reference no longer gets the excuse. A plain `int` hint keeps it, and the volatile
  form stays silent. `idiom_doubleCheckedLocking_*` is the pair.
- **A LemonSqueezy key without `ls.store.id` no longer auto-mocks in CI (#1144).** Under
  LemonSqueezy a key counted as a commercial claim only together with the store id, so a key set
  without one read as "no credentials". With `CI` or `GITHUB_ACTIONS` set that run auto-mocked
  and was granted without the key ever being checked, while the same mistake under Keygen failed
  closed. The key alone now decides for both providers, and the run fails with
  `LICENSE MISCONFIGURED` naming `-Dls.store.id`. `LicenseGuardTest` pins the decision and the
  end-to-end refusal; the latter was red with `CI=true` before the fix and is green with and
  without it.
- **A coroutine on `newSingleThreadContext` now reaches the detectors (#1107).** kotlinx wraps that
  dispatcher's `ScheduledThreadPoolExecutor` in `Executors.unconfigurableExecutorService`, and the
  woven `execute` hands a task, and with it the run, to a pool thread only on the JDK's own pool
  classes by exact class, so the wrapper's thread was never attributed and nothing a coroutine did
  on it was seen. The agent now weaves `Executors.unconfigurableExecutorService` and
  `unconfigurableScheduledExecutorService`, remembers each wrapper's delegate weakly, and `execute`
  judges a wrapper by the executor behind it, so a wrapped `ThreadPoolExecutor`, which hands its task
  back, is still left unwrapped. `AgentHappensBeforeFeedTest` pins both directions (red before), and
  `KotlinRunBlockingInsideACoroutineIsReportedTest` gained a `newSingleThreadContext` case that
  failed against the previous jar with exactly this gap. That case also showed why the factory
  call was never seen: kotlinx makes the wrapper in `ThreadPoolDispatcherKt__ThreadPoolDispatcherKt`,
  a Kotlin multifile facade part, which the compiler flags synthetic and the agent ignored with
  every other synthetic type. Facade parts (`...Kt__...`) are now woven; lambda classes and other
  synthetic types are still ignored (`AsyncTestAgentTest`, red before). A wrapper made in code the
  agent does not weave is not looked through.
- **An `@AsyncTest` that returns a value no longer passes with nothing run (#1119).** JUnit runs
  no `@TestTemplate` that returns a value and reports it only as a discovery warning, so a body
  written as `CompletableFuture<Void> body()`, the natural spelling of an async test, started zero
  tests and left the build green. The extension never sees such a method, so the check is
  `InvalidAsyncTestListener`, a launcher discovery listener registered through `ServiceLoader`. It
  fails the Jupiter engine's discovery with a message naming the method and the fix (declare it
  `void`, await with `AsyncAssert.awaitAsync`), the way JUnit treats a critical discovery issue,
  and leaves every other method's issues alone. Adds `junit-platform-launcher` in `provided` scope.
  `InvalidAsyncTestFailsTest` runs the real launcher: red before, green after, with a void
  `@AsyncTest` and a non-void plain `@Test` as the twins that must not fail.
- **A `private` or `static` `@AsyncTest`, or a Kotlin `suspend fun`, no longer passes with nothing
  run or fails with a misleading message (#1146).** JUnit 6.1.3 skips a private or static
  `@TestTemplate` with a discovery warning, `must not be private. It will not be executed`, and the
  build went green; the #1119 listener, now `InvalidAsyncTestListener`, fails discovery for those
  too and names the method. A `suspend fun` was never silent, but both of JUnit's answers misled:
  without `kotlin-reflect` the whole class failed with "requires kotlin-reflect", and with it every
  worker failed with `wrong number of arguments: 0 expected: 1`, because the runner calls the
  method without a continuation. Both paths now say to use a plain `fun` with `runBlocking`: the
  listener on the first, `AsyncTestExtension` on the second. `InvalidAsyncTestFailsTest` gained
  the private and static cases (red before), and `KotlinSuspendAsyncTestFailsTest` in the Kotlin
  fixture covers both suspend paths (red against the previous jar). An unresolvable parameter is
  left to JUnit, which already fails that test when it runs.
- **`failOnBenchmarkRegression` never failed a test.** `BenchmarkComparator` throws
  `BenchmarkRegressionException`, a `RuntimeException`, and the runner's cleanup wrapped the
  benchmark step in `catch (Exception)`, logged `Benchmark completion failed` at WARN and let the
  run pass, so the option documented as "Fail CI/CD on regression" did nothing. The runner now holds
  the exception through cleanup and throws it once every round passed and the `failOn` gate let the
  run through, so a body failure or a gated finding still outranks it. The same holds for
  `AsyncTestRunner.run`. `ConcurrencyRunnerBenchmarkTest` went red first: a 20 ms body against an
  empty-body baseline passed.
- **A run could lose its first agent events to the run before it.** The telemetry drain read its
  callback once and then drained until the ring was empty, so a drain that began just before a run
  installed its bridge, and was preempted, delivered the events that run's workers published in the
  meantime to the callback it had replaced. The run's `AtomicityValidator` never saw them and could
  report nothing for a real race: `VolatilePublicationWeavingTest` was silent that way once on CI
  (2026-10-08). The drain now resolves the callback for every event. `TelemetryRegistryTest` holds
  the drain inside the previous callback while the next one is installed, and went red first with
  the new event delivered to the old callback.

### Maintenance

- **`bump-version.sh` now moves every module's coordinate.** It matched `async-test-lib:` only, so
  README's `asyncTestAgent(...)` line was reported as prose and stayed on the previous release, in
  the 1.14.0 bump and again in this one. `SatelliteVersionsTest.installSnippetsNameTheReactorVersion`
  now fails when an install snippet names another version.
- **The corpus now pairs common concurrency mistakes written as plain code.** Three agent pairs
  give `THREAD_LOCAL_LEAKS`, `THREAD_POOL` and `COMPLETABLE_FUTURE_COMPLETION_LEAKS` their first pair
  through the woven path, and ten idiom pairs cover shared collections, get-then-put counting, lazy
  init, reads outside the lock, a lock per caller, a lock on a boxed counter, `sleep` as ordering
  and plain counters in pool tasks.
  `CorpusClaimsInDocsTest` now holds the roster table in `corpus-eval.md` to the rows; its agent-pair
  figure said 19 where the lane pairs 38, under a sentence saying nothing there was kept by hand.
- **The workflows' supply-chain settings are now a gate (#1148).** An audit of the 21 workflows
  found nothing to change: every third-party action pinned to a commit SHA, a
  read-only top-level token (`contents: read`, or `read-all` in Scorecard's own workflow), no
  `pull_request_target`, `workflow_run` or `issue_comment` trigger, and all 44 harden-runner steps on
  `egress-policy: block`. The four jobs without harden-runner are three summary jobs that run one
  shell step and no network, and `os-sensitive`, which runs on Windows and macOS only, where the
  repository already skips it. Nothing enforced any of it: Scorecard reports weekly and blocks
  nothing. `WorkflowSupplyChainTest` now fails on each, and requires the 12 job-level write scopes
  to match a reviewed list exactly. One mutant per property, a tag pin, a top-level `write-all`, an
  extra `issues: write`, a `workflow_run` trigger and an `audit` egress policy, failed all five tests.
- **Every weaver is now checked together on two-slot operands (#1147).** The weavers keep frames
  valid by inserting only stack-neutral sequences, and a `long` or `double` is the case where the
  wrong copy instruction is a `VerifyError` at the first link in a user's build. An audit of the
  insertion points found every wide path already using the two-slot forms, and
  `PersistenceHandleWeaver` skipping calls with a wide argument. `WideOperandWeavingTest` now weaves
  `WideOperandSample`, every field width volatile and plain, static and instance, in compound,
  chained and value-returning stores, increments, array elements, another object's field, a
  lambda, a `synchronized` method, a loop, a handler, constructors and `EntityManager` calls with a
  wide value beneath them, through the exact chain `install` uses. The woven class must verify and
  return what the unwoven one does for four inputs. Three mutants, a one-slot copy in the volatile
  store, in the volatile load and in the persistence weaver's two-argument copy, each failed it with
  `VerifyError`.
- **A worker that outlives its run is now pinned as unable to reach the next one (#1145).** A
  worker stuck in code that ignores interrupts can outlive the quiesce grace, and the runner then
  reports without it. An audit found no path from such a worker into a later run: every run builds
  its own executor and all context state is per thread. `ConcurrencyRunnerTest` now runs an orphan
  past its run's end on platform and virtual workers, lets it record and uninstall while the next
  run is in progress, and checks the next run keeps its own threads and context. A mutant whose
  `uninstall()` cleared every thread's context failed it on that assertion. The quiesce WARNs are
  now explained in `docs/TROUBLESHOOTING.md`.
- **The two machine review lanes run only when asked (#1137).** The Inquisitor reran on every
  push to every pull request and the Copilot lane on every opened one, spending the subscription
  token and the Copilot Free quota on work-in-progress nobody had asked a reviewer to read. Both
  now trigger on the `adversarial-review` label alone: adding it requests one review, removing and
  re-adding it the next. `AdversarialReviewOnRequestTest` fails when either lane triggers on any
  other event type or runs its first job for a label other than that one; it went red on both
  workflows before the change and on a gate replaced by `if: always()` after.
- **Gradle jobs no longer depend on a warm cache to resolve plugins.** `plugins.gradle.org`
  answers every artifact download with a 303 to `plugins-artifacts.gradle.org`, which no
  harden-runner list in `gradle-tests.yml` or `load-tests.yml` admitted, so a plugin missing from
  the Gradle cache failed with "Temporary failure in name resolution"; the IntelliJ test job also
  lacked `data.services.jetbrains.com`, which its `:test` now reads. Both failed twice on PR #1134.
  Every blocking job that admits the portal now admits its artifact host, and
  `HardenRunnerEndpointsTest` fails when one does not.
- **The licence checks' comparisons now have tests that can fail.** Two authorization defects
  passed all 53 licence tests on main, each checked by hand: an `OfflineLicense` email comparison
  that accepted any address of the licensed text's length (every existing case differed in
  length, so the character loop never ran), and a `LicenseValidationCache.isFresh` that called
  any record fresh whatever its age, so a revoked key would never be validated online again.
  `OfflineLicenseGuardTest` gained 13 cases: same-length addresses and domains, ASCII case
  folding and the Kelvin sign that `String.equalsIgnoreCase` would fold onto `k`, addresses with
  no domain, malformed payloads, a truncated signature, and the shipped verify key, which no test
  had decoded before. `LicenseValidationCacheTtlTest` stages a record's age against the TTL, and
  checks that a TTL of 0 keeps the outage grace while a negative one turns the cache off. Each new
  test went red on its defect, put in by hand.
- **A controlled round's adopted task that never joins now has a test.** `ControlledSchedule`
  marks a task done at once when a caller-runs policy runs it inline or its executor rejects it
  (#1049), and nothing ran that path. With it broken by hand, a rejected task cost the round an
  escape and a caller-runs task hung the round until its timeout. `ControlledScheduleTaskTest`
  now runs both against a saturated one-thread pool and expects every round to have `escapes=0`.
- **A body that returns a `CompletionStage` is now tested through the one route that reaches it.**
  The runner waits for such a stage before it counts the worker done, but JUnit runs no
  `@TestTemplate` that returns a value and `AsyncTestRunner`'s body is void, so only a direct
  `ConcurrencyRunner.execute` call gets there and no test made one. `ConcurrencyRunnerCompletionStageTest`
  pins that a round waits for its stages, that a failed stage fails the run with its own
  exception, and that a stage that never completes is bounded by the round timeout. All three went
  red with the wait removed by hand.
- **The controlled schedule's escape count is tested where a thread does not take its turn
  (#1117).** The count is what tells the runner a seed no longer replays exactly, and removing any
  one of these increments passed the suite. `ControlledScheduleEscapeTest` expects one exact count
  for each: an adopted task its executor cannot start (1), an adopted child that blocks before its
  first point (1), one that ends before its first point (0: done, not escaped), and a worker
  interrupted while it waits for its turn (1). Each went red with its own branch changed by hand.
  The two branches that issue left open now have tests too, in `ControlledScheduleWatchTest`: a
  round whose second worker never joins starts without it and counts one escape, and a child that
  ends while nobody holds the round (its joiner waiting on it, the child already escaped) is marked
  done, not escaped, and hands the round back to the joiner. Both drive the schedule's own hooks
  directly, so neither needs a seam in `ConcurrencyRunner`.
- **A silent MUST_FIRE corpus row now says what it saw (#1133).** The agent-pairs row
  `agent_jctoolsHandOff_offererWritesAfterTheOffer` went silent once in about 100 legs and left
  nothing to tell a feed that lost the takes from a validator that excused them. Every
  `SILENT but must fire` line now prints the events the row published, and the two hand-off rows
  add how many polls took another worker's object and how many takes the run's
  `AtomicityValidator` had recorded (`ownershipTakes()`, a read-only count with no cost on the
  record path). Zero hand-offs is the premise, hand-offs with zero takes is the feed, takes
  recorded is the validator. `AtomicityOwnershipTakesTest` and a `CorpusGatesTest` case pin both
  halves.

## [1.14.0] - 2026-10-24

### Added

- **Both build plugins are published with every release (#1099).** `publish.yml` deploys
  `async-test-maven-plugin` to Maven Central as a second bundle right after the reactor's, under a
  `release` profile of its own (sources, javadoc, GPG, `waitUntil=uploaded`), and
  `wait-for-central.sh` now waits for all four artifacts; the GitHub Release attaches and signs the
  plugin's jars and its notes carry both plugins' snippets. The plugin's pom inherits the
  never-published `versions/pom.xml` and takes its version from it, so `flatten-maven-plugin`
  (`ossrh` mode) writes the pom that is installed and deployed with no parent, a literal version
  and the metadata Central requires; it runs in every build, and `e2e-tests.yml` no longer installs
  the parent before `quickstart-plugin` resolves the plugin, so a flatten that stopped running goes
  red there rather than at every user. A second job publishes `async-test-gradle-plugin` to the
  Gradle Plugin Portal with `com.gradle.plugin-publish` once the library is on Central, when the
  `GRADLE_PUBLISH_KEY` and `GRADLE_PUBLISH_SECRET` secrets exist, and a third prints a warning in
  the run summary when they do not, so the gap is never a silently skipped job. The release docs
  and skill describe both, and what to re-run when either plugin's publication fails after the
  library's succeeded. `BuildPluginsArePublishedTest` pins the workflow order and the two builds'
  publishing configuration. The README quick start switches to the plugins in #1100, once the
  first release carrying them is out.

- **The Maven plugin's descriptor stays usable from Maven 3.9.** Dependabot's #1103 bumped
  `maven-plugin-api.version` to 3.10.0, and `maven-plugin-plugin` copies that version into the
  descriptor as `requiredMavenVersion`, so every Maven 3.9 build, the version this project pins,
  would have refused `async-test:prepare-agent` outright; the bump was merged and nothing went red.
  The property is back on 3.9.16, `PluginDescriptorTest` reads the generated descriptor and fails
  on a required Maven at or above 3.10 (red at 3.10.0 before the pin, green after), and
  `.github/dependabot.yml` ignores minor and major bumps of `maven-plugin-api` and `maven-core`.

- **Build plugins that attach the agent at JVM startup in one block (#1045).**
  `async-test-gradle-plugin` (`id("se.deversity.async-test")`, `asyncTest { includes }`)
  adds an `asyncTestAgent` configuration and a `-javaagent:` `CommandLineArgumentProvider` on every
  `Test` task. `async-test-maven-plugin` (`async-test:prepare-agent`, `<includes>`) appends the
  argument to the `argLine` property, as `jacoco:prepare-agent` does, so the two compose with no
  surefire configuration: the hand-written `argLine` replaced JaCoCo's unless the user knew to write
  `@{argLine}`. `AsyncTestPluginFunctionalTest` (4 TestKit builds) and `PrepareAgentMojoTest` (6)
  pin the argument; the default-version and composition tests each went red when the code was
  broken. `consumer-fixture-langs/quickstart-plugin` runs the README's `counter++` through each
  plugin, the Maven build beside JaCoCo's agent, and goes red without the plugin. Both are published
  with this release (#1099, above), and the README quick start switches to them in #1100.

- **A Kotlin `runBlocking` inside a coroutine is reported (#1007).** With the agent and
  `collections=true`, `RunBlockingWeaver` inserts a hook call before every `runBlocking` call site in
  a woven class, matched by name since kotlinx is not on the agent's class path, and
  `BLOCKING_ON_NON_BLOCKING_THREAD` reports one entered on a `CoroutineScheduler` worker
  (`Dispatchers.Default` or `Dispatchers.IO`) or on a thread that must not block. On an ordinary
  thread, where `runBlocking` bridges blocking code to suspending code, nothing is reported. Kotlin
  2.4.21 against kotlinx 1.11.0 compiles `runBlocking { }` to `runBlockingK$default`, not
  `runBlocking$default`: the first version of the weaver matched only the old names and the new
  real-kotlinx fixture caught it, so all four names are matched (`RunBlockingWeaverTest`). Proven
  both ways through a Java stand-in (`RunBlockingWeavingTest`, `RunBlockingSparesTheCallerTest`),
  with real kotlinx in `consumer-fixture-langs/kotlin` (`KotlinRunBlockingInCoroutineIsReportedTest`
  went red with the weaver unwired, `KotlinRunBlockingOnCallerIsNotReportedTest`), and as a corpus
  agent pair on a Netty event loop. A `runBlocking` nested in another `runBlocking`, or on an
  `asCoroutineDispatcher` dispatcher, runs on no `CoroutineScheduler` worker: the first on the
  caller's own thread inside the outer event loop, the second on the executor's plain `Thread`
  (kotlinx 1.11 has no thread class for it). The detector now recognises both by a
  `kotlinx.coroutines` frame below the call on the calling thread's own stack, read with
  `StackWalker` only when the recorded thread is the caller, and reports them as "inside a
  coroutine"; the walk costs microseconds against a call that parks the thread and spins up an event
  loop. Unit tests put a stand-in `kotlinx.coroutines.DispatchedTask` frame on the stack and check
  that another thread's stack is never read; `KotlinRunBlockingInsideACoroutineIsReportedTest` runs
  both shapes against real kotlinx, and `KotlinRunBlockingOnCallerIsNotReportedTest` still passes,
  as does the corpus pair's silent row, whose `runBlocking` on an ordinary thread has no kotlinx
  frame below it. The debug-mode `@coroutine#n` suffix is now stripped from any thread's name, not
  only a dispatcher worker's, so the run's own worker inside a nested `runBlocking` is one finding
  rather than one per coroutine, and the worker finding's doubled comma is gone. What the fixture
  also showed: a `newSingleThreadContext` thread is never attributed to the run, because kotlinx
  wraps its `ScheduledThreadPoolExecutor` in `Executors.unconfigurableExecutorService` and the
  woven `execute` hands tasks over on the JDK's pool classes only, by exact class; that is #1107.
  A reentrant `Mutex` and races across suspensions still need a coroutine owner model and stay
  open in #1007.

### Changed

- **The Inquisitor runs on a Claude subscription token, as it does in vibetags.** Its preflight
  looked only for `ANTHROPIC_API_KEY`, which this repository does not carry, so every run concluded
  success with the Adversarial Review job skipped: the adversarial lane had never reviewed a pull
  request here. It now also accepts `CLAUDE_CODE_OAUTH_TOKEN` (from `claude setup-token`) and hands
  both to `claude-code-action`, whose pinned commit declares the `claude_code_oauth_token` input.
  `InquisitorCredentialGateTest` fails when the preflight and the review step stop agreeing; it was
  red on the old preflight, and red again with only the step's token input removed. The lane stays
  advisory, outside the required checks.
- **The README quick start attaches the agent at JVM startup, and the runner loads it at runtime
  only as a fallback.** The README's first example, a bare `counter++`, passed and reported nothing
  unless the user also passed `-Dasynctest.agent=fields=true`; adding the agent artifact was not
  enough. The quick start now starts the test JVM with
  `-javaagent:<agent jar>=fields=true,collections=true,includes=com.example`, two plugin blocks in
  Maven (`dependency:properties`, surefire `argLine`) and a configuration in Gradle, which is the
  route JEP 451 endorses. Those snippets are the build of the new
  `consumer-fixture-langs/quickstart`, which CI runs under Maven and Gradle; its test fails unless
  the agent arrived by `-javaagent:` and found the race, and `QuickStartAgentSnippetTest` fails if
  the README and the fixture drift apart. The quick-start examples now declare `package com.example;`:
  without it the class sat in the default package, which `includes=com.example` does not weave,
  so a verbatim copy reported nothing while the fixture's copy, in a package, passed; the same test
  now requires each example's package to sit under its snippet's prefix. With the artifact on the test classpath and no agent
  started with the JVM, the runner now loads it before the first round with
  `fields=true,collections=true,includes=` the first three segments of the test class's package, and
  logs `runner.agent.attached source=classpath mode=runtime` with a hint naming the startup route.
  That load works on JDK 21 to 26 with the JVM's four-line `WARNING`, and is refused by a JVM started
  with `-XX:-EnableDynamicAgentLoading`, the default JEP 451 announces for a future JDK (both checked
  on JDK 21.0.9 and 26). `-Dasynctest.agent=<args>` still passes through verbatim
  (`source=property`), `off` or `false` opts out, and an agent already running is left alone. A test
  in the default package, or a body run through `AsyncTestRunner`, gets no runtime default (#1042).
  Cost of the fallback, measured on Windows 11 and JDK 26: about 0.6 s once per JVM, and a body of
  200 synchronized map-backed calls at `threads = 10, invocations = 100` took 3.4 s instead of
  1.1 s. Tests: `AgentAutoAttachTest` (10 cases of the decision); `AttachedByDefaultTest`, red
  against the old runner, also pins the fallback's log line; `CounterTest` in the quickstart
  fixture, red without the `argLine`.

- **Every call the agent substitutes is a scheduling point of a controlled schedule (#1023).** Under
  `controlledSchedule = true` only woven field accesses and `AsyncTestContext.schedulePoint()` could
  hand a round to another worker, so a `containsKey` then `put` on a shared map, or a `get` then
  `set` on an `AtomicInteger`, in unmodified code ran in one turn and no seed could split it. Each
  hook that replaces a collection, concurrency-utility, shared-instance or atomic call now begins
  with `ControlledSchedule.point()`, which costs one volatile read on a thread outside a controlled
  round. Overload delegations and the inserted observations (the ownership and optimistic-read
  hooks, `offerResultDiscarded`) are not points. `runner.schedule.unpointed` now names
  `collections=true` in its hint. Lock acquisition is still not a point (#1022). Tests:
  `ControlledScheduleHookPointsTest` finds a seed that splits each race and replays it 10 of 10
  times, and went red ("no seed in 1..64 switched workers") before the hooks were points;
  `SubstitutionHooksArePointsTest` reads the hook classes' bytecode and fails on any substitution
  hook that never reaches a point. It found `compareAndSetInt`, which the first pass missed, and
  went red with the point removed from `mapContainsKey`.

- **A controlled schedule knows which worker holds which lock (#1022).** A worker paused at a point
  inside `synchronized` still holds the monitor, and the schedule used to hand the round to a peer
  whose next step entered it; the peer blocked, was marked escaped, and the round lost its exact
  replay, so every body that contended on a lock paid an escape. Entering a woven monitor, and
  `ReentrantLock.lock`/`lockInterruptibly` or a write lock, is now a point that names the lock; the
  worker granted the round with that step pending is recorded as the holder, `monitorExited` and
  `unlock` release it, and `tryLock` and a `synchronized` method's entry record a hold without a
  point. The grant passes over a ready worker whose pending lock another worker holds, and when
  every ready worker waits on a held lock it hands the round out anyway, so a real deadlock still
  happens and a stale hold (a monitor released inside `Object.wait` is not seen) costs at most an
  escape. Read locks, other `Lock` implementations and `StampedLock` are plain points, since they
  may be shared. Tests: `ControlledScheduleLockTest` (the woven calls made by hand: a monitor, a
  `ReentrantLock`, a reentrant entry, a real deadlock, and wait/notify) went red on the first three
  ("must not cost an escape"), and the wait/notify case times out with the grant fallback removed;
  `ControlledScheduleLockWeavingTest` runs a `synchronized` and a `ReentrantLock` increment through
  the real weaver, 20 seeds each with no escape, and went red with the hooks unwired.

- **Threads the body starts join the controlled schedule (#1024).** A controlled schedule ran only
  the runner's workers, so a thread the body started ran beside whichever worker held the turn: a
  race between a worker and its own child was neither forced nor replayed, and the worker's `join`
  blocked outside the schedule and cost an escape. A woven `Thread.start` now adopts the child into
  the round under the next slot, at a rank among the existing priorities drawn from the seed, so the
  order of the starts decides it. The child is a candidate from the moment it is adopted, so who
  runs never depends on how long the OS takes to start a thread; it joins at its first point, and
  touches nothing woven before then. An untimed `join` on a child waits inside the schedule, and a
  child whose thread has ended is done rather than escaped. Executor tasks are not scheduled. Tests:
  `ControlledScheduleChildThreadTest` (the woven start and join made by hand) went red ("no seed in
  1..64 lost the update between a worker and its child"); `ControlledScheduleChildThreadWeavingTest`
  runs `new Thread(...).start()` and `join()` in unmodified code through the real weaver, finds a
  losing and a keeping seed, replays each 10 of 10 with no escape, and went red with the hooks
  unwired ("seed 1 must lose the update on every replay").

- **`rendezvous()` under a controlled schedule replays exactly (#1021).** A worker waiting at a
  rendezvous is parked in a `Phaser`, outside any scheduling point, so the waiting workers marked it
  escaped and every round with a rendezvous was reported as not guaranteed to replay; once the
  phaser released them, the order they came back in decided who ran next. The rendezvous now steps
  the worker out of the round (`ControlledSchedule.stepOutside`), so the turn goes on to the workers
  that have not arrived and the wait costs no escape, and rejoins it afterwards; no grant is made
  while a worker is outside on its way back, or when the last worker steps out. The phaser, its
  timeouts and its broken-rendezvous errors are unchanged. Test: `ControlledScheduleRendezvousTest`
  (read, `rendezvous()`, write on three workers, 12 seeds each run twice) went red ("seed 1 must
  replay the same interleaving") and is green with every round at `escapes=0`; `RendezvousTest`,
  `RendezvousFailureE2eTest` and the three linearizability suites that use a rendezvous stay green.

- **`ThreadLeakDetector` is agent-fed (#1056).** A thread the body starts and never joins was
  reported on unmodified code only by `DaemonThreadHygieneDetector`, for its daemon status
  (`AgentFeedOverlapAuditTest` row 5). Every woven `Thread.start` now records the thread with the
  run's `ThreadLeakDetector`, which already decides at analysis whether each started thread is still
  alive, so no recording call is needed. `THREAD_LEAKS` is in `Preset.ESSENTIALS`: a test whose body
  starts a thread through woven code and leaves it running now gets a PROMPT-tier, `MEDIUM` finding.
  The agent-fed count goes from 37 to 38 and recording-only from 107 to 106. Tests:
  `ThreadLeakAgentFeedTest` (the woven start made by hand) was red ("Found: []") and is green, with
  its joined twin silent; the audit's row 5 now pins `ThreadLeakDetector`; a corpus library pair
  starts a Guava service and leaves it running against the same service stopped, and goes silent
  with Guava excluded from the weave, so the finding comes from Guava's own `Thread.start`.

- **One thread iterating a collection while another adds to it is reported (#1052).** The
  concurrent-modification race in unmodified code drew no finding (`AgentFeedOverlapAuditTest` row
  1); when it happened, the JDK's fail-fast iterator failed the test with no detector naming the
  cause. Two things stood in the way: the woven `Iterable.iterator()` and `Collection.stream()`
  recorded no read, and `SharedCollectionDetector` reported a round with one writer only when two or
  more other threads read. A woven iteration now records a read, and one writer beside any other
  reading thread in a round is reported; a writer reading its own collection is still not a second
  party, and the lockset and happens-before filter is unchanged. Tests: two new
  `SharedCollectionDetectorTest` cases (one red on the old rule), `IterationIsAReadTest` (red, then
  green, guarded twin silent), and the audit's row 1; the accuracy evals stay green, and on the
  corpus `SharedCollectionDetector` still draws nothing on its 100 documented-thread-safe subjects.

- **A plain stop flag read by another thread is reported (#1053).** `AtomicityValidator` excuses a
  field whose every write stores the same constant, because such writes cannot lose an update, and
  that excuse also hid the missing-`volatile` stop flag: `running = false` set by one thread and read
  in another's loop with nothing ordering the two (`AgentFeedOverlapAuditTest` row 2). The excuse
  still holds for atomicity; a new `unorderedPublications` section (kind `unorderedPublication`)
  reports such a field when a thread that never writes it reads it with no lock, no happens-before
  edge and no volatile bit, the declared kind or the bridge's safely-published mark on a read after
  a volatile read of the same object. A `static` field is judged as well: a woven static access now
  carries its declaring class's identity instead of 0, the bucket that pools accesses recorded
  without a receiver, where no per-object rule judges anything (audit row 2c, a plain static stop
  flag reported and its volatile twin silent; every corpus table row unchanged, `AtomicityValidator` still 0 findings on 100 documented-thread-safe subjects). Tests: `ConstantFlagVisibilityTest` (red at compile, then green: plain flag reported, volatile,
  ordered and single-thread twins silent, the atomicity excuse intact) and audit row 2, whose volatile
  twin first drew a false positive from a constant rewritten every round, now excluded by the
  safely-published mark. On the corpus `AtomicityValidator` still draws nothing on 100
  documented-thread-safe subjects (22 of 39 unsafe, unchanged), and every correct idiom stays silent.

- **A rejected submission the caller drops is reported (#1055).** A saturated pool's
  `RejectedExecutionException` caught and dropped by the calling code loses the task silently, and
  nothing reported it on unmodified code (`AgentFeedOverlapAuditTest` row 4). The woven `submit`
  (all three overloads) and `execute` now record a rejection with the run's `ThreadPoolMonitor`
  before rethrowing the same exception unchanged. The pool is not registered, so its bounds stay
  undeclared and the rules that compare against a bound skip it; declaring zeros, tried first,
  reported "All 0 threads busy" (#501), and the test now guards against it. `THREAD_POOL` moves to
  the AGENT feed: 39 agent-fed, 105 recording-only. Tests: `DroppedRejectionAgentFeedTest` (the woven
  call made by hand) was red ("Found: []") and is green, with the `CallerRunsPolicy` twin silent;
  the audit's row 4 now pins `ThreadPoolMonitor`.

- **`ThreadPoolMonitor` grades each finding by the path behind it (#1061).** The woven rejection is
  the executor's own answer, while the detector's other rules compare recorded counts against a
  bound or a threshold, and the report graded all of them with the one `HEURISTIC` class. The woven
  `submit` and `execute` now hand the exception to the new
  `ThreadPoolMonitor.recordRejectedExecution(executor, rejection)`, and the report implements
  `GradedFindings`: a rejection the executor threw is FACT on `OBSERVED` evidence, one only
  `recordTaskRejected` reported is FACT on `ASSERTED`, and the saturated queue, the busy pool and the
  long task are PROMPT on `HEURISTIC`. The observed rejection stops at FACT because a caller may
  handle a rejection on purpose, with a retry or a fallback, which the executor cannot tell. The
  `THREAD_POOL` row is PROMPT, its weakest path, on `OBSERVED`, and its
  `DetectorEvidenceMatchesCodeTest` exemption is gone (ceiling 16 to 15). The hooks' frozen contract
  said a hook records nothing when the underlying call throws; it now names the rejection as the
  one exception. Every grade keeps the severity the gate read before. Tests: four new
  `ThreadPoolMonitorTest` cases and a `DroppedRejectionAgentFeedTest` assertion that the woven path
  uses the new method, red against a stub that only delegated to `recordTaskRejected`, then green.

- **`AsyncTestRunner.run` gets the default agent attach (#1042).** With `async-test-agent` on the
  test classpath and no flag, the runner attaches the agent scoped to the test's project, inferred
  from the test class's package. A body run through `AsyncTestRunner`, the entry point for
  Kotlin, Scala, Groovy and Clojure suites that are not Jupiter, got no default: its invocation
  names the library's holder class, in a package the agent never weaves, so a bare field race went
  unreported unless the user set `-Dasynctest.agent`. `AsyncTestRunner` now passes the body's own
  class through the new `ConcurrencyRunner.executeForCodeIn`, and the include comes from its
  package; a lambda, a closure or a Clojure `reify` is compiled into the caller's. Nothing else
  reads it: the engine still reports the run as `AsyncTestRunner$BodyHolder#run`. Test:
  `ProgrammaticRunAttachedByDefaultTest` (agent module, own JVM) was red ("should have attached
  it") and is green, with a guarded field beside the racing one staying silent.

- **The `AsyncTestRunner` default attach is proven from Kotlin, Scala, Groovy and Clojure, and a
  Groovy closure body no longer scopes the weaving to `jdk.proxyN` (#1068).** Each
  `consumer-fixture-langs` module has a `RunnerDefaultAttachTest` that runs a body in that
  language with the agent only on the classpath, under Maven and, except Clojure, Gradle. The
  Groovy one went red: a dynamic-Groovy closure coerced to `AsyncTestRunner.Body` is a JDK proxy,
  so the include was `jdk.proxy2` and nothing of the caller's was woven. For a proxy body the runner
  now takes the first caller frame outside `AsyncTestRunner`, the JDK and the Groovy runtime. Tests:
  `AsyncTestRunnerCodeUnderTestTest` (red with the fallback disabled), and the Groovy fixture, red
  before the fallback and green after; the Kotlin fixture goes red with `-Dasynctest.agent=off`.

- **A controlled schedule no longer keeps a hold the waiter let go of (part of #1048).** Since #1022
  the schedule passes over a worker whose next lock another worker holds, and falls back to running
  one anyway only when every ready worker waits on a held lock. Two releases were invisible to it:
  `Object.wait`, which lets the monitor go while waiting, and an exception leaving a `synchronized`
  method, which passes no woven exit. The stale hold sent the round down that fallback while the
  monitor was free. The woven wait now hands the waiter's holds back before waiting and takes them
  again after, and each worker re-confirms its own recorded holds at its points and when its body
  ends, on its own thread. Each fallback grant is now counted: `runner.schedule.round` carries
  `fallbacks=`, and `ControlledSchedule.Summary` gains a `fallbacks` component, its four-argument
  constructor kept. Tests: `ControlledScheduleLockTest.aWovenWaitLetsTheMonitorGo` and
  `aMonitorLeftByAnExceptionIsNotHeldForTheSchedule` logged `fallbacks=1` and are green.

- **The agent weaves `Condition.await` (#1048).** `await` lets the condition's `ReentrantLock` go
  for the wait, as `Object.wait` lets a monitor go, and a controlled schedule kept listing the
  waiter as its holder. The five `await` forms are now substituted with `AgentLockHooks` hooks
  that hand the waiter's hold back for the wait. The lock is found among the worker's recorded
  holds by asking each `ReentrantLock` whether the condition is its own, so `newCondition` is not
  woven. A `ReentrantReadWriteLock` write lock's condition is not matched and keeps its hold.
  Tests: `ControlledScheduleLockTest.aWovenAwaitLetsTheLockGo` (the hook called by hand) logged
  `fallbacks=1` against pass-through hooks and is green, and
  `ControlledScheduleLockWeavingTest.aWovenConditionAwaitLetsTheLockGo` was red through the real
  weaver before the table entries and is green.

- **A `CompletableFuture` the code never completes is reported without a record call (#1054).** A
  `new CompletableFuture<>()` left pending on an exception path, in unmodified code, was reported by
  no detector (`AgentFeedOverlapAuditTest` row 3): `CompletableFutureCompletionLeakDetector` was
  recording-only. Its completion side never needed the test, since it registers a `whenComplete`
  callback on each future it is told about; what it needed was the creation. `ConstructionWeaver`
  now inserts a `DUP` and a call to `AgentConstructionHooks.completableFutureConstructed` after each
  `new CompletableFuture<>()` in woven code, which hands the future to the run's detector.
  `COMPLETABLE_FUTURE_COMPLETION_LEAKS` moves to the AGENT feed: 40 agent-fed, 104 recording-only.
  Tests: `PendingFutureAgentFeedTest` (the hook called by hand) was red against a no-op hook and is
  green, its `completeExceptionally` twin silent; the audit's row 3 now pins the detector, through
  the real weaver, and was red with the insertion broken; on the corpus the detector is now exposed
  to the 100 documented-thread-safe subjects through the agent and draws no finding on any, with
  every other row unchanged.

- **A controlled schedule schedules the tasks the body hands to an executor (#1049).** A thread the
  body started joined the round since #1024, but a task given to an executor ran on a pool thread
  beside whichever worker held the turn, and a `get` on its future blocked outside the schedule.
  Most code starts work that way. A task handed to one of the JDK's executors through a woven
  `submit`, `execute`, `supplyAsync` or `runAsync` is now adopted at the submission, joins the round
  when it starts on the pool thread and leaves when it ends, and a woven `get` or `join` on its
  future waits inside the schedule. A rejected task leaves the round, one its executor has not
  started within the stall bound escapes, and one run inline under a caller-runs policy is part of
  the submitter's turn. `SubstitutionHooksArePointsTest` counts the schedule's named points
  (`acquiring`, `joining`, `awaitingTask`) as well as `point`. Tests: `ControlledScheduleTaskTest`
  (the hooks by hand) was red ("no seed in 1..64 split the worker's increment and its task's") and
  is green, a losing and a keeping seed each replaying 10 times with no escape, a pool thread
  carrying nothing into later work; `ControlledScheduleTaskWeavingTest` does the same through the
  weaver with one pool across rounds, and both go red with adoption disabled.

- **`OperationHistory.assertLinearizableForAllScenarios` searches every small scenario (#1082).**
  `generate` draws one scenario per worker per round; a race only a particular small scenario
  exposes was found only if a seed happened to draw it. The new method enumerates every sequence of
  up to k declared operations on each of w workers, smallest first, runs each under a controlled
  schedule and 32 seeds on a probe history, and fails on the first with no linearization, listed
  per worker with its seed. It refuses a space larger than 20,000 runs instead of searching part of
  it. Test: `LinearizabilityEnumerationTest` finds one increment on each of two workers for the
  read, point, write counter, passes an `AtomicInteger` over all 49 scenarios of two operations on
  two workers, and goes red with every scenario skipped.

- **A failing drawn linearizability round is shrunk by re-running it (#1025).** For a round whose
  operations `OperationHistory.generate` drew, `assertLinearizable` now replays the drawn scenario
  with operations left out, delta debugging style, each attempt an `AsyncTestRunner.run` of a probe
  history under a controlled schedule and one of 64 seeds, and appends the smallest scenario that
  still fails, per worker, with the seed that reproduces it, beside the shortest impossible prefix.
  The probe records nothing into the test's history. Rounds recorded with `call`, and checks made
  with `verifiedAgainst` at analysis, are not shrunk. `AsyncTestContext.Round` now carries its worker
  count and the context its run's licence mode, which the re-runs repeat. Test:
  `LinearizabilityScenarioShrinkTest`, red ("the failure must carry the shrunk scenario"), then green
  with 18 drawn operations shrunk to two increments on two workers.

### Fixed

- **`TimerStarvationGapsTest` no longer fails when a CI runner stalls the timer thread.** Its
  silent case schedules two quick tasks for the same instant and asserts the `TimerDetector` reports
  nothing, which holds only while neither run spans a clock tick; on 2026-10-23 the JDK 26 leg of a
  Dependabot PR saw a 2 ms run of the first task, and the detector rightly reported the second for
  waiting on it. The test now reads the wall clock before and after each task's records, and when a
  run spanned a tick it discards that attempt and schedules the pair again, up to 20 times, failing
  with "the silent case never ran" only if the stall repeats on every attempt. Verified by injecting
  the stall: the old test goes red with the CI message, the new one is green with a stall on the
  first attempt and red with its own message when every attempt stalls. The detector is unchanged.

- **A licence record that is absent for a moment no longer reads as no record (#928).** The first
  fix retried every read failure but a missing file, taken as the one certain sign of "no record";
  on 2026-10-23 the concurrent-writers dogfood test failed again on main's Windows leg with a record
  the thread had just written reading back as missing or partial, and 19,000 local rounds under CPU
  load reproduced no read failure of any kind. `isFresh` and `hasRecord` now retry a missing file
  with the same backoff as any other failure, and only a file that stays away for the whole bound,
  now 255 ms (9 attempts), is "no record"; that wait is paid once per JVM on a machine with no
  record yet, before the online validation it precedes anyway. Security review: the element is
  `@AISecure` (authorization), and what is accepted is unchanged, a file whose content parses to a
  timestamp within the TTL; the retry can only turn a false "missing" into a read of a record that
  exists. `LicenseValidationCacheMissingForAMomentTest` deletes the record and writes it back 30 ms
  later while `isFresh` runs (red before the change, green after), and checks a record that never
  existed is still none. The dogfood test now reports what a direct read of the record sees when
  its assertion fails, so the next Windows failure names its cause instead of "missing or partial".

- **Dependabot proposes Copilot CLI bumps again (#1029).** The pin `instruction-evals.yml` installs
  sat under `.github/copilot-cli`, and every Dependabot npm run there resolved the bump and then had
  its `create_pull_request` refused with a 400 ("The request contains invalid or unauthorized
  changes"), four runs out of four, so the CLI stayed on 1.0.87 while 1.0.98 shipped, until
  #1027 bumped it by hand. It now lives at `tools/copilot-cli`, the layout vibetags uses for its
  Codex CLI pin, whose Dependabot PRs open (vibetags#985). Upstream reports the same 400 without a
  diagnosed cause (dependabot-core#15721), so the move is the best-supported fix rather than a
  proven one; the first Copilot CLI PR settles it. `DependabotNpmPinTest` fails on an npm entry
  under `.github/` and on a workflow installing from a directory no npm entry watches.

- **`ReentrantLockOwnerAndStarvationTest.aWaiterBargedPastOnANonFairLockFires` failed a CI run when
  its setup lost a race (#1085).** The test needs a waiter on a non-fair `ReentrantLock` barged past
  twice, and whether the barger's re-lock beats the woken waiter is the scheduler's call, so it
  retries; five attempts were too few on a loaded runner. With twice as many busy threads as cores,
  61 of 300 attempts lost the race; the bound is now 200 attempts of a few milliseconds each. The
  detector assertion is unchanged.

- **The release build runs on the runner image's Maven again (#974).** Since #949 `publish.yml`
  installed Maven 3.9.16, because under 3.10.0 `central-publishing-maven-plugin` 0.11.0 put
  local-repository files in the Central bundle and the portal rejected v1.13.0. With plugin 0.12.0
  the release profile's bundle, built with a dead upload URL, held the same 105 files under Maven
  3.10.0 and 3.9.16 and none of `.locks/`, `_remote.repositories` or `maven-metadata-local.xml`, so
  the pinned install step is gone. `PublishRunsOnPinnedMavenTest` became
  `PublishBundlesOnASafeMavenTest`, which refuses the image's Maven with a plugin older than 0.12.0
  and a pin at 3.10 or above; it went red with the plugin set back to 0.11.0. Not exercised: an
  actual upload to the portal, which only the next release does.

- **The Clojure language fixture's `@AsyncTest` tests ran 0 tests, green (#1078).** The module told
  Surefire to include `**/*Test.class`, since a gen-class is named by `:name`, and under Surefire
  3.6.0 a pattern ending in `.class` selects the classes and runs none, so `LostUpdateIsReportedTest`
  and `GuardedCounterStaysSilentTest` did not run, on main too (Consumer Fixture job of run
  39263416568). The include is now `**/*Test`, both classes run, and removing the guarded twin's
  `locking` turns it red again. The language fixtures' parent `pom.xml` sets `failIfNoTests`, which
  failed this module ("No tests were executed!") before the include was fixed.

- **A controlled schedule counted a worker waiting on the scheduler's own lock as an escape
  (#1065).** `watch()` runs in a waiting worker that holds the schedule's lock. It read the
  running worker's `inside` flag and then its thread state, so a worker that entered the
  schedule's code between the two reads (a point, or the bookkeeping after a lock it took) was
  seen `WAITING` on that very lock and counted as an escape, voiding the round's replay promise
  for nothing. `watch()` now reads the state first and then skips a worker queued on the
  schedule's lock. It showed up as `escapes=1` in a 0.366 s run of
  `ControlledScheduleLockWeavingTest` on JDK 25 CI, far below the 500 ms stall limit, and is the
  likely cause of #1063 as well. Test: `ControlledScheduleWatchTest` builds the state the race
  leaves behind (the running worker queued on the lock with `inside` still false) and was red
  ("expected: <0> but was: <1>"), then green.

- **An arriving child thread waiting on the scheduler's own lock was counted as an escape (#1072).**
  The same race on the path of a child the body started (#1024): a child granted the turn arrives
  through the schedule's lock before it has a slot, and `watchArriving()` read it `WAITING` there
  as an escape. Seen once as `escapes=1` in `ControlledScheduleChildThreadTest` under parallel load.
  Test: `ControlledScheduleWatchTest.anArrivingChildQueuedOnTheSchedulesOwnLockHasNotEscaped` was
  red ("expected: <0> but was: <1>"), then green.

- **`ControlledScheduleTest.aFixedSeedReplaysTheSameInterleaving` failed once on a loaded CI
  runner (#1063).** Exact replay is promised only for a round no worker escaped, and a worker that
  stalls past the schedule's stall limit on a busy machine is counted as an escape precisely
  because it voids that promise. The test compared every run regardless, so one stall read as a
  broken replay. It now reads each round's `escapes=` from the `runner.schedule.round` event,
  compares a pair only when both runs were escape-free, prints those events in the failure message,
  and fails if fewer than 16 of the 20 pairs could be compared. Verified by replaying with a
  different seed on purpose: the test still goes red with both rounds at `escapes=0`.

- **A refused runtime attach blamed the wrong switch.** `AsyncTestAgent.selfAttach` and the
  runner's `runner.agent.attach.failed reason=attach-refused` hint said self-attachment was disabled
  and to set `-Djdk.attach.allowAttachSelf=true`. In a JVM that refuses runtime agent loading that
  flag changes nothing: Byte Buddy attaches from a helper process when self-attach is off, and it is
  the load itself that `-XX:-EnableDynamicAgentLoading` refuses. Both now name that switch and the
  `-javaagent:` route. `SelfAttachRefusedTest` forks a JVM with the switch off and was red on the old
  message. `docs/agent/attaching.md` sections 3.3 and 3.4 said the same and are corrected.

- **`docs/analysis/comparison.md` said the library had 127 detectors and no happens-before race
  detection.** The enum has 148, and since 1.12.3 the agent-fed happens-before model orders the
  conflicting accesses the race detectors consult. The page now describes that, the experimental
  `OperationHistory` linearizability check beside Lincheck, and names no detector count. The count
  gate missed it twice over: `DetectorCatalogCoverageTest` exempted all of `docs/analysis/` as
  historical, and its pattern required a literal space between the number and "detector", so a
  number wrapped onto the next line was invisible. The gate now checks `comparison.md` (the one
  current page in that directory) and accepts any whitespace; widening the pattern also surfaced
  `docs/CI_INTEGRATION.md`'s historical "86 of the 142 detectors", rephrased so it no longer reads
  as a current count. Test: `aClaimSplitByALineBreakIsCaught`, red before the pattern change, and
  the prose test went red on both files before the prose was fixed.

Releases 1.13.2 and older, back to 0.5.0, are in [CHANGELOG-ARCHIVE.md](CHANGELOG-ARCHIVE.md).
