# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Added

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
  under the schedule (#2107). The corpus bodies that chose at random drew from `ThreadLocalRandom`,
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
  regression section of the page.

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
  own (#2098).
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

- **`common-license-lib` 0.6.0 to 0.7.0 (#2071).** A release-pipeline release: its changelog
  says the jar is built from the same sources. Checked: 24 of its 26 classes are byte-identical,
  and in `KeygenValidator` and `LemonSqueezyValidator` the only difference `javap -c -v` shows
  is one extra line-number entry, with the same instructions. The 92 licence and version-sync
  tests pass on 0.7.0.

### Fixed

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
  (`aNestedRunDoesNotTakeTheHeldVerdict`, red before). A timeout that fires still loses the
  judgement: JUnit abandons the timed-out thread, and the test fails on the timeout (#2089).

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

## [1.13.2] - 2026-10-18

### Added

- **`@AsyncTest(controlledSchedule = true)`: the replay seed decides the interleaving, so a failing
  seed replays it.** The seed a failing run printed replayed the body's random choices and never the
  thread schedule, yet the failure line said "paste into @AsyncTest(replaySeed=...) to reproduce", and
  `docs/usage/results-and-practices.md` said the same schedule was replayed. Pasting it back could pass.
  Under a controlled schedule a round's workers run one at a time and change hands only at scheduling
  points, every field access the agent weaves with `fields=true` and every new
  `AsyncTestContext.schedulePoint()`, in an order drawn PCT-style from the round's seed (random
  distinct priorities, two random priority drops, the step bound itself drawn from the seed). A
  worker that blocks or stalls without reaching a point is marked escaped by the waiting workers, so
  the round stays live, and counted: `runner.schedule.round test= round= seed= steps= switches=
  escapes=` at DEBUG, and the failure line now says what the seed replays (random choices only, this
  interleaving, or an interleaving that `N` escapes may change). `runner.config` gains `schedule=os`
  or `schedule=controlled`; a controlled run whose round reached no point logs
  `runner.schedule.unpointed` once at INFO. Controlled rounds run on platform workers, and
  `runner.config`'s `virtualThreads=` reports that: on JDK 21 a virtual worker parked inside
  `synchronized` pins its carrier, and enough of them leave the next worker nowhere to run. Off by
  default; experimental. Tests: `ControlledScheduleTest` (a fixed seed replays a 12-point trace 5 of
  5 times for 5 seeds; a seed in 1..64 that lost a read-point-write update loses it 10 of 10 replays,
  and one that kept both keeps them, on both thread modes; one worker between two points; a worker
  blocked on a lock its paused peer holds escapes instead of hanging) went 5 of 7 red against a no-op
  schedule, and 2 red with the priority choice replaced by lowest slot first;
  `ControlledScheduleWeavingTest` finds and replays the lost update in an unmodified `count = count + 1`
  through the real weaver and went red with the three hook points removed; the contract test pins
  `schedule=`, `virtualThreads=false` and the round event.
- **A non-linearizable round is reported as its shortest prefix that has no linearization.** The
  report listed every operation of the round, so a 30-operation round whose third response was
  already impossible put 27 irrelevant lines between the reader and the cause. Linearizability is
  prefix-closed, so the history cut at a response ticket (operations invoked before it, those not yet
  returned turned pending) is something the workers really observed, and an impossible one is a
  counterexample on its own; `LinearizabilityChecker.shortestViolatingCut` binary-searches the
  response tickets for the earliest such cut (at most 7 more searches for 64 operations, a cut whose
  search runs out of budget counting as not proven). The message keeps its first sentence, then says
  `The shortest prefix with no such order holds K of its N operations and ends at #T, when [thread]
  op(arg) returned R` and lists only those K, marking a call still running at the cut. The same text
  reaches the `Linearizability` finding. Nothing is dropped from the middle of a history, which could
  make a linearizable one look impossible. Tests: `LinearizabilityShrinkTest` went 4 of 5 red against
  a search that found no cut, and 3 red with the search keeping the longest violating prefix; the 28
  existing linearizability tests are unchanged and green.

- **`BLOCKING_ON_NON_BLOCKING_THREAD`, detector 148: a blocking call on a thread that must not
  block (#991, #993).** An event loop runs every task queued for it in turn, so a sleep, a `join`
  or `get` of a pending future, a latch await or a take on it stalls all of them; BlockHound exists
  for this, and nothing here covered it. The thread is classified by its class's names, as
  BlockHound does: a Reactor `NonBlocking` scheduler thread, a Vert.x `VertxThread` that is not a
  worker, a Netty `FastThreadLocalThread` whose `permitBlockingCalls()` is false, and, as the first
  coroutine rule (#993), a Kotlin `CoroutineScheduler$Worker` in state `CPU_ACQUIRED`
  (`Dispatchers.Default`; the same worker on `Dispatchers.IO` is `BLOCKING` and not reported).
  `HIGH`, tier `PROMPT`, evidence `OBSERVED`. With `collections=true` every woven blocking call
  feeds it; by the owner's choice the run claims an event-loop thread only when the framework's
  scheduler packages are in the agent's `includes=`, so the woven start or submission inside the
  framework carries the run to it, and a thread the run never saw reports nothing (41 detectors
  now see unmodified code). The rest of #993, the coroutine owner model, is #1007. New: example
  151, consumer-fixture `Phase26NonBlockingThreadFixtureTest`, catalog entry 148, a corpus agent-lane
  pair on Netty's real `FastThreadLocalThread`. Tests: the detector test was red with the
  classification stubbed; `BlockingOnNonBlockingThreadWeavingTest` fires through the real weaver
  and went red with the hook call removed; `BlockingOnNonBlockingThreadSparesTest` (an ordinary
  thread, and a non-blocking thread started by no worker) stays silent and went red with every
  thread classified as non-blocking on purpose.

- **`PROCESS_STREAM_STARVATION`, detector 147: `Process.waitFor()` on a child whose output nobody
  drains.** A child writes stdout and stderr into pipes of a few kilobytes and blocks once one is
  full, so a parent that waits before reading waits for a child that is waiting for it. It hangs
  only on a verbose child, which is why it passes tests that run a quiet one, and no detector
  covered it. The first wait for a process records which of its outputs are still pipes nobody
  took; analysis excuses a pipe a thread other than the waiter took at any time (the drain task
  that starts after the wait) and one the `ProcessBuilder` redirected. `MEDIUM`, tier `PROMPT`,
  evidence `ASSERTED`. With `collections=true` the agent weaves `ProcessBuilder.start` and
  `startPipeline`, `waitFor`, the timed `waitFor`, `waitFor(Duration)` on JDK 25+,
  `getInputStream`, `getErrorStream`, `inputReader` and `errorReader`, so it fires on unmodified
  code (37 of the detectors can see unmodified code, 110 remain recording-only). A recording body
  passes the builder to `recordStarted`: on Linux the JDK hands out a pipe object, at end of
  stream, for a stderr merged into stdout, where Windows hands out its null stream, and only the
  builder tells the two apart. The first CI run reported that merged stderr on every Linux leg;
  `mergedStderrIsSilentWhenTheBuilderSaysSo` reproduces it on any OS with a `Process` shaped like
  Linux's, and was red before `recordStarted` did anything.
  `ProcessStreamStarvationDetectorTest` failed against the first draft on a drain task taking its
  pipe after the wait began and on a `Process` without `pid()`; both pass.
  `ProcessFeedWeavingTest` fires through the real weaver and `ProcessFeedSparesCorrectUseTest`
  stays silent on three correct twins, and goes red when the `getInputStream` row is removed.
  New: example 150, consumer-fixture `Phase25ProcessStreamFixtureTest`, catalog entry 147.

- **`SYSTEM_PROPERTY_MUTATION` is fed by the agent, and covers the JVM's default Locale and
  TimeZone.** `System.setProperty` and `clearProperty` from several threads with no lock held race
  on state every thread reads, and the detector heard only writes a body recorded. With
  `collections=true` the static path now substitutes both, and `Locale.setDefault` and
  `TimeZone.setDefault`, which change what every `String.format`, `DateFormat` and `Calendar`
  without an explicit argument reads and which no detector covered, are recorded under the keys
  `default Locale` and `default TimeZone`. Writes under `synchronized (System.getProperties())`
  take turns and are not reported. `AgentGlobalStateHooksTest` did not compile against the old
  hooks and is green, and the corpus gains an agent pair. The detector moves to the agent-fed feed
  (36 of the detectors can see unmodified code, 110 remain recording-only).

- **`SYNCHRONIZED_COLLECTION_ITERATION` is fed by the agent.** Iterating a
  `Collections.synchronized*` wrapper without holding its monitor is the one rule those wrappers'
  javadoc leaves to the caller, and the detector heard only what a body recorded about itself. With
  `collections=true` the weaver now substitutes `Iterable.iterator()`, the call a for-each loop
  compiles to, `Collection.stream()` and `Map.keySet()`, `values()` and `entrySet()`, and the hook
  asks `Thread.holdsLock` of the monitor the wrapper really uses: a synchronized list's own, a map
  view's map, recorded when the woven call returned the view. A synchronized set the run did not see
  come out of a map is not judged, since it may be such a view. The detector now describes the first
  ten unguarded iterations of a wrapper and counts the rest, where it appended a line per iteration
  to a copy-on-write list. `AgentSynchronizedIterationHooksTest` did not compile against the old
  hooks and is green, and the corpus gains an agent pair. The detector moves to the agent-fed feed
  (35 of the detectors can see unmodified code, 111 remain recording-only).

- **A swallowed `InterruptedException` is found in unmodified code.** `catch (InterruptedException
  e)` that neither rethrows nor restores the flag is the most common concurrency defect static
  analysers report, and `INTERRUPT_SWALLOWING` and `INTERRUPT_MISHANDLING` fired only when a body
  recorded the catch itself. A handler also runs only when an interrupt arrives, which a test seldom
  delivers, so waiting for one would almost never report. With `collections=true` the new
  `InterruptHandlerWeaver` reads each method that declares such a handler, follows the handler
  through the method's control flow, ordinary code included, and calls it swallowing when a path
  reaches a return and no call that restores the flag (a method named `interrupt`, or a helper
  whose name says it restores one) is reachable from the handler; a path ending in an `ATHROW`
  hands the exception on. Following ordinary code keeps Guava's `Uninterruptibles` silent, which
  notes the interrupt, goes on waiting and restores it in a `finally`: the first corpus run named
  it on three Guava subjects until the rule did. A `run()` that
  returns on interrupt is a thread's own policy and is not named. A swallowing method's entry hands
  its handlers' `Owner.method:line` locations to both detectors, once per run, so the default
  preset, which runs `INTERRUPT_MISHANDLING`, reports them. `InterruptHandlerWeaverTest` pins ten
  shapes against the bytecode and loads every woven class through the verifier, which caught a
  buffered frame replaying the class reader's reused arrays,
  `AgentInterruptHooksTest` and `InterruptFeedWeavingTest` go through the hook and the real agent,
  and the corpus gains two agent pairs. Both detectors move to the agent-fed feed (34 of the
  detectors can see unmodified code, 112 remain recording-only).

- **The three `CompletableFuture` misuses that lose work or a thread are fed by the agent.** The
  agent has substituted `supplyAsync`, `runAsync`, every dependent stage, `join` and `get` since
  #741, for the happens-before model, and fed none of it to `COMPLETABLE_FUTURE_EXCEPTIONS`,
  `COMPLETABLE_FUTURE_BLOCKING_CALLBACK` or `CF_COMMON_POOL_BLOCKING`. A root future whose caller
  pops it can never be handled, joined or read; the static-call path now arms the same `POP`
  lookahead a `submit` uses, and `CompletableFutureExceptionDetector` reports such a future when its
  own state at analysis says its task failed. A woven stage marks its callback's entry and exit,
  and a woven `join` or `get` of a future not yet done, `Thread.sleep`, `CountDownLatch.await`,
  `Object.wait` or `take` from an empty queue inside it is recorded as blocking in a callback;
  `allOf(a, b).thenApply(v -> a.join() + b.join())` joins finished futures and stays silent. The
  same calls inside a task on the common `ForkJoinPool` are recorded as blocking that pool, except a
  `CompletableFuture` join or get, which the pool compensates for. `AgentCompletableFutureHooksTest`
  did not compile against the old hooks and is green, with the no-executor case assumed only where
  the common pool's parallelism exceeds 1 (below that the JDK runs such a task on a thread of its
  own); the corpus gains three agent pairs. The three move to the agent-fed feed (32 of the
  detectors can see unmodified code, 114 remain recording-only).

- **`EXECUTOR_SHUTDOWN` and `FUTURE_IGNORED` are fed by the agent.** The shutdown detector reports
  only an executor it was told the code created, which is what keeps a shared or injected pool
  silent, and the agent could not tell it because the `Executors` factories are static calls
  (#387). With `collections=true` the static path now weaves all fourteen `Executors` factories:
  an executor a run thread creates is declared as the run's own, one built in a static initializer
  is not, since a static pool lives as long as its class, and the woven `submit` and `execute`
  count its tasks. A pool created and closed in the body stays silent; one closed in `@AfterEach`
  still reads as leaked, because analysis runs first. For `FUTURE_IGNORED` the weaver turns the
  `POP` after a `submit` whose future the caller never kept into `submitResultDiscarded`, and the
  detector reports that future only when its own state at analysis says its task failed, naming
  the exception: fire-and-forget of a task that succeeded, or that is still running, draws nothing.
  `AgentExecutorHooksTest` did not compile against the old hooks and is 8/8 green, the
  `ExecutorFeedWeavingTest` and `ExecutorFeedSparesCorrectUseTest` pair runs the real weaver over
  a fixture in both directions, and the corpus gains the agent pairs
  `agent_executor_createdAndLeftRunning` and `agent_future_failingSubmitDiscarded` with their
  silent twins. Both detectors move to the agent-fed feed (29 of the detectors can see unmodified
  code, 117 remain recording-only).

- **`CONCURRENT_MAP_CHECK_THEN_ACT` is fed by the agent.** `if (!map.containsKey(k)) map.put(k, v)`
  on a `ConcurrentHashMap` is the most common misuse of the most used concurrent class, and the
  detector for it fired only when the code under test called `recordCheckThenAct` about itself,
  which code that makes the mistake does not do. With `collections=true` the agent already
  substituted every `Map.get`, `containsKey`, `put` and `remove`, and the hooks dropped a
  `ConcurrentMap`, `Hashtable` or `Collections.synchronized*` receiver because each call is atomic
  on its own. The hooks now hand the detector a `containsKey` that found the key absent, or any
  `get`, as the calling thread's pending check, and a `put` or `remove` on the same map and key in
  the same round completes the pair. A plain `HashMap` stays with `SharedCollectionDetector`, a
  `containsKey` that found the key starts no pair, and a round whose callers all put one instance
  is excused, so installing one shared object after a `get` is not reported; the documented cost is
  that racers putting one cached box (`Integer.valueOf(1)`) or one enum constant are excused too.
  `AgentMapCheckThenActHooksTest` went red on the four racing shapes before the change and is green
  with it, `CheckThenActWeavingEndToEndTest` runs the real weaver over a fixture and its monitor
  twin, and the corpus gains the agent pair `agent_concurrentMap_containsKeyThenPutRacing` (fires,
  HIGH) and its monitor twin (silent); the agent-on lane still shows 0 findings on its 100
  documented-safe subjects. The detector moves from the recording-only feed to agent-fed
  (`DetectorFeeds`, catalog, README: 27 of the detectors can see unmodified code, 119 remain
  recording-only). `DetectorFeedCoverageTest` now discovers every `AsyncTestContext.current*()`
  call in the `Agent*Hooks` sources instead of checking a hand-kept list, which had stayed green
  while the map hooks were rewired into this detector.

- **`VIRTUAL_THREAD_PINNING` reads the JVM's own `jdk.VirtualThreadPinned` JFR event.** The
  detector reported only pins a body passed to `recordPinningEvent`, which are the pins its author
  already knew about, and nothing in the harness fed it. On a run with virtual workers the runner
  now opens a JFR stream and every pin the JVM reports on one of those workers is a finding, with
  the JVM's reason (`pinnedReason` and `blockingOperation` on JDK 24+, the stack on 21-23) and its
  measured duration. The event is the running JDK's verdict, so an observed pin is never marked
  obsolete: it fires for a `synchronized` block on JDK 21 and not on 24+ (JEP 491), and for a
  blocking class initializer or an FFM upcall on every JDK, which a 2026-10-10 probe confirmed on
  21, 24 and 26. One blocking call that parks twice is one event. A call site is reported only when
  it pinned in at least two rounds: the first CI run reported hundreds of 0-36 ms pins on the
  corpus's correct bodies, workers contending on `ClassLoader.loadClass` and libraries' first use,
  which happen once per JVM; they are counted at DEBUG in `runner.pinning.single-round`, and a run
  of one round gets no observed finding. Pins on other threads, a thread
  the body started or a test running in parallel, are counted in the new per-test INFO event
  `runner.pinning.unattributed` and not reported. Cost when the detector is enabled: about 4 ms to
  start and 10-20 ms to stop per test, plus 230-535 ms once per JVM for JFR itself; without a
  usable JFR the detector keeps its recording feed. `VirtualThreadPinningJfrTest` went red first
  (with the feed disabled the class-initializer pin produced no report), and is green on JDK 21 and
  26. The detector moves from the recording-only feed to zero-config (`DetectorFeeds`, catalog,
  README); its trust row stays `PROMPT` on `ASSERTED` until the report grades the observed findings
  apart from the recorded ones.

- **A run that leaves detectors out says so once per JVM at INFO (#956).** #965 put the selection in
  `runner.config`, which is DEBUG, so a bare `@AsyncTest` that passed under 1.12 still passed under
  1.13 with nothing in a default build log saying `ESSENTIALS` ran instead of every detector. The
  first run in a JVM whose selection is not `all` now logs `runner.selection.partial test=...
  detectors=<n> of=<total> selection=<preset|custom>` with a hint naming
  `-Dasync-test.detectAll=true`; later runs stay quiet. The owner chose this over a report-header
  line: the console report prints only when there are findings, the JSON report is one file per
  JVM, and `SarifFormatter` sees only violations, so none of them could show the selection of a
  run that passed. `ConcurrencyRunnerLogContractTest` went red first (no announcement), and pins
  that a run of every detector does not trigger it.

### Changed

- **A Dependabot bump that changes the generated guardrail files now regenerates them on its own
  PR.** Every vibetags-processor release so far needed a regeneration commit, its Dependabot PR
  was red on Guardrail Drift until somebody pushed one, and #1010 was merged without it, which
  left main red until #1026 and every Dependabot PR cut in between red with it.
  `dependabot-regen.yml` runs the drift check's own regeneration on the PR in a job with no secret,
  then a second job that runs nothing from the PR applies the result, refusing any file outside
  `tools/guardrail-drift.sh --list-paths` (new), and pushes it with `[dependabot skip]` so
  Dependabot still manages the branch. The push needs a `DEPENDABOT_REGEN_TOKEN` Dependabot secret,
  because a push made with `GITHUB_TOKEN` starts no checks; without it the job fails and says so.

- **Every build outside the reactor takes its versions from `versions/pom.xml`.** The examples,
  both consumer fixtures, the corpus, the load tests and `tools/demo` restated every version they
  used: a JUnit bump rewrote ~300 example files, the language fixtures' Gradle twins had drifted a
  release or more behind their poms, and the README demo still pinned JUnit 5.11.4 and the library
  at 1.7.3. Their poms now inherit `versions/pom.xml` and their Gradle builds read it as
  `libs.versions.*` through `versions/versions.settings.gradle.kts`. `SatelliteVersionsTest` fails
  if a satellite build names a version again, or if `versions/pom.xml` disagrees with the reactor
  on the library version or on one of the five properties both declare. Dependabot's maven entries
  are one entry with `group-by: dependency-name`, so a shared bump edits both poms in one PR instead
  of two PRs that each fail that test. What every satellite resolves is unchanged (dependency and
  plugin versions of all 158 Maven modules compared before and after), except `tools/demo`, which
  moves onto the shared versions. An example copied out of the repository needs its
  `${name.version}` references replaced with numbers; `examples/README.md` says how.

- **Dependencies bumped to their latest releases.** byte-buddy 1.18.15, asm 9.11.1, SpotBugs 4.10.5
  (plugin 4.10.5.0), japicmp plugin 0.26.5, pitest 1.30.1, central-publishing 0.12.0 (its bundle is
  entry-for-entry identical to 0.11.0's, checked offline against a dead upload URL on the pinned
  Maven 3.9.16), Gradle spotbugs plugin 6.5.13 and cyclonedx 3.5.1, corpus caffeine 3.3.1,
  scorecard-action 2.5.0, the Copilot CLI pin 1.0.98. The language fixtures' Gradle twins had
  drifted from their poms (Groovy 5.1.0 vs 6.0.0, Scala 3.8.4 vs 3.10.0, Kotlin 2.4.10 vs 2.4.21)
  and now match. The bumpdeps skill reported "no reactor property updates" with four pending,
  because it ran the versions plugin with `-q`, which hides the lines it greps for; it now lists
  every reactor dependency and plugin update, including the ones its property pass cannot rewrite.

- **`SYSTEM_PROPERTY_MUTATION` names the property it saw written, never the value.** Its warning
  for a single-thread write read `Property 'k' set to 'v'`. Once the agent feeds every
  `System.setProperty` a run makes, that is any property the code under test sets, including one
  holding a credential such as `javax.net.ssl.keyStorePassword`, and the report ends up in CI logs.
  The detector no longer keeps the value at all; the line reads `Property 'k' set by thread 't'`.
  `SystemPropertyMutationDetectorTest.reportNamesThePropertyButNeverItsValue` failed on the old
  text and passes.

- **`VIRTUAL_THREAD_CONTEXT_LEAKS` reports set-without-remove at `MEDIUM`, not `HIGH` (#942).**
  The finding fires only on virtual threads, which are never pooled, so the value it names dies
  with the thread; the HIGH finding fired where the leak cannot happen and was silent where it
  can. Owner's option 2: it stays a finding (the same task code leaks once it runs on a pool, and
  the corpus pair still fires), but `failOn = HIGH` no longer fails on it, and its text now points
  to `THREAD_LOCAL_LEAKS` and `MDC_CONTEXT_LEAK`, which report the leak on pooled threads. A suite
  on `failOn = MEDIUM` or `LOW` still fails. The new detector test went red on HIGH first.
- **`common-license-lib` 0.5.0 to 0.6.0.** The licence guard now runs on the hardened validator:
  only a 2xx response can produce `Allowed` (a proxy's 302 or 400 page carrying `valid: true` used
  to let a build through), a mock-mode `LicenseConfig.Builder` no longer keeps placeholder
  credentials that a later non-mock `build()` would send to Keygen, a deeply nested response body
  maps to `NETWORK_ERROR` instead of throwing `StackOverflowError` out of the check, and a
  LemonSqueezy licence bought from a free-mail address binds to that exact address. No API used
  here changed. Verified against the jar Central serves (sha1 `ade9c76`): 78 licence tests and
  `BuildMetadataSyncTest` green, 5 real-licence E2E tests skipped locally (they need the
  `ATL_E2E_*` secrets and run in `license-e2e.yml`).
- **Publish Release creates the GitHub Release only after Maven Central serves the jars (#966).**
  The Central wait (#952) used to run after `gh release create`, so a stalled publication still
  produced a GitHub Release marked Latest whose coordinates 404'd, as v1.13.0's did (#949). The
  wait now comes first; a stall leaves the tag without a Release, and `docs/RELEASE.md` ("When a
  release fails") says how to create it by hand. `PublishWaitsForCentralTest` went red on the old
  order first.
- **japicmp compares against 1.13.1, with no waiver.** The baseline was 1.12.4 for 1.13.1, because
  1.13.0 never reached Central (#949), and nine `<excludes>` entries waived the 1.13.0 removals. Both
  are gone: the gate now checks this release against the published 1.13.1 jar, and any binary
  break against it fails the build. `docs/SUPPORT_POLICY.md` and `docs/RELEASE.md` say so.

### Fixed

- **`VIRTUAL_THREAD_PINNING` no longer reports JDK class initialization spread over two rounds as a
  recurring pin.** Corpus Eval went red on JDK 25 (run 39115010864) on the correct
  `idiom_stampedLock_validatesItsOptimisticRead`: three FACT pins under one `readLock()`, a worker
  waiting for `StampedLock$WriterNode`'s initializer in one round and two waiting on
  `StampedLock$ReaderNode`'s in another. Each class initializes once per JVM, but the JFR feed counted
  rounds per call site, the first frame outside the JDK, and both initializations shared it. A pin now
  recurs only at the same site and the same top frame, the JDK instruction it pinned at, so the two
  initializations are two single-round pins and are not reported, while an initializer that blocks in
  every round still is. The run passed on JDK 21 and 26 (26 unmounts on class-init waits) and on the
  next JDK 25 run of the same commit. Tests: `JfrPinningStreamTest`, whose StampedLock case was red
  before the change with the three pins CI printed; a pin recurring at one frame in two rounds is still
  reported, and a pin in one round is not.

- **`VIRTUAL_THREAD_PINNING` no longer reports a JDK lock the JVM contended on while it loaded or
  initialized a class (#1028).** Corpus Eval went red on JDK 25 (run 39069516729) on the correct
  `idiom_completableFuture_publishesThroughCompletion`: `Freeze or preempt failed (2) (Contended
  monitor enter)` in `CompletableFuture.waitingGet`, the line that creates a `Signaller`. Code 2 is
  `Continuation.Pinned.CRITICAL_SECTION`: the JVM keeps a virtual thread from unmounting while it
  loads, links or initializes a class, and only JDK code can otherwise enter such a section
  (`Continuation.pin()` is internal). A JFR probe on JDK 24 recorded the same event at the same
  instruction; on JDK 24 and 26 it also showed the application loader's per-name lock under
  `Class.forName` pinning in every round of a body that loads a new class per round, at one JDK
  frame, so the two-round rule could not tell it from the code's pin. Such a pin with a JDK frame on
  top is now counted at DEBUG in `runner.pinning.critical-section` and not reported. With the body's
  own frame on top (a class loader the code wrote taking a monitor of its own, which the probes saw
  pin in every round) it is still reported. Tests: `JfrPinningStreamTest`, whose `CompletableFuture`
  and class-loading-lock cases were red before the change; the code's-own-monitor case went red with
  the JDK-frame condition removed.

- **`VIRTUAL_THREAD_PINNING` no longer reports one line initializing a different class in each round
  as a recurring pin (#1038).** Through `Class.forName` or `MethodHandles.Lookup.ensureInitialized`,
  every class's initialization waits at the same native frame, so on JDK 24 and 25, where waiting for
  another thread's initializer pins, one line loading a different slow class per round read as one
  pin seen in every round; a JDK 24 probe recorded exactly that. A wait that JDK 24+ name (`Waited for
  initialization of X by another thread`) now recurs only for the same class X, and the loader-lock
  pin beside it is the JDK's (#1028). A fresh copy of one class initialized again in every round
  still recurs and is still reported. Tests: `JfrPinningStreamTest`, whose case built from the probe's
  events was red before the change; the new corpus row
  `agent_virtualThreadPinning_waitsForADifferentInitializerEachRound` (MUST_STAY_SILENT) initializes
  four classes through one `Class.forName` line, one per round, while the other workers wait.

- **`THREAD_LOCAL_LEAKS` and `MDC_CONTEXT_LEAK` are fed by the agent, and the per-thread cache idiom
  stays silent (#995).** Both fired only on recorded calls. With `collections=true` the task wrapper
  a woven `submit` hands the pool now snapshots `MDC.getCopyOfContextMap()` at each task's start and
  end into the MDC detector (the library already depends on `slf4j-api`, so nothing about MDC is
  woven), and gives each task an id. `ThreadLocal.get`, `set` and `remove` are woven, and
  `ThreadLocalMonitor` judges contamination rather than absence: a read in a pooled task of a value
  an earlier task on that thread set and never removed, reported only for a `ThreadLocal` two tasks
  on one thread both set. A formatter or buffer set once per thread and reused is the cache idiom
  the issue named and is not reported. 40 detectors now see unmodified code, 107 stay
  recording-only. Tests: `ThreadLocalTaskLeakWeavingTest` and `MdcTaskLeakWeavingTest` were red
  before the feeds; the removal, cache and MDC-cleared twins stay silent, and the removal and cache
  twins went red with the remove made a no-op and every thread-local made per-task on purpose. (An
  earlier draft of those twins passed for nothing: it filtered on a detector name the violations do
  not carry.) Agent module (417) and the full corpus module, whose libraries now run through the
  woven `ThreadLocal` calls, are green.
- **A JPA `EntityManager` or Hibernate `Session` shared across threads is reported (#992).** Both
  are documented as one thread at a time, and the typical misuse (an `@Async` method or a parallel
  stream inside a transaction) had no coverage. By the owner's choice it extends
  `JDBC_CONNECTION_SHARED` into one "persistence handle shared" detector rather than adding a 148th:
  the detector recognises `jakarta`/`javax` `EntityManager` and Hibernate `Session`/`StatelessSession`
  by interface name, with handle-specific report text. With `collections=true` the new
  `PersistenceHandleWeaver` makes it agent-fed (38 detectors can now see unmodified code, 109 stay
  recording-only): the persistence types cannot be `Class`-literal rows and a hook could not call
  them, so before a call on one of those owners, matched by name, it copies the receiver with a
  stack-neutral `DUP` / `SWAP, DUP_X1` / `DUP2_X1, POP2, DUP_X2` and calls `persistenceHandleUsed`,
  or `persistenceHandleClosed` before a `close()`, the per-transaction hand-off. Calls with more than
  two or wider arguments are left alone. New test dependency `jakarta.persistence-api` 3.1.0 (EPL-2.0,
  interfaces only, a `docs/DEPENDENCIES.md` row) replaces the Hibernate corpus library the option
  named: a `Proxy` handle needs no provider or database. Tests: `sharedEntityManagerIsFlagged` was
  red before the type check; `PersistenceHandleWeavingTest` fires through the real weaver and went
  red with the weaver unregistered; the one-per-thread and handed-over twins stay silent. Agent
  module (412), library gates and the full corpus module are green.
- **A piped stream pair used from one thread is reported (#994).** The `PipedInputStream` javadoc
  warns that using both ends from one thread may deadlock it: once the 1024-byte buffer fills, the
  write waits for a read that thread never makes. Nothing covered it. It is a second rule in
  `PROCESS_STREAM_STARVATION`, the same "a stream nobody drains on another thread" family, rather
  than a 148th detector: new `recordPipeWrite(sink, thread)` and `recordPipeRead(source, thread)`,
  and with `collections=true` the agent weaves `PipedOutputStream.write` (three overloads) and
  `PipedInputStream.read` (three overloads) and pairs each write with its pipe through the writer's
  private `sink` (new `PipeSinks`; the agent now also opens `java.io` to the library;
  `JdkPipeShapeCanaryTest` pins the field). A write through a variable typed `OutputStream` is not
  woven. Tests: `onePipeUsedFromOneThreadIsReported` was red before the rule;
  `PipedStreamWeavingTest` fires through the real weaver and went red with the `java.io` opening
  disabled; the one-thread-per-end twins stay silent in the unit test and in
  `PipedStreamSparesOneThreadPerEndTest`. The agent module (410 tests) and the full corpus module
  are green.
- **`VIRTUAL_THREAD_CARRIER_EXHAUSTION`: `jdk.VirtualThreadSubmitFailed` measured and not used
  (#986).** A probe on JDK 21.0.9 and 26 saturated a one-carrier scheduler with pinned threads and
  200,000 virtual-thread starts and saw zero events: the JDK emits it only when the scheduler rejects
  a submit, which the default one does not do under saturation. The catalog entry records the
  measurement; the detector keeps its record-call feed. JDK 24 and 25 were not probed.
- **`PROCESS_STREAM_STARVATION` says how to make an unwoven drain visible (#996, item 5).** A pump
  thread in a process library outside the agent's `includes` (commons-exec, zt-exec) takes its pipe
  unseen, so a correct wait is reported. A stream the woven getter handed out and that pump then
  reads is already seen since #998, wherever the pump's code lives. For a pipe no thread was seen
  taking at all, the finding now ends with a hint to add that library's package to `includes=`.
  A library taking the pipe itself in unwoven code stays unobservable without weaving the JDK's own
  pipe classes, which the agent never does. `waitForWithUntakenPipesIsReported` asserts the hint and
  was red before it.
- **`CONCURRENT_MAP_CHECK_THEN_ACT`: racers that put one cached box or one enum constant are
  reported (#996, item 1).** The agent-fed check-then-act excused a round whose callers all put the
  same instance, for the idiom of installing one shared object after a `get`. That also excused
  `put(k, get(k) + 1)` when every racer computed `Integer.valueOf(1)`, and `IDLE` to `STARTED`
  transitions, because the JVM hands out one instance per small box and one per enum constant. A
  boxed primitive (`Number`, `Boolean`, `Character`) or enum constant now carries no value into the
  excuse, like a remove; a shared object still does. The issue proposed a data-flow mark in the
  weaver; telling a value from a chosen object was enough for both cases it named.
  `AgentMapCheckThenActHooksTest.cachedBoxIncrementIsReported` (formerly the pinned false negative)
  and the new `enumConstantTransitionIsReported` were red before the change; the shared-generation
  idiom stays silent; the full corpus module stays green.
- **`EXECUTOR_SHUTDOWN` no longer reports a pool the test class closes in `@AfterEach` (#996,
  item 3).** Analysis runs inside the test method, before JUnit calls `@AfterEach`, so a pool the
  run declared and teardown shut down read as never shut down. In a class that declares an
  `@AfterEach`, the JUnit interceptor now runs the body through
  `ConcurrencyRunner.executeBeforeTeardown`, the detector holds its "never shut down" verdicts, and
  the interceptor's new `afterEach` callback, which JUnit calls after the test's own `@AfterEach`
  methods, reports the pools still open through the same print, listener and failOn path as every
  other finding (gated only when the run had passed its own gate). Behaviour change for listeners:
  in such a class that report now arrives after `@AfterEach`. A class without `@AfterEach`, and the
  programmatic `AsyncTestRunner`, report inline as before. The corpus's subject window moved from
  `before/afterTestExecution` to `before/afterEach` to keep attributing it. Tests:
  `ExecutorClosedInTeardownTest.closedInAfterEachIsSilent` was red before the change; a pool a
  teardown forgets is still reported, and still fails `failOn = MEDIUM` (that case went red with the
  held verdict's gate disabled on purpose). Full corpus module green.
- **`SYNCHRONIZED_COLLECTION_ITERATION` judges a synchronized set it did not see being made (#996,
  item 2).** The agent-fed path judged a synchronized list against itself and a map view against
  the map it saw return it, and skipped any other synchronized set or collection, since it might be
  a view guarded by a map. With `collections=true` the agent now also opens `java.util` to the
  library's module (beside `java.util.concurrent.locks`, and `atomic` under field weaving), and the
  detector reads the wrapper's private `mutex` (new `SynchronizedMutexes`), so every wrapper is
  judged against the monitor it really locks, a `subList` against its parent included. Without the
  opening the old rule stands. `JdkSynchronizedWrapperShapeCanaryTest` pins the field on every CI
  JDK. `SynchronizedSetIterationWeavingTest` (a set built in unwoven code, iterated without its
  lock) was red before the change; `SynchronizedSetIterationSparesTheMutexTest` (the set under its
  own monitor, and a synchronized map's key set taken in unwoven code under the map's monitor)
  stays silent. The full corpus module stays green.
- **`INTERRUPT_SWALLOWING`/`INTERRUPT_MISHANDLING`: a restoring call answers only for its own path
  (#996, item 4).** `InterruptHandlerWeaver` treated an `interrupt()` call reachable on any path
  from the handler as handling the whole handler, and counted any call whose name mentions an
  interrupt, `acquireUninterruptibly` and `lockInterruptibly` included, as a restore. The walk now
  reports a handler when some path reaches a return without passing a restore, `*Interruptibly`
  names restore nothing, and the walk tracks the `int` locals a constant made non-zero so Guava's
  `if (interrupted) interrupt()` in a `finally` stays handled. `InterruptHandlerWeaverTest` was red
  on the two new shapes (`restoreOnOnePathOnly`, `callAnUninterruptibleMethod`) before the change;
  the six handled shapes, Guava's idiom among them, stay silent, and the corpus idiom, agent-pair
  and library-excluded lanes, which drive real Guava `Uninterruptibles` bytecode, stay green.
- **`PROCESS_STREAM_STARVATION` reports a pipe the waiter took before `waitFor` but read only
  after it (#998).** A take used to count as a drain, so `InputStream out = p.getInputStream();
  p.waitFor(); out.readAllBytes()` was silent, although it hangs a verbose child exactly like an
  untaken pipe. New `ProcessStreamStarvationDetector.observeStream(process, stream, raw)` hands out
  a `FilterInputStream` over the pipe that notes which threads read it and whether a read reached
  its end; with the detector on, the woven `getInputStream` and `getErrorStream` return it (the
  same instance per process and stream). A pipe the waiter took that way counts as drained only if
  it was read to its end before the wait, or another thread read or took it. `inputReader`,
  `errorReader` and `recordStreamTaken` keep the old rule. Tests: the unit test and
  `ProcessTakenBeforeWaitWeavingTest` were red before the change; the twins (read to the end then
  wait, and take then hand the stream to a drain thread) stay silent in the unit test and in
  `ProcessFeedSparesCorrectUseTest`. The corpus agent-pair lane's two process rows read through
  the wrapped stream and stay green; no corpus idiom-lane body uses a process, so that lane says
  nothing about the wrapper.
- **`VIRTUAL_THREAD_PINNING` reports a pin on a virtual thread the body starts, with the agent
  attached (#983).** JFR reports every virtual thread in the JVM and names no parent, so the feed
  kept only the workers' own pins and counted a thread the body started
  (`Thread.ofVirtual().start(...)`) as unattributed. `AsyncTestContext` now keeps the ids of the
  threads a run's threads start through the woven `Thread.start` and `Thread.Builder.start`
  (`spawnedThreadIds()`), and `JfrPinningStream` reads them beside the workers, giving each the
  round its starter was in. With the agent the feed also opens on platform workers, for the
  virtual threads their body starts. Without the agent nothing changes. Tests:
  `BodyStartedPinningOnVirtualWorkersTest` and `BodyStartedPinningOnPlatformWorkersTest` were red
  before the change; `ForeignPinningIsNotAttributedTest` (fresh pinning threads started each round
  by a thread that is no worker) stays silent, and went red when the spawned set was made JVM-wide
  on purpose.
- **`VIRTUAL_THREAD_PINNING` grades observed pins apart from recorded ones, is paired in the
  corpus, and stopped reporting the agent's own pins (#984).** `PinningReport` implements
  `GradedFindings`: a pin the JVM reported through `jdk.VirtualThreadPinned` is `FACT` on
  `OBSERVED` evidence, one described through `recordPinningEvent` stays `PROMPT` on `ASSERTED`,
  and `PinningEventSnapshot.isObserved()` says which. The `DetectorTrust` row moves from `ASSERTED`
  to `OBSERVED` evidence (tier `PROMPT`, its weaker path) and leaves `FED_BELOW_OBSERVED`. A new
  agent-lane corpus pair fires on a worker that initializes a fresh copy of a class whose
  initializer sleeps, and stays silent on the same load followed by the same sleep outside it.
  Its first run fired the silent twin 235 times, on three causes, each fixed:
  - **The agent pinned virtual threads itself.** Byte Buddy's default self-injection gave every
    class woven at load a `<clinit>` that loads `net.bytebuddy.dynamic.Nexus` through the system
    class loader, and threads initializing woven classes at once contended on its lock under the
    JVM's initializer frame. `AsyncTestAgent` now installs with `InitializationStrategy.NoOp`, which
    the dynamic-attach path always used, since no weaver registers a loaded-type initializer.
  - **Pins inside the agent's transformer and the library's bookkeeping were reported as the
    code's.** The agent's per-loader bookkeeping (`UpdaterAccess.openTo`) takes a contended monitor
    under `defineClass`, and so, once in four lane runs, did `LocksetRegistry.register` behind a
    woven monitor enter. `JfrPinningStream` now drops a pin whose first frame outside the JDK is the
    agent's package, or library code other than a woven `Agent*Hooks`/`TelemetryRegistry` hook (told
    apart from user code sharing the package names by its code source), and counts it in
    `runner.pinning.instrumentation` (DEBUG).
  - **Under the agent every woven pin had the hook as its site** (`AgentSleepHooks.sleep`), so two
    call sites pinning in different rounds passed the two-round rule as one. The site skips the
    library's `Agent*Hooks` and telemetry frames.

  The lane's fresh loaders also serve the classes they delegated from a map after the first round,
  since six of them asking one parent at once pin on its per-name locks. The agent-pair lane is
  green locally on JDK 26 (104 tests); paired detectors 133 to 134, refusals 14 to 13.
- **`VIRTUAL_THREAD_PINNING` dropped a recorded pin inside a class initializer on JDK 26
  (#985).** `classifyOperation` mapped every description naming `<clinit>` or a static
  initializer to `PinningCause.CLASS_INIT`, which `stillPinsOn` calls obsolete on JDK 26. That
  holds for waiting on another thread's initializer, not for blocking inside one: a 2026-10-10
  probe saw JDK 26 emit `jdk.VirtualThreadPinned` with "VM call to X.<clinit> on stack" for an
  initializer that sleeps, and nothing for the thread waiting on it. A new constant,
  `PinningCause.CLASS_INIT_EXECUTING`, pins on every JDK; `CLASS_INIT` keeps its meaning (waiting)
  and its JDK 26 cut-off, and a description is classified as waiting only when it says so ("waiting
  for class initialization", the JDK 24 reason "Waited for initialization of X by another
  thread"). The JFR feed labels its causes the same way; its pins were never filtered.
  `blockingInAStaticInitializerStaysAFindingOnEveryJdk` was red on JDK 26 before the split. The
  JDK 25 waiter row was not re-probed (no JDK 25 here); the javadoc's "pinned up to JDK 25" for
  waiting is unchanged.
- **`TelemetryEventBufferTest.testMpscConcurrency` asserted zero loss from a buffer that drops by
  design (#987).** `publish` drops an event after a second with no consumer progress and counts it
  in `droppedCount()`; a full-suite run starved the test's 10 ms scheduled drainer that long once
  and the test read 3,998 of 4,000. It now asserts that drained plus dropped equals published and
  that no event drains twice. The new `testMpscConcurrencyWithAStarvedConsumer` starts the drainer
  after 1.3 s, which reproduces the drop on every run: it read 3,992 of 4,000 against the old
  assertion and passes against the new one.
- **`OwnershipOfferWeavingTest` could read zero offers on a loaded runner, and Gradle hid why
  (#997).** One Gradle JDK 21 run failed `Collection.addAll / Queue.remove()` with "the offer must
  be published once" and passed on rerun; Gradle printed only the exception class and line. Two
  changes: the Gradle `test` task now prints full assertion messages, and the test flushes until
  the chunk's offer and take have both arrived (at most 10 s) instead of flushing once.
  `TelemetryRegistry.flush()` gives up after one second and closing the bridge discards anything
  drained later, which is the one way the case could see no event at all; a doubled event still
  fails, now with the events and the drop count in the message. Not reproduced locally: 83 of 83
  green under Maven and Gradle.

## [1.13.1] - 2026-10-09

> **The first 1.13 on Maven Central.** 1.13.0 was tagged and released on GitHub, but Central
> rejected its bundle and published nothing (#949, see Fixed), so 1.13.0 is marked yanked. Upgrading
> from 1.12: everything under 1.13.0 below applies, so read [the 1.13.0 migration guide](migration/1.13.0.md)
> first. The japicmp baseline stays 1.12.4, the newest version on Central.

### Added

- **`-Dasync-test.detectAll=true` turns every detector on for a whole run (#946).** The 1.13.0
  migration guide's audit, run everything once and go back to `ESSENTIALS`, meant adding
  `detectAll = true` to every annotation and removing it again. The property reads as
  `detectAll = true` on every `@AsyncTest`: it overrides any preset, the default included, while
  `includes` still select exactly their list and `excludes` still apply. `RunWideDetectAllTest`
  went red first on the three cases that set it; `mvn test -Dasync-test.detectAll=true` turns
  `LeanDefaultSelectionTest`'s bare annotation from 12 detectors to 146, so the property reaches
  surefire's forked JVM.
- **`runner.config` says which detectors ran (#956).** After the 1.13.0 default flip a test that
  passed under 1.12 passes under 1.13 with nothing in its output saying that 12 detectors looked
  instead of 146. The DEBUG event now ends with `detectors=<count> selection=<all|preset|custom>`,
  where `selection` names the preset whose set the run's selection equals. The log contract test
  went red on both fields first. The report header does not carry it yet: where it belongs there is
  an owner decision, left on #956.

### Security

- **Releases carry SLSA build provenance (#961).** Releases were GPG- and cosign-signed but had no
  provenance, so Scorecard's Signed-Releases scored 8. `publish.yml` now attests every attached
  artifact with `actions/attest-build-provenance` (`gh attestation verify` checks it) and attaches
  the bundle as `async-test-lib-<version>.intoto.jsonl`, the only suffix Scorecard's
  `releasesHaveProvenance` probe counts. `PublishAttachesProvenanceTest` pins the wiring; the
  step itself runs only on a tag push.
- **The demo workflow blocks egress (#960).** `demo.yml` was the one workflow whose harden-runner
  only audited, and its job holds `contents: write` and `pull-requests: write`. It now blocks, with
  the hosts its steps reach. `HardenRunnerEndpointsTest` requires `egress-policy: block` on every
  harden-runner step and went red on `demo.yml` first.
- **corpus-eval's jackson-databind moves from 2.22.2 to 2.22.3 (#958).** 2.22.2 is in the range of
  GHSA-wv8q-qhhj-9h54 and GHSA-cxp5-3px4-pw24, both high. It is a test-scope corpus subject, so
  nothing shipped with it, but no Dependabot PR was ever raised: `.github/dependabot.yml` watched
  the reactor only. A second Maven entry now watches `corpus-eval`, `consumer-fixture`,
  `consumer-fixture-langs` and `examples` weekly. Every source file the corpus cites by line
  (`ObjectMapper`, `ObjectReader`, `ObjectWriter`, `SequenceWriter`, `LRUMap`, `TokenBuffer`) is
  byte-identical between the two source jars; 2.22.3 changes five deserializer and serializer
  classes.

### Fixed

- **The release reaches Maven Central again (#949).** v1.13.0's publish run went green, but the
  portal rejected its bundle ("Bundle has content that does NOT have a .pom file") and nothing
  was published, so 1.13.0 exists only as a GitHub release. The runner image had moved to Maven
  3.10.0 three days earlier, and under it `central-publishing-maven-plugin` 0.11.0, the newest,
  stages into a directory Maven treats as a local repository: the bundle gained `.locks/`,
  `_remote.repositories` and a `maven-metadata-local.xml` beside each module's version directory,
  the four paths the portal named. Reproduced locally on one commit with the upload pointed at a
  dead URL: 79 bundle entries under Maven 3.10.0, 42 under 3.9.16 with none of those. `publish.yml`
  now installs a checksum-verified Maven 3.9.16 before the deploy, and
  `PublishRunsOnPinnedMavenTest`, red first, holds the pin below 3.10.
- **Publish Release is green only once Maven Central serves the release (#952).** The deploy
  returns when the bundle is uploaded, so v1.13.0's run went green while nothing reached Central
  (#949). A last step, `.github/scripts/wait-for-central.sh`, polls each module's jar sha1 on
  repo1.maven.org, compares it with the jar the run built and fails after an hour.
  Checked against 1.12.4 (passes), a tampered jar (fails on the sha1) and 9.9.9 (times out);
  `PublishWaitsForCentralTest` went red first and pins the step. `docs/RELEASE.md` also said
  `waitUntil=published` and `.bundle` files, both out of date, and now matches the workflow.
- **A test body can no longer drive the round (#947).** `openRendezvousForRound`,
  `markInvocationStart`, `setReplaySeedForRound` and `markRoundTimedOut` are public only because
  the runner is in another package, and a body reaches the instance through
  `AsyncTestContext.get()`: from a body they replaced the rendezvous the workers were in, reset
  every round-scoped detector mid-round, or rewrote the reported seed. They now throw
  `IllegalStateException` on a thread with a run's context installed, which the runner's thread
  never has. `breakRendezvous` stays callable (the runner calls it on the failing worker) and says
  what it does. `RunnerOnlyLifecycleTest` went red first (24 of 24 body calls allowed).
- **`StructuredTaskScopeMisuseDetector` says when a scope id must be unique (#943).** Scopes are
  keyed by id and owner thread, so a constant id is safe while scopes stay on their opening
  thread. A scope handed to another thread under a shared id resolved to the receiver's own scope
  (the off-owner use went unreported) or, with several owners, to an arbitrary one. The class and
  `recordScopeOpened` javadocs now say to give each open its own id when a scope crosses threads,
  and two tests pin that both cases are reported exactly with one id per open.
- **Three more detectors end their per-thread state at the round boundary (#964).** The leads
  the #944 follow-up hunt left unverified are all real, each shown by a test that failed first:
  - `NestedMonitorLockoutDetector`: a body that threw between `recordMonitorAcquired` and
    `recordMonitorReleased` left the monitor recorded, and a pooled platform worker was reported
    "holding 1 monitor(s)" for a blocking call in a later round.
  - `VarHandleNonAtomicUpdateDetector`: a get recorded in one round and a set the same pooled
    worker recorded in the next were counted as one non-atomic get-then-set, a lost update.
  - `VirtualThreadCarrierExhaustionDetector`: nested `recordBlockingStart` calls on one virtual
    thread counted it once per call, so one thread blocked in a synchronized block around a native
    call read as two pinned carriers and, with two carriers, as exhaustion; and a start never
    ended kept counting in every later round. A thread now counts once whatever its depth, keeps
    its outermost reason, and the count restarts each round.
  Each gained a `markInvocationStart()` in the round fan-out; the in-round cases still report.
- **`CompletableFutureBlockingCallbackDetector` keeps a stack of open callbacks and ends them at
  the round boundary (#941).** The active callback was one `ThreadLocal` slot. A callback that
  completes another future runs that future's dependent inline, so the inner exit cleared the slot
  and a blocking call the outer callback made afterwards went unreported; a callback that threw
  before its exit left the slot set on a reused pool thread, so later blocking calls outside any
  callback were attributed to it. Each thread now keeps its open callbacks innermost first, stamped
  with the round, and `markInvocationStart()` ends every thread's stack. Both directions red first.
- **`ForkJoinTaskBlockingDetector` tracks nested tasks and ends them at the round boundary
  (#940).** "Inside a ForkJoinTask" was a set of thread ids. A parent's `join()` often runs its
  child inline on the same worker, so the child's exit took the parent out of its task and a
  blocking call the parent made afterwards went unreported; a body that threw between enter and
  exit left its worker marked, so a reused pool thread was reported for blocking outside any task
  in later rounds. It is now a per-thread depth, cleared at each round start through
  `AsyncTestContext.markInvocationStart()`. Both directions red first: the nested parent's
  blocking call fires, the next round's call after an aborted task stays silent.
- **Detector javadoc examples run under the 1.13.0 default (#955).** 46 javadoc comments in main
  code (45 detector classes and `AsyncTestContext`) called the accessor of a detector outside
  `ESSENTIALS` with no selection, so copied as written they threw `Detector not active` once a
  bare `@AsyncTest` stopped running every detector. Each now says `includes = DetectorType.X`.
  `JavadocExamplesSelectTheirDetectorTest` keeps the next detector's example honest: an accessor
  call in a javadoc comment needs its `DetectorType` named in that comment (as `DetectorType.X`
  or a `{@link DetectorType#X}`), or `detectAll = true`. Its first version went red on 49
  comments; 3 of them already linked the type and needed no change.
- **The Windows legs of Tests & Build pass the skipped-tests gate again (#950).** The gate's
  context for the full suite named the JDK and not the OS, so the baseline could only say
  `LicenseValidationCacheTransientReadTest` skips everywhere, and the `@EnabledOnOs(WINDOWS)` test
  failed the gate on all three Windows legs of every main run since #927, hidden by those legs'
  `continue-on-error`. The context is now `tests/jdk<N>/<os>` and the baseline line names Linux and
  macOS only. `SkippedTestsGateWiringTest` went red first on `tests.yml:test`; the gate's
  `--self-test` gained an OS-qualified case.
- **The weekly mutation gate clears its threshold again (#970, #971).** With #951 fixed it
  computed 74%, under the pom's 76%: 1.13.0 deleted about 1,150 mutants that tests almost always
  killed, and the hooks the agent weaves into user code had no test in this module. Three tests
  that compare each hook with the JDK call it replaces fill that: `AsyncTestConfigBuilderFluencyTest`
  (every Builder boolean setter returns its own builder, 121 mutants), `AgentStageHooksMatchTheJdkTest`
  (every `CompletionStage` hook, on a `CompletableFuture` and on a foreign stage) and
  `TelemetryRegistryHooksMatchTheJdkTest` (every atomic, field-updater, VarHandle and
  stamped-reference hook, with and without an `ABAProblemDetector` taking the reference path). Each
  went red on a hook broken by hand. The first two took run 37862260543 to 77% (9367 of 12216),
  all three run 37872957654 to 79% (9645 of 12216, mutants with no coverage 1401 to 695); the
  threshold is unchanged.
- **The weekly mutation gate computes a score again (#951).** Its coverage pass runs every test
  class in one JVM, and a record-path allocation budget failed there on 2026-10-04, so no score was
  computed. Allocation budgets now skip under pitest (`-Dasynctest.mutationRun=true` in its
  `jvmArgs`, read by the test helper `AllocationBudgets.assumeMeasurable()`) and are still measured
  by surefire, one JVM per class. `AllocationBudgetUnderMutationTest` went red first on the four
  unguarded measuring sites and the missing property.

## [1.13.0] - 2026-10-08 [YANKED]

> **Never on Maven Central.** The tag and the GitHub release exist, but Central rejected the bundle
> (#949), so no 1.13.0 artifact can be resolved; use 1.13.1. The entries below are part of 1.13.1.
> The japicmp gate does not count a yanked version as a release (`JapicmpBaselineFreshnessTest`).

> **Breaking release.** 1.13.0 removes what 1.12 deprecated and changes what a bare `@AsyncTest`
> runs. Two of the changes compile and pass while checking less. Upgrading from 1.12: read
> [the 1.13.0 migration guide](migration/1.13.0.md) first.

### Added

- **Linearizability pairs on corpus libraries (#932).** `LinearizabilityLibraryPairsTest` in
  corpus-eval checks Guava's `AtomicLongMap` (linearizable, silent) against a read-modify-write over
  commons-lang3's `MutableInt` (reported as not linearizable), whole history and key by key, through
  drawn scenarios and `verifiedAgainst`. Found on the way: a second `generate()` call in a round
  restarted the worker's stream and drew the same operations again; streams now persist per round
  and worker. Measured limit: a bare `MutableInt.incrementAndGet()` was caught on 16 cores in 10 of
  10 runs and on 2 cores in 0 of 6, so the broken twins align their read and write with
  `rendezvous()`; the design note says so.
- **`OperationHistory.verifiedAgainst(spec)`: a failed linearizability check is a finding (#934).**
  The check was only an `@AfterAll` assertion, invisible to `failOn`, the reports and listeners. A
  verified history checks each run's rounds at analysis and reports a round with no linearization as
  `Linearizability`, severity HIGH, trust tier FACT. Both directions tested; dropping the run checks
  from analysis turns two of the five tests red.
- **`OperationHistory.operation(...)` and `generate(n)`: drawn linearizability scenarios (#935).**
  The test author declares what a worker may do; each worker of each round draws its own sequence
  from the replay seed, the round and its slot, so a pasted `replaySeed` reproduces a failing
  scenario. A drawn `increment`/`get` mix stays linearizable on an `AtomicInteger` and fails on a
  read-sleep-write counter with no interleaving scripted; workers sharing one stream turns the
  replay test red.
- **`OperationHistory.assertLinearizable(spec, partition)` checks one independent object at a
  time (#933).** One search takes at most 64 operations, so a round of more could not be checked at
  all. Linearizability is local, so grouping a round's operations by the object they touch, such as
  a map's key, and searching each group on its own proves the same thing with small searches. A
  round may now record up to 1,024 operations; a whole-history check of more than 64 fails and says
  to partition. Both directions: a `ConcurrentHashMap` counter at 120 operations a round passes, a
  per-key read-then-write counter fails naming the key.
- **`AsyncTestConfig.Builder.preset(Preset)`.** A programmatic run could not ask for the
  annotation's default, `Preset.ESSENTIALS`, except by listing its 12 types in `includes`, although
  `AsyncTestRunner`'s javadoc and the usage docs already told readers to call `preset(...)`. It
  resolves as `@AsyncTest(preset = ...)` does: `includes` first, then `detectAll(true)`, then the
  preset, with `excludes` on top. `builder()` alone still starts from deadlock detection, so no
  existing caller changes (#931).
- **`OperationHistory`: check that a concurrent object's results are linearizable** (experimental).
  The detectors recognise known race shapes; nothing checked whether the workers' results could be
  explained at all. Record each operation with `call(...)` from the body, then
  `assertLinearizable(SequentialSpec)` searches every round for an order of its operations, one
  at a time and consistent with real time, that gives the same results. A round with none fails with
  its operations and their tickets. Tested both ways: `AtomicInteger` and `ConcurrentLinkedQueue`
  stay linearizable over 30 rounds, a read-then-write counter fails on round 1; letting the search
  ignore real-time order turns three checker tests red (#924).
- **`AsyncTestConfig.enabledDetectors()` and `isEnabled(DetectorType)`: the resolved selection as
  one set.** `build()` now resolves `detectAll`, the per-detector setters, `includes` and `excludes`
  into one `EnumSet`, and every public detector flag is a membership test against it. Each flag
  used to be its own resolution line, 146 expressions that could each be wrong; a test now checks
  across 200 random selections that the flags and the set agree, and goes red when one flag is
  derived from the wrong type (#917).
- **`DetectorRegistry` builds its detectors from the enabled set, keyed by type.** Each of the 146
  constructions read a config flag of its own, `cfg.detectXxx ? new Xxx() : null`, so a
  construction keyed on the wrong flag compiled and built the wrong detector. Each is now one row,
  `create(DetectorType.XXX, Xxx::new)`, and a test checks across 50 random selections that the
  registry built exactly the selected types, one instance each (#916).
- **A third-party detector can have an identity of its own.** `Detector.id()` and
  `DetectorFactory.id()` default to the `DetectorType` name, and `type()` is now optional, so a
  genuinely new detector returns an id such as `"com.acme.pool-misuse"` instead of borrowing a
  built-in constant; two detectors that borrowed one constant used to replace each other in the
  type-keyed SPI registry. The registry is keyed by id (`get(String)`), and
  `@AsyncTest(excludeIds = ...)` and `AsyncTestConfig.Builder.excludeIds(...)` switch a detector
  off by id, even when its factory ignores the config (#919).
- **Per-instance detectors share one base class, and no longer keep what they track alive.**
  `AbstractInstanceDetector` owns the identity-keyed map, the allocation-free lookup and the
  single registration of a first sighting, which detectors used to copy one by one. It keys each
  object weakly: an object the code under test dropped can be collected, while the state, and any
  finding it latched, stays. Every detector that keeps state per object it is told about now
  extends it, from the `Shared*` family to the lock, executor, collection and `CompletableFuture`
  detectors and `RaceConditionDetector`, and each has a test that fails if it holds a recorded
  object strongly; each of those 69 tests was red against the code it replaced. The migration also took a
  per-call key, and in most cases a capturing lambda, off record paths that still built them
  (`RaceConditionDetector` did so on every field access), and folded detectors that kept two to
  four parallel maps for one subject into one state each. Detectors whose state is not per
  subject keep their own maps: transient sets that shrink on close or exit (`StreamClosing`,
  `ConcurrentMapComputeRecursion`), registrations that replace on purpose (`MutableMapKey`,
  `CompletableFutureCompletionLeak`), and maps whose keys are read back at
  analysis (`LockLeak`, `ConfinedArenaThreadEscape`) (#918).
- **Unnamed subjects are labelled, not `null`.** A lock, semaphore, pool, executor, cache or HTTP
  client registered without a name with `ReadWriteLockMonitor`, `SemaphoreMisuseDetector`,
  `ThreadPoolMonitor`, `ThreadPoolDeadlockDetector`, `ThreadStarvationDetector`,
  `CacheConcurrencyDetector` or `HttpClientConcurrencyDetector` was reported under the name
  `null`; it now gets the numbered label of its kind, like every other unnamed subject. And
  `ThisEscapeDetector`, `ThreadLocalRandomMisuseDetector`, `VirtualThreadMonitorSerializationDetector`
  and `VirtualThreadPoolingDetector` labelled an unnamed object by its identity hash, which two live
  objects can share, and so did `CacheConcurrencyDetector` (`cache-` and the hash) for a cache first
  seen by `recordGet` or `recordPut`; they now print `kind@n` too. The #860 scan that forbids such labels missed
  them because the hash went through a local (`int id = key.hashCode()`); it now follows that
  shape (#918).
- **`AsyncTestContext.rendezvous()`: make a round's workers meet mid-body.** A body that needed its
  workers to meet after the start built a `CyclicBarrier` of its own, and had to get the party
  count, the timeout and the reuse across rounds right by hand; five `@AsyncTest` classes in this
  repository did. The runner now opens one rendezvous per round, sized to its workers and
  bounded by the time the round has left (or by `rendezvous(Duration)`). A worker whose body throws
  breaks it, so its peers fail at once with "the rendezvous was broken" next to the real exception,
  instead of waiting out the round and reporting a timeout that hides it.
- **`RunOutcomes`: assert that something happened exactly once, at most once, or with distinct
  values.** Record from the body, assert after the run. It replaces the static counter and the
  hand-written `@AfterAll` such checks needed, one of which asserted something that held whatever
  the code did (#904). A failure names the count and the first threads that recorded the event.

### Fixed

- **`StructuredTaskScopeMisuseDetector` no longer reports CRITICAL misuse when every worker opens
  a scope under the same id.** The class javadoc's own example, `@AsyncTest(threads = 8)` with the
  constant id `"fanout"`, opens one scope per worker at once. Scopes were keyed by id alone, so the
  second open replaced the first and a correct open, fork, join, get, close on each worker was
  reported as off-owner fork and fork after join, CRITICAL. A scope is now keyed by id and owner
  thread; a fork, join or timeout from a thread that opened no scope under that id is still an
  owner-confinement violation. Three tests in `StructuredTaskScopeMisuseDetectorTest`, two red on
  the old keying.
- **`VirtualThreadContextLeakDetector` no longer fails a run over an `InheritableThreadLocal` set
  in a virtual thread.** The finding said virtual threads do not inherit those values by default;
  they do (JEP 444, `Thread.Builder.inheritInheritableThreadLocals`, checked on JDK 26). It is now a
  warning in the report, outside `hasIssues()` and the structured findings, worded as what is true:
  every thread a virtual thread creates gets a copy. The class javadoc and the report's learning
  text no longer say virtual threads are pooled. A value set and never removed is still an issue.
  `VirtualThreadContextLeakDetectorTest.inheritableThreadLocalInVirtualThread_isAWarningNotAnIssue`,
  red before.
- **`MdcContextLeakDetector` reports a leak on a reused pool thread.** Only the last task per
  thread was compared, start against end. A leaked key is still in the MDC when the next task on
  that thread starts, so from round two on each task's start snapshot already held it and the
  leak hid itself: a pool that ran more than one task per thread, which is the case the detector
  exists for, passed clean, and so did a body leaking on the runner's own workers with
  `useVirtualThreads = false` and more than one round.
  Leaks are now settled when each task ends and accumulated per thread.
  `MdcContextLeakDetectorTest.leakIsReportedWhenTheNextTaskOnTheSameThreadInheritsIt`, red on the
  old comparison.
- **A licensed run no longer revalidates online because the cache file was being replaced (#928).**
  On Windows, a read that meets another JVM's replace of the validation record fails with
  `AccessDeniedException`, and `LicenseValidationCache.isFresh` read every failure as "no fresh
  record". Measured: one failure in eight runs of the concurrent-writers dogfood test under eight
  CPU-bound threads, and the exception was that one. Only a missing file now means no record; any
  other read failure is retried with backoff for up to 127 ms. What is accepted is unchanged: the
  content must still parse to a timestamp within the TTL. `LicenseValidationCacheTransientReadTest`
  holds an exclusive lock on the record for 50 ms; it failed 3 of 3 times before the change.
- **`ThreadStarvationDetector` no longer throws when an executor has no name (#918).** One
  executor registered without a name made `recordTaskStart` and `recordTaskEnd` throw a
  `NullPointerException` for every executor, because both compared each tracked name with
  `equals()`. The regression test was red on the old source.
- **`FutureIgnoredDetector` and `CompletableFutureChainDetector` no longer forget what they saw
  (#918).** Recording a future a second time replaced its state: `FutureIgnoredDetector` reset
  "inspected" and reported an inspected future as ignored, and `CompletableFutureChainDetector`
  reset "joined" and reported a joined future as never joined. The first record now wins; both
  regression tests were red on the old source.
- **`UnboundedQueueDetector` reports a shared queue once (#918).** Registering the same queue from
  every worker of an `@AsyncTest` body replaced its state each time, resetting its counts, and
  recorded one "unbounded queue" event per worker: four workers, four identical findings. The first
  registration now wins; the regression test saw 4 events on the old source and 1 now.
- **A detector no longer keeps an unnamed subject alive through its label (#929).**
  `UnnamedLabels`, which names the objects a test recorded without a name for the base class and
  for every detector that labels its own, held a strong key per object, so each such object stayed
  reachable for the whole run even where the detector's own state was weak. It now keys weakly; a
  live object keeps its label. Retention tests for both lookup paths and for
  `AbstractInstanceDetector` with an unnamed subject were red (still held after 50 collections)
  before the change.
- **21 detectors' structured findings now carry a name `DetectorTrust` resolves (#930).** Their
  `Violation.detector()` literal was a third spelling, neither the class name nor the alias
  (`"BusyWait"` beside `"BusyWaiting"`), so `DetectorTrust.tierOfDetector(v.detector())` answered
  PROMPT for them whatever their tier. 44 literals now use the alias the other 125 detectors already
  use. Listeners and `AsyncFindings` were not affected: they receive the class name. SARIF rule ids
  are this string, so a code-scanning tool sees the 21 renamed rules as new on the first 1.13.0
  upload. A new check in
  `DetectorTrustCoverageTest` resolves every literal; it listed all 44 before the fix.
- **The weekly concurrency kill check measures every test marked for a class.** It keyed its
  results by class, so a second `@ConcurrencyTestFor` for the same class silently replaced the
  first. It now runs PIT once per class with all of its marked tests together, and `RendezvousTest`
  is marked for `AsyncTestContext`: the class's kill share rose from 6% to 21% (109/512), and its
  floor from 4% to 14% (#925).
- **The real-licence E2E tests run in CI.** `RealKeygenLicenseE2eTest` and
  `RealOfflineLicenseE2eTest` had skipped on every CI leg since 1.9.1, and the offline class also
  skipped on the Windows operator machine, because the env file's MSYS path (`/c/Users/...`) does
  not resolve in Java and a missing file read as "not configured". The new `license-e2e.yml`
  workflow runs them from repository secrets with `ATL_E2E_REQUIRED=true`, and
  `LicenseE2eEnvironment` now fails on a partial configuration or an unopenable file instead of
  skipping. Nothing configured still skips, so contributor machines and `tests.yml` are unchanged.
- **The licence validation cache no longer litters `~/.asynctest` on Windows.** When concurrent
  writers recorded the same validation, Windows refused to replace the record another writer had
  open; the failure was dropped by design, but the temporary file being moved was left behind. A
  new `@AsyncTest` dogfood test measured about 1,265 stray files per 1,600 concurrent writes, on
  every run. `record` now deletes its temporary file when the move does not consume it, and names
  it uniquely: the old name came from the thread id, which the main thread of every forked test
  JVM shares, so parallel forks could move each other's half-written record into place.

### Changed

- **A bare `@AsyncTest` runs `Preset.ESSENTIALS`, not every detector (breaking, 1.13.0).** The
  defaults are now `detectAll = false` and `preset = Preset.ESSENTIALS`, and `detectAll = true` is
  the explicit opt-in to every detector, whatever the preset says; `includes` still wins over both.
  Every test paid for all 146 detectors' setup and read findings from every trust tier while most
  suites want a curated subset. `ESSENTIALS` holds 12 detectors and none at the ADVISORY tier, which
  `LeanDefaultSelectionTest` keeps true. That test went red first: a bare annotation resolved to all
  146 types and `detectAll = false` to none. `detectAll = false` beside a named preset now resolves to
  that preset. The 694 annotations in this repository that relied on the old default now say
  `detectAll = true`, so what they test did not shrink. [migration/1.13.0.md](migration/1.13.0.md) has the rewrite (#923).
- **A docs-only pull request can no longer wait forever on `E2E Tests` (#910).** The check is
  required, but `e2e-tests.yml` skipped pull requests that touch only docs, so the context would
  never report. Its pull-request trigger is no longer path-filtered, and
  `RequiredCheckIsNeverPathFilteredTest`, whose copy of the required checks lacked `E2E Tests` and
  `Corpus Eval`, now lists them and reads only pull-request filters.
- **Two surefire forks on the Ubuntu CI legs is a recorded decision (#898).** Shipped in 1.12.4
  ahead of its soak. The soak is now in: 17 Tests & Build runs (51 Ubuntu legs) with no failure and
  no timeout, and the test step's median fell from 1,049 to 619 s on JDK 25 and from 1,066 to
  947 s on JDK 21. The pom comment and `docs/BUILDING.md` record the numbers.
- **CI fails when the set of skipped tests changes (#905).** Skips used to be a count in a log
  line, and the real-licence E2E tests skipped unnoticed for two months. Every job that runs a
  suite now runs `.github/scripts/skipped_tests_gate.py`, which fails when a test skips that
  `.github/skipped-tests.txt` does not list, or a listed skip ran. `SkippedTestsGateWiringTest`
  requires every test-running job to call it or carry a reason it does not.
- **A Windows-only regression can fail a pull request (#907).** The full suite's Windows and
  macOS legs are advisory and skip pull requests, so `LicenseValidationCacheDogfoodTest`, which
  guards a temp-file leak only Windows produces, could go red on no leg that blocks anything. Test
  classes like it carry the new `@OsSensitive` tag, and Tests & Build's `OS-Sensitive Tests` job
  runs that tag on Windows and macOS on every event, as an ordinary failing job that also fails
  when the tag selects nothing. Both legs are required checks on `main`.
- **The weekly PIT run checks that each concurrency test would fail if its class broke (#909).**
  `.github/scripts/concurrency_test_kills.py` mutates each `@ConcurrencyTestFor` class with only its
  marked test, and fails below a per-class floor in `.github/concurrency-kill-floors.txt`. A test
  weakened the way `LicenseGuard`'s old one was drops from 61% to 22% of the class's mutants and is
  named.
- **Every `@AIThreadSafe` class has a test that can fail when the claim breaks (#906).**
  `ThreadSafetyClaimsAreTestedConcurrentlyTest` requires each class outside the detectors that
  carries the annotation to be named with `@ConcurrencyTestFor` by a test that runs it through
  `@AsyncTest` or a `CyclicBarrier`. The five such classes are covered; the new
  `ConcurrencyRunnerCollisionDogfoodTest` checks that every worker of a round is in the body at once
  and that rounds never overlap. `DetectorRegistry` claimed `SYNCHRONIZED` while holding no lock;
  its claim now describes what makes it safe (final fields published before the workers start).
- **Three licence guardrails reach the always-loaded `CLAUDE.md`.** `OfflineLicense`'s embedded
  vendor key is `@AILocked`, so the Locked Files Guard stops any change that would deny every
  offline file already issued; `LicenseValidationCache` is `@AISecure`, joining `LicenseGuard` and
  `OfflineLicense`, because it decides when online validation is skipped and when outage grace
  applies; and `LicenseGuard`'s fingerprint record is `@AIPrivacy`, the library's first, because
  its generated `toString()` prints the licence key and the user's email together.

### Removed (1.13.0)

1.13.0 breaks the public API in a minor release, by the owner's decision (2026-10-06) rather than
a 2.0.0. `docs/SUPPORT_POLICY.md` records the exception, [migration/1.13.0.md](migration/1.13.0.md) the rewrite, and
japicmp waives exactly these removals by name; checked by narrowing an unrelated public method,
which still fails the build.

- **The 146 per-detector boolean attributes on `@AsyncTest`.** `detectRaceConditions = true` and the
  other 145 are gone; select detectors by `DetectorType` with `includes`, `excludes` and `preset`.
  The attributes were a trap as well as an edit tax: 144 defaulted to `true`, so
  `@AsyncTest(detectAll = false, detectX = true)`, which this repository's own fixtures described
  as "only X", ran every detector except `VISIBILITY` and `LIVELOCKS`. `detectAll = false` on its
  own now selects the default preset, `ESSENTIALS` (#923). The detector-not-active error now names the `DetectorType` to add to
  `includes`. 360 annotations across the tests, fixtures and examples were rewritten by intent
  (flags under `detectAll = false` became `includes`; flags the default `detectAll` ignored were
  dropped). `AsyncTestConfig`'s public flags and builder setters stay (#383). [migration/1.13.0.md](migration/1.13.0.md)
  has the rewrite (#920).
- **The 42 deprecated `*Monitor()` accessors on `AsyncTestContext`.** Each was a second name for
  the instance its `*Detector()` replacement returns, deprecated since 1.7 and naming that
  replacement. 38 differ only in the suffix; `semaphoreMonitor`, `completableFutureMonitor`,
  `conditionMonitor` and `copyOnWriteMonitor` were renamed to say what they detect, and
  `nestedMonitorLockoutMonitor` becomes `nestedMonitorLockoutDetector`. [migration/1.13.0.md](migration/1.13.0.md) has the
  table (#921).
- **The built-in SPI bridge.** `se.deversity.asynctest.spi.adapters` (`LegacyDetectorFactories`,
  `LegacyDetectorAdapter`, `SharedMessageDigestDetectorFactory`), the
  `META-INF/async-test/builtin-detector-factories` list and `spi.DetectorRegistry.build(config)`
  are gone. Each built-in detector was wired twice: once in the runner's registry, which the run
  reads, and once as a bridge factory building a fresh instance that observed nothing, reachable
  only through `build(config)`, which only tests called. The SPI stays as the path for detectors
  the library does not ship: `buildExternal(config)` is unchanged. Migration: replace
  `DetectorRegistry.build(cfg)` with `AsyncTestConfig.enabledDetectors()` to ask what is selected,
  or `buildExternal(cfg)` for third-party detectors (#922).

## [1.12.4] - 2026-10-04

### Changed

- **Only the Tests & Build leg that uploads coverage runs JaCoCo (#899).** Every leg of the matrix
  ran the suite under the JaCoCo agent, but only Ubuntu with JDK 21 uploads to Codecov. One
  `UPLOADS_COVERAGE` flag on the job now passes `-Djacoco.skip=true` to the other legs and guards
  the coverage-file check and the Codecov steps, so a leg without JaCoCo cannot fail looking for
  the report. The `jacoco-check` gate still runs on the uploading leg.
- **JaCoCo instruments only this project's classes (#897).** The `prepare-agent` execution and
  Gradle's `JacocoTaskExtension` had no `includes`, so every per-class test JVM instrumented every
  class it loaded, JUnit, Byte Buddy and ASM among them, for a report that only covers
  `se.deversity.*`. Both builds now include `se.deversity.*` only and keep excluding the named-module
  fixture. `JacocoInstrumentsTheProjectOnlyTest` pins both.
- **Example 116 shows the gatherer race through a real `Gatherer` on JDK 24+ (#893).** A
  `jdk24-gatherer` profile, in the pom and mirrored in Gradle, compiles `RealGathererTest` on JDK 24
  or later: a `Gatherer.of` with a combiner whose initializer returns one shared set is reported as
  a shared-state race, and `HashSet::new` stays silent. The examples' baseline stays JDK 21, so a
  new `Examples on JDK 25` CI leg runs it and fails if the test did not run.
- **`ABAProblemDetector` grades its findings by path (#817).** An A-B-A the agent took inside each
  operation is graded `VERDICT` on `OBSERVED` evidence, so a `minTrust = VERDICT` gate now sees it;
  one recorded by hand stays `FACT` on `ASSERTED`, because a toggle that ran before the read
  produces the same records (#810). The detector row moves from `ASSERTED` to `OBSERVED` evidence
  and keeps its `FACT` tier.

- **The agent's two unmeasured costs are measured and documented (#844).** A woven access inside
  `synchronized` methods pays about 15 ns per enclosing method for the `Thread.holdsLock` check
  #822 added (1.5 ns with none, 90 ns at depth 6). It stays: every cheaper check found was
  unsound. Volatile fields keep 340 to 492 bytes each while their owner lives, of which #813's
  four kept releases add about 100 to 150. Both are in `docs/agent/overview.md`.

- **`StatefulLambdaDetector`'s object-taking overloads are stable (#800).**
  `recordCapturedMutation(lambda, name, state, thread)` and `recordCapturedRead(lambda, state,
  thread)` leave `EXPERIMENTAL`. They are the fix for #800: without the captured object, two
  captures each under its own lock read as one capture under no common lock, and keying by name
  instead would let two names for one object hide a race. The class javadoc, `examples/README.md`
  and example 76, whose counting task now hands its counter to the hook, use them.

- **Unnamed objects are labelled `kind@n`, counted per detector, in every report (#860).** #854
  moved nineteen detectors off a `type@identityHash` label, but 60 sites in 52 other detectors
  still built one, from `System.identityHashCode` or from an `IdentityKey`'s `hashCode()`, which
  is the same number. None was a map key, so no report merged two objects yet, but two live
  objects share an identity hash often enough that any later keyed use would. The 21 sites #854
  fixed drew their numbers from one JVM-wide counter, so a label read `queue@4711` deep in a
  suite. All 81 now take their label from the detector's own `UnnamedLabels`, which counts per
  kind from 1. A detector lives for one `@AsyncTest` invocation, so the same test prints `queue@1`
  on every run, and a registration repeated by every worker no longer uses up a number.
  `ReportLabelsAreNotIdentityHashesTest` refuses a new hash label. Baselines are unaffected: a
  fingerprint reads `@` and digits as `@#`.

- **Build: PMD 7.28.0, NullAway 0.14.2, setup-gradle 6.4.0, codecov-action 7.1.1 (#870, #873,
  #880, #727).** PMD 7.28.0 renamed `UseUtilityClass` to `InstantiableUtilityClass`, so the
  ruleset's exclude for the public `AsyncAssert` and `ConcurrencyRunner` constructors stopped
  matching; it now names the new rule. The same release reports `ReturnEmptyCollectionRatherThanNull`
  on `LeakedFuture.getCreationStackTrace()`, `NestedSubmissionSnapshot.getStackTrace()` and
  `PinningEventSnapshot.getStackTrace()`, which returned `null` for a field that is never null.
  They now return the copy unconditionally and are no longer declared `@Nullable`.
- **Build: vibetags-processor 1.3.7 (#871).** 1.3.7 drops an element from the `<scoped_rules>`
  index when its rule file holds only safety-tier stanzas, since those stay inline in the
  aggregate. Four index entries leave the module `CLAUDE.md` files and `GEMINI.md`; every rule file
  and every inline guardrail is unchanged.
- **Build: maven-surefire-plugin 3.6.0 (#488).** Every agent self-attach test failed under 3.6.0
  with `Agent failed to start!`. The JDK prints its dynamic-agent warning to `System.err` from the
  Attach Listener thread, whose context class loader is null; 3.6.0's output capture throws while
  initialising on that thread, and the error aborts `InstrumentationImpl`'s constructor. The test
  JVM now runs with `-XX:+EnableDynamicAgentLoading`, which suppresses the warning, and the
  self-attach snippet in `docs/agent/attaching.md` carries the same flag for consumers on 3.6.0.

### Fixed

- **A non-owner that met a few hundred threads keeps the hand-off it follows (#840).** A
  happens-before clock kept 256 threads and dropped the lowest ids past that, so a thread that
  had met more than 256 others lost the entry of the thread that handed it an instance, and
  `SelfGuard` fell back to the whole window's lockset: a finding on correct code. A tick copied the
  whole clock, which is what kept the cap low. A clock now carries its own thread's count beside
  its shared arrays, so a tick allocates one small object whatever the size (1,000 ticks of a
  2,001-thread clock went from 1,064,000 bytes to under 128,000), and the cap is 4,096. Past it the
  fallback stays conservative, as pinned.
- **The shared-instance detectors see the threads a worker hands work to (#834).** Under the agent,
  the `MessageDigest`, `Calendar`, `SimpleDateFormat` and other shared-instance hooks looked up the
  run on the accessing thread only, so a thread the body started, or a pool thread running a task
  it submitted, used a shared instance unseen however it overlapped the workers. A thread started
  through a woven start now works for the starting thread's run, and a pool thread for the run that
  handed it a task, stage function or executed task while it runs it, with the run's round scope
  too. A run stops lending once its analysis starts, the thread registry is weakly held, and a pool
  thread's loan ends in a `finally` with the task.
- **`Executor.execute` orders its task where nothing can hand it back (#741, #834).** A task given
  to `execute` started with nothing ordering it after the caller, and its pool thread's accesses
  were dropped as unattributed. On a `ForkJoinPool`, a `ScheduledThreadPoolExecutor` and the
  virtual-thread-per-task executor, matched by exact class, the task now runs wrapped like a
  submitted one: ordered after the call, and attributed to the run while it runs. A
  `ThreadPoolExecutor` returns the task itself from `getQueue`, `shutdownNow` and `remove` and
  passes it to `beforeExecute`, so its tasks, a subclass's, and any non-JDK executor's stay
  unwrapped.
- **A dependent `CompletableFuture` stage is a happens-before edge under the agent (#741).** A
  function registered with `thenApply`, `thenAccept`, `thenRun`, `thenCombine`, `thenAcceptBoth`,
  `runAfterBoth`, `thenCompose`, `whenComplete`, `handle`, `exceptionally` or
  `exceptionallyCompose`, and their `Async` forms, ran on another thread with nothing ordering it,
  so data the registering thread wrote before the call, or the completing thread wrote before
  `complete`, read as a race inside the function, as did the function's own writes read after a
  `join` of its stage. The weaver now wraps the function: the thread running it receives the
  registering thread's clock and acquires each completion it waits for, and a `join` or `get` of
  the stage on the registering thread receives the clock the function finished with. The
  `Either` forms carry only the registering thread's clock, and a join of a composed stage is
  also ordered after the completion of the stage its function returned. The wrapper also attributes a pool
  thread running such a function to the run (#834). A `CompletableFuture` never hands its
  functions back, so nothing can see the wrapper. Calls typed against `CompletionStage` are woven
  as well, and wrap only when the stage is a `CompletableFuture`.
- **A `validate` whose answer is thrown away no longer hides torn reads under the agent (#823).**
  The agent dropped the reads of a speculation whose `validate` failed, on the grounds that the
  caller discards them; a caller that discards the answer instead, `lock.validate(stamp);` as a
  statement, used them anyway and went unreported. The weaver now recognises the call followed by
  a `POP`, as it does for a discarded `BlockingQueue.offer`, and a refuted speculation's reads are
  then delivered as plain reads that race the writer. A failed validate the caller branches on is
  unchanged, and a discarded `true` still reads under the lock. The corpus idiom row for the
  validated optimistic read was also shown to depend on the weave: with `tryOptimisticRead`,
  `validate` and `tryConvertToOptimisticRead` removed from the agent's table, the correct row
  reported `PROMPT/HIGH` on both fields and failed the lane.
- **The bytecode identity-key gate now scans the agent too (#895).**
  `LibraryStateIsKeyedByIdentityTest` ran `IdentityHashKeyScanner` over the library's classes only,
  so a map or set keyed by an identity hash added to `async-test-agent` would have passed.
  `async-test-analysis` now declares the agent at test scope, as it already did the library, and
  scans the agent's package with its own anchor and minimum class count. Under Gradle the agent
  arrives as its shaded jar, so the relocated Byte Buddy is left out. Invariant 5 now says main
  code: no main code depends on the agent or the analysis module.
- **A calendar `set()` before its first recorded access is seen on a default JVM (#820).**
  `CalendarDetector` read the flags that say a `get()` will recompute fields only when the test
  JVM opened `java.util` to the library. `set()` computes every field before clearing those
  flags, so on a default JVM such a calendar read as complete, and gets under one read lock went
  unreported. The flags are now read from the text `Calendar.toString()` prints, which computes
  nothing; a calendar class that overrides `toString()` is still read as complete, since its
  text is not the JDK's.
- **A reassigned instance lock was never reported (#793).** `SynchronizedNonFinalDetector` could
  decide a non-final instance field only when the body passed the owner to `recordLockObject`, so
  one instance whose lock was swapped between two `synchronized` blocks went unreported. With the
  agent attached it now needs no call: the weaver recognises the `ALOAD owner; GETFIELD; DUP;
  ASTORE` that javac emits before the `MONITORENTER` of `synchronized (owner.field)`, reloads the
  owner from its local and hands it to the detector with the monitor. One owner on two monitors is
  reported, a non-final lock per instance stays silent, and the detector is agent-fed (22 of them
  now). The feed holds up to 4,096 owners per run and names any it dropped in a note. A new corpus
  agent pair reads as stated in both directions, and on the 100 documented-safe corpus subjects
  the detector stays at zero findings with the agent attached.
- **The bytecode identity-key gate missed three shapes (#803).** `IdentityHashKeyScanner` now
  follows a hash stored into an array a field holds, an `Object.toString()` whose text ends in the
  identity hash (called, passed to `String.valueOf` or built into a string), and a virtual or
  interface call to any override in the scanned set rather than only the declared one. Following
  the ring's event arrays surfaced `AtomicityValidator`'s ownership state, which its own javadoc
  keys by identity hash on purpose (a collision can only withhold an excuse); those five methods
  are excused in `LibraryStateIsKeyedByIdentityTest` with that reason. Scanning `async-test-agent`
  is #895.
- **`AtomicStampedReference` was not woven (#817).** A stamp reused across an A-B-A, a store that
  keeps the stamp it found, is the same bug as a bare reference's A-B-A, and nothing saw it. Its
  `get`, `getReference`, `set`, `compareAndSet`, `weakCompareAndSet` and `attemptStamp` are now
  woven: `ABAProblemDetector` judges the (reference, stamp) pair, so a stamp bumped on every store
  stays silent and a reused one is reported, and the stores release and the reads acquire in the
  happens-before model as an `AtomicReference`'s do.
- **An A-B-A of a record holding mutable state was judged harmless (#817).** On the agent path a
  compare-and-set is reported only when its expected value can carry state, and a value whose
  fields were all final, a record among them, never could. A record holding a `List` can: the list
  may have changed while the record was away. Such a value now carries state when one of its
  final fields reaches state, followed three fields deep.
- **An A-B-A through an updater, an `AtomicReferenceArray` or a `VarHandle` went unreported (#817).**
  `ABAProblemDetector` was fed by the agent through `AtomicReference` only. The other reference
  slots' woven operations now run through it too, each slot (a field per updater or handle, an
  element per index) judged on its own, with the record taken under the same monitor as the
  operation, so a toggle before the read stays silent and one between the read and the swap fires.
- **Two optimistic-read shapes under the agent read as unguarded (#823).** A read or write lock
  converted with `tryConvertToOptimisticRead` opened no speculation, so the reads after it, which
  a later `validate` covers, were delivered as plain reads; the conversion now opens one, and
  converting an optimistic stamp counts as that stamp validating. A speculation also gave up after
  256 reads and delivered every read it held as plain; the bound is now 4,096, and only an
  unbroken run of reads can reach it.
- **A `ReentrantLock` leaked by a nameless thread went unreported (#855).** A lock names its holder
  only by name, and every unnamed virtual thread is `""`, so a hold such a thread kept through a
  balanced re-entry was printed as context by `ReentrantLockDetector` and missed by
  `LockLeakDetector`. With the agent attached, in any mode, it now opens
  `java.util.concurrent.locks` to the library, which reads the lock's owner `Thread`: an owner that
  has terminated or sits idle in a pool leaked the lock whatever it is called, and one still
  working is context. Without the agent the name rules apply as before. `JdkLockShapeCanaryTest`
  fails the build on a JDK that moves the members read.
- **Woven calendar rolls and zero adds were recorded as leaving fields to recompute (#820).** On
  a `GregorianCalendar` a roll of `HOUR` or `HOUR_OF_DAY` keeps every field computed, and an
  `add` or `roll` by 0 returns before touching the calendar, both measured against the class's
  `isTimeSet` and `areFieldsSet`. The agent's hooks recorded them as adds, so gets after them
  under one read lock were reported as writes. They are now recorded by effect on a plain
  `GregorianCalendar`; other calendars stay conservative. `CacheConcurrencyDetector`'s thread
  count is now labelled as counted across the run; its finding was already decided per round.
- **A reference handed through an updater, an `AtomicReferenceArray` or a `VarHandle` read as a race
  (#741).** The agent wove those slots' stores as ownership offers but not their reads, and the
  stores released nothing to the happens-before model, so a plain update published by storing a
  reference there was reported against the reader that took it out. An updater `get`, an array
  `get` or `getAcquire`, and a handle's `getVolatile` or `getAcquire` are now woven and acquire
  what the store whose value they returned published; volatile, release and successful
  compare-and-set stores release. A slot is keyed by the field its updater or handle reaches,
  the same clock a direct access to that field uses, or by the element index. Plain and opaque
  accesses still order nothing.
- **Two happens-before edges the volatile model missed or invented (#813).** The agent named a
  field by the static type of the access, so one field read through `Sub` and through `Base` had
  two names, and the model matched fields by simple name to meet them. That let a subclass field
  stand in for the superclass field it shadows: a read of the shadowed field, which nothing
  released, was ordered by the other field's write and hid a race. The weaver now names a field
  by its declaring class, and two names match only when one is a dot-suffix of the other, so a
  manual `ready` or `Holder.ready` still meets `com.example.Holder.ready`. A volatile write in a
  constructor also releases now, once the super constructor has run, so a flag set there
  publishes what the thread wrote before it instead of reading as a race. Still known and now
  pinned: a value stored twice is acquired from the later release.
- **A gatherer integration left open by one round read as an overlap in the next (#846).**
  `GathererConcurrencyMisuseDetector` reports two integrations of one state open at once on two
  threads. An enter whose exit was never recorded stayed open until a 4,096-entry cap cleared it,
  so the next round's first integration of that state on another thread was reported HIGH. Rounds
  run one after another, so the detector now drops open integrations at each round start; within
  one round a missing exit still cannot be told from an overlap. Decided on #846 and unchanged: a
  missed-speedup LOW still counts in `hasIssues()`, and a deliberately shared, thread-safe state
  is still reported, since the contract is one state per initializer call. Example 116's real
  `Gatherer` waits on the examples' JDK baseline (#893).
- **IntelliJ plugin: a directory at a report path hid the real report (#723).** The tool window
  took the first configured report path that existed, so a directory named like the report shadowed
  a file at a later path and the panel showed an empty parse. It now takes the first regular file.
  The lookup moved to `ReportLocator` in the plugin's model package, which tests it without
  booting an IDE. The UI layer had no test at all, which is how the Refresh button was documented
  for the plugin's whole life without existing: `FindingsToolWindowPlatformTest` now boots a
  headless IDE (the IntelliJ Platform test framework) and checks the Refresh action and its Tools
  menu entry, the tool window's content and Refresh title action, a report under the project
  loading into the summary, and the settings page's apply and reset.
- **One `TelemetryRegistry.stop()` switched off woven happens-before edges for the rest of the JVM
  (#891).** `stop()` sets a flag that exists so nothing fills an event ring no drain thread will
  empty, but the woven hooks also checked it before telling the happens-before model about a queue
  hand-off, a volatile publication or an `AtomicReference` set. After one stop, every later woven
  hand-off went unrecorded and read as a race. A consumer that stops the registry, as
  `docs/agent/consuming-events.md` shows, hit it. So did the weekly mutation gate, red since
  2026-09-27: pitest runs every test class in one JVM, and the tests that stand in for the agent by
  starting and stopping the registry ran first, so 10 tests failed before a mutant was made. The
  flag now guards the ring only. `AgentHappensBeforeFeedTest.aStoppedRegistryStillOrdersWovenHandOffs`
  pins it.
- **A folded console line could lead with advice and count it as findings (#773).** A passing
  run prints each PROMPT or ADVISORY report as one line, `findings=N: <headline>`. For a report
  without graded findings, N and the headline came from the report's `"  - "` bullets, which
  also carry its "Why" and "Fix" text: an unbounded queue created four times printed
  `findings=3: Use a bounded queue: ...`. Measured over the structured-coverage drivers, 45 of the
  folding reports disagreed with their findings. The line now reads the report's structured
  findings, which every built-in detector keeps since #801 (`findings=4: unbounded-queue:
  Unbounded queue created`); only a third-party report with none is still read by its bullets.
  New, experimental: `DetectorDefaultSeverity.structuredFindingsIn(report)` and
  `AsyncTestContext.findingMessages()`.
- **Examples 114 and 117 taught the label-only record calls (#852).** `StableValueMisuse` and
  `LazyConstantMisuse` gained holder-taking overloads in #776, and the catalog says to prefer them,
  but both examples and their READMEs still keyed every record by the label `"CONFIG"`, which
  judges two holders sharing a label as one. They pass the holder now, and each gains a test that
  two holders sharing a label, each used once, report nothing (red on the label-only calls).
- **Six CI jobs restored a Maven cache they never read (#887).** `corpus-eval`, `consumer-fixture`,
  `junit-compatibility`, `examples-changed`, `examples-all` and `tests.yml`'s `test` restore
  `~/.m2/repository` through setup-java's `cache: maven`, then ran every Maven step with
  `-Dmaven.repo.local=.m2/repository`, so each run downloaded every dependency from Central. That
  exposure is how a change in Central's CDN kept E2E Tests red (#884), and how a `429 Too Many
  Requests` failed an examples shard on a PR. The redirect and its `mkdir` steps are gone (each job
  still installs the library from source before anything resolves it), and
  `WorkflowMavenCacheTest` refuses the combination in any job. Reading setup-java's cache was not
  enough on its own: it is one entry for every job, keyed on the pom hashes and never saved again
  after a hit, and on PR #889 the consumer fixture's install took 2:21 against 2:25 before (#890).
  The jobs with a dependency set of their own (`examples-all` per shard, `consumer-fixture`,
  `corpus-eval`, `enabled-demos`; `examples-changed` restores the examples' entries) now keep an
  `actions/cache` entry of their own that excludes `se/deversity`, so a cached build of the library
  can never stand in for the one built from the commit.
- **E2E Tests had been red on `main` since 2026-09-24 (#884).** The Kotlin example needs
  `kotlin-compiler-embeddable` (60 MB), and Central began serving that download on the runners as
  a redirect to `release-assets.githubusercontent.com`, which the `examples-all` and
  `examples-changed` jobs' harden-runner allowlists did not name, so Maven failed with
  "Connection refused" in `Examples Reactor (shard 0/4)` on every run. Both lists admit it now,
  and `HardenRunnerEndpointsTest` requires it on every blocking job that builds the examples
  with Maven.
- **Ninety-nine more detectors state each finding's severity instead of leaving it to their text (#801).**
  `SynchronizedOnLiteral`, `BoxedPrimitiveLock`, `ExplicitGc`, `DeprecatedThreadApi`,
  `SystemPropertyMutation`, `PublicLockExposure`, `FutureIgnored`, `SharedTimeZone` and
  `UncaughtExceptionHandler` reports now carry a `structuredViolations` list, so the `failOn` gate,
  JSON and SARIF read the severity each finding states. The severities are the ones their text
  resolved to before (HIGH, and LOW for `ExplicitGc`), measured per report and pinned in
  `StructuredViolationCoverageTest`, so no gate fails on anything new.
  A second batch of eight followed: `CompletableFutureCommonPoolBlocking` (MEDIUM),
  `InterruptSwallowing`, `MdcContextLeak`, `SharedDecimalFormat`, `SharedFormatter`,
  `SharedMatcher`, `SharedXmlParser` and `StatefulLambda` (HIGH), measured and pinned the same way.
  A third batch of eight: `AtomicNonAtomicUpdate` and `ThreadLocalContamination` (HIGH),
  `CopyOnWriteCollection`, `LockContention` and `ForkJoinTaskBlocking` (MEDIUM), and
  `ExecutorDeadlock`, `FutureBlocking` and `NestedMonitorLockout` (CRITICAL).
  A fourth batch of six with several sections each: `MutableMapKey`, `LockDowngrade`, `Wakeup`
  and `VisibilityMonitor` (HIGH), `LatchMisuse` and `LockOrderValidator` (CRITICAL). Their findings
  take the severity the report's own text resolves to, a marker in it or the value the table
  declared, which is what the gate read before.
  A fifth batch of eight the same way: `Calendar`, `StringBuilder`, `SimpleDateFormat`,
  `SemaphoreMisuse` and `Timer` (HIGH), `ResourceLeak` and `ExecutorShutdown` (MEDIUM), and
  `SharedRandom`, whose text marks it LOW.
  A sixth batch of eight: `HttpClientConcurrency`, `LazyInitRace` and `ParallelStream` (HIGH),
  `StreamClosing`, `ThreadLocalMonitor` and `ThreadPoolMonitor` (MEDIUM), and `LockLeak` and
  `SynchronizerMonitor` (CRITICAL).
  A seventh batch of seven: `CacheConcurrency`, `CompletableFutureChain`,
  `CompletableFutureException`, `ConcurrentMapComputeRecursion` and `ConcurrentModification`
  (HIGH), and `BlockingQueue` and `BusyWait` (MEDIUM).
  An eighth batch of four, all HIGH: `InheritableThreadLocalMisuse`, `InterruptMonitor`,
  `SharedCollection` and `SynchronizedNonFinal`.
  A ninth batch of four: `OptimisticReadValidation`, `SynchronizedCollectionIteration` and
  `WeakReferenceRace` (HIGH), and `CountDownLatch` (CRITICAL), whose report is built from latch sets,
  so its findings are worded as its text lines.
  A tenth batch of eight whose reports are built from string lists: `DoubleCheckedLocking`,
  `FinalFieldMutation`, `ForkJoinPool` and `StampedLock` (HIGH), `LazyConstantMisuse`,
  `ScopedValueMisuse` and `StableValueMisuse` (CRITICAL, marked in their text) and
  `GathererConcurrencyMisuse` (LOW, marked in its text).
  An eleventh batch of five: `StructuredConcurrencyMisuse`, `ThreadFactory` and
  `VirtualThreadContextLeak` (HIGH), `StructuredTaskScopeMisuse` (CRITICAL) and
  `VirtualThreadCpuBoundTask` (MEDIUM).
  A twelfth batch of four, whose reports hold objects rather than text lines, each finding worded as
  its text line: `CyclicBarrier`, `Phaser` and `WaitTimeout` (CRITICAL) and `ThreadLeak` (MEDIUM).
  A thirteenth batch of four the same way: `PipelineMonitor` and `VolatileArray` (HIGH), and
  `SleepInLock` and `UnboundedQueue` (MEDIUM).
  A fourteenth batch of four: `VirtualThreadCarrierExhaustion` (HIGH, marked), and `ThreadStarvation`,
  `ReadWriteLockMonitor` and `ScheduledExecutor` (MEDIUM).
  A fifteenth batch of four: `Exchanger` (CRITICAL, marked), `MissedSignal` (CRITICAL), and
  `CompletableFutureCompletionLeak` and `MemoryOrderingMonitor` (HIGH, marked).
  A sixteenth batch of four: `Livelock` (CRITICAL), `ABAProblem` and `ConstructorSafetyValidator`
  (HIGH, marked), and `FalseSharing` (LOW, marked, and still only with its experimental flag on).
  A seventeenth and last batch of four: `ConditionVariable` and `ReentrantLock` (HIGH, declared),
  `ThreadPoolDeadlock` (HIGH, marked) and `VirtualThreadPinning` (MEDIUM, marked). Every built-in
  detector now keeps structured findings: the text-only register in
  `StructuredViolationCoverageTest` is empty and stays as the ratchet, and the
  `DetectorDefaultSeverity` table is empty, so `DetectorDefaultSeverity.of(DetectorType)` yields
  empty for every type.

- **Every `HEURISTIC` detector names its threshold, and the evidence gate requires it (#756).**
  Eleven `HEURISTIC` detectors wrote the number their findings turn on as a bare literal, which
  `DetectorEvidenceMatchesCodeTest` cannot see, so nothing tied the class to the code. Each now names
  it (`LONG_TASK_THRESHOLD_MS`, `STATE_CHANGE_THRESHOLD` and so on), and the gate's seventh rule fails
  a `HEURISTIC` row whose detector names none. No threshold value changed.

- **A `LinkedBlockingDeque.addAll` that overflows part way no longer publishes what it refused
  (#806).** A queue with its own `addAll` keeps that call under the agent, and the hook released
  every element first and withdrew nothing when the call threw, so a write to a refused element read
  as ordered for a consumer that never received it through the queue. When such a call throws, every
  element the queue does not hold afterwards now withdraws its release.

- **Worker thread names no longer repeat across runs (#861).** Every run numbered its workers
  `async-test-worker-0` upward, so two `@AsyncTest` methods running in parallel had workers of the
  same name. `ReentrantLockDetector` confirms a lock's holder by name, and could report a lock as
  held by this run's finished `async-test-worker-3` when the live holder was the other run's
  `async-test-worker-3`. Workers are now numbered JVM-wide; the `async-test-worker-N` format is
  unchanged, so baseline fingerprints (`async-test-worker-#`) still match. Within a run the numbers
  no longer start at 0.

- **A woven class in a named module now links to a module-path library in every agent mode
  (#862).** Woven code calls into the library, and the JVM's own read edge for a transformed class
  reaches only the unnamed module of the agent's loader. With the library on a module path (the
  automatic module `se.deversity.asynctest`) or in another loader, only `fields=true` added the
  edge, so under `collections=true` or the default accessor weaving the first woven call in such a
  class threw `IllegalAccessError` out of user code. The read edge is now given in every mode;
  `java.util.concurrent.atomic` is still opened only under `fields=true`.

- **A secret-gated CI lane now skips its job, not its steps (#868).** `inquisitor.yml` and
  `instruction-evals.yml` gated every step on an env flag for whether their secret was set, so
  without the secret the job ran, skipped everything, and reported success, which branch protection
  reads as a passed check. Each now has a preflight job whose output gates the lane's job, and
  `WorkflowSecretGateTest` refuses any `if:` that reads a secret-presence env variable.

- **The fuzzing workflow checks the Jazzer CLI's SHA-256 before running it (#867).** The archive
  was downloaded by a versioned URL and executed against the library's classes with no check of its
  bytes, and a release asset can be replaced behind an unchanged URL. `WorkflowDownloadIntegrityTest`
  now requires `sha256sum -c` in every workflow step that downloads a release asset.

- **A printed stack starts at the caller's line, not the agent hook that fed the detector (#858).**
  `SleepInLockDetector`, `ThreadLeakDetector`, `UnboundedQueueDetector`,
  `CompletableFutureCompletionLeakDetector` and `ThreadPoolDeadlockDetector` printed a stack from a
  fixed second or third frame, and `BusyWaitDetector` and `InterruptMonitor` named that frame as the call
  site. That is the caller only on a direct call: through the agent, a sleep-in-lock report opened
  at `AgentSleepHooks.recordHeld`. All seven, and `DaemonThreadHygieneDetector`'s own filter, now
  take the first user frame by `SiteCapture`'s rule, which also skips a class nested in a detector
  (`ThreadLeakDetector$ThreadState`) for every reported site.

- **`DetectorAccuracyEvalTest` covers `LazyCollectionMisuseDetector` (#852).** A dependency cycle
  across two threads, recorded through the overloads that take the collection, must produce the
  cycle finding, and the same reads made after each computation returned must stay silent. The
  detector's thread-safety note now says what #776 and #852 changed: state is keyed by the
  collection's identity when it is passed, and name-keyed edges last one round.

- **A third-party report whose `structuredViolations` list cannot be read now says so (#859).**
  The SPI adapter grades such a finding from its text, which keeps it, but nothing told the author
  the severities it chose were ignored, not even under strict mode. One stderr line per report type
  now names the type and the fix (open its package to the library), in every mode, without failing.

- **Guardrail drift can fail before a push (#869).** The CI Guardrail Drift check moved into
  `tools/guardrail-drift.sh`, and `.pre-commit-config.yaml` runs the same script as a local
  `guardrail-drift` hook whenever a file that can change the guardrails is staged. The hook ignores
  whitespace-only differences, which a regeneration on another OS can produce; CI stays byte-exact.
  `GuardrailDriftWiringTest` holds both callers to the one script.

- **`LazyInitValidator.markInvocationStart()` closes a round (#764).** The validator kept one
  state per field name for the whole run, so a holder built per round and initialised once per
  round by a different thread added up to "multiple initializations across threads". The new method
  keeps the round's findings for `analyze()` and drops its state; `reset()` also forgets closed
  rounds. The runner does not wire this class, so a test that drives it across rounds calls the
  method itself.

- **An optimistic read on a second `StampedLock` no longer closes the first (#823).** Under the
  agent, `tryOptimisticRead` on another lock while one speculation was open delivered the first's
  reads as plain reads, so a reader that validated both, correctly, was reported against the
  writer. Speculations now nest per thread (up to 8): a validated inner one hands its reads, under
  its lock, to the enclosing one, and a new speculation closes only an open one on the same lock.

- **The agent records every `Calendar` mutator, not only `get` and `set` (#820).** With
  `collections=true`, a shared calendar moved by `add`, `roll`, `clear`, `setTime`,
  `setTimeInMillis` or `setTimeZone` produced no record at all. Those call sites are now woven, and
  each hook records the call the way its effect calls for, so a `setTime` under the write lock leaves
  the gets after it reads.

## [1.12.3] - 2026-09-28

### Added

- **One happens-before model for the field detectors** (`diagnostics.HappensBefore`, experimental):
  per-thread and per-object vector clocks, fed by the agent from calls it already weaves (hand-offs
  through `java.util.concurrent` queues and maps and the synchronized wrappers, concurrent-map
  put/get, latches, semaphores, `Thread.start` and, newly woven, `Thread.join`, and the volatile
  write/read bits), and by `HappensBefore.release/acquire/fork/join` for recording-fed tests. An
  edge can only remove a finding, never add one.
- `AsyncTestContext.ownershipTaken(instance)` declares a pool checkout the agent cannot see. It is
  also the way through for a pool that hands out a wrapper around the tracked instance (#747): the
  woven take names the wrapper, so behind a plain deque and a lock, which order nothing in the
  happens-before model, the taker declares the wrapped instance. The javadoc shows the shape, and
  the corpus idiom lane pins it both ways: the undeclared holder pool as a known gap that still
  reports, the declared one silent, and a declaration over a holder every thread peeks still
  reported.
- Record methods that let detectors see what they could not: `recordSiblingWaitEnded`,
  `recordBlockingWaitEnded`, `recordWaitAttempted(Object)`, `recordCapturedMutation(lambda, name,
  state, thread)`, `recordCapturedRead(lambda, state, thread)`, owner-keyed `LazyInitRace` overloads,
  `recordIntegrate(name, state, thread)`, `ABAProblemDetector.recordRead(name, value)`,
  `recordRequestSent(client, request, name)`.
- **`recordValuesUsed` and `recordCapturedRead` are in the accuracy eval and the examples (#788).**
  Both were pinned only by their detectors' unit tests. `DetectorAccuracyEvalTest` gains the pairs:
  optimistic values used after a `validate()` that latches force to fail fire, while the same failed
  validation followed by a re-read under `readLock()`, and a use after a passing `validate()`, stay
  silent; a captured read outside the writer's `synchronized (counter)` fires, the same read inside
  it stays silent, and a reader recorded only through `recordExecution` is pinned as the false
  negative `recordCapturedRead` exists for. `examples/62-optimistic-read-validation` and
  `examples/76-stateful-lambda` each gain a both-directions `@Test` pair and a `@Disabled`
  demonstration of the new record method.
- **corpus-eval gains an `idioms` lane.** Correct user-code concurrency (a queue hand-off, volatile
  publication, `start`/`join`, an `AtomicInteger` counter, a latch, a pool checkout, guarded waits and
  more) runs with the agent attached and every detector on, each idiom beside its broken twin. A
  correct idiom fails the run on any finding at FACT or above, and an idiom the happens-before
  model does not see yet is a pinned row that flips visibly when fixed, as the `CompletableFuture`,
  executor submit/get, `Exchanger` and `AtomicReference` rows did (#741). The false positives fixed here were all found this
  way, by a throwaway probe; the lane keeps them from coming back.
- **Listeners see each graded finding's tier (#837).** A `Violation` built from a report that
  grades its findings carries a `findingTiers` attribute beside `trustTier`: each finding's tier in
  report order, comma-separated, after the evidence cap, as the `failOn` gate read them.
  `trustTier` is the detector's tier and is unchanged; with only that, a listener, the JSON output
  or corpus-eval could not tell an observed mutation from the structural note beside it, since
  both arrived as `PROMPT`. `AsyncTestListenerRegistry.fireDetectorReport` gains an overload
  taking the grades, which the runner calls. corpus-eval's idiom lane now reads a graded report at
  the strongest of those tiers instead of the detector's evidence cap, and its table prints that
  tier. No idiom row moved: no graded detector reports on any idiom row today.
- **A detector's evidence class is checked against its code (#756).** `DetectorTrust.Evidence` is
  declared by hand and caps the tier, so a detector that gained or lost a lockset kept a class it no
  longer earned. `DetectorEvidenceMatchesCodeTest` reads each detector's source: a `CONTEXTUAL` row
  whose detector reads no lockset, monitor probe or happens-before edge fails the build, and so does
  a row other than `CONTEXTUAL` or `OBSERVED` whose detector reads one, unless the test names the
  finding path that decides without it. On the current tree every row agrees; the six rows that read
  a lockset on one path and are classified by a weaker one are named with that path. No tier moved.
- **The evidence check separates `OBSERVED`, `ASSERTED` and `HEURISTIC` where the source shows it
  (#756).** `DetectorEvidenceMatchesCodeTest` gains four implications. An `OBSERVED` row needs a
  detector the agent or the JVM feeds (`DetectorFeeds`) or one that asks a live object for its state,
  so declaring a detector that only reads record calls `OBSERVED` fails the build. A detector the
  agent or the JVM feeds that is classified lower names the path holding it there
  (`FED_BELOW_OBSERVED`: `ABA_PROBLEM`, `ATOMICITY_VIOLATIONS`, `BLOCKING_QUEUE`, `LIVELOCKS`,
  `STATIC_INIT_DEADLOCK`), which is how making `ABA_PROBLEM` agent-fed while keeping it `ASSERTED`
  becomes a stated decision rather than an unchecked one. A graded detector's class must be one its
  grades name. An ungraded detector above the PROMPT cap that names a threshold must say why the
  threshold decides no finding (`THRESHOLD_DECIDES_NO_FINDING`: four detectors whose threshold only
  fills a warning section their `hasIssues()` ignores). Both lists may only shrink. Each rule was
  shown red by one wrong declaration within the row's tier cap, which `DetectorTrustCoverageTest`
  passed. No evidence class or tier moved: every disagreement on the current tree was a weaker path
  or a warning, now named.
- **`Thread.join` weaving is tested with the agent attached (#743).** The four woven `join`
  overloads were covered only by the table-resolution test, which proves a call site is matched and
  not that the match orders anything. `ThreadJoinWeavingTest` has a child write a field its parent
  reads: after each overload returned the pair is silent, and read before the join it is reported.
  With the join entries removed from the weaver's table, all four joined cases report.
- **The lazy-initialisation detectors take the holder, not only its name (#776).**
  `StableValueMisuseDetector`, `LazyConstantMisuseDetector` and `LazyCollectionMisuseDetector` gain
  an experimental overload of every record method that also takes the `StableValue`, the
  `LazyConstant` or the lazy collection, e.g. `recordSet(holder, "CONFIG", thread)`. A name only
  labels a holder: two holders under one name were judged as one (two sets read as a double set,
  and one holder's set excused another's read before set; for a lazy collection, a one-way
  dependency in each of two collections read as a cycle), and one holder under two names as two.
  The name-only methods also judge per round, so that a fresh holder per round under a reused
  name is not "set twice", and so miss a static holder set or computed once in each of two rounds.
  Keyed by the holder, state lasts the run and that second set or computation is reported, while
  contention and convoys are still judged per round. The name-only methods behave as before; a
  `null` holder falls back to them. No agent hook feeds these detectors.
- **An identity-key gate that reads the bytecode (#803).** `DetectorStateIsKeyedByIdentityTest`
  reads the source, so a hash stored in a field, returned by a helper longer than one `return`,
  passed through a chain of helpers, or taken from `Object.hashCode()` of a type that does not
  override it (a `Thread`, say) reached a map key unseen. `LibraryStateIsKeyedByIdentityTest`, in
  `async-test-analysis` because ASM may not leave that module, follows the hash through the
  library's class files: locals and branches, arithmetic, boxing, string building and records,
  fields, helper returns and parameters, and lambdas. It is red on the old
  `ABAProblemDetector` (line 191) and `OptimisticReadValidationDetector` (all four map calls), and
  on a field, a two-statement helper and a `Thread.hashCode()` key the source gate passed. On the
  current tree it finds no detector state keyed that way, and exempts six methods by name, each
  with its reason: two in `LambdaLostUpdateDetector`, which groups by rendered value on purpose,
  and four in `SpinLocks`, which keys by hash on purpose. It exempted 19 more when it landed,
  which keyed a report map or set by the text it prints; #854 fixed those. The source
  gate stays, since it also counts a hash inside a JDK call the bytecode gate does not follow. `async-test-analysis` now declares
  `async-test-lib` at test scope; its main code still depends on nothing else.
- **`GathererConcurrencyMisuseDetector` sees one state shared by several streams at once (#846).**
  A combiner-less gatherer whose initializer returns one captured object to streams running at the
  same time races on it, and the detector could not see it: the three-argument `recordIntegrate`
  skips a gatherer without a combiner, because the JDK hands such a gatherer's single state between
  threads in order (#777), so a state on two threads proves nothing. The new
  `recordIntegrateEnter(name, state, thread)` and `recordIntegrateExit(name, state)` record when an
  integration starts and ends, and two integrations of one state in progress at once on two threads
  is reported as the existing `HIGH` shared-state finding, for any registered gatherer. The JDK
  never overlaps integrations of one state, so its hand-off stays silent. JDK 24+ tests pin both
  with a real `Gatherer` by reflection: two parallel streams sharing an initializer's state fire
  (and one of them emits the other's elements, which the three-argument overload missed), one
  parallel stream handing its state across threads does not. On JDK 21 those two are skipped; two
  thread-level tests pin the same pair there. The existing findings and their severities are
  unchanged.

### Changed

- **`SynchronizedNonFinalDetector.recordLockObject(lock, fieldId, ownerClass)` is deprecated for a
  non-final instance field (#793).** Without the instance, one holder reassigning its lock and
  several holders each keeping their own record the same monitors, so this form can never tell
  them apart, and a reassigned instance lock recorded through it goes unreported. Pass the owner:
  `recordLockObject(lock, fieldId, ownerClass, owner)`. The method itself is not deprecated,
  since it stays exact for static and final fields. A test pins the migration both ways: the
  reassigned holder reports through the owner-taking call, and holders that each keep their own
  non-final lock stay silent.
- **Trust tiers are capped by what each detector decides from.** VERDICT needed only a
  both-directions pair, and a detector whose finding is the test's own `record*` call, a thread
  count or a threshold passes that rule by construction. `DetectorTrust.Evidence` now classifies
  every detector (OBSERVED, CONTEXTUAL, ASSERTED, CONTEXT_FREE, HEURISTIC) and a gate refuses a
  tier above its class's cap: VERDICT needs OBSERVED or CONTEXTUAL, ASSERTED stops at FACT, the
  other two at PROMPT. 32 VERDICT and 5 FACT rows moved down, and a graded finding is clamped to
  its detector's cap at run time. A build gating on `minTrust = VERDICT` now fails on fewer
  detectors, each of which it can stand behind.
- **Graded findings take their tier from the path that produced them, not their severity (#753).**
  `GradedFindings.Grade` gains an optional `evidence` component, and the report path caps a grade
  by the evidence it names as well as by its detector's class, so a recorded path no longer drags
  a JVM-answered one down with it. What changed tier, for a `minTrust` gate and for folding in a
  passing run:
  - `CONFINED_ARENA_THREAD_ESCAPE`: a thread `MemorySegment.isAccessibleBy` refuses goes from FACT
    (clamped) to VERDICT. An access to a segment whose `scope().isAlive()` is false is VERDICT, and
    is now reported at all: the liveness probe resolved `isAlive` on a non-exported JDK class and
    never answered, so only a close the test recorded could raise the finding. An access after a
    close only the test recorded stays FACT, now on its own `ASSERTED` evidence; the owner
    comparison and the wrong closer stay PROMPT. The finding text says which close it rests on.
  - `VIRTUAL_THREAD_POOLING`: a pool whose factory makes virtual threads goes from FACT (clamped)
    to VERDICT; two recorded executions on one virtual thread stay FACT.
  - `SHARED_MEMORY_SEGMENT_RACE` and `STATIC_INIT_DEADLOCK`: no tier changes. The access after a
    recorded close and the recorded init cycle are FACT at the source instead of VERDICT clamped
    to FACT, and the live init sample stays FACT.
  `CONFINED_ARENA_THREAD_ESCAPE` and `VIRTUAL_THREAD_POOLING` are classified `OBSERVED` (was
  `ASSERTED`); both detector-wide tiers stay PROMPT.
- **Six more reports grade each finding by its path, so the primary finding is no longer rated by
  a threshold or a recorded error beside it (#754).** Every grade keeps the severity the gate
  already read for the report, and each detector-wide tier stays where it was. What changed tier:
  - `THREAD_LEAKS`: a tracked thread `Thread.isAlive()` still answers for goes from PROMPT to
    VERDICT (`OBSERVED`); the auto mode's `Thread.activeCount()` growth stays PROMPT.
  - `CALENDAR`: a shared calendar with no common lock in the per-round lockset goes from FACT to
    VERDICT (`CONTEXTUAL`); a recorded error stays FACT.
  - `SIMPLE_DATE_FORMAT` and `STRING_BUILDER`: the shared formatter or builder goes from PROMPT to
    VERDICT (`CONTEXTUAL`); the error findings stay PROMPT.
  - `LOCK_LEAKS`: an acquire with no release and a lock left held go from PROMPT to FACT
    (`ASSERTED`, since both count recorded calls); a hold over 5 s stays PROMPT.
  - `BLOCKING_QUEUE`: an offer whose `false` was discarded goes from PROMPT to FACT (`ASSERTED`,
    and a lossy queue may drop by design); saturation stays PROMPT.
  A block holding one of the raised findings now prints in full in a passing run instead of
  folding to one line, a `minTrust` gate at the new tier now fails on it, and a baseline accepts
  these detectors' findings by their graded lines rather than by every line of the report. The
  evidence classes follow the strongest path (`THREAD_LEAKS` `OBSERVED`, `CALENDAR`,
  `SIMPLE_DATE_FORMAT` and `STRING_BUILDER` `CONTEXTUAL`, `LOCK_LEAKS` and `BLOCKING_QUEUE`
  `ASSERTED`), which takes the last three out of `DetectorEvidenceMatchesCodeTest`'s exemptions
  (six to three).
- **`LOCK_LEAKS`: a leak the `ReentrantLock` confirms is a VERDICT (#837).** An acquire with no
  recorded release, and a lock recorded as held, were FACT on `ASSERTED` evidence whatever the lock
  said. The detector now asks a `ReentrantLock` at analysis, with `REENTRANT_LOCK`'s holder test:
  when `isLocked()` is still true, the analysing thread is not the holder, and the holder the lock
  names has ended or waits idle in its pool, both of that lock's findings go from FACT to VERDICT
  on `OBSERVED` evidence and say so in the text. A `minTrust = VERDICT` gate now fails on them,
  and a passing run prints the block in full. The added text changes those findings'
  fingerprints, so a baseline entry recorded for such a leak before has to be recorded again. A
  holder still running, a free lock whose counts
  disagree with it, and a `Lock` that is not a `ReentrantLock` stay FACT; the 5 s hold stays
  PROMPT and the detector-wide tier stays PROMPT. `LOCK_LEAKS` is classified `OBSERVED` (was
  `ASSERTED`). `BLOCKING_QUEUE` stays at FACT: a discarded `false` cannot be confirmed from the
  queue afterwards.
- **The three oldest graded reports name the evidence of each finding (#837).**
  `VAR_HANDLE_NON_ATOMIC_UPDATE`, `RECORD_MUTABLE_COMPONENT_LEAK` and `PLATFORM_THREAD_PER_TASK`
  graded by severity and named no evidence, so every grade fell back to the detector's class. Each
  now records its grade as it adds the finding: the lost update and the plain-mode note on
  `CONTEXTUAL`, the observed mutation and the probed executor on `OBSERVED`, the structural note on
  `CONTEXT_FREE` and the churn count on `HEURISTIC`. No tier changes; `Grade.evidence()` is no
  longer `null` for these findings. `DetectorEvidenceMatchesCodeTest` now fails on a built-in grade
  constructed without evidence.
- **The trust banner no longer claims more than its weakest finding.** A block mixing a VERDICT and
  a PROMPT finding was headed "a finding means the code is wrong"; it now reads
  `trust=PROMPT..VERDICT` and lists each finding's tier.
- **Passing runs print PROMPT and ADVISORY reports as one line each.** With the defaults every
  detector printed its full report, so what the library can stand behind was buried under what it
  cannot. A block that trips `failOn` still prints in full, listeners still receive the full text,
  and `-Dasync-test.report.full=true` restores full printing.
- **`failOn` uses the severity a detector put in its structured findings.** Detectors with no
  severity word in their text were gated as HIGH: `ThreadLocalCacheDegradation` (MEDIUM) no longer
  fails a `failOn = HIGH` build, and some `Scope*` findings now gate as CRITICAL.
- **A baseline accepts findings, not whole detectors.** Accepting one known finding hid every new
  finding that detector later reported in the same test. Entries now carry a finding fingerprint
  (`FORMAT_VERSION` 2); existing detector-wide lines keep working and are announced at INFO
  (`baseline.detector-wide.suppressed`) when they hide something. This file shape ships with the
  reader that understands it, which the expand-contract rule in SUPPORT_POLICY otherwise asks not
  to do; readers from 1.9.4 on refuse a v2 file by its marker, older ones suppress less, never more.
- **Four detectors now say what they can observe.** A shared `java.util.Random` is a LOW contention
  advisory (the class is documented thread-safe); virtual-thread monitor queues are a MEDIUM
  throughput advisory; `VisibilityMonitor` reports value divergence as an observation, since it
  records a name and a value and cannot tell a stale read from a value meant to change;
  `MemoryOrderingMonitor` asks for a happens-before edge instead of claiming a stale read.
- **`DetectorStateIsKeyedByIdentityTest` sees an identity hash built into a key (#763).** It
  matched only a hash passed straight into a map call or stored in an int local first, so
  `identityHashCode(lock) + ":" + threadId`, the key `OptimisticReadValidationDetector` used
  until 1eef9c4f, and `(long) identityHashCode(attempt)` in `ABAProblemDetector` both passed. It
  now flags a key argument that holds the hash anywhere, and follows it one step through a local
  and one step through a single-`return` helper. Run against the old `OptimisticReadValidation`
  source it reports all four of its map calls. `SpinLocks` keys by hash on purpose and checks the
  referent on every lookup, so it is listed as deliberate, and the gate fails if it stops matching.
- **`RunnerAllocationBudgetTest` measures the record paths (#752).** Its body was empty, so an
  allocation added to `SelfGuard`'s lockset, round window or stamp, or to the happens-before
  volatile-read path, passed it. A second body records through them 1,024 times per execution,
  with a few `RaceConditionDetector` records, `HappensBefore` edges and agent field events through
  `TelemetryRegistry`, and its cost beyond the empty body is held under 110,000 bytes per
  execution: 84,297 to 91,227 measured on JDK 21, 24 and 26, and 123,804 with one `new Object[4]`
  kept per `SelfGuard.noteAccess`, which the empty body's 80,000-byte ceiling let through.
- **The `Shared*` detectors' record paths stop allocating per access, and the recording
  ceiling drops from 110,000 to 25,000 bytes (#812).** Measured per call on one thread after
  warm-up, `SharedCollectionDetector` spent 72 bytes on every access: an `IdentityKey` and a
  capturing lambda for `computeIfAbsent`, and a boxed thread id. The rest of the family spent 24 to
  72 the same ways. Each now looks its state up with `IdentityKey.lookup`, which reuses the
  thread's key while it names the same instance (a fresh key per `get` was removed by the compiler
  in some JVMs and not in others, which read as a 24,000-byte swing between runs), builds the
  factory only on a miss, and adds thread ids with `SelfGuard.addThreadId`, which boxes the calling
  thread's id once. Of the twelve measured, eleven read 0 bytes per access on JDK 26;
  `SharedMessageDigestDetector` still walks the stack for its site on every access (1,152 bytes). The recording body fell from 88,203 to 91,227 to 10,897 to 18,203 on JDK 21, 24 and 26,
  so the ceiling now catches a 16-byte object per `SelfGuard` access: 27,612 to 33,808 measured,
  red. `SharedCollectionDetectorTest` and `SharedChecksumDetectorTest` pin the per-access cost
  below one byte on the thread that records.
- **`SharedMessageDigestDetector` stops walking the stack on every access, and
  `SharedStatefulCryptoDetector` stops reading the algorithm on every access (#849).** The digest
  detector looked up the user-code call site of every access, 1,152 to 1,345 bytes each, although
  its site list deduplicates to one entry per line. It now captures the site of each thread's first
  access to an instance and skips the walk after that. A report lists each thread's first line: a
  thread that goes on to use the instance at another line no longer adds that line. The verdicts
  are unchanged. `SharedStatefulCryptoDetector` built a method reference for the algorithm on every
  access, 16 bytes, which only a first access uses; it now reads the algorithm there. The digest
  detector and the seven `Shared*` detectors #812 changed without a probe (CharsetCoder, Deflater,
  Iterator, JsonMapper, Kdf, MemorySegment past its access cap, StatefulCrypto) are pinned below
  one byte per access with `RecordPathAllocation`.
- **`FILE_CHANNEL_POSITION_RACE` stays PROMPT for the reason it has now (#755).** Its hold in
  corpus-eval's `PairEvidence`, the `verdict-evidence-corpus` argument and the catalog said it
  had no lockset, which stopped being true when it joined the `Shared*` family's: a
  `synchronized (channel)` or `HeldLocks` guard is silent. Re-read against the detector, the pair
  is still held: the detector judges single accesses, and `FileChannel` serializes each implicit
  `read(buffer)` or `write(buffer)`, so threads making one such call each lose nothing and still
  draw the finding. A probe of 8 threads on JDK 21 and 26 bore that out, with 40,000 16-byte
  records written by `write(buffer)` all whole and none lost, against 1,450 to 1,693 wrong reads
  of 40,000 for an unguarded `position(n)` then `read(buffer)`, and none under
  `synchronized (channel)`. `FileChannelPositionRaceDetectorTest` pins a declared lock staying
  silent, two different locks firing, and the self-contained case the hold rests on.
- **`CONCURRENT_MAP_CHECK_THEN_ACT` stays VERDICT, now for a reason the evidence file agrees
  with (#818).** The header of `verdict-evidence-corpus` argued it could not back a VERDICT,
  because `recordCheckThenAct` is the body saying a check-then-act happened and the detector only
  counted threads on the `(map, key)` site, while a line further down registered it and
  `DetectorTrust` rated it VERDICT. Re-read against the detector, the argument stopped holding on
  2026-09-25: the detector now asks whether one lock covered every call and whether the
  happens-before model orders them, so the recorded call names an operation that is correct on one
  thread and the finding is the detector's own. The tier does not change, so neither does what a
  `minTrust = VERDICT` gate or a passing run's report shows. The registration was made on 2026-09-07,
  before that model existed, and was unearned for 18 days. The header now names held detectors on
  `# held:` lines, and `DetectorTrustCoverageTest` refuses a detector named there, or kept as a
  commented-out capped line, that is also registered or rated VERDICT; restoring the old header's
  hold fails it with `CONCURRENT_MAP_CHECK_THEN_ACT is held on its model and also registered`.
  Known limits, unchanged: a lock the library never saw leaves the finding standing, and callers
  that all put the same value lose nothing and are still reported (the second is lifted for a
  caller that says what it put, #827, under Fixed).
- **`FILE_CHANNEL_POSITION_RACE` judges the seek-then-I/O sequence, and reaches `VERDICT`
  (#819).** It reported any two threads making implicit-position calls on one channel, so threads
  that each made one self-contained `read(buffer)` or `write(buffer)`, which `FileChannel` runs one
  at a time and which lose nothing, drew a finding saying they corrupted the file or lost writes.
  An operation recorded as `position` now opens a seek, and the same thread's next implicit call on
  that channel in the same round is the I/O relying on it. A finding needs such a sequence and
  another thread's implicit-position call that no lock common to both and no happens-before edge
  keeps out of it, which is `SelfGuard`'s verdict with the sequence's I/O as the write and every
  other call as a read: self-contained calls alone are silent, and a read lock guards them but not
  a sequence. The report says what is true of that shape (the I/O runs at an offset its thread did
  not choose) and adds holding one lock across the seek and the I/O to the fixes. The corpus
  firing row, one self-contained read per body, is now a silent row; the new firing row is a
  `position(n)` then `read(buffer)`, beside the same body under `synchronized (channel)`, and that
  pair is registered in `verdict-evidence-corpus`. Example 123 said one record lands on top of
  another and quoted a sentence the `FileChannel` javadoc does not contain; it now quotes the
  javadoc and demonstrates a seek-then-read returning the wrong record. Not seen: a self-contained
  call relying on where an earlier one left the cursor, such as `write(buffer)` then `position()`.
- **The corpus measures the lock direction for `VAR_HANDLE_NON_ATOMIC_UPDATE` and
  `SYSTEM_PROPERTY_MUTATION` (#771).** Both detectors stay silent when one lock covers every
  access, and only unit tests said so: each corpus silent row separated on something else (an atomic
  update, a per-thread key). The recording lane gains a silent twin for each that is its firing row
  inside `synchronized` and nothing else, on the receiver's monitor and on `System.getProperties()`.
  Both stay silent, and both fire with the `synchronized` removed. No tier moves:
  `SYSTEM_PROPERTY_MUTATION` is already registered, and `VAR_HANDLE_NON_ATOMIC_UPDATE` grades its
  findings, which holds its pair back from promotion.
- **`THREAD_LOCAL_RANDOM_MISUSE` is paired in the corpus recording lane, and its refusal is gone
  (#761).** The idiom lane already paired it, but `DetectorCoverage` does not count that lane, so
  the refusal written before the per-thread model still stood. The new pair uses one class and the
  same two calls: a `current()` captured while the test class initialised and used by every worker
  fires, and each worker calling `current()` itself stays silent. The pair is measured, not a
  promotion: the detector decides from the body's own records, which caps it below `VERDICT`.
  A lock released and taken again between the seek and the I/O read as held across until #831.
- **`CONCURRENT_MAP_CHECK_THEN_ACT`'s evidence line names the pair that separates on the lock,
  and `VISIBILITY`'s removal is a line the gate reads (#828).** The line named a pair that
  separates on the key, while the property its `VERDICT` rests on since its lockset is the lock.
  The pair that separates on the lock, `idiom_synchronizedCheckThenAct_*`, is in the idiom lane,
  which the file could not cite: corpus-eval's `CorpusGates` resolved ids in the recording and
  agent-pair lanes only. It now resolves idiom rows with the same checks, and refuses as a silent
  half a known gap or a correct row expecting a note, the two kinds of idiom row that lane does not
  hold to silence. `VISIBILITY`'s removal was prose only; it is now a commented line with its
  `CONTEXT_FREE` class, so `DetectorTrustCoverageTest` fails with `VISIBILITY is kept as capped at
  CONTEXT_FREE and also registered` if it is registered again, where before only the tier check
  caught that. No tier moves.
- **`SYSTEM_PROPERTY_MUTATION`'s evidence line names its lock twin, and `DetectorCoverage` counts
  the idiom lane (#836).** The line named the per-thread-key row as the silent half; it now names
  the twin that differs from the firing row only in holding `System.getProperties()`. A detector
  paired only in the idiom lane kept a stale refusal, the trap #761 hit, because the pairing count
  read the recording and agent-pair lanes only. It now counts a detector with a firing row and a
  correct row held to silence in the idiom lane, so `noRefusalOutlivesItsPair` sees that lane too.
  No tier and no pairing count moves.
- **An evidence line's two halves must come from one corpus lane (#842).** Since #828 a line may
  name recording, agent-pair or idiom rows, and `CorpusGates` held each half to its own lane's
  rules only, so a line could pair a recording-lane firing row with an idiom-lane correct row.
  Those differ in their bodies and their feeds, not only in the defect, which is the bar the file
  states. The gate now fails such a line, naming both lanes. No current line mixes lanes, and no
  tier moves.

### Fixed

- **An agent-fed `SharedMessageDigest` finding names the user's line, not the library's hook
  (#853).** With the agent attached, a woven `update()` or `digest()` reaches the detector through
  `AgentSharedInstanceHooks`, and `SiteCapture` skipped detector frames but not the root-package
  `Agent*Hooks` classes, so every access site read
  `AgentSharedInstanceHooks.recordDigest(AgentSharedInstanceHooks.java:354)`. `SiteCapture` now
  also skips a top-level `se.deversity.asynctest.Agent*Hooks` class and the classes nested in it;
  a user class named `*Hooks` and the library's own `Agent*HooksTest` classes stay user frames.
  `AgentSharedInstanceHooksTest` pins the site end to end through the hook, `SiteCaptureTest` the
  rule for all eight hook classes in both directions.

- **A lazy collection rebuilt each round under one name no longer reads as a dependency cycle
  (#852).** `LazyCollectionMisuseDetector`'s name-only record methods closed an element's state at
  each round start (#498) but kept its dependency edges for the run, so a fresh `List.ofLazy` per
  round under a reused name, whose element 0 read element 1 in one round and element 1 read 0 in
  the next, was reported as a CRITICAL circular dependency. The round start now judges the
  name-keyed edges it closes and keeps only the cycles and one-way edges they held, so a cycle
  still has to form inside one round. A collection passed to the #776 overloads keeps its edges
  for the run, and outside a run, with no round start, the whole run is still one round. Pinned by
  `LazyCollectionMisuseDetectorTest` (the cross-round case, a same-round cycle that survives the
  round closing, and a static collection's cross-round cycle).
- **Two unnamed objects whose identity hashes collide no longer print as one report line (#854).**
  Nineteen report paths (ABA, BlockingQueue, Calendar, CompletableFutureException,
  ConcurrentModification, CopyOnWriteCollection, LatchMisuse, LockLeak, LockOrder twice,
  RaceCondition, ReentrantLock, SharedCollection, SharedRandom, SimpleDateFormat, ThreadLocal,
  Timer and Wakeup, plus ParallelStream, whose fallback was unreachable and is gone) named an
  object the test gave no name by its type and identity hash, then keyed a report map or set by
  that name, so two such objects sharing a hash came out as one line.
  The detector state behind the line was already kept per object, so no verdict changed. An
  unnamed object is now labelled once, where its state is created or where a report first names
  it, with a number no other label has had (`ReportSections.unnamed`, `queue@3`), and a named
  object keeps its name. User-visible: the digits after `@` in such a label are that number, not
  the identity hash, so a baseline fingerprint (which reads `@` and digits as `@#`) still matches.
  Two labels change shape: an unnamed thread-local is `ThreadLocal@n` (was `ThreadLocal-hash`),
  and a latch registered with a null or blank name is `CountDownLatch@n` (was plain
  `CountDownLatch`, which merged every such latch); a baseline entry for either must be
  re-recorded. `LibraryStateIsKeyedByIdentityTest` drops the 19 exemptions, so a report key built
  from an identity hash is red again.

- **With the agent, two more daemon decisions are seen (#856).** A thread from a
  `Thread.Builder`'s `factory()` was not marked constructed, so a missing daemon decision on it was
  never judged: the agent now weaves `Thread.Builder.factory()` and `ThreadFactory.newThread`, and a
  thread a woven `newThread` gets from a builder's factory counts as constructed in woven code and
  carries the builder's woven `daemon(...)` decision, as `unstarted` does. And a daemon decision
  made by a call into unwoven code on a thread woven code constructed read as missing: the library
  now records the flag the thread inherited from its constructing thread, and a woven start, or a
  `ThreadFactoryDetector` recording, that finds a different flag with no woven decision takes the
  flag as decided. User-visible: a builder-factory thread with no daemon decision left running is
  reported by `DaemonThreadHygieneDetector`, and a thread built on a non-daemon thread and made
  daemon in unwoven code is no longer reported by it or by `ThreadFactoryDetector`. Still reported,
  as a known false positive: `setDaemon(true)` in unwoven code on a thread a daemon worker
  constructed, which leaves the inherited flag unchanged. `DaemonDecisionWeavingTest` pins the
  three new shapes end to end, `DaemonThreadFactoryWeavingTest` both factory directions,
  `AgentThreadHooksTest` the hooks. The `AsyncTestAgent` guardrail note now names every weaver and
  what each inserts, instead of "neither weaver".
- **With the agent, `ConstructorSafetyValidator` knows when a constructor returned (#791).** After
  #778 two cases still counted a read of an earlier, already published instance as an escape,
  because the stack held a constructor of its class: a pooled thread inside the next constructor
  before it recorded its start, and a later constructor that records no start. With
  `collections=true` the agent now inserts a call before every `RETURN` of every constructor in a
  woven class (`ConstructionWeaver`, `AgentConstructionHooks.constructorReturned`), which ends the
  construction when the returning constructor is the object's own class's, and one after a
  `this(...)` delegation (`constructorResumed`), which reopens what the callee's return ended. A
  superclass constructor's return ends nothing, an end recorded by hand is never reopened, and a
  class in a named module that cannot read the library is not woven. User-visible: both cases are
  silent with the agent, and a construction whose end nobody recorded no longer shows as "started
  but never completed" once its constructor returned. The hook costs every woven construction a
  check of an empty map while nothing is tracked, 0 bytes measured for a class nobody tracks,
  24 bytes for an instance of a tracked class. `ConstructorExitWeavingTest` pins the two silent
  cases and three escapes that still fire (in the same constructor, after a delegation returned,
  after a superclass constructor returned) through real weaving; `ConstructorSafetyValidatorTest`
  the same through the hooks, and `ConstructionWeaverTest` that every return and delegation
  shape verifies and reports once.
- **With the agent, LRU gets under one read lock are reported on a default JVM (#807).** A `get` on
  an access-ordered `LinkedHashMap` relinks the entry, so it needs the exclusive lock, but the
  order is a private `java.util` field the library could read only with
  `--add-opens java.base/java.util=ALL-UNNAMED`, so on a default JVM every such get counted as a
  read and a read lock guarded it. With `collections=true` the agent now weaves the three-argument
  constructor in a woven class (`ConstructionWeaver`): the order argument goes to
  `AgentConstructionHooks` before the call and the built map after it, for a
  `new LinkedHashMap<>(capacity, loadFactor, accessOrder)` and for a subclass's
  `super(capacity, loadFactor, accessOrder)`, the usual LRU cache. `SelfGuard` keeps the order
  weakly by identity. User-visible: `SharedCollectionDetector` and `CacheConcurrencyDetector`
  report LRU gets under one read lock on such a map, and a map seen built insertion-ordered gets
  the #787 round rule, so gets alone beside a put in another round stay silent.
  `AccessOrderedMapWeavingTest` pins both LRU shapes firing end to end, its `Spares` twin both
  insertion-ordered shapes silent beside a firing control, `ConstructionWeaverTest` that every
  construction shape verifies and reports once with its order. Still unknown: a map built by a
  constructor reference, reflection, or in a class outside `includes=`.
- **With the agent, a daemon decision the agent could not see no longer reads as a missing one
  (#737).** `DaemonThreadHygieneDetector` and `ThreadFactoryDetector` judged a daemon thread
  undecided unless a woven `setDaemon(true)` was seen, so `Thread.ofPlatform().daemon().unstarted(r)`
  started from woven code, a thread given `setDaemon(true)` in a class outside `includes=`, and a
  factory there that did the same were all reported. The agent now weaves a platform builder's
  `daemon(boolean)` and `daemon()` and `Thread.Builder.unstarted(Runnable)`, and carries the
  builder's decision to the threads it makes, and it marks every thread a woven class constructs
  (after a `new Thread(...)`, and after the superclass call in a `Thread` subclass's constructor,
  `ThreadConstructionWeaver`). A missing decision is evidence only for a thread the agent saw
  constructed; any other thread is judged by its flag, so a non-daemon one is still reported
  wherever it was made. User-visible changes: a `Thread.Builder` start is now an observed start,
  so a builder thread with no daemon decision left running is reported (before #737 it was
  skipped), and a daemon thread constructed outside `includes=` with no decision anywhere is no
  longer reported, the miss that makes the decided one safe. The finding's text no longer says
  the flag came from "the runner's daemon worker", only from the thread that created it.
  `DaemonDecisionWeavingTest` pins eight shapes end to end, `DaemonThreadFactoryWeavingTest` the
  factory ones, `ThreadConstructionWeaverTest` that every construction shape still verifies and is
  marked once. Still unseen: a decision made by a call into unwoven code on a thread woven code
  constructed.
- **`DAEMON_THREAD_HYGIENE` has corpus agent pairs (#736).** The agent-pair lane gains
  `agent_thread_startedWithNoDaemonDecision` (fires) and `agent_thread_markedDaemonBeforeStart`
  (silent), and a library pair: `agent_guavaService_startedAndLeftRunning` (fires) starts a Guava
  `AbstractExecutionThreadService` and leaves it running, whose thread Guava's own bytecode starts
  from `Executors.defaultThreadFactory` and so is never daemon, and
  `agent_guavaService_stoppedBeforeTheRunEnds` (silent) stops and awaits the same service. The
  detector leaves `LibraryReach.UNREACHED`: 18 of the 21 agent-fed detectors are now measured on a
  call site inside a library.
- **`GathererConcurrencyMisuseDetector` no longer says a combiner-less gatherer loses results
  (#777).** The missing-combiner finding claimed that on a parallel stream "the per-thread states
  cannot be merged, results are lost". The JDK does not work that way: a gatherer whose combiner is
  `Gatherer.defaultCombiner()` is evaluated sequentially even on a parallel stream, one state
  integrated segment by segment in encounter order and handed between threads. A new JDK 24+ test
  runs a real `Gatherer` through `parallel().gather(...)` by reflection (the library compiles
  against 21) and pins it: one state, no overlapping integration, all 20,000 elements in order,
  while the combiner twin splits into several states and merges them. The finding still fires on
  that shape, now at `LOW`, and says what it costs: the gather stage runs sequentially and the
  parallel stream buys it nothing. A shared-state race stays `HIGH` and sets the report's severity
  when both are present. On JDK 21 the two new tests are skipped by assumption.
- **The SPI bridge reads a third-party detector whose class or report type is not public (#851).**
  After #847, a detector wrapped in `LegacyDetectorAdapter` whose class or report type was not
  public, such as one nested in a test class, failed the build under strict mode, or wrote a
  `failed during analysis` line and reported nothing, although the library could have read it.
  The adapter now calls `trySetAccessible` on the report method and `hasIssues()`, as it already
  did for `structuredViolations` and as `DetectorFailurePolicy` does for `hasIssues()`, so such a
  detector's findings come out wherever its package is open to the library, which the class path
  always is. It opens nothing a module keeps closed: in a named module that does not open the
  package, the report method or `hasIssues()` is still refused and reported as #847 describes, and
  a `structuredViolations` list there that the library may not read gives way to the text finding
  graded by its text, which strict mode no longer calls an empty list. Built-in detectors are all
  public and see no change. `LegacyDetectorAdapterTest` pins each outcome with fixtures in another
  package, loaded once from the class path and once into a named module built in the test that
  exports the package without opening it.
- **The SPI bridge reports a detector whose report it cannot reach (#847).** `LegacyDetectorAdapter`
  calls each built-in detector's report method and the report's `hasIssues()` reflectively from
  another package. A report type it may not call into, such as one that is not public, raised an
  `IllegalAccessException` that the adapter returned as an empty list without a word, so the
  detector read as clean through `spi.DetectorRegistry.build` whatever it recorded. It now goes
  through `DetectorFailurePolicy.detectorFailed`, like a detector that throws: outside strict mode
  one `[AsyncTest] Detector X failed during analysis and was skipped` line names it, under
  `async-test.strict-detectors` the build fails. A detector with no report method at all still
  returns an empty list and writes nothing; built-ins are held to that shape by
  `DetectorFiringContractTest`. A new `AllDetectorsSpiCoverageTest` check reads every built-in's
  report methods, `hasIssues()`, `toString()` and `structuredViolations` from outside the
  detectors' package and found none unreachable today: the legacy registry names each report's
  `hasIssues` by method reference, so javac already refuses a non-public report type there, and
  the check covers report methods that registry does not name.
- **The SPI bridge reports a detector that throws, and each finding at its own severity (#841).**
  `LegacyDetectorAdapter`, which `spi.DetectorRegistry.build` wraps every built-in detector in,
  invokes the detector reflectively and caught everything that came back as a reflection failure.
  A detector whose `analyze()` or report threw therefore returned no findings and wrote nothing,
  and strict mode's own `AssertionError` raised inside `analyze()` was swallowed the same way, so a
  broken detector looked like a clean one on this path even under `async-test.strict-detectors`.
  The detector's exception now goes through `DetectorFailurePolicy.detectorFailed`, as on the
  registry path: outside strict mode the finding is lost and one `[AsyncTest] Detector X failed
  during analysis and was skipped` line names it, under strict mode the build fails, and any other
  `Error` reaches the caller. The adapter also graded every finding `HIGH`. Output change for
  callers of `spi.DetectorRegistry.build(config).analyzeAll()` or an adapter's `analyze()`: a report
  that keeps `structuredViolations` now comes out as those `Violation`s, one per finding with the
  detector's own message, severity and attributes, instead of one `HIGH` `Violation` holding the
  whole report text; a text-only report is still one `Violation` with that text, at the severity
  the `failOn` gate reads from it (`DetectorDefaultSeverity.of`), which is `HIGH` only when neither
  the text nor the detector's declared default says otherwise. The runner's path
  (`buildExternal`, third-party detectors only) is unchanged. `LegacyDetectorAdapterTest` pins
  both: a throwing detector fails strict mode and is logged and contained outside it, and
  `ThreadLocalCacheDegradationDetector`'s `MEDIUM` finding comes out `MEDIUM` through
  `spi.DetectorRegistry.build`.
- **`LOCK_LEAKS` confirms a hold only when the lock's holder name is the recorded thread (#843).**
  A `ReentrantLock` names its holder by thread name alone, and the #837 probe took that name at
  its word. The lock's `held by ''` matched any unnamed virtual thread, so a counted leak whose
  lock was now held by another, still running, unnamed virtual thread was graded VERDICT as "held
  by '', which has finished". A name the recorded thread did not carry was looked up among the
  live platform threads only, so a virtual holder that never recorded, and is still working, read
  as ended; and a live platform thread sharing the recorded thread's name was ignored. Each of
  these now stays FACT: the lock must name the thread this detector recorded acquiring it, by a
  non-empty name no other live platform thread carries. A named thread that recorded and ended
  holding the lock, the runner's own arrangement, is still a VERDICT. A virtual thread given the
  recorded thread's exact name remains undetectable, since nothing at analysis can list it.
- **corpus-eval reads the graded tier in every VERDICT bar (#843).** The agent-pair lane's
  collateral bar and the documented-thread-safe false-positive count compared the detector's row
  tier to VERDICT, so a verdict-grade finding from a lower-rated graded detector passed as the
  weaker claim. Both now read `CorpusGates.claimedTier`, as the idiom lane has since #837, and the
  report tables print that tier.
- **The E2E lock tests wait for the holder to end instead of assuming it (#843).** Both fixtures
  (`PerFindingTierGateTest`, `ReentrantLockHeldAtAnalysisRunTest`) described the leaking worker as
  idle in the runner's pool at analysis; the runner shuts its executor down first, and the virtual
  worker has ended. The workers that find the lock taken now join the holder's thread, bounded, so
  it has ended before the last round does.
- **`REENTRANT_LOCK` judges a held lock only for the named thread recorded taking it (#848).** Its
  held-at-analysis finding read the lock's holder name the way `LOCK_LEAKS` did before #843, and it
  is a VERDICT. After an unnamed virtual thread recorded taking and releasing a lock, another
  unnamed virtual thread that never recorded took it and kept working, and the lock's empty name
  matched no live platform thread, so the detector reported "Locked by thread , which has
  finished". A named virtual holder that never recorded read as finished the same way, and so did a
  recorded thread that had ended while a live platform thread of the same name held the lock. The
  detector now applies the #843 rule, through the same code `LOCK_LEAKS` uses: a hold is judged only
  when the lock's holder name is not empty, is the name of the thread last recorded acquiring the
  lock while holding it (`recordLockAcquired`), and no other live platform thread carries it.
  Every other hold is printed as context, "a thread the detector cannot identify", with the
  reason, and is not a finding. Behaviour change: a hold left by a thread that never recorded its
  acquisition, or by an unnamed virtual thread, is no longer reported by this detector alone; with
  `LOCK_LEAKS` enabled (the default) an unbalanced recorded pair is still reported there as a FACT.
  The runner names its workers, so the documented shape, a worker that records its acquisition and
  ends holding the lock, is still reported at VERDICT, and the corpus pair is unchanged.
- **`REENTRANT_LOCK` and `LOCK_LEAKS` see a live virtual thread that shares the recorded holder's
  name (#855).** The #843 rule refused a holder name that another live platform thread also
  carries, but no scan lists virtual threads, so a thread from a virtual factory with a fixed name
  was missed. A correct helper that re-entered the lock, recorded its own pair and gave every hold
  back left its thread the recorded holder; when another thread of the same name, which registered
  the lock and took it without recording, was still working at analysis, `REENTRANT_LOCK` reported
  "Locked by thread pooled, which has finished" at VERDICT, and `LOCK_LEAKS` raised an unbalanced
  pair to VERDICT the same way. The rule now also refuses a name carried by any other live thread
  that registered or recorded against the lock, virtual ones included, and the hold is context.
  Not changed, on purpose: a hold whose name identifies no one stays context rather than becoming
  a FACT. A balanced re-entry leak by an unnamed virtual thread, or by a thread that never recorded
  its acquisition, leaves exactly the evidence correct code leaves while a holder the runner does
  not join is still working, and two tests now pin each leak against its correct twin. Name the
  thread and record the acquisition, as the runner's workers do, to have the hold judged.
- **`ABA_PROBLEM` is fed by the agent, and a toggle that ran before the read is no longer an ABA
  there (#817).** Recorded by hand, two threads that swing a value A to B to A wholly before a
  third thread reads it, and record the swing after the read, leave exactly the records of a real
  ABA, and nothing in the records tells them apart (#810 pins that). The agent already substituted
  every `AtomicReference` `get`, `getAcquire`, `set`, `lazySet`, `setRelease`, `compareAndSet` and
  `getAndSet`; on a thread whose test has the detector each now runs through
  `ABAProblemDetector.agentSlot(atomic)`, which takes its record inside the same lock as the
  operation, so one atomic's records are in the order its operations ran. The toggle before the
  read is silent and the one between the read and the swap fires, with no recording call. The
  agent path keeps no history, only each thread's last read and whether the value left it and came
  back since, and allocates nothing per operation once an atomic and a thread have been seen
  (measured: 0 bytes per get, compareAndSet and set in steady state). It reports only a
  compare-and-set whose expected value has a mutable field of its own: an A-B-A of an enum
  constant, a boxed number, a `String`, a record or `null` leaves nothing stale, so a state
  machine's toggle is silent. The recording path is unchanged. `ABA_PROBLEM` moves from
  recording-only to agent-fed in `DetectorFeeds` and the catalog; its trust row stays `FACT`
  (`ASSERTED`), the weaker of its two paths. `AbaAgentFeedWeavingTest` pins both directions end to
  end, and the corpus agent-pair lane gains `agent_abaStack_nodePushedBackAfterTheRead` (fires) and
  `agent_abaStack_nodePushedBackBeforeTheRead` (silent). Not fed yet: `AtomicStampedReference`,
  `AtomicReferenceFieldUpdater`, `AtomicReferenceArray` and `VarHandle`.
- **A parent that polls `Thread.isAlive()` instead of joining is ordered after its child, and a
  `Thread.Builder` start is attributed to the run (#834).** `isAlive()` returning `false` is an
  edge the Java memory model names (everything a terminated thread did happens before another
  thread learns it terminated), but it was not woven, so a body that spun on `isAlive` and then
  read what its child wrote had the read reported as racing the write once #745 attributed the
  child. The agent now weaves `isAlive` like the joins: a `false` answer about a thread that ran
  acquires its clock, a `true` one orders nothing. `Thread.Builder.start(Runnable)` and
  `Thread.startVirtualThread(Runnable)` are woven too and fork and attribute the thread like a
  woven `Thread.start` (what a builder start means for `DAEMON_THREAD_HYGIENE` is #737's entry
  below). A task start and end now also
  carry how many wrapped tasks the thread is running, so an end the ring gave up on no longer
  leaves the pool thread attributed to the run until the run ends: its next start or end ends the
  frames the bridge missed. `ThreadJoinWeavingTest` and `SpawnedWorkAttributionWeavingTest` pin
  each form both ways end to end, and `TelemetryBridgeTest` the lost end. Still open: a thread
  started in unwoven code, `Executor.execute`, dependent stages, the Shared*/SelfGuard feeds on
  spawned threads, and a fork-join worker helping outside a wrapped task.
- **`OptimisticReadValidationDetector` names a field in every never-validated finding (#826).**
  Once eight fields read under a stamp filled the name list, a field read after a passing
  `validate()` and never revalidated was reported as `data accessed (2 reads not named)`, naming
  nothing. The reads after a passing `validate()` now take the last name slot: a field the list
  already names moves into it, and a new field replaces the last name, which joins the count of the
  earlier reads that a failed-use finding prints. The tail still counts reads, not fields, and
  says so: a field past the cap read five times is `, and 5 more reads`, since telling fields apart
  past the cap would need the names the cap drops. No verdict changed.
- **A volatile read takes the write it saw behind pending writers, and only that object's (#813).**
  A volatile write is released just before it is stored, and the model kept the field's last two
  releases, so a read of the stored value while two later writers had released and not yet stored
  acquired nothing, and its later accesses were reported as racing that write. A reference was
  compared by its identity hash, so a read of one object could take the release of another that
  shared the hash, which hid a race. A field now keeps its last four releases, linked, and a read
  takes the latest that stored its value; a reference is matched by identity through the release
  record itself, a `WeakReference` (`HappensBefore.releaseVolatileReference`/
  `acquireVolatileReference`), so nothing the program stored is kept alive and no object is added:
  one 48-byte record per volatile write, up from 40, and none per read. Same-value writes,
  constructor writes and fields sharing a simple name stay the documented limits.
- **A `synchronized` method's monitor counts in everything the method calls (#822).** The monitor
  comes from an access flag, with no instruction to weave, and until now only the queue offer and
  take hooks and the field hooks were handed it. `SharedCollectionDetector` never was, so a
  `HashMap` or an `ArrayDeque` touched only inside `synchronized` methods was reported as
  unguarded, and a pool whose queue call sits in another object's method, a static helper or a
  lambda body under the pool's `synchronized` method was reported by `AtomicityValidator` too.
  The weaver now declares the monitor to `HeldLocks` at the method's entry and releases it before
  each return (`TelemetryRegistry.methodMonitorEntered`/`methodMonitorExited`). An exception
  leaving the method passes no return, and catching it would need stack map frames the weaver
  does not compute, so the entry is re-confirmed with `Thread.holdsLock` whenever the lockset is
  read and dropped once the monitor is let go; a `synchronized` block's release never takes a
  method's entry. `PlainDequePoolWeavingTest` pins each shape both ways, including a method left
  by an exception, and `HeldLocksTest` pins the path allocation-free.
- **`CONCURRENT_MAP_CHECK_THEN_ACT` excuses callers that all put the same instance (#827).**
  `if (!map.containsKey(k)) map.put(k, Boolean.TRUE)` on two threads puts one instance twice, so
  the map ends as `putIfAbsent` would leave it and nothing is lost, yet the pair was reported at
  VERDICT/HIGH because the detector was never told what was put. The new overload
  `recordCheckThenAct(map, key, value, operation, thread)` takes the value, and a site whose every
  caller recorded the same instance is silent. Values are compared by identity: two new empty
  lists are equal, yet the one the map dropped loses what its caller adds next, so
  `NonAtomicConcurrentMapUpdateDetectorTest` pins that pair firing, along with callers putting
  different values and a pair where one caller recorded no value. The four-argument overload has
  no value and reports as before. The value is for the absent-check form only: after
  `v = map.get(k); map.put(k, v + 1)` two equal puts are the lost update itself, and a check that
  also gates other work, such as sending once, is a defect whatever is put; the javadoc says to
  record those without the value.
- **The same-instance check-then-act excuse is judged per round (#833).** The #827 excuse asked
  whether every caller of the whole run put one instance, so callers that each put their round's
  one object, a new one every round, were reported at VERDICT/HIGH although rounds run one after
  another and never overlap. The detector now keeps one state per `(map, key)` site per round,
  holding the sharing verdict and what that round's callers put, and reports a round that raced
  and did not all put one instance. A round whose callers disagreed but had one caller no longer
  convicts a round that raced in agreement. Only the round in progress and the round a finding
  came from are kept. `NonAtomicConcurrentMapUpdateDetectorTest` pins both directions, and the
  idiom lane gains a pair: `idiom_checkThenAct_everyCallerPutsTheRoundsOneInstance` silent,
  `idiom_checkThenAct_everyCallerPutsItsOwnInstance` firing. Known limits, now in the javadoc:
  equal immutable values built per caller, such as `"v" + i` or a `Long` outside the boxing cache,
  are still reported, and the detector takes the caller's word for the value, so recording a
  read-modify-write or a dedup check through the value overload excuses a real lost update.
- **The agent attributes a thread the body starts, and a task it submits, to the run (#745).**
  The telemetry bridge forwarded only the runner's workers, so a child thread a worker started and
  a pool thread running a task a worker submitted had every field access dropped
  (`runner.telemetry.unattributed`), and a race between a body and the thread it spawned passed
  silent. A woven `Thread.start` now tells the bridge which thread started which, and a task
  submitted to a JDK executor or to `CompletableFuture.supplyAsync`/`runAsync` carries a token its
  wrapper publishes at the submit and around the task. The bridge forwards a thread started by a
  forwarded one from its first access, and a pool thread only while it runs a task a forwarded
  thread submitted. Attribution lives in the run's own bridge, so a thread that outlives its run,
  or a pool shared across tests, gives a later run only what that run's workers hand it.
  `SpawnedWorkAttributionWeavingTest` pins both directions end to end (an unjoined child's write
  and an ungotten task's write are reported, the joined and gotten ones stay silent, and a
  lingering child from the previous run contributes nothing), and the corpus idiom lane's
  `start`/`join` and executor submit/get rows run on the woven path instead of the manual API.
  Still dropped: a thread started in unwoven code, a task given to `Executor.execute`, and a pool
  thread's work outside a wrapped task. A `Thread.Builder` start is attributed since #834.
- **`FILE_CHANNEL_POSITION_RACE` no longer counts a lock released and taken again between a seek
  and its I/O as guarding them (#831).** The locks were probed at the seek and at the I/O, so a
  thread that sought under a lock, let it go and took it again to read looked exactly like one
  that held it across, and another thread's call under the same lock, which can run in the gap,
  went unreported at `VERDICT`. `HeldLocks` now stamps every acquisition, the seek keeps the
  thread's mark, and the I/O counts only the locks held without a break since it. That covers
  declared locks and, with the agent attached, woven `synchronized` blocks and `Lock` calls; the
  channel's own monitor left and entered again in code the agent does not weave still reads as
  held across, since nothing reports its release. A lock held across the whole sequence still
  guards it, with another lock released and taken again inside it or the same lock taken again
  reentrantly around the read.
- **`FILE_CHANNEL_POSITION_RACE`: every read or write after a seek relies on it, not only the
  first (#831).** A thread that sought once and read twice, letting its lock go between the reads,
  looked self-contained on the second read, though that read starts wherever a call in the gap
  left the cursor. Every read or write a thread makes on the channel after a seek, in the same
  round and until its next seek, is now judged as relying on it, under the locks held since the
  seek. A `position` call stays a seek and is never judged as relying on the call before it: the
  operation name cannot tell `position()` from `position(long)`, and reading it that way would
  report a fresh seek under the lock before each read, which is correct. So `write(buffer)` then
  `position()` to learn where it landed is still not reported, and a test pins that choice.
- **`FILE_CHANNEL_POSITION_RACE`: only a read or a write relies on a seek (#831).** Operation names
  are free-form, and any call after a seek was taken as the I/O relying on it, so a `truncate`
  there was judged as a read or write at an offset the thread chose. Only a name starting with
  `read` or `write` relies on a seek now; any other leaves the seek open and relies on nothing,
  while another thread's `truncate`, which can move the cursor, still counts as a call that can
  land inside a sequence. No caller, example or corpus row records `transferTo` or
  `transferFrom`, which #819 dropped from the implicit-position list because they neither use nor
  move the position; the record method's javadoc now says so.
- **`FILE_CHANNEL_POSITION_RACE` lets go of the channel at each round start (#831).** A thread's
  open seek lived in a per-thread slot that kept the channel reference until the thread sought
  again, so a pooled worker that never did kept it reachable. `AsyncTestContext.markInvocationStart()`
  now calls the detector's new `markInvocationStart()`, which clears every slot opened since the
  last one; the seeks are linked through themselves, so listing one allocates nothing.
- **`FILE_CHANNEL_POSITION_RACE` no longer reports a sequence guarded by an unwoven
  `synchronized (channel)` around a woven re-entry of it (#835).** With the agent attached, only
  the woven inner block or `synchronized` method reaches `HeldLocks`, and it is entered after the
  seek, so the monitor read as taken again since the seek and a correctly guarded sequence was
  reported. The seek now also notes whether the thread held the channel's monitor with no entry
  for it, and if so the I/O counts the monitor whenever the thread holds it, as a monitor with no
  entry at all already was. The cost is the mirror case, an unwoven block around the seek left
  before a woven block around the read, which now reads as held across, the same limit as a
  release in unwoven code; a test pins it. A woven block around the seek inside an unwoven one,
  left and entered again before the read, is still reported.
- **`FILE_CHANNEL_POSITION_RACE` keeps a thread's seeks on up to four channels (#835).** A thread
  had one open seek, so in `seek(a); seek(b); read(a)` the read on `a` looked self-contained,
  though it starts where the seek on `a` left the cursor. Each thread now keeps its latest seek on
  each of four channels, in slots allocated once per thread, and a seek on a fifth replaces the one
  sought longest ago; a test pins the bound.
- **`FILE_CHANNEL_POSITION_RACE` ignores calls that neither use nor move the position (#835).**
  `size`, `force`, `transferTo`, `transferFrom`, `map`, `lock` and `tryLock` recorded through
  `recordImplicitPositionAccess` counted as calls that can land inside another thread's sequence,
  so a thread calling `size()` beside correctly locked seek-then-read sequences was reported. By
  the `FileChannel` javadoc only `read`, `write`, `position(long)` and `truncate` move the cursor,
  and the transfers, `map` and the file locks take an explicit position. These names are now
  ignored; any other name still counts, as the conservative choice, and a test pins that.
- **A detector note that is not a finding now reaches the user (#816).** A report is printed only
  when `hasIssues()` is true, so a note in a report with no finding, such as
  `SynchronizedNonFinalDetector`'s undecided slot and the four-argument `recordLockObject` call
  that decides it, was shown only when the same report also had a finding. The runner now logs
  such notes at INFO as `runner.detector.note test=… detector=… notes=… note="…"`, once per run,
  at most three per detector, and `ConcurrencyRunnerLogContractTest` pins the event. A note is
  not a finding: it fails nothing, and a note beside a finding stays in the report text as before.
  `SynchronizedNonFinalDetector` hands its notes out through `SynchronizedNonFinalReport.notes()`.
- **The notes that ask for a different recording now reach the log from three more detectors
  (#816).** `ConditionVariableReport.notes()`, `ExchangerReport.notes()` and
  `ReentrantLockReport.notes()` hand out, and the runner logs as `runner.detector.note` on a run
  with no finding: recorded awaits still open on a condition registered without its lock (the
  stranded consumer `DetectorAccuracyEvalTest` pins as a false negative), parked threads with no
  predicate or a predicate that threw, and a registered lock that did not make the condition; an
  exchange end recorded on a thread with no start there; a lock held at analysis by a thread that
  never recorded taking it, and the waits recorded with the lock-less `recordStarvation`, counted in
  one note. Each is something the detector cannot decide until the caller records it differently,
  and before this a passing run said nothing about it. Background for a finding (an idle consumer,
  a signal with no waiter, a handled timeout, a holder still running) stays in the report text, and
  Phaser, CyclicBarrier, ABA and LockDowngrade context is not logged at all; the decision per
  detector is in [docs/agent/diagnostics.md](agent/diagnostics.md#when-a-detector-leaves-a-note).
  The lock-less condition note now names `registerCondition(lock, condition, ready, name)`.
- **A report with issues carries a structured finding, and a gate checks it (#774).** The `failOn`
  gate reads a finding's severity from the report's `structuredViolations` list first and guesses
  from the text only when the list is empty, but nothing checked that a report that fired had
  filled it. `StructuredViolationCoverageTest` now drives every detector that keeps the list, once
  per place its report writes a finding, and fails on a report with issues and an empty list. A
  detector whose report has no list fails too, unless it is pinned in the test's text-only
  allow-list, which can only shrink. `DeadlockDetector`, `RaceConditionDetector` and
  `AtomicityValidator` were text-only and now keep their findings as `Violation`s at the
  severity their text already resolved to: `CRITICAL` for a deadlock, `HIGH` for a race and for
  an atomicity violation. No `failOn` outcome changes, and the test pins that agreement.
  `AtomicityValidator`'s `DetectorDefaultSeverity` entry is removed as redundant; it declared the
  same `HIGH` the fallback gives.
- **A structured report with issues and an empty list fails this build wherever it fires (#802).**
  `StructuredViolationCoverageTest` needs one hand-written driver per finding site, so a text-only
  site added later to an already-structured detector passed it. `DetectorRegistry.ifIssue` now
  checks each report with issues once: under `async-test.strict-detectors`, which this repository's
  builds set, a report type that keeps a `structuredViolations` list and returns it empty throws an
  `AssertionError` naming the detector. Every test, corpus lane and example that makes a detector
  fire is a driver. Report types without the field are skipped. Consumers see no change: with the
  flag off the check returns before looking at the report and writes nothing. In this module's
  suite 86 built-in reports with issues pass through the check, 49 of them structured, and none
  came back with an empty list.
- **The structured-list check runs where a detector builds its report, so its own unit tests drive
  it (#829).** The #802 check sat in `DetectorRegistry.ifIssue`, which only the tests that fire a
  detector through the registry reach: in this module's suite, 50 structured reports from 14 of
  the 47 report types that keep a `structuredViolations` list. Every structured detector's
  `analyze()` now returns through `DetectorFailurePolicy.checkedReport`, which applies the same
  check under the same `async-test.strict-detectors` flag, so a detector unit test that calls
  `analyze()` directly fails on a finding path that left the list empty. The suite now checks 618
  structured reports with issues from all 47 of those report types, 555 of them outside
  `StructuredViolationCoverageTest`; none came back empty. The no-context
  `Phase1DetectorSet.printReports()` path is covered by the same call. `StructuredViolationCoverageTest`
  now also fails a structured detector whose source does not return through the check, keeps one
  driver per detector as a floor, and drops seven second- and third-site drivers whose findings the
  detectors' own tests were measured producing. Consumers see no change: with the flag off the call
  returns the report without reading it.
- **`ABAProblemDetector` keeps every compare-and-set it records (#763).** Attempts were keyed by
  their identity hash, so a later attempt sharing one replaced an earlier one, and a stale
  compare-and-set already judged an ABA dropped out of the report: of 300,000, two runs reported
  299,986 and 299,985. Attempts are now keyed by instance.
- **`ABAProblemDetector` reports an A-B-A whose changes are recorded after the compare-and-set
  (#779).** It only looked at changes already recorded when the compare-and-set was, so another
  thread that swung A to B to A between the read and the compare-and-set, and recorded the swing a
  moment later, went unreported. Such a late change back now counts when nothing recorded after
  the read, neither a change nor a successful compare-and-set, took the variable off the value the
  compare-and-set wrote before the next round started: a toggle that really followed the
  compare-and-set would have needed that first. A timestamp would not have helped, since it orders
  the records, not the operations. The runner now tells the detector where each round starts.
- **`ABAProblemDetector` no longer judges a compare-and-set against a read from an earlier round
  (#810).** A read stayed the thread's premise across a round boundary, so a pooled worker whose
  compare-and-set in the next round recorded no read of its own was judged against last round's
  read and last round's changes, all finished before the round began, and could be reported as an
  ABA that could not have happened. A round start now drops every read no compare-and-set
  consumed; such a compare-and-set draws no verdict, like any other with no recorded read. The
  class javadoc now states two limits. The verdict assumes every change is recorded. And a toggle
  that ran wholly before the read, with both records landing after the read's, is reported: its
  records are those of a real ABA, and a read, which changes nothing, leaves no value to tell them
  apart. That takes two threads toggling, or one recording both changes late.
- **A volatile edge in the happens-before model is per field, not per object (#742).** A volatile
  write released its whole object and a later access the weaver marked as following a volatile
  read acquired it, so reading one volatile field ordered a plain access after a write of another
  field of the same object, which publishes nothing to that reader, and the race between them went
  unreported. The clock is now kept per object and field, and a read acquires only the field it
  read; `RaceConditionDetector`'s own volatile rule, for a test that records by hand, acquires
  only the field it recorded a read of. Reading the field that was written still orders the
  access.
- **A woven volatile read acquires at the read, and only what the write it saw published (#742,
  #804).** The weaver reported a volatile read before the read instruction and never saw its
  value, so the acquire waited for the next access the weaver marked and took the field's clock
  as it was by then. An access after a read that returned an older value was ordered by a write
  the read never saw, which hid the race; and a node read through a volatile `next` acquired
  nothing for the node, because the marked access was on another object, so correct linked-node
  publication was reported (#804). The weaver now hands the value to the model on both sides of a
  volatile field instruction, just before a store and just after a load
  (`TelemetryRegistry.volatileStore` / `volatileLoad`), and the reader takes what the write that
  stored that value published into its thread's clock, at the read. Measured with a throwaway
  probe: a spin read of a published field still allocates 0 bytes per iteration, and a write then
  a read on one thread 88 against 80.
- **A volatile read is no longer forgotten, and no longer outlives its method (#805).** For the
  per-field model each thread remembered its last 8 volatile reads, and an access the weaver
  marked acquired the fields of its object among them: more than 8 other volatile reads in
  between evicted the entry and reported a correctly published access, and a read in an earlier
  method still ordered an access after a read of another field, which hid a race. With the
  acquire taken at the read, the ring is gone (`HappensBefore.volatileRead` and
  `acquireVolatileReads` are removed). What a thread keeps is a cache of 8 field clocks, where a
  miss costs a lookup and never an edge.
- **A refused offer or a failed `compareAndSet` no longer publishes (#742).** The agent's hooks
  release the element to the happens-before model before the call, so the take that returns it
  finds the release, and left that release in place when a bounded queue refused the element, a
  blocking offer was interrupted or an `AtomicReference.compareAndSet` failed. Whoever later
  received the element some other way was then ordered after the offering thread by a hand-off
  that never happened, and a race between them went unreported. The hooks now withdraw the release
  when the call fails (`HappensBefore.retract`, `TelemetryRegistry.ownershipRefused`); an accepted
  offer and a successful swap still order the take.
- **A `CompletableFuture` completion, an executor submission and its get, an `Exchanger` swap and
  an `AtomicReference` set and get order what they hand over (#741).** None of these calls fed the
  happens-before model, so correct code publishing through them still drew a `RaceConditionDetector`
  or `AtomicityValidator` finding, and the corpus idiom lane pinned all four as known gaps. With
  `collections=true` the agent now substitutes `CompletableFuture.complete`,
  `completeExceptionally`, the two `obtrude` calls, `join`, `supplyAsync` and `runAsync`,
  `Future.get`, `ExecutorService.submit` and `Exchanger.exchange`: a completion releases the future
  and a `join` or `get` that observed it acquires it; a task submitted to a JDK executor or through
  `supplyAsync`/`runAsync` runs wrapped, receiving its submitter's clock before it starts and leaving
  its own for a `get` or `join` on the submitting thread; an exchange releases the object handed
  over and acquires the one received. A `complete` the future refused and an exchange that failed
  withdraw their release. With `fields=true`, `AtomicReference.get` and `getAcquire` are
  substituted too, and a store into the slot is modelled as the volatile write it is: a get acquires
  what the store of the value it returned published, and the same object read out of another slot
  receives nothing. The four idiom rows are silent now and their twins still fire. Limits: a get on
  a thread other than the submitter's, `Executor.execute`, a user-defined executor and a dependent
  stage's function (`thenApply`) are not edges. Measured cost: 24 bytes per submission (the
  wrapper), nothing for an `AtomicReference.get`, and about 190 bytes per future completed and
  joined through the hooks.
- **An `addAll` a bounded queue takes only part of publishes only that part (#806).** The woven
  `addAll` released every element before the call and withdrew nothing, so an element the queue
  refused still read as handed over, and whoever reached it another way was ordered after the
  producer by a hand-off that never happened. A queue whose `addAll` is `AbstractQueue`'s, which
  includes `ArrayBlockingQueue`, `LinkedBlockingQueue` and the other bounded JDK queues, is now
  filled one `add` at a time, the calls its own `addAll` makes, so a refused element withdraws its
  release and the elements after it are never offered. A queue that implements `addAll` itself,
  `LinkedBlockingDeque` among them, keeps its own call and still withdraws nothing when it throws.
- **`LockUpgradeDeadlockDetector` and `LockDowngradeDetector` name unnamed threads by id (#766).**
  Both printed a thread by name alone, so a finding on default virtual threads, which have no
  name, printed an empty name for every thread, and the upgrade report collapsed them into one.
  A thread now prints as `name (id=N)`, or `#N` when it has no name, in the report line and in
  the `deadlockedThreads` attribute.
- **Six more detectors name unnamed threads by id (#790).** ConcurrentMapComputeRecursion,
  FutureIgnored, StatefulLambda, ThreadLocalContamination, ThreadLocalRandomMisuse and
  VarHandleNonAtomicUpdate (its lost-update detail) printed `Thread.getName()` alone, so every
  default virtual thread read as `''`. StatefulLambda also listed its executing threads as one
  empty entry, and ThreadLocalRandomMisuse counted every unnamed misusing thread as one, so two
  threads read as `used by 1 thread(s)`. They now print a thread the way #766 does, `name (id=N)`
  or `#N`, which changes their report text for named threads too. DaemonThreadHygiene is
  unchanged: it never reports a virtual thread, and its report already prints the thread id.
- **The Shared* family lists unnamed threads apart (#798).** The detectors built on
  `SelfGuard.ThreadTrackedInstance` (the Shared* family, FileChannelPositionRace,
  NonAtomicConcurrentMapUpdate, WeakHashMapShared, JdbcConnectionShared and others) kept the
  threads of a round by `Thread.getName()`, so every default virtual thread was the same blank
  entry and a finding on two of them printed `2 threads ()`. An unnamed thread now prints as
  `#N`, as #790 does; a named thread still prints by its bare name. The name is taken once, on the
  thread's first access in the round, so the record path allocates nothing new per access.
- **`JdbcConnectionSharedDetector` counts every thread in an overlap.** With ownership modelled
  (`recordRelease`), the report counted and named only the threads that took a resource while
  another held it, never the one already holding it, and kept them by name, so unnamed threads
  merged into one blank entry: two named threads read as `accessed from 1 threads (second)`, and
  three virtual threads as `1 threads ()`. Every holder at the moment of an overlap is now counted,
  by thread id, and an unnamed one prints as `#N`, as #798 does for the rest of the family.
- **`TryLockMisuseDetector` no longer reports the `tryLock()`-then-`lock()` fallback (#757).** A
  failed try left its `false` recorded for the thread, and the `unlock()` after a blocking `lock()`
  was judged by it. A blocking acquire through the agent now clears it
  (`TryLockMisuseDetector.recordLockAcquired`); a failed try followed directly by `unlock()` still
  reports.
- **`UncaughtExceptionHandlerDetector` honours a JVM-wide default handler (#758).** A thread with
  no handler of its own was reported even when `Thread.setDefaultUncaughtExceptionHandler` had set
  the handler its exception is dispatched to, which is the fix the report itself suggests. The
  default is sampled when the exception is recorded.
- **`SynchronizedOnLiteralDetector` no longer reports a runtime-built lock string (#759).** Its
  `s == s.intern()` test is true for any string not yet pooled, because `intern()` inserts the
  receiver and returns it, so a private `StringBuilder`-built lock read as a literal and was pinned
  in the pool as a side effect. It now interns a copy, the fix `BoxedPrimitiveLock` already had. A
  literal, and a string the code interned itself, still report.
- **`DaemonThreadHygieneDetector` reads the daemon flag when it analyses (#760).** It judged a
  hand-recorded thread by the flag it had at `recordThread`, but `setDaemon` may run between the
  recording and `start()`, the order the detector's own usage example shows. A thread made daemon
  after recording was reported as non-daemon, and one made non-daemon after recording was missed.
- **`ConstructorSafetyValidator` no longer mistakes a pooled thread's next construction for the
  previous one (#778).** With no end recorded, it judged "still constructing" by any constructor of
  the class on the constructing thread's stack, so a pooled thread building a second instance made
  every read of the first, already published one an escape. A start recorded on that thread at
  the same stack depth or shallower now closes the earlier construction; a construction nested
  inside a running constructor starts deeper and closes nothing, so an escape after it still
  reports. A read made before the later constructor records its start is still undecidable from
  the stack and counts against the earlier instance.
- **The lock-aware `Shared*` family starts its lockset again at an ordered hand-off (#746).** A
  thread that set an instance up unlocked and handed it on through an edge the model sees, after
  which every use was under one lock, was still reported: the unlocked accesses before the hand-off
  stayed in the window's lockset. `SelfGuard` now restarts the lockset at a take-over, and only
  while every later access is ordered after the previous owner's last one; an access that is not
  may overlap the unlocked ones and brings them back. Pinned both ways in
  `SharedMessageDigestDetectorTest`: a guarded use reached through an unseen edge, and an unguarded
  use after the hand-off, still fire.
- **A late access after two ordered hand-offs no longer brings back the whole window (#792).** When
  an instance went from A to B to D through edges the model sees, an access ordered after A's
  hand-off but not after B's fell back to every access of the round, so A's unlocked set-up, which
  that access is ordered after, reported it beside guarded uses by B and D. `SelfGuard` now keeps
  the hand-offs of a window, at most eight, and such an access falls back to the latest one it is
  ordered after; past eight a new hand-off absorbs the one before it (narrowed by #821 and removed by #830, below),
  which can only add a finding. A late access that may overlap an unguarded owner still reports.
  Also pinned: the same lockset answers `AtomicNonAtomicUpdateDetector`, so one lock before an
  ordered hand-off and another after it are not a lost update, while the same two locks with no
  edge still report; and an access recorded for a thread other than the caller carries no clock
  and never takes an instance over, because that thread's clock read at the record may already
  know an edge made after the access.
- **A late access past the eighth hand-off is judged from the hand-off it is ordered after (#821).**
  Past eight hand-offs in one window, each new one absorbed the one before it, so in a chain of 12
  owners where owner 8 used a digest unlocked, a guarded use ordered after owner 9's hand-off fell
  back to owner 7's and reported owner 8's use, which it is ordered after. When the chain is full,
  `SelfGuard` now first drops the hand-offs a fallback gains nothing from, those where the locks
  and writes since them equal those since the one before, and absorbs only when every kept one
  still matters, which needs the owner to hold six or more locks at every access. Separately, an
  owner's own access no longer asks its clock whether it follows the hand-off it took the instance
  over at: past 256 threads the clock can drop the previous owner, and the access then fell back
  to the whole window while nothing was shared. Pinned both ways in
  `SharedMessageDigestDetectorTest`: a late use that may overlap an unguarded owner past the
  eighth hand-off, one ordered after no hand-off, and an unguarded use beside the owner whose
  clock dropped the hand-off still report.
- **A hand-off chain in which every hand-off matters no longer merges two of them (#830).** With
  eight hand-offs kept in one window, each adding a lock the owners after it held, a new take-over
  absorbed the latest into the one before, so a late use ordered after the absorbed hand-off fell
  back one further and brought in an owner it is ordered after: ten owners each holding one more of
  seven declared locks, and a late use under the seventh ordered after owner 7's hand-off, reported
  owner 7, which never held it. `SelfGuard` now lets such a chain grow past eight and prunes it
  again at each take-over; it stays within the locks one access can hold plus three. Pinned both
  ways in `SharedMessageDigestDetectorTest`: a late use that may overlap owner 7, an unguarded one
  and one ordered after no hand-off still report. Also pinned, unchanged: a thread that never owned
  the instance and whose clock dropped the hand-off it follows (past 256 threads) still falls back
  to the whole window, since unlike the owner it has no earlier access that orders it; and
  `AtomicNonAtomicUpdateDetectorTest` now shows the owner's own access past a dropped clock judged
  from its hand-off, as #821 did for the digest.
- **The lock-aware detectors no longer count a read-only round as sharing (#787).** `SelfGuard`'s
  per-round verdict did not tell reads from writes, so two threads reading with no lock in one round
  latched it, and a mutation in a different round, which never overlapped the reads, completed a
  finding: `StatefulLambdaDetector` reported a lambda whose readers and writer ran in different
  rounds, and `SharedCollectionDetector` reported two writers that both held the list's monitor. A
  window is now shared only once one of its accesses wrote, and a write before an ordered hand-off
  does not count against reads after it. A writer and an unguarded reader in the same round still
  report. The detectors that record every access as a write keep their verdict. A read that writes
  still counts as a write for this rule: a `get` on a `LinkedHashMap` (which may be access-ordered,
  relinking the entry on every `get`) and a `Calendar.get()` (which recomputes the fields after a
  `set()`), so gets alone in one round on an LRU cache or a shared calendar still report. The
  lockset still judges those reads as reads, so a read lock held over them guards them as before.
- **A read that writes now needs an exclusive lock where the detector knows it writes (#807).** The
  lockset judged every such read as a read, so readers holding one shared read lock counted as
  guarded while they wrote the instance together. `CalendarDetector` now tracks per calendar whether
  a recorded `set` or `add` left fields to recompute: the first `get` after one counts as a write,
  so gets under one read lock after a `set` report, while gets under one read lock with nothing
  pending, or after a `get` already recomputed the fields, stay silent. `CacheConcurrencyDetector`
  and `SharedCollectionDetector` judge a `get` on a `LinkedHashMap` known to be access-ordered as a
  write, and gets alone in one round on one known to be insertion-ordered as reads. The order is a
  private field of `java.util`, read only when the test JVM already opens that package to the
  library (`--add-opens java.base/java.util=ALL-UNNAMED`); the library never opens it, and an
  unknown order keeps the verdict it had.
- **A `WeakHashMap` read counts as a read (#807).** #787 counted every read of one as a write for
  the round rule, because a read expunges cleared entries, so gets alone in one round beside a put
  in another were reported. The JDK makes expunging safe among readers: `expungeStaleEntries`
  unlinks each entry inside `synchronized (queue)`, keeps the unlinked entry's `next` for a
  traversal standing on it, and a `get` never returns a cleared entry's value. Gets alone in a
  round, and gets under one read lock beside puts under the write lock, are no finding; a put and
  an unguarded get in one round still are. `WeakHashMapSharedDetector` gained a way to record a
  read in #820.
- **`CacheConcurrencyDetector` counts a stampede within one round (#820).** The threads that wrote
  a key were counted across the run, so one thread computing the key in each of two rounds was
  reported as a key "recomputed by 2 threads", though the runner finishes one round before it
  starts the next and the two computations never overlapped. The writers of a key are now kept per
  round, and the report counts the round that saw the most: two threads recomputing one key in the
  same round still report.
- **`CalendarDetector` can tell a `setTime()` from a `set()` (#820).** `recordSet` was the only way
  to record either, and `recordAdd` did not say which field it added to, so the first `get` after a
  `setTime()`, or after an `add()` to an hour or a day, counted as a write and needed an exclusive
  lock, though both compute every field at once and leave the `get` nothing to write. A `setTime`
  under the write lock and gets under the read lock were reported. The new `recordSetTime` and
  `recordAdd(calendar, name, field)` record them: after either, the next `get` only reads, except
  after an `add` to the era, the year or the month, which sets that field and leaves the rest to
  recompute, as a `set()` does.
- **`CalendarDetector` sees fields left to compute before a calendar's first recorded access
  (#820).** A calendar started out as complete, which is what `Calendar.getInstance()` returns, but
  `new GregorianCalendar(year, month, day)` only sets the fields it is given, so the first `get` on
  it computes the time and every other field. Gets under one read lock on such a calendar were not
  reported. The detector now reads the calendar when it first sees it: a field that is not set
  means the fields are pending, through public API. A `set()` on a calendar whose fields were all
  computed leaves every field set, and is seen only when the test JVM opens `java.util` to the
  library, the same condition as a `LinkedHashMap`'s order; otherwise it keeps the old verdict. The
  agent still weaves only `get(int)` and the `set` overloads, so a woven `add`, `roll`, `clear` or
  `setTimeZone` is not recorded.
- **`SharedCollectionDetector` counts a relinking `get` as a writer (#820).** #807 made a `get` on a
  `LinkedHashMap` known to be access-ordered a write for the lockset only; the detector's own tally
  still counted it as a read, and its findings need a writer, so two unguarded `get`s alone in one
  round on an LRU cache reported nothing. Such a `get` now counts as a write in the tally too. Gets
  inside `synchronized (map)`, gets on an insertion-ordered map, and gets on a map whose order is
  unknown (`java.util` not open to the library) are unchanged.
- **`WeakHashMapSharedDetector` can record a read (#820).** `recordAccess` counts every access as a
  write, so gets under one read lock beside puts under the write lock were reported, though #807
  settled from the JDK source that a `WeakHashMap` read is a read: its cleanup is serialized among
  readers on the reference queue. The new `recordRead(map, name, thread)` records a `get`,
  `containsKey`, `size` or iteration of a `WeakHashMap` or `IdentityHashMap`; reads alone in a
  round, and reads under a read lock whose writes hold the write lock, are no finding, while an
  unguarded write beside them still is. `recordAccess` keeps its meaning. The detector is fed only
  by hand, so no woven path changes.
- **`SynchronizedNonFinalDetector` decides an owner-less recording from the field's declaration
  (#768).** Recorded with `recordLockObject(lock, fieldId, ownerClass)`, a monitor that changed was
  only ever an undecided note, so a reassigned static lock went unreported. The field `fieldId`
  names on `ownerClass` now decides it: a static non-final field is reported, since a class has
  one value for it, and a final field is not, since its monitors can only be several instances. A
  non-final instance field stays a note, which now names the four-argument call that decides it.
- **`OptimisticReadValidationDetector` can see torn values used after a failed `validate()`
  (#762).** A failed validation closes the read like a successful one, so the retry idiom stays
  silent, but nothing recorded what the caller did next, and using the optimistic values anyway
  went unreported. The new `recordValuesUsed(lock, stamp, thread)` takes the stamp the used values
  were read under: the failed optimistic stamp reports, once per read; the read-lock stamp of a
  re-read, or a stamp that validated, stays silent. A use with no `validate()` at all is still the
  one never-validated finding.
- **`OptimisticReadValidationDetector` judges a use against the latest `validate()` of its stamp
  (#795).** A read that validated was dropped at once, so when a revalidation of the same stamp
  failed after a writer landed, and the caller used the values anyway, nothing was reported. The
  read is now kept with its latest outcome: validate-ok, validate-fail, use reports once, while a
  revalidation that still passes, and a re-read under the read lock after the failure, stay
  silent. A `true` recorded after a `false` for the same stamp now counts as the latest outcome
  and silences a later use; a real `StampedLock` never returns that, since a failed stamp stays
  failed.
- **`OptimisticReadValidationDetector` reports data read after a successful `validate()` and not
  validated again (#809).** Once a stamp validated, further `recordDataAccessed` calls on it were
  dropped, so read x, validate, read y, use went unreported although a writer landing between the
  validate and the read of y leaves x and y torn. A read after a successful validate now awaits a
  `validate()` of its own and, if none follows, is reported like a never-validated read, naming
  only the fields read since the validate. Reading everything before the validate, revalidating
  after each read, and the retry loop falling back to the read lock stay silent; a read whose
  failed validate was already reported for a use is not reported a second time.
- **`OptimisticReadValidationDetector` names the whole torn snapshot in a failed-use finding
  (#815).** A read made on a stamp whose `validate()` had already failed was not recorded, and a
  read after a passing `validate()` dropped the fields read before it, so read x, validate, read y,
  failed revalidation, use named only y, and read x, failed validate, read y, use named only x.
  The finding now names every field read under the stamp: the failure makes the snapshot torn as a
  whole, and re-reading only the later fields under the read lock would still pair them with the
  stale earlier ones. The never-validated finding still names only the reads no `validate()`
  covered, and no verdict changed. Each field is named once and at most eight per read, with the
  rest counted (`, and N more reads`); a stamp read in a loop used to add a name per read.
- **`RaceConditionDetector` and `AtomicityValidator` no longer report correctly ordered code.** A
  hand-off through a concurrent queue or map, volatile-flag publication, a single lock-free writer
  publishing through a volatile, an object published in the same round through
  `ConcurrentHashMap`, and a child ordered by `Thread.start`/`join` were all reported; the model
  above now orders them. The race hotspot line counts writer threads rather than writes and no
  longer prints line `-1`.
- **Lock-aware detectors judge sharing within one invocation round, per owner, in happens-before
  order.** The runner finishes a round before starting the next, but `SelfGuard` counted threads
  over the whole run, so with virtual threads any instance used in two rounds read as shared, and a
  different lock each round read as inconsistent locking. A take out of a woven queue or atomic slot
  now starts a new owner, so a `MessageDigest` pool is not reported, and a latch, `start` or `join`
  that orders two threads excuses them. `AtomicityValidator` and `AtomicNonAtomicUpdateDetector`
  judge their lockset per round too. Concurrent unguarded use still reports.
- **Thread counts beside the round verdict are per round too (#748).** A report printed "accessed
  from N threads" over every thread of the run, which with virtual threads grows with the number of
  rounds; it now counts and names the round the finding came from. `StringBuilderDetector` needs
  two writers in one round, not one writer in each of two rounds; `SharedTimeZoneDetector` names
  the mutators of the round that raced; and `SharedJsonMapperReconfigDetector` judges "used by two
  threads" and "a thread that never used it" within the round of the reconfiguration, so a mapper
  reconfigured in a round where nothing else used it is not reported.
- **`SharedJsonMapperReconfigDetector` reports a reconfiguration recorded before another thread's
  use in the same round (#784).** It judged a reconfiguration by the users recorded so far, so one
  recorded first in its round, before the other workers used the mapper, was never reported, and
  since the per-round change (#748) that held in every round. Inside a run a reconfiguration now
  races with any other thread that uses the mapper in its round, before or after it. A single
  thread that reconfigures and uses its mapper, a use in another round, and configuration before
  the first use outside a run (the documented config-then-publish pattern) stay silent.
- **`SharedJsonMapperReconfigDetector` no longer keeps a record per reconfiguration (#799).** Every
  flagged reconfiguration, and every one waiting for its round's users (#784), was held until the
  report, so a body that reconfigures a mapper on every execution grew the detector by one record
  per call for the whole run. A waiting round is now judged and dropped once a later round
  reconfigures the mapper, and a finding names at most five mutations followed by "and N more"; the
  `mutationCount` attribute still counts every one, while `mutationDescriptions` and the "mutated
  by" threads cover the named ones. What fires is unchanged.
- **`StringBuilderDetector`'s exception finding counts one round's threads (#783).** "N
  exception(s) while N threads used it" counted every thread of the run, so one thread per round,
  each failing alone, read as concurrent access. It now counts the users of the busiest round an
  exception was recorded in, and needs two of them; two threads sharing the builder in one round
  still report, with that round's count.
- **`StringBuilderDetector` needs two writers and unguarded sharing in the same round (#782).**
  Each condition was judged per round, but not in the same one, so a round where one writer raced a
  reader plus a round where two writers held a common lock reported "mutated by 2 threads", a
  finding neither round supports. The sharing verdict is now taken afresh each round and the
  finding latches on the first round that meets both, whose writers are the count printed; a guarded
  round with more writers no longer lends its count. The exception finding now compares each error
  round once it is over, so a round whose users arrived after its exception is counted with them.
- **`HttpClientConcurrencyDetector` keeps one thread-activity line per client (#767).** The lines
  were filed under the client's name, so two clients registered under one name overwrote each
  other's and the report showed only one. Each client object now gets its own line, still printed
  under its name.
- **Seven more detectors keep one activity line per tracked object (#789).** CacheConcurrency,
  ConditionVariable, LockLeak, ResourceLeak, SemaphoreMisuse and StringBuilder tracked each object
  by identity but filed its activity line under the object's name, so two objects sharing a name
  overwrote each other's line. InheritableThreadLocalMisuse keyed its thread count itself by name,
  so two variables sharing a name were counted as one. Each object now gets its own line, still
  printed under its name.
- **`FalseSharingDetector` compares thread sets within one round (#765).** Behind its experimental
  flag it compared each field's threads over the whole run, so with virtual threads two threads on
  one field in one round and two others on the adjacent field in a later round were reported as a
  pair, and one thread per round hammering a field read as a high-contention field. Both findings
  now need their threads in the same round; the same accesses inside one round still report.
- **`FalseSharingDetector` counts its high-contention threshold in contended rounds only (#794).**
  After #765 the field needed two threads in one round, but the access threshold (100 on the field,
  more than 50 from one thread) was still counted over the run, so a platform thread that raced
  once and then worked alone for many rounds crossed it. Only accesses made in a round with more
  than one thread on the field now count. Steady contention every round keeps its verdict, since
  every access in it is contended.
- **`FalseSharingDetector`'s high-contention line gives both thread models the same verdict (#811).**
  Its threshold also needed more than 50 contended accesses from one thread over the run. A pooled
  platform worker reaches that across rounds; a virtual thread lives one round, so under
  `useVirtualThreads = true` it needed them inside one body execution, and the same workload
  reported on platform threads and stayed silent on virtual threads. The threshold now counts the
  field's contended traffic (100 accesses in rounds with more than one thread on it), whichever
  threads made it, since cache-line traffic follows the field's accesses, not a thread's identity.
  User-visible: with the experimental property set, many threads touching a field lightly in
  shared rounds can now report on platform threads too, where no single worker made more than 50.
- **`FalseSharingDetector` no longer reports a field that is only read (#825).** Behind its
  experimental flag its high-contention line counted every access, reads included, and its pair
  line needed only two threads on adjacent fields. Read-only sharing leaves a cache line Shared on
  every core and causes no coherence traffic; only a write invalidates the other copies. The new
  `recordFieldAccess(object, field, type, write)` overload says whether an access wrote the field.
  The high-contention threshold (100) now counts writes made in rounds with more than one thread
  on the field, and a pair needs a write to one of its two fields in the round that put them on
  different threads. The three-argument overload counts as a write, so its callers keep their
  verdict; the report's two headings now say a write was involved.
- **`FalseSharingDetector`'s pair verdict no longer depends on map iteration order (#839).** Behind
  its experimental flag the pair line looked at each pair of adjacent fields once, in the order its
  `ConcurrentHashMap` yielded them, and needed the field it met first to be the one with two or
  more threads in a round. Two threads on one field beside a single thread on its neighbour
  reported or not depending on which field name hashed first, so renaming a field, or a JDK with a
  different map layout, could change the verdict. Each pair is now tried with either field in that
  role, and pairs are taken in field-name order, so the report also names them the same way on
  every run. User-visible: with the experimental property set, such a pair now reports in both
  orders, where before it reported in one.
- **Eight detectors consult the lock context they ignored.** ConcurrentModification (concurrent
  iteration), NonAtomicConcurrentMapUpdate, StatefulLambda, SystemPropertyMutation, VolatileArray and
  VarHandleNonAtomicUpdate reported the `synchronized` twin at VERDICT; they now need no lock common
  to every recorded access. The map detector keys sites by map identity and key equality instead of
  strings, LazyInitRace keys a field by its owner, and SynchronizedNonFinal reports a changing
  monitor only when the owner is recorded or the field's declaration decides it (#768).
- **`StatefulLambdaDetector` judges the lock per captured object** (#769). The lockset was kept per
  lambda, so a lambda mutating two captures, each under its own lock, intersected the two locks to
  nothing and was reported. A capture mutated with no lock, or under a different lock on each
  thread, is still reported.
- **`StatefulLambdaDetector` sees a thread that only reads a capture** (#770). Only a mutation was
  recorded, so a lambda that one thread wrote through while other threads read the capture put one
  thread in the round and was not reported. `recordCapturedRead(lambda, state, thread)` records the
  read, with the lock probe taken on the reading thread: a writer and its readers all under one lock
  are not reported, and a read outside the writer's lock is. Reads with no mutation are not reported.
  `recordExecution` still names no capture and does not count as a read.
- **`StatefulLambdaDetector` documents that unnamed captures share one lockset** (#785). A mutation
  recorded through `recordCapturedMutation(lambda, name, thread)` names no captured object, so it is
  judged against the lambda, and two such captures each under its own lock are still reported. The
  overload's javadoc now says so and points to `recordCapturedMutation(lambda, name, state, thread)`,
  and a test pins both forms. The overload is not deprecated: its replacement is experimental. Used
  alone, the limit only adds findings; mixed with the object-taking overload it could hide one,
  which #800 fixes.
- **`StatefulLambdaDetector` no longer lets an unnamed capture hide a race on a named one** (#800).
  A mutation recorded without its object was judged apart from the named captures, so one object
  recorded with `recordCapturedMutation(lambda, name, state, thread)` under one lock and through the
  object-less overload under another read as two guarded captures and was not reported. An unnamed
  access may be of any capture, so a lambda with one is now judged as one capture, all its
  accesses together: a lambda whose named captures each hold their own lock is reported once it
  also records an unnamed mutation. Unnamed captures cannot be keyed more finely: the object-less
  overload carries no object, and keying by name lets two names for one object hide a race. A test
  now pins that one object under two names is still one capture.
- **Objects are no longer merged by identity hash or by name.** LOCK_ORDER, READ_WRITE_LOCK_FAIRNESS,
  LOCK_DOWNGRADE, LOCK_UPGRADE_DEADLOCK, LAMBDA_LOST_UPDATE, SCOPE_CONFIGURATION_MISUSE,
  OPTIMISTIC_READ_VALIDATION, HTTP_CLIENT and the agent-fed atomicity groups keyed objects by
  `identityHashCode`, so two live objects sharing one merged into a false inversion, upgrade or lost
  update. REENTRANT_LOCK matched a holder by thread name, so one unnamed virtual thread excused
  another's leak. HTTP_CLIENT also reported a reused `HttpRequest` as unanswered and blamed an
  arbitrary client.
- **Per-round state for detectors that counted thread ids across rounds.** SHARED_SECURE_RANDOM,
  HIGH_CONTENTION_ATOMIC, RECORD_MUTABLE_COMPONENT_LEAK, FINAL_FIELD_MUTATION (concurrent mutators),
  LAMBDA_LOST_UPDATE, LAZY_INIT_RACE, STABLE_VALUE_MISUSE, LAZY_CONSTANT_MISUSE and
  LAZY_COLLECTION_MISUSE read `threads = 1` over several rounds as sharing, or a fresh object per
  round under a reused label as "set twice".
- **Detector models that fired on the correct idiom.** Executor-deadlock and future-blocking counted
  waits ever recorded against the pool size and now count waits that overlap (the corpus twin that
  had to declare a pool larger than the whole run is gone). `wait()` on the only monitor held is not
  nested monitor lockout. A failed `StampedLock.validate()` followed by a retry is not a torn read.
  `ThreadLocalRandom.current()` on every thread is correct use. A parallel gatherer with a combiner
  is judged on state identity. ABA needs a stale read held across another thread's A-B-A, not an
  A-B-A history. Constructor safety is judged by the constructing thread's stack.
- **Agent events keep the round that produced them** even when the drain runs past the 1 s flush
  budget; they were paired with the next round.
- **Docs.** A detector flag set to `false` does not opt out under the default `detectAll = true`;
  only `excludes` does. The stale `DetectorType` constant count in the architecture docs is gone and
  `DetectorCatalogCoverageTest` now catches that wording.
- **`AtomicityValidator` no longer reports a volatile that one thread writes and others read.** One
  writer's read-then-write cannot lose an update and volatile reads are not data races;
  `RaceConditionDetector` already agreed. Two writers still report.
- **`AtomicityValidator` judges double-checked locking per round (#749).** The safe-publication
  excuse intersected write locks over the whole run, so a correct lazy initialiser that took a
  different lock in each round was reported. Each round's own writes now decide once the run-wide
  set is empty; two writes under two locks inside one round still report.
- **`AtomicityValidator` judges the confirmed-hint excuse per round (#781).** An unlocked read
  re-read under the write lock (#311) was checked against write locks intersected over the whole
  run, so the idiom with a different lock in each round was reported. Once that set is empty, each
  round's reads are judged against that round's write locks; two write locks in one round still
  report.
- **A poll out of a plain `ArrayDeque` is a hand-off only under a lock the offer shared (#751).**
  With the agent, every `Queue` take was a hand-off, so an object passed through a plain deque was
  excused as exclusive to its taker, and the idiom lane's unguarded twin reported
  `AtomicityValidator` in some runs only. A take out of an unsynchronized `java.util` collection
  (`ArrayDeque`, `LinkedList`, `PriorityQueue`) now opens no generation when the matching offer and
  the take held no lock in common, a side with no lock sharing none: the unguarded deque, one
  guarded on one side only, and one guarded by two different locks are reported. That reads an
  empty lockset as unguarded, which needs every monitor the pool holds to be visible, so the
  `synchronized`-method monitor now reaches the queue hooks (below, #796), and in any other
  instance method but a constructor the weaver passes `this`, which counts when held: a
  `synchronized` method that polls or offers through a private helper stays silent. A pool whose
  lock is a `synchronized` method of another object up the stack is reported. Concurrent queues,
  synchronized wrappers, JCTools queues and reference slots are unchanged. The idiom lane's
  `idiom_blockingQueue_handsOffThroughAPlainDeque` twin now pins `AtomicityValidator`.
- **A queue offer or take inside a `synchronized` method now carries the method's monitor (#796).**
  The monitor comes from the access flag, with no instruction to weave, so the collection hooks
  never saw it and a plain-deque hand-off inside a `synchronized` method read as holding no lock.
  With `collections=true` the weaver now loads it (`this`, or the class for a `static` method) and
  calls a variant of each queue offer and take hook that takes it, as it already did for
  `Thread.sleep`; it joins the locks the event carries. A give-back in a `synchronized` method and
  a borrow under an unrelated lock are now reported by `AtomicityValidator`, and a
  `synchronized`-method pool matches a `synchronized (this)` block on the other side.
- **A validated `StampedLock` optimistic read is a read under the lock (#740).** The agent wove
  the stamped acquisitions but not `tryOptimisticRead()`/`validate(long)`, so reads between them
  looked unguarded, and `AtomicityValidator` reported the class javadoc's own `Point` in runs where
  no validation failed and was silent in runs where one did. With `collections=true` both calls are
  now woven and publish the speculation's start and result to the telemetry stream; the bridge
  holds that thread's reads until the answer, records them under the lock in shared mode when
  `validate` held, drops them when it failed, and records them as plain reads when nothing
  validated them before the thread's next speculation, its next write or the end of the round.
  `TelemetryEventBuffer.DrainCallback.onFlush()` is new for that last case. The idiom lane gains
  the pair: the validated read stays silent, a read used without `validate` fires.
- **`AtomicityValidator.recordFieldAccessOn` keeps two objects apart (#750).** Owner-aware accesses
  were grouped by field name alone, so two objects that each stayed on one thread merged into one
  history and read as a field shared by two threads. They are now grouped by the owner they name;
  two threads on one object with no lock still report.
- **`IssueDeduplicator` no longer prints line `-1` (#744).** `IssueGroup.formatDetailed` printed
  `(line -1)` and `formatBrief` printed `location:-1` for any event whose site was not captured;
  both now omit the line when it is unknown, as `RaceConditionDetector` already did.
- **`Phase1DetectorSet.printReports` hands listeners the structured severity (#775).** It was the
  last caller that let the listener registry read severity from the report text, so a report whose
  structured findings said one severity and whose text marked another reached the JSON and SARIF
  output with the text's, where the `failOn` gate and the runner's own listener calls use the
  structured one. It now passes the same severity the runner does. Two of the seven detectors in the set, `RaceConditionDetector`
  and `AtomicityValidator`, keep structured findings since #774, at the severity their text already
  resolved to, so their output is unchanged.

- **With the agent, `DaemonThreadHygieneDetector` judges a thread the test body constructs, and
  `ThreadFactoryDetector` judges a factory that never decides (#731).** Both read
  `Thread.isDaemon()`, which on the runner's daemon workers (#479) is true for every thread a body
  creates, whether or not anybody called `setDaemon(true)`. Attached with `collections=true`, the
  agent now weaves `Thread.start()` and `Thread.setDaemon(boolean)` into `AgentThreadHooks`: a
  thread a woven call site starts is reported while alive unless a woven `setDaemon(true)` was seen
  on it, and a factory's daemon thread is reported as "daemon only by inheritance" when none was.
  The runner stops announcing `runner.detector.inert` for the daemon detector once the weave is
  installed. Without the agent nothing changes. A builder's `daemon(true)` and a decision made in
  a class outside `includes=` are handled since #737 (see its entry under Fixed).
  `DaemonThreadHygieneDetector` moves from recording-only to agent-fed, with corpus agent pairs
  since #736.

- **`DaemonThreadHygieneDetector` stopped being able to see a thread a test body creates, and
  said nothing about it (#730).** A thread inherits the daemon flag of the thread that created
  it. When the runner's platform workers became daemon threads so that a deadlocked worker could
  not hold the JVM open (#479), every `new Thread(...)` constructed inside a test body became
  daemon in both thread modes, and this detector skips exactly those. `useVirtualThreads = false`
  was the documented way round it, from #352, and stopped working; `examples/46-daemon-thread`
  passed silently when enabled for a fortnight. The runner's one-shot `runner.detector.inert`
  announcement was conditioned on `useVirtualThreads`, so the configuration the docs recommended
  was the one that got no warning. It now fires whenever the detector is enabled, names the
  workers rather than the thread mode, and points at what can still be judged: a thread whose
  `ThreadFactory` sets the flag itself, such as anything from `Executors.defaultThreadFactory()`
  or a JDK thread pool, and a thread created outside the body and recorded from inside it. The
  javadoc, the `detectDaemonThreadHygiene` attribute, the diagnostics table and the catalog entry
  say the same, the example demonstrates through a factory, and
  `DaemonThreadHygieneObservabilityTest` pins both directions through the real runner. What
  remains, a bare `new Thread` in a body that can never be judged and the same blind spot in one
  `ThreadFactoryDetector` branch, is #731.

- **The IntelliJ plugin builds again, and stops losing findings.** Three defects, none of which a
  workflow could have reported because no workflow builds `intellij-plugin/`. Its Gradle 8.13
  wrapper could not start on JDK 26, where `./gradlew buildPlugin` failed with
  the whole message being `26`; the wrapper is now 9.7.1 like the root build, with
  `org.jetbrains.intellij.platform` 2.19.0 and an explicit `junit-platform-launcher`, both of
  which Gradle 9 requires. `JsonReportParser` split the findings array by counting braces without
  tracking strings, so a report text holding one unbalanced `{` dropped that finding and every
  later one, and a `}` truncated it; it also printed the `\u00XX` escapes `JsonReportListener`
  writes for control characters as literal text. And the Refresh button the README describes did
  not exist: the action was only in the Tools menu, and is now also in the tool window title bar.
  The `.intellijPlatform/` cache, which every build rewrote, is no longer tracked.

## [1.12.2] - 2026-09-21

### Added

- **The agent weaves `Object.wait`, `notify` and `notifyAll`, so `MissedSignalDetector` works on
  code that records nothing (#694).** With `collections=true` the three calls are substituted in
  the included classes and recorded by `AgentMonitorHooks` while the monitor is held, so the waiter
  set a notify is judged against is the threads really inside `wait()`. The weaver also inserts a
  call to `loopBackEdge()` in front of every backward jump that comes back over a woven wait: a
  wait whose thread reaches it after waking, in the same round, is a `while (!ready)` loop's and is
  never reported, and a wait with no such jump is judged like `recordWait(monitor, false)`. The
  inserted call takes and returns nothing, so it adds no branch and no frame. A wait the body
  recorded itself is not observed a second time, and a recorded notify is not counted twice, so
  existing `recordWait`/`recordPredicateCheck` users see no change. `MISSED_SIGNAL` moves to the
  agent-fed table (19 agent-fed detectors, 124 recording-only) and gains the corpus agent pair
  `agent_wait_behindAnIf` / `agent_wait_insideAPredicateLoop`. It stays `PROMPT`: its inputs on
  the recording path are still the body's own record.

- **`MissedSignalDetector.recordLoopStart(Object)` and `recordLoopEnd(Object)` mark a `while (!ready)` loop around waits on a monitor (#669).** Once a monitor has a marked loop, an undeclared wait inside one is guarded and a wait outside every mark is judged unguarded, so `if (!ready) wait()` followed later by a check that finds `ready` true, and two consecutive `if (!ready) wait()` blocks, are reported where the marked loop stays silent. Monitors nobody marks keep the `recordPredicateCheck` reading.

### Changed

- **The corpus pairs `ATOMICITY_VIOLATIONS` through the real JCTools queue (#692).**
  `agent_jctoolsHandOff_offererWritesAfterTheOffer` and its silent twin use netty's shaded
  `MpscArrayQueue`, which `netty-buffer` already brings, so no dependency was added. The woven
  `offer` and `poll` are in the test body, so the pair is kept out of the library-exclusion lane
  and out of `LibraryReach` by `Corpus.BODY_CALL_SITE_ROWS`: that lane requires a library row to go
  silent when its library is not woven, and a hand-off is what makes a row silent. With the
  weaver's `MessagePassingQueue` match disabled the silent twin fires. The pair is recorded in
  `PairEvidence.HELD_ON_MODEL`, not promoted.

### Fixed

- **A loop around a `wait()` is recognised across methods, and a `do`/`while` around one no
  longer reads as a loop (#707).** The back-edge mark #694 added was decided one method at a
  time, as a single `MethodVisitor` pass allows, so `while (!done) { awaitOnce(); }` had no
  backward jump in the method that waits and a correct bounded poll written that way was
  reported, while `do { wait(); } while (!ready)`, which does enter `wait` before it reads the
  predicate, had one and stayed silent. The monitor wrapper now buffers a class and resolves
  which of its methods reach a `wait`, directly or through each other, before it emits any of
  it, so the loop may be in the caller. A helper in another class is recognised when that class
  was woven first. A backward jump marks a loop only when it is an unconditional `goto` and
  something is read between the loop's head and the wait, so `do`/`while` and a loop closed by
  `continue` are both reported. `MissedSignalBackEdgeWeavingTest` reads the marks off the woven
  bytecode, one method per shape, including one no fixture can run.

- **The ownership model sees elements that enter or leave a queue through the `Deque` forms,
  `addAll`, `remove()`, `remove(Object)` and `removeIf` (#692).** #664 wove `offer`, `add`, `put`,
  `poll`, `take` and `drainTo`. An element that went in through `Deque.offerFirst`, `offerLast`,
  `addFirst`, `addLast`, `push` or `Collection.addAll` had no recorded offer, so every thread got
  the #557 excuse; one that came out through `Queue.remove()`, `remove(Object)` or the `Deque`
  `pollFirst`/`pollLast`/`removeFirst`/`removeLast`/`pop` was never a take, so the offerer's own
  late write after such a hand-off was reported as a race. All of these are now table entries in
  `CollectionAccessWeaver` with hooks that publish the offer before the call and the take after
  it, and `removeIf` on a queue drops the queue's recorded offers the way `drainTo` does. So are
  the forms only `BlockingDeque` declares: `putFirst`, `putLast`, `takeFirst`, `takeLast` and the
  timed `offerFirst`, `offerLast`, `pollFirst` and `pollLast`. The same
  hooks record the call for `SharedCollectionDetector`, which did not see these methods either.
  Still open in #692: removal through an iterator.

- **A reference slot is its own container, not its holder (#692).** An offer through an
  `AtomicReferenceFieldUpdater`, a `VarHandle` (instance field, static field or array element), or
  an `AtomicReferenceArray` named the receiver or the array as its container, so two reference
  fields of one object, or two elements of one array, read as one. An object offered into one slot,
  moved by code the agent does not see, and taken out of the sibling then matched the first offer,
  and its offerer was named the owner of a hand-off it was not part of. The container is now the
  holder combined with the updater, the handle or the index, which both ends have in hand. A slot
  reached through two different handles reads as two containers, which can only lose a match and
  fall back to the #557 excuse. Static-field `VarHandle` operations key on the handle, and
  array-element operations key on the array and element index.

- **Reports name the version of the jar that wrote them (#703).** `JsonReportListener` wrote
  `"asyncTestVersion": "1.6.0"` from a literal while the library was at 1.12.1, and the SARIF
  tool version read `unknown` from every released jar, because the jar manifest carried no
  `Implementation-Version`. The Maven and Gradle builds now both write it, and both reports read
  it from there. Run from unpackaged classes (the library's own tests) the value is `unknown`.

- **`CyclicBarrierDetector` sees a broken barrier reused across rounds on virtual threads (#693).**
  With `useVirtualThreads = true` every body execution runs on a fresh virtual thread, so "the same
  party came back" could never be true of a thread and a barrier left broken from one round to the
  next was not reported. On a virtual thread the party is now the runner's worker slot, the
  worker's index within its round, which does come back. The runner hands it over through a new
  `AsyncTestContext.install(ctx, workerSlot)`, and `uninstall()` clears it under the same
  ThreadLocal symmetry rule as the context. Platform-thread runs keep thread-id parties, so what
  they report does not change, and reuse across rounds on fresh platform threads is still missed.

- **The agent opens `java.util.concurrent.atomic` only to the library copy that reads it (#668).**
  With `fields=true` it used to open the package to the unnamed module of every woven class's
  loader and of each ancestor. It now resolves `TelemetryRegistry` through each woven loader, as
  the woven call sites do, and opens the package to that class's module alone, so an isolated test
  classloader that only delegates to the library is no longer opened. The same lookup finds a
  library copy in a sibling loader outside the woven chain (OSGi-style) and one in a named module on
  a module path, so pre-attach updaters resolve there too instead of being reported. A loader that
  cannot resolve the library opens nothing. `JdkUpdaterShapeCanaryTest` fails the build when a JDK
  changes the updater implementation's `tclass`/`offset` fields or constructor.

- **The remaining spinlock release forms are observed (#667).** `setPlain`, `setOpaque` and
  `setRelease` on `AtomicInteger` and `AtomicBoolean`; `getAndUpdate`, `updateAndGet`,
  `getAndAccumulate` and `accumulateAndGet` on `AtomicInteger` and `AtomicIntegerFieldUpdater`
  (the two `getAnd` forms read the flag after the call, since the new value is not on the stack);
  the deprecated `weakCompareAndSet` and the `Acquire`/`Release` swaps on both atomics; and on an
  `int` `VarHandle` the `Acquire`/`Release` variants of `getAndSet`, `getAndAdd`,
  `compareAndExchange` and the weak swaps, plus all nine `getAndBitwise` forms. Each is a
  substituted static hook with the call's own stack shape. A holder releasing through one of
  them between a contender's flag check and its swap no longer passes re-confirmation until the
  contender declares. Still unobserved, by design: `Unsafe`, JNI, reflection, subclass-typed call
  sites, `VarHandle` call sites with an `Object` or `long` result, and unwoven code.

- **Reference-slot and JCTools hand-offs name their owner (#664).** With `fields=true`, `set`,
  `lazySet`, `setRelease` and `compareAndSet` on `AtomicReference`, `AtomicReferenceFieldUpdater`,
  `AtomicReferenceArray` and an instance-field `VarHandle` publish an offer with the slot as
  container, `getAndSet` on them publishes its take with the same container, and JCTools
  `MessagePassingQueue` `offer`/`relaxedOffer`/`poll`/`relaxedPoll` do the same with the queue. A
  take-first generation through these paths now names its offerer, so an alias write there fires
  where every thread used to be excused. With `collections=true`, `BlockingQueue.take` reports a
  take and both `drainTo` forms drop the offers recorded into the drained queue, which closes the
  over-report where a stale offer named the wrong owner after an element was taken or drained and
  put back through an unwoven call. Still excused: elements that entered through unwoven methods
  (`addAll`, `offerFirst`, `push`, code outside `includes`), removals not reported as a take, and
  `VarHandle` takes from a static field or an array element. JCTools is matched by name and tested
  against a stand-in interface; no corpus row runs the real netty or JCTools queue yet.

- **`CyclicBarrierDetector` reports reuse only when a party comes back to a barrier it already saw broken, with no `reset()` in between (#665).** One arrival that hits a break, such as a late party that catches `BrokenBarrierException` and drops a barrier broken to cancel it, is now silent; a reset is recorded with `recordReset` or observed when a later arrival finds the barrier whole. **Behaviour change:** a body that records a single arrival or await at a broken barrier no longer gets the reuse finding. `CYCLIC_BARRIER` is promoted to `TrustTier.VERDICT` on a new corpus silent twin for cancellation without a reset, so a build gated on `minTrust = VERDICT` now fails on its findings.

- **`ConditionVariableDetector` reports only a thread the lock shows parked while its registered predicate holds (#666).** A thread parked on a condition registered with its lock but no predicate, a recorded await with no exit on a condition registered without its lock, an await abandoned in an earlier round, and a missing signal (`recordAwaitExit(..., false)` with no `recordSignal`) are now notes in the report. **Behaviour change:** register with `registerCondition(lock, condition, ready, name)` to keep a stuck-waiter finding. `CONDITION_VARIABLES` is promoted to `TrustTier.VERDICT` on its existing predicate pair, so a build gated on `minTrust = VERDICT` now fails on its findings.

## [1.12.1] - 2026-09-17

### Fixed

- **Spinlock releases through value-returning calls are observed (#658, #621).** `getAndSet`,
  `getAndAdd`, `addAndGet`, `getAndDecrement`, `decrementAndGet`, `compareAndExchange` and the weak
  swaps on `VarHandle`, `AtomicIntegerFieldUpdater`, `AtomicInteger` and `AtomicBoolean` are now
  woven as releases, so a holder that releases between a contender's flag check and its swap no
  longer reads as guarded until the contender declares. Releases the weaver still does not see
  (`getAndUpdate`/`updateAndGet`, `setPlain`/`setRelease`, `VarHandle` acquire/release variants,
  `Unsafe`, reflection) are listed in the `SpinLocks` javadoc.

- **A pre-attach `AtomicIntegerFieldUpdater` is resolved from its own target (#659).** The updater's
  target class and field offset are read from the JDK implementation at the woven call site, in
  whichever library copy the woven class's loader reaches, so resolution works under isolated
  classloaders and never names the wrong flag for an updater made in an unscanned or JDK class.
  With `fields=true` the agent opens `java.util.concurrent.atomic` to the unnamed modules of woven
  classes' loaders and their ancestors. This replaces #619's weave-time hierarchy records; if the
  target cannot be read the updater stays unresolved and accesses are reported, not excused.

- **`AtomicityValidator` names the offerer as owner of a take-first generation (#630).** When a queue
  `poll` is the first recorded event for an object, the thread that offered it to that same queue
  (now published by the queue offer hooks) is generation 0's owner, so an alias write in that
  generation fires while the offerer's own late write stays silent. Takes from reference
  `getAndSet` slots and JCTools queues still excuse every thread, because their offer is not
  observed.

- **`MissedSignalDetector` takes only the waiter's next call for a loop re-test (#656).** A wait
  recorded without `guarded` is confirmed as a loop's only by its thread's next calls on the
  condition in the same round: a satisfied check right after the wakeup, or an unsatisfied check
  followed by another wait. `if (!ready) wait()` followed later by an unrelated check is reported
  again, and the `satisfied` argument of `recordPredicateCheck` is now used. Woken waits that can no
  longer be confirmed are folded into a count, so memory no longer grows with every wait.

- **`ConditionVariableDetector` no longer reports a signalled waiter queued on the lock as stuck (#657).**
  With a predicate registered, a thread parked while `ready` holds is now a note rather than a stuck waiter
  when other threads are queued on the lock at analysis: a waiter woken by `signal()` may still be queued to
  re-acquire the lock, and a `tryLock()` that barged in ahead of it saw the remaining consumers parked while
  the item was not yet taken. Unrelated contention on the lock gives the same note, which says so.

- **`CyclicBarrierDetector` treats a recorded `reset()` as recovery (#662).** A party that arrives at
  a broken barrier, catches `BrokenBarrierException` and resets it no longer draws the reuse
  finding; reuse with no reset after it still fires.

- **Corpus: firing rows pin their severity, and new twins for two synchronizers (#660, #661, #662).**
  Every MUST_FIRE row in the recording and agent-pair lanes pins its expected severity, lane reports
  print observed severities, and `CorpusGates.everyFiringRowPinsItsSeverity` rejects an unpinned
  firing row. `CYCLIC_BARRIER` gains a handled-break silent twin and a stranded-party pair (#631);
  `CONDITION_VARIABLES` gains an idle-consumer twin on the predicate registration. Both stay
  `PROMPT`; `PairEvidence.HELD_ON_MODEL` records why.

- **`MissedSignalDetector` observes predicate re-checks via `recordPredicateCheck` (#635).**
  Guardedness previously required the caller to declare `guarded = true|false` at `recordWait()`.
  New `recordPredicateCheck(Object monitor, boolean satisfied)` and
  `recordPredicateCheck(String conditionName, boolean satisfied)` (`@since 1.12.1`) allow
  observing a predicate re-evaluation occurring after wait wakeup, marking the completed wait
  as predicate-guarded and silencing false-positive missed signal reports. The corpus recording lane
  MUST_FIRE row no longer declares its wait unguarded. A check confirms only the thread's latest
  wait, in the invocation round that wait woke up in, and never a wait recorded with an explicit
  `guarded` flag: as first merged, a pooled worker's `if (!ready)` test in the next round marked
  the previous round's unsignalled `if`-wait guarded and hid the lost signal, and a check after
  `recordWait(monitor, false)` overrode the caller. The `satisfied` argument is not used in the
  decision.

- **`ConditionVariableDetector` distinguishes stranded condition waiters from idle consumers via waiter predicates (#643).**
  A thread parked on a condition at analysis was previously reported as a stuck waiter even if it was legitimately
  awaiting work. New `registerCondition` overloads accept a `BooleanSupplier ready` predicate evaluated under lock
  with `tryLock()`. When parked threads exist and the predicate is false, the waiter is recorded as an idle consumer
  in unconfirmed waits rather than failing the run; when the predicate is true or unspecified, parked threads are
  reported as stuck waiters. A predicate that throws leaves the parked threads unconfirmed and names the exception;
  as first merged it was swallowed and read as an idle consumer, silencing the run.

- **`CyclicBarrierDetector` reports barriers left a party short with untimed waiters parked (#631).**
  A barrier that never tripped because a party never arrived previously resulted in a round timeout
  without naming the barrier or indicating that it was left short. New `markRoundTimedOut()` on
  `CyclicBarrierDetector`, called by `AsyncTestContext` before worker cancellation, records the
  barriers left a party short before runner cancellation interrupts their waiters, and `analyze()`
  applies the same check at quiescent analysis. The timeout error message now names
  `CyclicBarrierDetector` and surfaces the stranded barrier, the number of waiting parties, and the
  short count. A party counts as parked only when a thread that recorded an arrival or await on
  the barrier is in an untimed `await()` there, read from the thread's state and stack rather than
  from `getNumberWaiting()`: as first merged, that call took the barrier's lock on the runner
  thread, so a barrier action blocked while holding it hung the round timeout instead of failing
  it, and timed awaits and threads that recorded nothing were counted as stranded.

- **`AtomicityValidator` withdraws exclusivity from closed ownership generations when touched by an alias (#630).**
  An ownership generation that a later take closed previously retained take-granted exclusivity even
  if another thread touched the receiver through an alias inside that generation. `AtomicityValidator`
  now tracks the taker thread for each generation and distinguishes alias accesses from late-published
  handoff accesses by the previous owner: an access by a thread that was neither the generation's
  taker nor the previous owner withdraws the taker's exclusivity for that generation, exposing races
  between the taker and the alias while preserving silence for clean object handoffs. Generation 0's
  owner is recorded only when an access first creates the receiver's state, and an unknown previous
  owner excuses the access (#557): as first merged, a take recorded before any access made the taker
  generation 0's owner, so the offerer's write draining after the take was reported on a clean
  handoff. `reset()` now also forgets the generation takers.

- **Spinlock re-confirmation revokes a stale holder before another thread's won swap lands (#621).**
  A thread that released a spinlock flag through an unobserved call (such as `getAndSet(0)`)
  remained listed as the lock holder until another thread won a substituted compare-and-swap and
  recorded itself as holder. Between that swap and the holder write, the flag read locked and the
  holder still named the previous thread, excusing accesses in that gap. The holder is now a fresh
  stamp object per observed won acquire; a contender reads the stamp, then the flag, and only when
  the flag is free clears that exact stamp before its swap, so a stale holder is revoked and a
  holder that won after the contender looked is not. As first merged, the revocation was
  check-then-clear and could revoke a live holder (correct spinlock code reported as a race; 178 of
  300 amplified `SpinLockWeavingTest` repetitions failed), and the later workaround moved the
  bookkeeping after the swap, reopening the gap. The `SpinLocksTest` seam now pauses right after
  the swap lands. One narrow window remains: an unobserved release landing between a contender's
  flag check and its swap.

- **`AsyncTestAgent` resolves `AtomicIntegerFieldUpdater` spinlock fields whose updater was bound before attach (#619).**
  When a class containing an `AtomicIntegerFieldUpdater` initializes before the agent attaches, its type
  initializer `<clinit>` executes prior to bytecode weaving, so `atomicUpdaterBound` never runs for that
  instance. On retransformation, the updater's field binding is now captured at weave time via
  `AtomicFieldRegistry.recordIntUpdater` and registered in `SpinLocks.recordUpdaterField`. When a CAS or
  release is subsequently encountered for an updater with no instance binding, `SpinLocks.fieldOf(updater, receiver)`
  resolves the target field from the receiver class hierarchy when exactly one field updater is bound for it,
  and only when every non-JDK class in that hierarchy was scanned by the weaver and none makes an updater
  the weaver cannot read. As first merged, an updater bound in an unwoven superclass resolved to the
  subclass's recorded field, declaring a lock on the wrong flag that could excuse a race.

- **The remaining twenty-one unreviewed PROMPT corpus pairs were read and held back on their detector's model (#571).**
  `ASYNC_PIPELINE`, `COMPLETABLEFUTURE_CHAIN`, `CONSTRUCTOR_SAFETY`, `COPY_ON_WRITE_COLLECTIONS`,
  `FINAL_FIELD_MUTATION`, `FLOW_PUBLISHER_CONCURRENCY`, `FORK_JOIN_POOL`, `HTTP_CLIENT`,
  `INHERITABLE_THREAD_LOCAL`, `LAZY_CONSTANT_MISUSE`, `LOCK_CONTENTION`, `PARALLEL_STREAMS`,
  `SCOPED_VALUE`, `STABLE_VALUE_MISUSE`, `STRUCTURED_CONCURRENCY`, `STRUCTURED_TASK_SCOPE_MISUSE`,
  `SYNCHRONIZERS`, `THREAD_POOL`, `VIRTUAL_THREAD_CONTEXT_LEAKS`, `WAIT_TIMEOUT` and
  `WEAK_REFERENCE_RACE` were read against both corpus bodies in `CorpusRecordingLaneTest` and the
  underlying detectors. Each detector relies on caller-asserted record methods without bytecode or
  object introspection, on synthetic string identifiers rather than JVM construct state, or on
  arbitrary contention/write heuristics on types thread-safe by contract. `PairEvidence.HELD_ON_MODEL`
  records the model limitation and what is required to re-evaluate each pair, bringing the unreviewed
  backlog in `docs/analysis/corpus-eval-future-improvements.md` from 21 down to 0, verified by
  `EveryEligiblePairIsPromotedOrExplainedTest`.

- **`ConditionVariableDetector` reads stuck waiters from the lock, and keeps an abandoned await
  in its own round (#592, #593).** A stuck waiter was any recorded await with no recorded exit, so
  a body that recorded an await and then threw, or found its predicate true and never called
  `await()`, was reported, and a thread parked on the condition by an await nobody recorded was
  not. New `registerCondition(ReentrantLock, Condition, String)` and
  `registerCondition(ReentrantReadWriteLock, Condition, String)` overloads hand the detector the
  lock that created the condition; at analysis it takes the lock with `tryLock()` and reads
  `getWaitQueueLength(condition)`, and that count is the finding. A recorded await the lock does
  not show parked is a note, and a lock held by another thread at analysis, or one that did not
  create the condition, is not read and reports nothing. A condition registered alone keeps the
  recorded model. Separately, an await a pooled platform worker recorded in one round and never
  exited was merged into the same thread's await in the next round, so the abandoned wait
  vanished and a signal owed to it credited the new await. A new `markInvocationStart()`, wired
  from `AsyncTestContext.markInvocationStart`, stamps each await with its round: an await from an
  earlier round replaced by a new one is counted as abandoned and the new await starts with no
  wakeup owed, while a `while` loop that awaits again inside one round, and a waiter parked across
  a boundary, are unchanged. The boundary does not clear open awaits, because a consumer the body
  started on a thread of its own may wait through it. `ConditionVariableDetectorLockAndRoundsTest`
  pins eleven cases, seven of them red against stubs of the new methods that kept the old model;
  `DetectorAccuracyEvalTest` gains the lock-registered pair and
  `ConcurrencyRunnerInvocationEpochBindingTest` the cross-round pair through the real runner,
  which goes red with the `AsyncTestContext` call removed.

- **`ExchangerDetector` closes an exchange only with an end from the thread that started it, and
  not with the runner's own timeout interrupt (#597, #598).** Since #585 the finding is an exchange
  started and never ended, but the counts were per exchanger: a completion recorded by a thread that
  never recorded starting offset a different thread's orphan, and the orphan went unreported. Open
  exchanges are now kept per exchanger and per thread, an end closes only one of its own thread's
  starts, and an unmatched end is printed as context. Separately, an untimed orphan inside an
  `@AsyncTest` holds its round until `timeoutMs`, and the runner then interrupts the workers; a body
  that caught that interrupt and recorded it closed its own orphan, so the timeout said no detector
  had a finding. The runner now calls `AsyncTestContext.markRoundTimedOut()` before cancelling the
  workers of a timed-out round, and an interrupt recorded after it leaves the exchange open. An
  interrupt the body sends itself on a round that did not time out still ends the exchange.
  `ExchangerOrphanMatchingTest` pins both boundaries in both directions (three of its six cases red
  before the change), and `ExchangerOrphanRunTest` adds the runner pair: an orphan whose body
  records the runner's interrupt is still named by the timeout (red before), and a body that
  interrupts itself and handles it passes a `failOn = LOW` gate.

- **`MissedSignalDetector` can be told whether a wait is predicate-guarded (#599).** The
  recording calls could not see the predicate, so two shapes were decided wrongly. A consumer
  polling `while (queue.isEmpty()) lock.wait(100)` after the last producer's notify found nobody
  waiting timed out by design and was reported CRITICAL; and because only the notify just before a
  wait was consulted, a lost notify followed by one consumed by another waiter hid a later
  unguarded wait. The new `recordWait(Object monitor, boolean guarded)` (`@since 1.12.1`) lets the
  caller say: a guarded wait is never reported, since its loop re-tests the state a lost notify
  would have changed, and an unguarded wait is judged against every notify lost before it. The
  existing `recordWait(Object)` and `recordWait(String)` do not say and keep the #586 rule.
  `MissedSignalPredicateTest` pins four cases on real monitors, three of them red against the
  #586 rule, and a fifth pinning that the forms that do not say keep both of that rule's
  boundaries. Example 58, the Phase02 consumer fixture and the corpus MUST_FIRE row now record
  their unguarded wait with `recordWait(monitor, false)`; the corpus pair stays held, because
  guardedness is still the body's declaration.

- **`PhaserDetector` sees a phase stalled by a party that never arrived, with no timeout recorded (#602).**
  Since #587 a stall was reported only when the body recorded a timed wait that expired on a phase
  still current at analysis. A registered party that never arrived while every other party sat in
  an untimed `arriveAndAwaitAdvance()` recorded nothing, so the report did not name the phaser and
  only the run's own timeout reported the stranded threads. New `recordAwaitAdvanceStarted(phaser)`
  and `recordAwaitAdvanceReturned(phaser, phase)` bracket the call per phaser and thread; a wait
  that never returned is a stall when, at analysis, its phase is still current, a party has not
  arrived and its thread is still parked inside `Phaser`. The last check keeps a start whose call
  threw, and a pooled thread that moved on, silent. Registrations left behind with nobody waiting
  are not a stall. `PhaserStalledPhaseTest` pins five cases on real phasers, the firing one red
  before the change, and `DetectorAccuracyEvalTest` gains the early-return pair: a party that
  returns without arriving fires, the twin that arrives in `finally` stays silent.

- **`ReentrantLockDetector` judges a held lock by where its holder is, and starvation by what the
  lock showed (#608, #609).** A lock held at analysis was reported whoever held it, so a thread the
  body started that was still working under the lock read as a leak. The holder is now named by the
  lock and looked up among the threads that recorded against it and the live platform threads: the
  hold is reported when no thread of that name is alive or every one that is sits idle in a pool
  (`ThreadPoolExecutor.getTask`, `ForkJoinPool.awaitWork`), and a holder still working is printed as
  context. `recordStarvation(threadName, waitMs)` made any positive wait a finding. The new
  `recordStarvation(lock, threadName, waitMs)` is a finding only when another thread recorded
  acquiring the lock twice while the waiter stayed queued (`hasQueuedThread`), which is barging; a
  fair lock taken through `lock()` cannot do that. The lock-less overload and an uncorroborated wait
  are context, since a wait's length is not evidence (#575). `ReentrantLockOwnerAndStarvationTest`
  pins seven cases on real locks, four of them red before the change, and `DetectorAccuracyEvalTest`
  gains the still-working twin. Known boundary: a body-started virtual thread that never recorded
  against the lock is not enumerable, so its hold is still treated as finished.

- **`WakeupDetector` lets a deadline loop record that it gave up (#607).** Since #590 the finding
  is a `wait()` that returned with no notify accounting for it, after which the same thread did
  not wait again. A timed wait whose caller gives up once its deadline passes records exactly that
  sequence, so correct code was reported. The new `recordGaveUp(Object monitor)` (`@since 1.12.1`)
  is recorded on the give-up branch and closes that thread's pending return on the monitor without
  a finding; it is kept as context in the report. It is the branch, not a `timedOut` flag on
  `recordWaitExit`, because a timeout alone does not say what the thread did next: an `if` guard
  that times out and proceeds is the defect itself. A give-up closes only its own thread's return
  on its own monitor, in its own round, and nothing recorded later. `WakeupDetectorDeadlineTest`
  pins six cases, two of them red against a no-op stub, and `DetectorAccuracyEvalTest` gains the
  deadline-loop true negative. Existing callers see no change.

- **`TimerDetector` sees tasks that fell due together, and fixed-delay repetitions (#614, #615).**
  Since #575 a task was starved only when its `scheduledExecutionTime()` fell strictly inside
  another task's recorded run, so two tasks due at the same instant never reported: the timer runs
  one first, and the second one's due time is at or before that run's start however long it takes.
  Eight reminders scheduled with delay 0, each taking 150 ms, serialised for over a second in
  silence. A task is now starved when a different task's run held the thread for a whole clock tick
  at or after the instant it fell due, which is the existing rule when the due time is inside the
  run and covers the co-due case when it is not; two short co-due tasks that finish inside the tick
  they started in stay silent, and no duration threshold is involved. A fixed-delay repetition
  (`schedule(task, delay, period)`) reports the instant the timer picked it from
  `scheduledExecutionTime()`, not when it fell due, so it was never seen waiting; the new
  `recordFixedDelayTaskRun(timer, name, task, periodMs, taskName)` counts its due time from the
  previous pick plus the period. `TimerStarvationGapsTest` pins both directions on real timers,
  including the JDK premise that a waited fixed-delay execution reports its pick; the co-due and
  fixed-delay firing cases were red before the change. The TIMER corpus pair gains its starvation
  twin (#616): `recorded_timer_taskStarvedBehindAnother` must fire and
  `recorded_timer_slowTaskWithNothingDueBehindIt` must stay silent, with the same records on both
  sides. The pair stays held, now on the off-thread exception alone.

- **`ConditionVariableDetector` pairs each await with the signals that could have woken it (#583).**
  It decided missing signals on run-wide counts (`awaitCount > 0 && totalSignals == 0`), so one
  recorded signal anywhere silenced every waiter that nothing woke, and a timed-await poll that is
  never signalled by design fired. `recordAwaitExit`'s `timedOut` argument was never read, and a
  signal made while nobody waited was reported as lost, which the class javadoc already conceded
  happens in correct code whenever the producer gets there first. A signal now owes a wakeup to a
  waiter that is waiting at that moment (`signalAll` to every such waiter), a woken exit settles
  one, and a woken exit with none owed is the missing-signal finding. A timed-out exit is not a
  finding, an exit with no open await on its thread is ignored, and a signal into an empty
  condition is printed as a note outside `hasIssues()`. `ConditionVariableDetectorModelTest` pins
  eight cases, four of them red before the fix, and `DetectorAccuracyEvalTest` gains the pair: a
  producer that signals the wrong condition strands a real parked consumer, and the twin that
  signals the right one stays silent. `examples/42-condition-variable` demonstrated only the
  no-waiter signal, and the consumer fixture only a timed-out await followed by one; both now
  strand a consumer on the wrong condition, which is the defect the detector reports.

- **`CyclicBarrierDetector` reports an await on a broken barrier, not the break (#584).**
  `recordBroken` added the barrier to a set that `hasIssues` reported CRITICAL, so the call was
  the finding: a barrier broken on purpose to cancel its parties (`reset()` with parties waiting,
  or interrupting them) and then discarded was reported. Reuse-after-broken was decided from the
  same set, so an await on a barrier broken by a timeout nobody recorded was silent, and
  `recordReset` removed the barrier from the set although `reset()` is exactly what breaks it for
  the parties waiting at that moment. An arrival or await is now reported when the barrier's own
  `isBroken()` is true at that moment; `recordBroken` and a `recordReset` with parties waiting are
  context for that report and never a finding. The never-read `completedCycles` counter is gone,
  and the class javadoc no longer promises "missing participants" and "inconsistent
  participation" checks that did not exist. `CyclicBarrierDetectorAccuracyTest` pins both
  directions against real barriers, five of its six cases red before the change.
  `examples/45-cyclic-barrier` claimed a worker throwing before `await()` breaks the barrier,
  which it does not; its service now waits with a timeout, the timeout breaks the barrier, and
  the demo reports later rounds arriving at it broken. The corpus row
  `recorded_cyclicBarrier_leftBroken` becomes `recorded_cyclicBarrier_awaitedWhileBroken` and
  awaits a barrier broken for real. `recordTimeout` stayed the caller's declaration until #595.

- **`CyclicBarrierDetector` no longer reports a recorded `await()` timeout (#595).**
  `recordTimeout` added the barrier to a set that `hasIssues` reported CRITICAL with no check, so a
  timed `await(timeout, unit)` whose `TimeoutException` the caller handled, by calling `reset()` as
  the report's own fix text said or by backing off and dropping the barrier, failed the gate exactly
  like code that went on to use the broken barrier. A timeout breaks the barrier for every party,
  and the consequence that fails is the next arrival or await on it while it is still broken,
  which the reuse finding already decides on `isBroken()`. A recorded timeout is now context for
  that report, which names it as what broke the barrier. The arrival counter the old timeout text
  printed had no other reader and is gone; `recordBarrierComplete` is kept and records nothing.
  `CyclicBarrierDetectorAccuracyTest` adds three cases on real barriers (a handled timeout with
  `reset()`, a handled timeout with the barrier dropped, and a timeout followed by an await on the
  still-broken barrier), all three red before the change. The consumer fixture recorded a timeout
  on a one-party barrier that could not time out and relied on it firing; it now times out a
  lone party for real and awaits the broken barrier again without a reset.

- **`ExchangerDetector` reports an exchange that was never left, not a timeout that was handled
  (#585).** `recordTimeout` and `recordInterrupted` put the exchanger in a set and any entry was a
  CRITICAL finding, so a timed `exchange(v, t, unit)` that catches `TimeoutException`, the fix the
  report itself prescribed, failed the gate, while an untimed exchange whose partner never came
  recorded nothing. The started and completed counts that would show the orphan were written and
  never read. The detector now counts, per exchanger, exchanges started against exchanges ended by
  a completion, a timeout or an interrupt, and reports the ones still open at analysis; timeouts,
  interrupts and null payloads are printed as context. A start on an exchanger nobody registered is
  now tracked under its label instead of dropped. Inside an `@AsyncTest` an untimed orphan holds its
  round until `timeoutMs`, so the finding arrives with the timeout and is named in its message;
  `ExchangerOrphanRunTest` pins that through the runner, and `examples/48-exchanger-misuse` now
  demonstrates the untimed orphan rather than the handled timeout. The class javadoc no longer
  lists an odd-thread check it never had or null payloads as misuse. `ExchangerDetectorTest` and two
  `DetectorAccuracyEvalTest` twins pin both directions; nine of those tests were red before the fix.

- **`MissedSignalDetector` reports a lost signal only when a wait missed it (#586).** Any notify
  with no recorded waiter was CRITICAL, which is also the correct flag-then-notify handshake: the
  class javadoc's own "bug" example was that correct code. A lost notify is now remembered, and the
  finding is a wait that begins after it and receives no notify of its own, either ending
  unsignalled or still open at analysis. Each wait is matched to the wakeup its own thread
  records, replacing a shared counter whose decrement-then-clamp let a wakeup from a thread that
  never waited erase a live waiter. New `recordWait`/`recordWakeup`/`recordNotify`/
  `recordNotifyAll(Object monitor)` overloads key state by monitor identity; the `String` forms
  still key by name. `MissedSignalDetectorAccuracyTest` pins the javadoc handshake, a signalled
  later wait and the stray-wakeup case, all red before the change, and two cases that must fire.
  The corpus pair, the consumer fixture and example 58 now record the unsignalled wait they
  describe. Boundary: the recording API cannot see the predicate, so a guarded timed wait that
  runs out after a lost notify is still reported.

- **`PhaserDetector` reports a short party count instead of termination (#587).** `recordTermination`
  was the CRITICAL finding with no check, and termination is how a phaser ends: `arriveAndDeregister`
  to zero, `forceTermination` and `onAdvance` all produce it in correct code. `recordTimeout` was the
  same bare assertion, so a timed wait that expired and was handled fired too. `arrivals`,
  `completedPhases` and `currentPhase` were never read, the class javadoc's missing-arrive and
  party-count checks did not exist, and `recordPhaseComplete(phaser, 0)` did nothing. The detector
  now decides on the real phaser. The new `recordArrival(Phaser, int)` takes the phase that
  `register`, `arrive`, `arriveAndDeregister` or `arriveAndAwaitAdvance` returned, and a negative
  phase on a phaser with no party left registered is the finding: a party that was never in the
  count. A timeout is a finding only if the phase it expired on is still current, with parties not
  arrived, at analysis. Termination and a timeout whose phase advanced later are printed as notes
  outside `hasIssues()`. `PhaserDetectorModelTest` pins eight cases on real phasers, six red before
  the fix, and `DetectorAccuracyEvalTest` gains the pair: two workers leaving a phaser created for
  one party fires, the twin created for both stays silent. The consumer fixture, which fed only a
  timeout, and the corpus recording rows now use a real late arrival.

- **`StampedLockDetector` infers leaks from the real lock and matches reads per thread and lock
  (#588).** A leak was reported only when the body called `recordStampNotReleased`, which added a
  string with no check, so a real leak was silent and the finding was the caller's assertion. It
  is now an acquisition no recorded unlock matched on a lock that `isWriteLocked()` or
  `getReadLockCount()` still reports held at analysis; a declaration stands in for the unmatched
  acquisition under the same condition, and a declaration on a free lock is dropped. Failed
  validations were pending under the thread and the lock's *name*, so a fallback on another lock
  with the same label cleared them, and optimistic reads were checked as reads minus validations
  per lock, so a second validation on one thread cancelled a read another thread never validated.
  Both are now keyed by thread and lock instance and matched by stamp, a zero stamp from
  `tryOptimisticRead()` needs the same fallback as a failed validation, and a round boundary
  (`markInvocationStart`, wired in `AsyncTestContext`) seals what a pooled worker left open. The
  never-written `unvalidatedOptimisticReads` set and the never-read `unlockCount` are gone, and
  the javadoc and catalog no longer promise wrong-stamp or upgrade checks that did not exist.
  `StampedLockDetectorModelTest` pins ten cases, five red before the fix;
  `DetectorAccuracyEvalTest` gains the leak pair and `ConcurrencyRunnerInvocationEpochBindingTest`
  the cross-round pair. The corpus MUST_FIRE row now takes a real write lock and declares
  nothing, and `examples/75-stamped-lock` no longer records a zero stamp as an acquisition.

- **`ReentrantLockDetector` reports a lock left held, not a timeout that was handled (#589).**
  `recordLockTimeout` put the lock in a set and any entry was a HIGH finding, so a `tryLock(t)`
  that timed out and backed off, which is correct, failed the gate exactly like one whose `false`
  return was discarded; the detector cannot see which. `recordStarvation` fired on any call,
  including a wait of 0 ms, against a threshold its javadoc described and the code never had. The
  finding is now a lock still held when the run is analysed, by a thread other than the analysing
  one, read from the lock itself with `isLocked()`: the hold nobody gave back, including the
  re-entered hold whose recorded acquire and release pair balances, which no count could show.
  When `LockLeakDetector` is enabled and the forwarded counts already show the leak, the finding is
  left to it. Timeouts are printed as context with a pointer to `TRY_LOCK_MISUSE`;
  `recordStarvation` applies no threshold and ignores a wait of zero or less, as its javadoc now
  says. `examples/66-reentrant-lock`, the consumer fixture and the corpus MUST_FIRE row (now
  `recorded_reentrantLock_holdLeftTaken`) demonstrate the leaked hold. `ReentrantLockDetectorModelTest`,
  two `LeakedHoldReportedOnceTest` cases, a `DetectorAccuracyEvalTest` twin pair and the runner-level
  `ReentrantLockHeldAtAnalysisRunTest` pin both directions; against the unchanged detector, four of the
  model and registry tests failed.

- **`WakeupDetector` reports a wakeup acted on, not a notify with nobody waiting (#590).** It
  reported HIGH on any `notify()` that found no recorded waiter, which is also the correct
  `ready = true; notifyAll()` handshake, and its spurious-wakeup finding was the `wasNotified =
  false` flag the caller passed, so a spurious return inside `while (!ready) wait()` was reported
  while the `if`-instead-of-`while` bug it names was invisible. A shared waiter count was
  decremented by exits from threads that never waited, so it could go negative, and a third
  report field was never part of `hasIssues` and read the count outside its lock. The finding is
  now a wait that returned with no recorded notify accounting for it (a `notifyAll` accounts for
  every open wait, a `notify` for one) after which the same thread did not wait again, closed at
  each round boundary through a new `markInvocationStart` so a pooled worker's next-round wait is
  not taken for the re-check. `wasNotified = true` still silences a return; `false` alone is no
  longer a finding. A notify with nobody waiting is kept as context in the report, since a wait
  that misses one is `MissedSignalDetector`'s finding. Each exit is matched to its own thread's
  wait, so a stray exit changes nothing. `WakeupReport.alwaysNotifyWithoutWait` is deprecated and
  always empty. The corpus pair's silent twin, the consumer fixture and `examples/95-wakeup-issues`
  now exercise the unsignalled return that is not waited again; the pair stays held, because the
  recording API cannot see a timeout and a timed wait whose caller gives up by design also fires.
  `WakeupDetectorAccuracyTest` was 4 of 8 red before the change, all on correct code.

- **`AtomicityValidator` and `RaceConditionDetector` no longer crash on a lock held twice (#605).**
  Both recomputed "some lock was held at every access" with an intersection that sized its result
  by the shorter set and copied every match from the other. A held-lock set can name a lock twice:
  a lock acquired reentrantly repeats in its fingerprint's members, and a `synchronized` method on
  the receiver carried the receiver as both its own monitor and the method's. `{M, M}` against
  `{M}` then threw `ArrayIndexOutOfBoundsException: Index 1 out of bounds for length 1` out of
  `analyze()`, where `DetectorFailurePolicy` skips the detector with one stderr line, so the test
  reported nothing for it and read as clean. The corpus eval hit it on main (run 34890157370, JDK
  25) through the per-generation ownership excuse (#555), only when the access holding the lock
  twice drained first. Both detectors now share one duplicate-safe `Lockset.intersect`, and
  `AtomicityValidator` counts the carried monitors with the same union the streamed lockset uses.
  `DuplicateLockIntersectionTest` pins both shapes and a must-fire twin for each; five of its six
  cases threw on main. The skip line now also ends with the top three frames the failure was
  thrown from, because the exception message alone named no class and the crash could not be
  traced from either CI log.

- **`TimerDetector` observes starvation instead of timing tasks against 100 ms (#575).** A task
  whose run-to-complete time passed 100 ms was reported as starving the tasks behind it, so a GC
  pause or a loaded CI runner made a correct, short task fire, and a lone slow task that starved
  nobody fired too. A task is now reported when it fell due, by its own
  `TimerTask.scheduledExecutionTime()`, strictly inside a recorded run of a different task on the
  timer thread: it waited for that task, and the report names both and the offsets. The due time
  needs the task, so a new `recordTaskRun(Timer, String, TimerTask, String)` overload is called
  from inside `run()`; the name-only form still marks who held the thread but never decides a
  starvation. The boundaries are all towards silence and are in the class javadoc: two tasks due at
  the same instant, fixed-delay repetitions, a fixed-rate task overrunning its own period, and
  overlaps shorter than a millisecond. `TimerStarvationModelTest` pins both directions on real
  timers, four of its six cases red before the change; `DetectorAccuracyEvalTest` gains the pair.
  Example 88's demonstration now schedules its eight reminders 10 ms apart so each falls due inside
  an earlier one's run. The detector also keys its timers by identity rather than identity hash.

- **A spinlock released where the agent cannot see it no longer hides a race, and three more
  spinlock shapes are modelled (#558).** #554's `VarHandle` spinlock stayed in the lockset until
  the agent saw a release. A release through a call it does not substitute (an `int`
  `getAndSet(this, 0)`, say) left the lock declared for the rest of the round, so every later write
  on that thread looked guarded, and two threads doing that raced on a field the validator called
  consistently locked. A spinlock now counts as held only while its flag still reads locked and
  this thread is its last observed winner: `HeldLocks.Revocable` re-confirms it whenever the
  lockset is read. With that in place the agent also declares spinlocks taken through an
  `AtomicIntegerFieldUpdater` (`compareAndSet`, released by the swap back, `set`, `lazySet` or the
  holder's write, bound by its `newUpdater` call), through an `AtomicBoolean` or `AtomicInteger`
  used as the lock (`compareAndSet`, `getAndSet(true)`, released by the swap back, `set` or
  `lazySet`), and through a `VarHandle` bound before the agent attached, resolved from the
  handle's own nominal descriptor. Two live receivers that share an identity hash no longer share
  a spinlock. `SpinLockWeavingTest` pins every shape both ways, 16 cases: before the change 10 were
  red, among them the unobserved `VarHandle` release, which was a false negative on main. An
  updater created before the agent attached and `Unsafe.compareAndSwapInt` stay unmodelled, so
  writes under them still report.

- **`StampedLockDetector` records mode conversions and reports a read stamp released twice
  (#604).** A conversion changes the stamp, and the recording API had no method for it: a body
  that took a read lock, upgraded it and leaked the write had its leak counted against the read
  stamp it gave up, and an optimistic read converted to a lock was reported as never validated,
  although `tryConvertToReadLock` succeeds only for a stamp that still validates. The new
  `recordConversion(lock, name, fromStamp, toStamp)` reads each stamp's kind from the stamp
  (`isOptimisticReadStamp`, `isLockStamp`): from a lock stamp it moves the outstanding acquisition
  to the returned stamp, from an optimistic stamp it is a validation (a failed one needs the usual
  fallback), a zero result moves nothing, and the optimistic stamp a downgrade returns is not
  judged. The leak evidence now says whether write or read stamps are outstanding, and an
  optimistic stamp passed to `recordReadLock` or `recordWriteLock` is no longer an acquisition.
  Of the wrong-stamp releases the lock itself refuses a mismatched mode and a repeated write
  release with `IllegalMonitorStateException`, and releasing from another thread is legal, so
  none of those is reported; the one it accepts is a read stamp released again, which takes
  another reader's hold because `unlockRead` checks only the stamp's version. That is now a
  finding when the lock corroborates it: after an unmatched release, `getReadLockCount()` is below
  the recorded read holds still outstanding, so a release whose acquisition was never recorded
  stays silent. `StampedLockConversionTest` pins thirteen cases against real locks, eight red
  against a no-op `recordConversion`, with a first case that pins which wrong stamps the JDK
  refuses; `DetectorAccuracyEvalTest` gains the repeated-release pair.

- **`RaceConditionDetector` intersects lock sets instead of comparing them (#570).** It recorded a
  digest of each access's locks and treated a field as guarded only when every digest was equal,
  which asks whether every access held the same locks rather than whether some lock was held at
  all of them. A thread writing under `synchronized (shared)` and another under the same monitor
  plus a declared lock of its own are excluded by the monitor, and the field was reported. Each
  access now records the lock set itself, empty and allocation-free when nothing is held, and a
  round or an adjacent pair is guarded when the sets intersect. `RaceConditionLocksetTest` pins
  the superset case, red before the fix, and two disjoint-lock cases that must still fire. The
  class javadoc said a guard on any lock but the object's own monitor is invisible, which declared
  locks had already made untrue, and now says why the detector does not grade its findings.

- **Detectors no longer merge two objects whose identity hashes collide (#564).** 86 detector
  classes kept per-instance state in a map or set keyed by `System.identityHashCode`, which is not
  unique: two live objects share one about half the time once some 54,000 are tracked, and the
  shared entry silently attributed one object's events to the other. A fresh pool per body could
  inherit an earlier pool's shutdown, two per-thread `Shared*` instances could read as one shared
  instance and report a race on correct code, a colliding owner could make a field look like it
  changed its lock. 80 of them now key by a package-private `IdentityKey` that caches the hash and
  compares referents with `==`, or by a value that is already unique (`ThreadLeakDetector` by
  thread id, because it must not retain the thread). Report labels print the same hash as before.
  `DetectorStateIsKeyedByIdentityTest` refuses the pattern in main sources; the other six, which
  open pull requests also rewrite, are listed as pending there until those merge. `ThreadPoolMonitor`,
  `SynchronizerMonitor` and `ConstructorSafetyValidator` now ignore a `null` subject in every
  record method, where some used to file it under hash 0.

- **`TimerDetector` reports a timer thread's death only when the thread died (#567).**
  `recordTaskException` set the death flag unconditionally, so the call was the finding: a task
  that catches its exception, records it and carries on, with the timer still running, was
  reported as having silently cancelled every remaining task. An exception recorded on the timer
  thread now makes analysis ask that thread whether it died, with a bounded join for the moment
  between the exception leaving `run()` and the thread exiting; a record from any other thread is
  still taken at its word. Two smaller defects in the same class: the schedule call stored a start
  time under a key nothing ever removed, one entry per schedule, and task durations used the wall
  clock, which an NTP step can stretch. `TimerDetectorAccuracyTest` pins both directions, the
  caught exception red before the fix.

- **`LockUpgradeDeadlockDetector` stops reporting a legal write re-acquire as a permanent deadlock,
  and reaches `TrustTier.VERDICT` (#566).** A thread that holds the write lock of a
  `ReentrantReadWriteLock` may take the read lock and then the write lock again; the JDK's own
  downgrading example depends on it. The detector kept no write holds and reported that sequence
  at HIGH, including when `LockDowngradeDetector` forwarded it, although that detector's own
  comment calls it a legal reentrant acquire. Read holds were also a set, so a read lock taken
  twice and released once went silent at a write attempt that really never returns. The detector
  now asks the lock whenever the recording thread holds it (`isWriteLockedByCurrentThread`,
  `getReadHoldCount`), counts recorded read holds otherwise, and `LockDowngradeDetector` no longer
  forwards a re-acquire made while holding the write lock. `LockUpgradeDeadlockAccuracyTest` pins
  six cases, four of them red before the fix. Both corpus bodies now take the real lock, which
  made the pair decided by the JDK's rule, and it is promoted: VERDICT goes to 68 of 146.

- **`ExecutorShutdownDetector` asks the executor, so a timed-out `awaitTermination` is reported
  and try-with-resources is not (#568).** Recorded calls say that a shutdown or an await happened,
  never how it ended. An `awaitTermination` that gave up with tasks still running, which is the
  leak the detector exists for, was recorded like one that succeeded and went silent; and
  `ExecutorService.close()`, which the report's own fix text recommends, records nothing and was
  reported as never shut down. The detector now keeps the declared executor and consults
  `isShutdown()`/`isTerminated()` at analysis: shut down but still running is reported whatever was
  recorded, a pool really shut down is never reported as not shut down, and a missing await is not
  reported once nothing is left in flight. The records still decide for a body that declares calls
  it does not make. Executors are now keyed by identity rather than by `identityHashCode`, which
  let a colliding fresh pool inherit an earlier pool's shutdown (part of #564).
  `ExecutorShutdownAccuracyTest` pins four cases, three red before the fix.

- **`ThreadLocalMonitor` judges cleanup per thread and per round, in both directions (#565).**
  It kept one `cleanedUp` flag per `ThreadLocal` for the whole run, so a `remove()` recorded on
  one thread, or in round one, silenced every other thread and every later round that left its
  value set. The accumulation rule counted every `ThreadLocal` a thread had touched, including
  removed ones, so a thread that tidied up after six was reported for retaining six values. A
  value is now held per thread until that thread's own cleanup, a round that ends with any value
  held is what the missing-cleanup finding needs, and only values still held count toward
  accumulation. `ThreadLocalMonitor` state is keyed by identity instead of `identityHashCode`
  (part of #564). `ThreadLocalMonitorAccuracyTest` pins four cases, three red before the fix.

- **`AtomicityValidator` sees a compare-and-swap spinlock and an object handed between owners (#554,
  #555).** With `fields=true`, a won int `VarHandle.compareAndSet(this, 0, 1)` is now a lock on that
  receiver's flag, released by the swap back, a set through the handle or the holder's write, so a
  volatile field replaced only under it is safe publication. The object a reference `getAndSet`, a
  `Queue`/`BlockingQueue` `poll` or a JCTools `MessagePassingQueue` `poll`/`relaxedPoll` returns is
  reported as taken: it starts an ownership generation exclusive to the taker, locks only have to
  agree within a generation, and the take corroborates the builder's construction accesses.
  Documented-thread-safe Caffeine and netty classes drew `PROMPT` findings for both; the corpus
  noise column went from 2 or 3 of 100 to 0 of 100 on JDK 21, 25 and 26 and on the local JDK 26
  run, with all 39 documented-unsafe subjects still detected. Each shape is pinned in both
  directions in `DetectorAccuracyEvalTest`, `OwnershipTransferWeavingTest` and
  `SpinLockWeavingTest`. Not modelled yet: spinlocks through `AtomicIntegerFieldUpdater` or atomic
  objects (#558), and an alias racing a taker after its last access (#559).

- **`AtomicityValidator` reports an alias that races a taker after the taker's last access (#559).**
  A take makes an object exclusive to the taker until another thread touches it, and the analysis
  ends that exclusion at the first foreign access in drain order. A thread that kept a reference
  from before the take and wrote through it only after every taker access therefore changed
  nothing: each taker access stayed exclusive, the alias write agreed with nothing but itself, and
  the race was silent. When the receiver's current ownership generation, one no later take closed,
  was touched by another thread, the taker's accesses in it are now judged by the lockset like
  everyone else's. A generation a later take closed keeps the exclusion, because a later take is
  the only evidence a value-free stream has that the object left the previous owner; that residual
  false negative is pinned in `DetectorAccuracyEvalTest` and tracked in #630. On lane one of the
  corpus eval (local JDK 26) the rule withdrew exclusivity in 7 analyses, all in netty's
  `adaptiveByteBufAllocator_bufferAndRelease`. That subject stayed silent, the documented-thread-safe
  column stayed at 0 of 100, and all 39 documented-unsafe subjects were still detected, with
  `AtomicityValidator` firing on 22 in both runs. The firing twin was red before the change.

- **The agent observes a woven JDK call made through a method reference (#550).** `builder::append`
  or `lock::lock` compiles to an `invokedynamic`, and the JVM makes the call from a hidden class
  the agent cannot weave, so every detector the agent feeds was blind to it: a shared `StringBuilder`
  appended to via `builder::append` drew no finding, while the lambda `s -> builder.append(s)` did.
  The weaver now rewrites a `LambdaMetafactory` implementation handle that names a woven call to a
  static handle on that call's hook, and widens the captured receiver in the call site's descriptor
  to the hook's type, because the factory requires captured types to match exactly. Serializable
  lambdas and every other `invokedynamic`, record `ObjectMethods` bootstraps included, pass through
  untouched.
- **The agent sees a `SimpleDateFormat`, `StringBuilder` or `NumberFormat` reached through a wider
  static type (#542).** The weaver matched a call only when its owner was the concrete type or a
  subtype, so `dateFormat.format(date)` on a `SimpleDateFormat` held as a `DateFormat`,
  `appendable.append(s)` on a `StringBuilder` passed as an `Appendable`, and every
  `NumberFormat.parse` were never observed. That is how Jackson, Guava's `Joiner.appendTo` and
  Spring's `NumberUtils` hold these objects. The table now weaves `DateFormat.format`/`parse`,
  `Appendable.append` (three overloads) and `NumberFormat.parse` (two). `DateFormat` and `Appendable`
  have thread-safe implementations, so those hooks record only when the runtime receiver is a
  `SimpleDateFormat` or `StringBuilder`; a shared `StringBuffer` or stateless `DateFormat` stays silent.
  Each `Appendable`-typed call in a woven class now passes through a hook that costs one
  `instanceof` when the receiver is not a builder.
- **`SleepInLockDetector` reports a sleep held under a `ReentrantLock` or `ReentrantReadWriteLock`,
  not only under a monitor.** With the agent attached, a woven `Lock.lock()` puts the lock on the
  thread's lockset and the woven `Thread.sleep` passes it to `recordSleep(ms, monitor)`, which
  confirmed it with `Thread.holdsLock`. That is false for a `java.util.concurrent` lock however long
  the thread holds it, so every such sleep was dropped. Both types now answer for their holder
  directly, and a lock held by a different thread still records nothing.
- **A woven `Thread.sleep` is checked against every lock the thread holds, not only the innermost
  one (#543).** The hook handed the detector the top of the lockset, so a `StampedLock` on top,
  which keeps no owner, and a confirmable `ReentrantLock` held one level below an unconfirmable
  entry were both dropped. The new `SleepInLockDetector.recordSleepUnderHeldLocks(long)` walks the
  set and records against the first lock it can confirm. A `StampedLock` counts when this thread's
  lockset holds it and the lock is locked in that mode, write for an exclusive entry and read for a
  shared one; a caller naming a `StampedLock` to `recordSleep(ms, monitor)` still records nothing.

### Changed

- **`REENTRANT_LOCK` reaches `TrustTier.VERDICT`, taking it to 69 of 146; `CYCLIC_BARRIER` and
  `CONDITION_VARIABLES` stay `PROMPT`.** All three were held in the second reading (#571) because
  the body declared the finding, and all three now ask the real lock or barrier, so they were
  re-read. `REENTRANT_LOCK`'s finding is a lock still held at analysis by a holder that has finished
  or is idle in its pool (#589, #609), and its corpus pair really leaves a re-entered hold taken
  against a contended lock that is released; the timeout only the firing half records is context,
  which `PairEvidence.REVIEWED_DESPITE_SHAPE` states. `CYCLIC_BARRIER` still fires on a party that
  arrives at a barrier broken to cancel and handles it with `reset()`, reproduced against the
  detector, and its stranded-party finding (#631) has no pair. `CONDITION_VARIABLES` has no silent
  twin for an idle consumer registered with its predicate, the case #643 exists for. Each hold's
  reason is in `PairEvidence.HELD_ON_MODEL`. **Upgrade note:** a build gated on
  `minTrust = VERDICT` now fails on a `REENTRANT_LOCK` finding. Verified with
  `DetectorTrustCoverageTest` (red with the tier left at `PROMPT` beside the new evidence line) and
  a full corpus-eval run against the installed library.

- **The `CONDITION_VARIABLES` corpus recording pair runs against a real parked waiter under `registerCondition(lock, ...)` (#618).**
  The old recording pair simulated an abandoned await by having one thread record an await and then return without signalling, with no thread ever awaiting on the condition variable. The pair now registers the condition with `ConditionVariableDetector.registerCondition(CONDITION_LOCK, ...)`; the must-fire subject starts a background consumer parked in `UNSIGNALLED_CONDITION.await()` while worker threads signal another condition, leaving a stuck waiter detected via `getWaitQueueLength`, and the silent twin signals and joins a parked consumer on `SIGNALLED_CONDITION`, clearing all waiters before analysis.

- **Corpus-eval, the consumer fixtures and the examples fail on a detector that throws during
  analysis (#612).** `async-test.strict-detectors=true` was set only for this library's own tests,
  so in every build that measures the detectors from outside, a detector that crashed was skipped
  with one stderr line and every row expecting it to stay quiet passed. That is how #605's
  `AtomicityValidator` crash left corpus lane one green on two JDKs. The switch is now on in all
  five corpus-eval lanes, `consumer-fixture` and `consumer-fixture-langs` (Maven and Gradle), the
  examples Gradle build, and the two e2e workflow commands that run the examples reactor through
  Maven; the example poms stay without it, because users copy them. The disabled-demo audit is left
  lenient on purpose: there a demonstration that fails is the pass, so a crash promoted to a failure
  would read as a demo that fired. `StrictDetectorsInDownstreamBuildsTest` pins every place, three of
  its four tests red before the change. Verified locally against a private repository with the
  switch on: consumer-fixture 282 tests, consumer-fixture-langs 8, corpus-eval lanes 191, 236, 68,
  68 and 139, the examples reactor 620 tests across 148 modules, all with 0 failures, no
  `failed during analysis` line, and the property present in every forked JVM's surefire report.

- **`READ_WRITE_LOCK_FAIRNESS` is `TrustTier.ADVISORY`, not `PROMPT` (#569).** Its finding is a
  read-to-write count ratio above 10, or a recorded writer wait above 100 ms; it never looks at
  the lock, and its report calls starvation something that "may" happen on a lock that is behaving
  correctly. `ADVISORY` is defined as a performance or hygiene note that says nothing about
  correctness, which is this detector. **Upgrade note:** a build gated on `minTrust = PROMPT` or
  higher no longer fails on it; the default floor (`ADVISORY`) is unchanged, so default builds
  still do. `ReadWriteLockFairnessTierTest` pins both, the PROMPT floor red before the change. The
  `starvedWriters` javadoc said it held writers that never acquired the lock, which the detector
  cannot record; it now says what it holds. The split is 67 VERDICT, 63 PROMPT, 11 FACT, 5 ADVISORY.

- **`NOTIFY_WITHOUT_MONITOR` and `SHARED_CHARSET_CODER` reach `TrustTier.VERDICT`, taking it to
  67 of 146.** Both held a same-class corpus pair that corpus-eval's promotion gate misread as
  calling different detector methods. It counted `CorpusRecorder.recordCrash`, the harness keeping
  a thrown exception, as a detector call, and it read `synchronized (monitor)` as a call to a
  helper named `synchronized`, whose body was then the first synchronized block anywhere in the
  lane. `PairEvidenceCallShapeTest` pins both defects and was red before the fix. The second one
  was shared with the gate that holds every silent row to reaching its detector, which could have
  passed a row on a neighbouring test's calls; both gates now read the source through one class.
  Each promotion was read against its detector before registering it: the notify check is the
  JVM's own `Thread.holdsLock` rule, and the charset coder keeps the same lockset as the already
  VERDICT `SHARED_DEFLATER` and `SHARED_CHECKSUM`.

- **Nine corpus pairs were read and held back on their detector's model, and the unread backlog is
  now derived.** `STREAM_CLOSING`, `EXECUTOR_SHUTDOWN`, `FUTURE_IGNORED`, `THREAD_LOCAL_LEAKS`,
  `SCHEDULED_EXECUTOR`, `TIMER`, `LOCK_UPGRADE_DEADLOCK`, `RACE_CONDITIONS` and
  `READ_WRITE_LOCK_FAIRNESS` each fire on correct code that reaches the same end another way, or
  decide on a number the caller supplies, so a finding does not mean the code is wrong however good
  the pair. `PairEvidence.HELD_ON_MODEL` records each reason, a gate fails an entry once its
  detector is no longer a candidate, and `corpus-eval-future-improvements.md` must state the
  backlog `PairEvidence.unreviewed()` derives: 29 PROMPT pairs, where the document said 69.
  `LOCK_UPGRADE_DEADLOCK` has since been fixed and promoted (#566, above).

- **The corpus eval reaches 17 of the 18 agent-fed detectors through library bytecode (#545).**
  `SHARED_MATCHER` is paired through Groovy's `StringGroovyMethods.getCount(Matcher)`, which calls
  `find()` on the caller's `Matcher` in Groovy's own class file; Groovy (`org.apache.groovy:groovy`,
  every dependency optional) joins `corpus-eval` as a ninth corpus library, agent-pair lane only.
  `LATCH_MISUSE` is paired through Guava's timed `Uninterruptibles.awaitUninterruptibly` on a latch
  nothing counts down, which is the detector's missing-countdown condition; its `LibraryReach`
  reason had assumed only a library `countDown` could reach it. `EXPLICIT_GC` remains the one
  agent-fed detector with no library pair, and is refused in every lane.
- **The corpus eval's lane one grows from 82 subjects to 139: 100 documented thread-safe, 39 not.**
  Sixty documented-safe subjects bounded the rate of `VERDICT`-tier false positives at 5.0% at 95%;
  a hundred bound it at 3.0%, and that column is still zero on JDK 21, 25 and 26 on Linux and 26 on
  Windows. The forty new safe subjects and seventeen unsafe ones were fixed before their first run,
  and every quoted javadoc sentence was checked against its sources jar (JDK rows against both 21
  and 26). Below the gate the widening first found `PROMPT`-tier findings on 2 or 3
  documented-safe subjects per run, Caffeine's CAS-spinlock-guarded `StripedBuffer` (#554) and
  netty's `AdaptivePoolingAllocator` hand-offs (#555); they stayed in the corpus, and the model
  changes under Fixed take the column to 0 of 100 on all four platforms. All 39 unsafe subjects are detected, and five agent-fed detectors that had
  never spoken in lane one now fire on their JDK subject: `StringBuilder`, `SimpleDateFormat` (also
  through a `DateFormat`), `Matcher`, `DecimalFormat` and `Formatter`. The agent-pair `CALENDAR`
  row no longer claims a javadoc contract `Calendar` does not state.
- **Lane one fails when a subject leaves something publishing after it.** A `TimedSemaphore` timer
  left running by the new subject added about 1,100 events to every later subject's count while
  every gate stayed green. It is now stopped in an `@AfterEach`, and
  `CorpusGates.nothingPublishesAfterTheLastSubject` fails the lane if the telemetry counter moves by
  more than 100 events in the 250 ms after the last subject (430 with the leak, 20 to 30 without).
- **`AsyncTestConfig`'s public boolean fields and `detect*`/`monitor*` builder setters survive 2.0.0
  (#383).** `docs/analysis/roadmap-v2.md` planned to remove them in Train 3, but none of the 151 fields
  or 145 setters was ever deprecated. The roadmap's own Consumers rule requires two minor releases
  of deprecation first, which would have put warnings on every consumer's configuration code to
  delete an API that still works. The roadmap now says they stay, and become one-line derivations
  of the `EnumSet` once Train 1 lands. Removing the deprecated `@AsyncTest` attributes and
  `AsyncTestContext.*Monitor()` accessors is still planned.
- **A fifth corpus lane checks that each library pair's finding comes from the library (#544).**
  `agent-pairs-library-excluded` reruns the agent-pair lane's library rows with every corpus library
  on the agent's `excludes=` list, so the JDK calls inside Guava, Jackson and HikariCP are no longer
  substituted. Every library firing row must go silent there. It also fails when a library row's
  package is missing from the list or a row did not run in full. This replaces a one-off manual run
  with a check on every build, at about 16 s per corpus leg: only the library rows run in it.
  Verified by rewriting one library row to take its lock in the test body. The agent-pair lane
  stayed green and the new lane failed naming that row.
- **`SHARED_FORMATTER` is measured through library bytecode too (#545).** commons-lang3's
  `FormattableUtils.append` calls `format` on the `Formatter` it is handed, which the earlier survey
  missed because it searched for fields and locals rather than parameters. A new agent-lane pair
  shares one `Formatter` across threads through it, against one per call. The same widened search
  found that a woven call made through a method reference, such as `builder::append` or
  `latch::countDown`, was never observed (#550).
- **The corpus measures 15 of the 18 agent-fed detectors on a call site inside a library.** Ten new
  agent-lane pairs call only Guava, Jackson or HikariCP, so the JDK call the detector is fed by is
  woven inside the library's own class file rather than written in the test. A run with those
  three libraries excluded from weaving silenced exactly the ten firing rows and changed no other
  row, three more reach their object through a wider static type (see the #542 entry), and the
  commons-lang3 pair above adds one more. `LibraryReach` and
  `EveryAgentFedDetectorIsReachedThroughALibraryTest` account for the other three. `AgentRowPremise` now pairs a
  firing row with the silent row of the same class, since a detector can have a JDK pair and a
  library pair.

## [1.12.0] - 2026-09-10

### Changed

- **The SBOM job verifies what it generated, and stops depending on a lucky DNS answer.**
  `upload-artifact` warns and exits 0 on a path that does not exist, so `sbom.yml` was green for
  any BOM the plugin happened to emit, including none. `.github/scripts/verify-sbom.sh` now runs
  in `sbom.yml` and in `publish.yml` and fails when either format is missing or empty, when the
  JSON does not parse, when the schema is not CycloneDX 1.6, when the serial number is absent,
  when fewer than 15 components are listed, or when any of the three modules, slf4j-api,
  byte-buddy or asm has dropped out. Separately, `results-receiver.actions.githubusercontent.com`,
  where `upload-artifact` sends its FinalizeArtifact call, was in no workflow's harden-runner
  allow-list; run 34254099745 was blocked there with a 403 from the intermediary after the content
  had already uploaded, while runs on either side of it passed on the identical list. Every
  workflow that uploads an artifact now names the endpoint. `sbom.yml` also runs weekly, because
  its artifact expires after 30 days and its paths filter only fires on a pom change, and it no
  longer allows `uploads.github.com`, which nothing in that job calls.
- **`TrustTier.VERDICT` goes from 21 of 146 to 65.** 44 detectors were already measured in both
  directions by a corpus pair meeting the documented bar - same class, halves differing only in
  the state their calls carry - and sat at `PROMPT` because registering a pair is a manual step
  that nothing enforced. `DetectorTrustCoverageTest` asks whether a VERDICT has evidence and never
  the reverse, so the measurement ran green nightly while a build gated on `minTrust = VERDICT`
  ignored the detector. `EveryEligiblePairIsPromotedOrExplainedTest` now derives eligibility from
  the rows and fails until a qualifying pair is registered or explained, so the backlog cannot
  rebuild. `FACT` and `ADVISORY` detectors are excluded: those tiers classify the kind of claim a
  finding makes rather than record missing evidence.
- **`Corpus.recordingByTestMethod` searches both pair lanes.** It searched only the recording one,
  which silently meant an agent-lane pair could not back a tier at all.

### Fixed

- **The release SBOM ships as JSON as well as XML.** `cyclonedx-maven-plugin` was configured
  with `<outputFormat>xml</outputFormat>`, while `sbom.yml` uploaded `target/bom.json` and
  `publish.yml` signed it and attached it to the release. Both referenced a file the build never
  wrote, and both skipped it in silence: `upload-artifact` only warns, and the publish loops guard
  every file with `if [ -f ]`. Every release up to and including v1.11.2 therefore carries
  `bom.xml`, `bom.xml.asc` and `bom.xml.sigstore.json` and no JSON at all, which is the format
  Dependency-Track, grype and trivy read. `outputFormat` is now `all`; the Gradle aggregate task
  writes both formats too, which is what its comment already claimed.
- **`BlockingQueueDetector` no longer loses saturation on a queue the agent observed.** A bound is
  read as `remainingCapacity() + size()`, two reads that an offer can land between, and the sum is
  then one too large. `widerBound` keeps the larger value for the rest of the run, so a queue of
  three needs a high-water mark of 3.6 to count as saturated and can never reach it. Saturation is
  the only signal `BlockingQueueReport.hasIssues` gates on once no element was dropped, so one
  straddled read switched the detector off for that queue and nothing said so. Four threads
  offering to a bounded queue of three reproduced it 8 times in 400 runs; the read is now bracketed
  by a second `size()` and retried when the two disagree, which measured 0 in 400. This affects
  every queue reached through the agent's woven hooks; an explicit `registerQueue` was never
  affected.
- **`ExchangerDetector` no longer reports a null-payload rendezvous** (#521).
  `Exchanger.exchange(null)` is permitted and a payload-free handoff is how the class is used as a
  pure rendezvous; the report already printed the count as "legal" and then called it a warning.
  The corpus pair moves onto the hazard the detector actually models: a recorded timeout fires, and
  both payload shapes stay silent. The null count is still collected and printed as context on a
  run that had something to report.


## [1.11.2] - 2026-09-06

### Fixed

- **`InheritableThreadLocalMisuse` reported inheritance working as designed.** It flagged any
  variable touched by more than one thread, which is what an `InheritableThreadLocal` is for -
  the value is inherited by child threads by design, so under `@AsyncTest`, where N workers share
  a static holder, it fired in every run. The count moves to `threadActivity` and out of
  `hasIssues()`; the two findings that remain both require the caller to have declared which
  threads are pooled, which is the thread-pool situation the class is about (#518).

- **`CompletableFutureCompletionLeak`'s completion CAS gains the guardrail it can have.** The
  change shipped without a test, because no deterministic behavioural test distinguishes a
  check-then-set from a compare-and-set here: every sequential ordering of the two paths behaves
  identically, since the second caller sees the flag already set. The test pins the mechanism
  instead - the flag must be an `AtomicBoolean`, as a `volatile boolean` cannot claim anything
  exactly once - and its javadoc says why it is structural (#518).

- **Six detector false positives from the 2026-09-05 correctness hunt, each pinned by a test
  that was red first.** `ConcurrentModification` reported two threads iterating a collection
  nobody mutates, at VERDICT tier, whose contract is that a finding means the code is wrong; a
  mutation somewhere in the run is now required (#504). `CompletableFutureCancellationPropagation`
  keyed pipeline state by the label alone, so one worker's cancel convicted another worker's
  healthy stage and a cancel in one round convicted a stage in the next; state is now scoped per
  round, and a completion is not reported when the thread that recorded it cancelled afterwards
  (#505). `StampedLock` reported `validate()` returning false, which is the case the class exists
  for; a failed validation is now held pending and cleared by the read lock or retry that
  answers it (#506). `CacheConcurrency` reported one thread using its own `HashMap`, and its
  stampede rule counted threads inside the record methods, which under `@AsyncTest` measures the
  runner's barrier; read/write now needs two threads and a collapsed lockset, and a stampede is
  the same key recomputed by more than one thread (#507). `LazyConstantMisuse`,
  `LazyCollectionMisuse`, `StableValueMisuse` and `ConcurrentMapComputeRecursion` carried
  in-flight state that only the matching `end` call cleared, so a supplier that threw without a
  `finally` made the next round on a pooled worker read as re-entrancy; all four now clear it on
  `markInvocationStart` (#508). `LockDowngrade` closed a gap opened in one round with a read lock
  taken in another, and `LatchMisuse` called a latch that reached zero a missing countdown when
  the countdowns happened outside the weaving boundary; the gap is now round-scoped and a
  returned `await()` clears the finding (#509).

- **Report defects: text that asserted what the detector could not know, and one inert
  detector.** `SimpleDateFormat` and `StringBuilder` called a single-threaded exception
  "potential data corruption" and "from concurrent access"; both now need more than one thread to
  have touched the instance. `ThreadPoolMonitor` invented a pool with bounds of 0 for a rejection
  on an unregistered executor, and `0 >= 0` reported "All 0 threads busy". `ThreadStarvation`
  treated `recordTaskSubmission`'s 0 sentinel as a timestamp, turning `System.nanoTime()` into a
  wait of millions of milliseconds. `ConstructorSafetyValidator` counted accesses and printed
  them as threads. `SynchronizedNonFinal` told N instances each holding their own final lock that
  the reference is "NOT FINAL", a fact it had no way to know; a new overload takes the owner
  instance, and without one the report names both explanations. `ConditionVariable`'s "lost
  signal" fires whenever a consumer tests its predicate before awaiting, which the class javadoc
  now states. `VirtualThreadPinningDetector`'s monitoring flag defaulted to false and nothing in
  main code turned it on, so `detectVirtualThreadPinning = true` alone recorded nothing.
  `CompletableFutureCompletionLeak` check-then-set its completed flag from two paths, so racing
  they decremented the leak count twice (#511).

- **`RaceConditionDetector` folded a read-mode lock in as if it were exclusive.** It computed its
  lockset with the mode-blind fingerprint while `AtomicityValidator` used the mode-aware one, so
  two threads writing under the same `ReentrantReadWriteLock.readLock()` were treated as
  consistently guarded - a false negative, and a divergence between two detectors that claim the
  same model. A read lock admits every other reader and guards nothing a writer does (#510).

- **The weekly mutation gate had never once completed, so the 76% threshold had never gated
  anything.** The cause is virtual-thread carrier starvation, not the memory exhaustion first
  suspected: an instrumented run measured memory flat at 2.3 GB of 16, swap at 0, threads near
  320 and the load average at 0.00 for three hours. `StaticInitSampleSeesVirtualThreads` parks
  four virtual threads inside a `<clinit>` and `VirtualThreadLockGraph` deadlocks two more, on
  purpose in both cases, and before JEP 491 a virtual thread wedged that way pins its carrier -
  six pins against a pool sized to `availableProcessors`, four on a runner. Surefire hides it by
  forking per class; pitest runs all 1194 in one. Both classes are excluded from pitest, two
  `Phase2AsyncIntegrationTest` fixtures that deadlock on monitors moved to platform threads, and
  `SleepInLockDetectorTest` no longer asserts about a thread the harness owns, which had aborted
  the run before any mutant was analysed. Coverage now completes on CI in 76 seconds (#514).

- **An overridden `@BeforeEachInvocation` / `@AfterEachInvocation` hook ran twice per round.**
  Hook discovery walked the class hierarchy and collected an overridden hook from both the
  subclass and the superclass; `Method.invoke` on the superclass method dispatches to the
  override, so it ran once for each. An override without the annotation was invoked through its
  annotated parent although it is not a hook. Discovery now follows the `@BeforeEach` /
  `@AfterEach` rules: a subclass method of the same signature supersedes the inherited hook, and
  is a hook only if annotated itself. Before-hooks run superclass first and after-hooks subclass
  first, where they previously both ran subclass first. Pinned by `PerInvocationLifecycleTest`.

- **Detector correctness sweep: 39 detectors, each change pinned by a test that was red first.**
  Reported correct code: `RecordMutableComponentLeak` graded a mutated `java.util.concurrent`
  component, its own recommended fix, as a VERDICT; `ScopedValueMisuse` collapsed a nested
  rebinding into one set entry so the outer scope's `get()` became CRITICAL; `BoxedPrimitiveLock`
  reported every runtime-built lock string, because `obj == obj.intern()` is true for any string
  not yet pooled and pinned it in the pool as a side effect; `ExecutorDeadlock` and
  `FutureBlocking` never drained `queued` on completion, so one finished sibling wait made every
  later round CRITICAL; `Gatherer` demanded a combiner from a sequential gatherer;
  `ThreadPoolDeadlock`'s report fired on any nested submission where the detector's own
  threshold is the pool size; `AtomicNonAtomicUpdate` (VERDICT), `Calendar`, `StringBuilder`,
  `FileChannelPositionRace` and `JdbcConnectionShared` reported accesses made under the
  instance's own monitor, and now consult the lockset like the `Shared*` family;
  `SynchronizerMonitor` called a barrier reused for a second generation a duplicate arrival;
  `BusyWait`, `AtomicNonAtomicUpdate` and `SharedMemorySegmentRace` summed or paired state
  across rounds the runner orders, and now close their round on `markInvocationStart`;
  `ScopeResultEscape` and `ScopeConfigurationMisuse` continued a closed scope when its id was
  reopened in the next round.
  Could not report what they document: `ThreadFactory`'s missing-handler check compared against
  `null` where a live thread returns its `ThreadGroup`; `StampedLock` never read its
  optimistic-read counters; `ParallelStream` dropped a side effect reported before registration.
  Severity at the `failOn` gate: `HighContentionAtomic` carried a bare `HIGH` in its header and
  ranked an advisory as HIGH; `LockContention`'s text shadowed its declared MEDIUM;
  `DaemonThreadHygiene` and `LazyCollectionMisuse` marked no severity in the text the gate reads.
  Record path: null subjects threw `NullPointerException` into the test body from
  `CountDownLatch`, `CyclicBarrier`, `Phaser`, `ReentrantLock`, `ScheduledExecutor`,
  `SharedRandom`, `Timer`, `SynchronizerMonitor` and `Wakeup`; `CompletableFutureChain` appended
  to a plain `ArrayList` from worker threads and NPEd on an unnamed future; `ScheduledExecutor`'s
  exception count and `ReadWriteLockMonitor`'s maximum wait lost updates; `FalseSharing` and
  `MemoryOrdering` iterated a `synchronizedList` without its lock; `StructuredConcurrencyMisuse`,
  `VirtualThreadCarrierExhaustion` and `VirtualThreadCpuBoundTask` appended to instance state in
  `analyze()`, doubling findings on a second call.


### Changed

- **The demo GIF is re-recorded weekly, and only proposed when the demo's output changed.** The
  workflow compared the recording byte for byte, which can never come out equal: the cast carries
  the recording's wall clock, elapsed seconds on every event, an event split that follows PTY
  read timing, and the demo is a recording of an actual race that lands differently each run. It
  therefore opened a pull request after every qualifying merge - five between 2026-08-28 and
  2026-09-03, each a diff of one binary and fourteen timing lines. `tools/demo/normalise-cast.py`
  now reduces a cast to the text the demo says, masking identity hashes, thread ids, durations
  and the verbs in the access-sequence lines; measured on the two recordings from #483, 35
  differing raw lines come out identical. The trigger moves from every push to `main` to a Monday
  schedule plus `workflow_dispatch` (#512).

- **A docs-only pull request no longer runs the full check fan-out.** `e2e-tests`, `load-tests`,
  `codeql`, `inquisitor`, `copilot-review` and `dependency-review` skip a diff limited to
  `docs/**`, `**/*.md`, `.github/ISSUE_TEMPLATE/**` or `LICENSE`; between them that is roughly
  twenty jobs, the largest being the fifteen in `e2e-tests`. The workflows reporting a required
  status context are deliberately not filtered, because GitHub does not read "never ran" as
  "passed" and a pull request whose required check never reported sits at BLOCKED with every
  visible check green. `RequiredCheckIsNeverPathFilteredTest` now fails the build if one ever is
  (#513).
## [1.11.1] - 2026-09-04

### Added

- **A discarded `offer` result is a finding; a checked one stays a count.**
  `BlockingQueueDetector` counted offers that returned `false` but could not say whether
  anyone read the `false`, so a rejected offer stayed context under the saturation finding
  and never became a finding of its own. The defect is not the rejection, which is
  backpressure working: it is the `false` nobody looked at, which is an element dropped with
  nothing in the program knowing.

  The bytecode tells the two apart. A discarded result compiles to a `POP` right after the
  `invokeinterface`; a checked one compiles to `IFNE`, `ISTORE` or `IRETURN`. The weaver
  carries a one-instruction lookahead and replaces that `POP` with a call consuming the same
  category-1 value, so no branch, no handler and no new frames appear and retransformation
  under `disableClassFormatChanges` stays safe. `hasIssues()` now gates on a dropped element
  as well as on saturation, so a `SynchronousQueue`, which cannot saturate, can carry the
  finding on its own. (#454, #462)

### Changed

- **CI stopped queueing behind its own fan-out.** Wall time for `Tests & Build` had grown
  from a 23.4-minute median to 28.9 over three days while every job stayed the same speed
  to the tenth of a minute - at one point 40 runs were queued behind 4 running jobs. Two
  causes, both structural. The `Test Suite` matrix ran nine legs on every pull request, six
  of them `continue-on-error` windows and macos jobs that could never fail a PR and that
  `Build Maven Project` nonetheless waited for; those now run on pushes to `main`, on the
  nightly schedule, and on demand via a new `workflow_dispatch`, which is how an
  OS-sensitive branch still gets all nine before merging. And nine of the nineteen
  workflows had no `concurrency` group, so a force-push left the previous run alive to
  compete with its replacement; every workflow now has one, cancelling in progress for
  pull requests only. `publish.yml` deliberately has none: cancelling a release mid-flight
  is worse than queueing behind it. Nothing left the required set. (#484)
- **The agent-fed hook shims are measured rather than assumed.** The six `Agent*Hooks` classes
  are called only from bytecode the agent rewrites, so PIT reported about 130 of their mutants
  as having no coverage and the roster was read as unmeasurable without an attached agent
  (#427). It was not: a hook is a static method that records and delegates, and a test can
  call it the way woven code would. All six now stand at **0 uncovered and 0 surviving
  mutants**: from the ~130 uncovered #427 opened with, and from the 53 survivors #476 listed
  by method across the four classes that remained.

  What the tests added is the half the earlier ones never asked for. A hook is substituted
  for the call it replaces, so it owes its call site two things beyond reaching a detector:
  it must perform the original operation, and it must return what that operation returned.
  Every `MessageDigest.update`, `Calendar.set` and `Thread.sleep` form is now checked against
  a twin driven through the JDK call directly, `System.gc()` against a cleared weak reference,
  and every predicate in the direction that can fail - a `contains` that is false, a `put`
  with something to displace, an `offer` a full queue refuses, a `tryAcquire` on an exhausted
  semaphore. No production code changed. (#427, #476)

- **31 unwoven sibling overloads now reach their detectors.** The weaver matches an exact
  descriptor, so an unwoven overload produced silence indistinguishable from correct code:
  nothing failed, no log line said a call site was skipped, the detector simply never spoke.
  A corpus row written to fire came back silent, and the gate written for it found 31 gaps
  across the whole weaving surface - among them `Matcher.group(int)`, which is what `find()`
  is followed by; `Semaphore.acquire(int)`, so a pool sized in permits was entirely
  invisible; `BlockingQueue.poll(long, TimeUnit)`, the form production code prefers;
  `NumberFormat.format(long)`; and `Calendar.set(int, int, int)`. Semaphore permits are
  recorded per permit rather than per call, so `acquire(3)` followed by `release(1)` reads as
  the leak of two that it is rather than as balanced.

  `WovenOverloadCoverageTest` enumerates every public overload of every woven method and
  requires each to be woven, refused as a decision, or listed as a tracked gap naming an
  issue. The last three gaps - `Thread.sleep(Duration)`, `Thread.sleep(long, int)` and
  `Map.remove(Object, Object)` - are now woven too, and `KNOWN_GAP` is empty. (#434, #440,
  #441, #456)

- **Three `Shared*` detectors stopped quoting a JDK contract that does not exist.**
  `SharedChecksumDetector` said "None of the JDK implementations are thread-safe",
  `SharedDeflaterDetector` said "They are not thread-safe", and `SharedTimeZoneDetector`
  called reads "effectively safe in practice". The javadoc for `Checksum`, `CRC32`,
  `Deflater`, `Inflater` and `TimeZone` states no thread-safety contract in either
  direction, so all three were the library's inference presented as the platform's word, and
  two of them said it in the message a user reads and might go looking for. Each now says
  what is actually documented and names the gap. `SharedKdfDetector` is untouched: it quotes
  `javax.crypto.KDF` verbatim and is the one member of the family whose claim had a source.
  (#437, #441)

- **Every corpus number names the build behind it.** `corpus-eval` resolves the library from
  the local repository rather than from the reactor, deliberately, because it measures the
  library a user would get. The cost was a failure mode with no symptom: change a detector,
  forget `mvn install`, and every number comes from the previous build while the source says
  otherwise. A row green for four waves failed for no visible reason against a `1.11.0` jar
  built before a detector fix - same version string, different bytes. Report headers now
  name the artifact with a digest, and `ResolvedLibraryIsCurrentTest` fails the run when the
  working tree is newer, naming the command that fixes it. Where there is no working tree it
  reports as unchecked, not as passed. The gate covers the agent jar too, because a
  mismatched pair fails by substituting nothing, with no error anywhere. (#425, #445)

### Fixed

- **A deadlocked worker held the whole JVM open.** The runner cannot interrupt a worker
  blocked on a monitor - nothing can - so a test body that deadlocks leaves its workers
  alive for the life of the process. Those platform workers came from
  `Executors.defaultThreadFactory()` and were therefore non-daemon, which turned a failing
  test into a JVM that could not exit. They are daemon now, which is what virtual threads -
  the default - have always been.

  Surefire hid it completely: `reuseForks=false` gives every test class its own fork and
  kills it. PIT does not, and that is where it surfaced - the weekly mutation job has never
  once completed, because it runs every class in one JVM and then waits for that JVM to
  exit. An instrumented run sat at zero CPU for three hours after its last output, using
  2.3 GB of a 16 GB machine, and ended with the runner reporting orphaned java processes;
  a thread dump of the reproduction showed nothing left but `DestroyJavaVM` and two BLOCKED
  `async-test-worker-*` threads. The same trap was available to any consumer running an
  `@AsyncTest` with `useVirtualThreads = false` outside a forking test runner. (#479,
  `WorkerThreadsAreDaemonTest`)

- **`CountDownLatchDetector` no longer reports a latch that timed out and later fell.** A
  `CountDownLatch` only counts down, and once it is at zero every await returns at once, so it
  cannot succeed and then start timing out again: an await that completed proves the latch reached
  zero, which makes a timeout recorded earlier a wait that started too early rather than a
  `countDown()` that never came. Reporting the latter accuses code that worked, and a slow start
  under load is exactly when it happened.

  `recordAwaitSuccess` is what clears it. Until now that method set a field nothing in the library
  ever read, so calling it had no effect at all (#477) - which also meant the agent's
  `AgentConcurrencyUtilHooks.await` had been recording successes into a void. The record now lives
  against the latch rather than its registry entry, so it works on the agent-fed path, where
  nothing calls `registerLatch`.

- **`LATCH_MISUSE` and `BLOCKING_QUEUE` were agent-fed on paper and inert in practice.** Both
  are classified AGENT-fed in `DetectorFeeds`, which is the claim that attaching the agent
  and writing no instrumentation is enough to reach them. It was false: every record path on
  either detector resolved its state through a registry only the public `register*` methods
  populated, and no hook in `AgentConcurrencyUtilHooks` called one, so both iterated an empty
  map and could report nothing in either direction. The weaving for `countDown`, `await`,
  `offer`, `poll` and `put` was already in place, feeding detectors that could not act on it.

  The hooks now register the subject on first observation. A latch's starting count is read
  off `getCount()` before the operation and the largest reading wins, which is exact because
  `getCount()` never increases and the globally first count-down is preceded by a reading no
  count-down has touched. A queue's bound is `remainingCapacity() + size()` and the widest
  reading wins, because under-reading the bound is what would invent a saturation finding.
  The two timed overloads, `offer(E, long, TimeUnit)` and `poll(long, TimeUnit)`, recorded
  without registering their receiver and are fixed with them;
  `everyQueueHookRegistersItsReceiver` builds each hook's arguments from their types rather
  than from the method name, so an overload added tomorrow is exercised without being named.
  (#436, #446)

- **`HttpClientConcurrencyDetector` lost 12% of requests to a racing registration.**
  `recordClientCreated` is optional, so the ordinary path is that the first
  `recordRequestSent` auto-creates the client state - and that auto-creation was a
  `findFirst()` over an empty map followed by a plain `put`, the check-then-act shape this
  library exists to find, in a detector. Racing threads each built their own `ClientState`
  and each `put` discarded the one before it, so every thread but the last counted into an
  object no longer reachable from the map. Both lost numbers are load bearing: a request
  count that low stops `requests > responses` tripping, and `maxConcurrentRequests > 50`
  stops tripping for the same reason, so the detector went quiet on exactly the contention it
  exists to observe. Measured, not estimated: 352 of 400 requests accounted for, short in 35
  of 100 rounds. The window is one round wide, so the regression test gives each round its
  own detector rather than testing a single registration. (#439)

- **`GathererConcurrencyMisuseDetector` could report nothing under real concurrency.** The
  finding was emitted only when `integratingThreadIds.size() == 2` - an equality test on a
  set the other workers are adding to at that same instant. The thread whose add takes the
  set to two can read it back as five, no other thread sees two either, and the report is
  then never emitted at all. The corpus recording lane is where it showed: 240 body
  executions across six workers produced zero findings, twice over, while the class's own
  tests stayed green because they start their two threads one after the other. The condition
  is now "at least two distinct threads", claimed once through an `AtomicBoolean`.

- **`VolatileArrayDetector` reported per-thread buffers as one shared array.**
  `findArrayInfo` resolved an access by identity **or** name, so distinct arrays sharing a
  label collapsed onto whichever registered first and six private arrays read as one array
  written by six threads. That is a false positive on the standard per-thread-buffer pattern:
  a `ThreadLocal<int[]>` registered under one stable name in every worker is confined,
  correct code. Registration now asks for identity with no name fallback; access resolution
  prefers identity and keeps the label only for an array that was never registered.

- **`WeakHashMapSharedDetector` flagged `synchronized (map)` as loudly as the bug.** The
  detector reduced its input to how many threads touched the map and never joined the
  `SelfGuard.TrackedInstance` lockset rollout, so the guarded twin - every access inside
  `synchronized (map)`, the external synchronization the `WeakHashMap` javadoc asks for -
  drew the same PROMPT/HIGH finding as unguarded sharing. A user who fixed their race was
  told the fix is as broken as the bug. The record path now probes the accessing thread,
  `analyze()` gates on an unguarded access, and the finding carries `SelfGuard.REPORT_NOTE`
  so the report states what the probe can and cannot see.

- **`StaticInitDeadlockDetector` reported wedges that predate the run.** It took no
  construction baseline, so threads another test had left permanently wedged inside a class
  initializer were re-reported by every later detector instance, inside real `@AsyncTest`
  runs included. `DeadlockDetector` already baselines at construction for exactly this
  reason. Surfaced by reproducing pitest's shared JVM with a JUnit `Launcher` harness, where
  it was one of two roots behind 13 failures; the other was six license test classes whose
  shared helper saved the previous system-property value with `Map.putIfAbsent`, which treats
  a null-valued mapping as absent and so let `license.provider` and `ls.store.id` leak
  between tests.

- **Restoring a listener snapshot dropped findings fired during the restore.**
  `restoreSnapshot` cleared the listener list and then refilled it. That is two mutations of
  a shared `CopyOnWriteArrayList`, and a fire landing between them iterated an empty
  registry. Nothing threw: the listener simply never heard about a finding that had been
  reported, and nothing said so. `snapshot`/`restoreSnapshot` is the documented way to scope
  listeners around a block, so a `@BeforeEach` / `@AfterEach` pair restoring while worker
  threads still fire is the ordinary case. The listener set is now one immutable list in a
  volatile field, replaced wholesale, so a reader sees the set before or the set after and
  never a gap; writers take a private lock, readers never do, so firing stays as lock-free as
  it was. Measured on the old behaviour: 102 of 18,000 findings lost, in 10 of 30 rounds. The
  state moved to `ListenerRegistryCore` and `AsyncTestListenerRegistry` keeps every signature
  it had, which japicmp confirms. (#424, #450)

- **A sub-millisecond sleep taken under a lock went unreported.** `Thread.sleep(Duration)`
  and `Thread.sleep(long, int)` truncated to whole milliseconds before recording, and
  `recordSleep` drops anything at or below zero, so a sleep shorter than a millisecond under
  a lock recorded nothing at all - the same silence an unwoven call site produces. The sleep
  is real: measured on JDK 26, `sleep(0, 500_000)` blocks for about 1.5 ms against about
  17 us for `sleep(0)`. `recordableMillis` rounds up only when the millisecond part is zero,
  so `Duration.ZERO` and `sleep(0, 0)` stay silent, because `sleep(0)` is a yield idiom
  rather than a bug. `SleepInLockEventSnapshot.sleepDuration` was documented as nanoseconds
  while both `recordSleep` overloads take milliseconds and the report prints "ms"; the
  javadoc on that public field was simply wrong and a test now pins the unit. (#440, #459)

- **A partial build could strip 93 lines of guardrails out of the root aggregate.** The
  reactor-root aggregate in `CLAUDE.md` and `GEMINI.md` is assembled from the
  `.vibetags-mod-*` files present on disk, one per module, and a region whose file is absent
  is dropped rather than preserved. Those files were gitignored and `async-test-lib` is the
  first module in `<modules>`, so any build that regenerated it on a tree where the other two
  had not yet produced theirs wrote an aggregate holding only its own block. Version skew was
  proposed as the cause, tested, and ruled out: the locally installed and the published
  vibetags-processor 1.3.0 are different artifacts, but both delete the identical 93 lines
  from the same reproduction. The three files are committed now, so every checkout carries
  every region. `GuardrailAggregateCoversEveryModuleTest` is the gate. (#423, #460)

- **A concurrent-initializer test asserted on a guess and on the machine.** Its premise,
  "both are inside their initializers now", was a fixed `Thread.sleep(5)`, so a run where
  that was wrong passed for the wrong reason and said so to nobody; each progressing
  initializer now counts down on entry and the test awaits it. And the margin was the
  runner's: the initializers take 20 ms against a 150 ms production window between samples,
  so a loaded machine starving those threads past the second sample turned ordinary class
  loading into a reported deadlock. `SECOND_SAMPLE_DELAY_MS` is a package-private field the
  test widens and restores, which changes nothing about what is asserted. (#457, #458)

## [1.11.0] - 2026-08-30

### Added

- **The corpus eval has its own workflow, `corpus.yml`.** It was a job inside `e2e-tests.yml`,
  which is where things that consume the built artifact live. This eval answers a different kind of
  question - whether a finding on somebody else's code means their code is wrong - and publishes
  numbers the README and the trust tiers both rest on, with nine detectors carrying `VERDICT` on
  the strength of pairs measured in it. It now has its own history, its own badge and a
  `workflow_dispatch` for running it against a library change without the whole end-to-end suite.

  The three per-JDK legs keep the names they had, so anything naming `Corpus Eval (Java 21)`
  individually is unaffected. A new summary job named **`Corpus Eval`** is the stable required
  check for the workflow, mirroring `E2E Tests`; **it has to be added to branch protection**, since
  removing the leg from the `E2E Tests` aggregate is what took the corpus out of that gate. The
  uploaded artifacts are renamed from `e2e-corpus-eval-report-java-<version>` to
  `corpus-eval-report-java-<version>`, and the analysis document is updated to match.

- **A `MUST_STAY_SILENT` corpus row can no longer pass by never calling its detector.** A silent
  row passes when its detector says nothing, and a row that never calls the detector satisfies that
  for free. One was: the silent half of `CONCURRENT_MAP_CHECK_THEN_ACT` was three lines of Caffeine
  with no detector call in them. `SilentRowPremise` now reads the lane's own source and requires
  each silent row to address the detector it names, following one level of helper because the lane
  uses one. The offending row was removed rather than repaired, and why it cannot be repaired is
  the point: a correct use of a `ConcurrentMap` has no check-then-act to record, so for that
  detector the correct twin is unrecordable. Nine silent rows now back a `VERDICT` tier, so this
  guards live claims. (#410)

- **`ExecutorShutdownDetector` now says what it is for.** It reported as a general-purpose thread
  leak check and is not one: it reports only executors declared through `recordExecutorCreated`,
  and that declaration means "this scope created it and owns closing it". An executor the code was
  handed - a shared static pool, an injected dependency, a framework-managed one - is untracked,
  because not closing it is correct. Two tests pin both sides: an undeclared executor draws nothing
  however many tasks it takes, and declaring a borrowed one reports correct code, which is the cost
  of the design rather than an accident of it. No behaviour changed; the rule was already narrow
  and the javadoc was what claimed otherwise. It also records why the detector is not agent-fed:
  weaving would declare every executor in the program and produce that second case everywhere.
  (#387)

- **The corpus numbers in prose are checked against the corpus.** `README.md` said 42 subjects,
  20 of 20 and 0 of 22 while the module measured 82, 22 of 22 and 0 of 60, and its own agent bullet
  said 21 in the same breath as its evidence section said 5. Corrected, and `CorpusClaimsInDocsTest`
  now fails when a stated denominator stops being true. The agent bullet also no longer says 21
  detectors "fire" on unmodified code: 21 can *see* it, and on 82 third-party subjects two of them
  produced every finding.

- **`CONCURRENT_MODIFICATIONS` reached `TrustTier.VERDICT`, taking it to 19 of 146.** It was one of
  three detectors held back when the corpus evidence channel landed, because its recording pair
  joined two different classes and so separated on the type as much as on the defect. Revisiting it
  for #406 found the detector is lock-aware: it intersects the locks held across every recorded
  mutation and reports only an empty intersection. A same-class pair therefore exists, and now
  does - one `CursorableLinkedList` mutated by six threads with no visible lock, a second mutated
  by six threads under the collection's own monitor. Removing that monitor makes the silent row
  fire, which is the check the promotion rests on.

- **The check-then-act silent row exercises the detector now.** `CONCURRENT_MAP_CHECK_THEN_ACT`'s
  `MUST_STAY_SILENT` row called no detector API at all, so a detector that fired on every single
  `recordCheckThenAct` would have passed it. A same-class row was added: the same map class and the
  same recorded check-then-act as the firing row, on a key private to each thread, which the
  detector must decide is not a site. Giving it one shared key makes it fire.

- **`CACHE_CONCURRENCY` and `CONCURRENT_MAP_CHECK_THEN_ACT` stay `PROMPT`, with the reason
  recorded.** Neither is a missing pair. `CACHE_CONCURRENCY` asks the map's own type whether it
  synchronizes itself, so given one class both halves of a pair get the same answer by
  construction, and it consults no lock, so a correctly guarded `HashMap` draws the same finding as
  a raced one. `CONCURRENT_MAP_CHECK_THEN_ACT` is classified by its caller: `recordCheckThenAct` is
  the assertion that a check-then-act happened, and the detector's own decision is only the
  more-than-one-thread threshold.

- **The corpus eval's true-positive side is gated now, not only reported.**
  `CorpusGates.theUnsafeGroupIsDetected` passed on one finding *or one crash* anywhere in the
  documented-not-thread-safe group, and three of those subjects throw on most runs, so the crash
  half satisfied it alone: both detectors that produce every finding in that corpus could have gone
  silent on all 22 subjects and the module would still have published its detection table green.
  It now requires 85% of the group to draw a finding and requires `AtomicityValidator` and
  `SharedCollectionDetector` each to report on at least one of them, with crashes counting towards
  neither. Verified by breaking it: silencing `SharedCollectionDetector` drops detection to 16 of
  22 and fails the floor of 18, where the old gate stayed green.

- **The documented-safe denominator went from 23 subjects to 60.** A zero over 23 bounds the
  false-positive rate near 13% at 95% confidence, because the rule of three sets that bound from
  the size of the denominator rather than the length of the run of zeroes. Sixty puts it at 5.0%.
  The 37 added are the JDK's own concurrent collections and `StringBuffer`, the commons-lang3
  concurrent package, the collections4 synchronized decorators and `StaticBucketMap`, guava's
  interners, synchronized wrappers, concurrent set, `MapMaker` map, `HashFunction` and `Cache`,
  caffeine's `AsyncCache`, `AsyncLoadingCache` and `LoadingCache`, netty's unpooled allocator and
  spring's `DefaultConversionService`. Each was chosen for shared mutable state behind a real
  mechanism; no stateless utility class is among them, because one would enlarge the denominator
  without ever having been able to draw a finding. Measured on JDK 26: 82 subjects, zero findings
  on all 60 documented-safe ones, every new subject carrying 421 to 29,764 observed events.

- **Eight detectors reached `TrustTier.VERDICT` on evidence the corpus already held.** Eleven of
  the twelve detectors the corpus recording lane measures in both directions sat at `PROMPT`,
  because `DetectorTrustCoverageTest` resolves VERDICT evidence by reflection over
  `async-test-lib`'s own test methods and `corpus-eval` is downstream of it: the pairs were
  structurally inadmissible rather than judged insufficient. A new resource,
  `META-INF/async-test/verdict-evidence-corpus`, names each pair, and both modules check it - the
  library refuses a VERDICT row nothing backs and a line naming a non-VERDICT detector, and
  `CorpusGates` resolves every id against its recording rows. `SHARED_JSON_MAPPER_RECONFIG`,
  `SHARED_MESSAGE_DIGEST`, `SHARED_STATEFUL_CRYPTO`, `CONCURRENT_MAP_COMPUTE_RECURSION`,
  `SYNCHRONIZED_COLLECTION_ITERATION`, `SHARED_ITERATOR`, `MUTABLE_MAP_KEY` and
  `JDBC_CONNECTION_SHARED` are promoted, taking VERDICT from 10 of 146 to 18. `CACHE_CONCURRENCY`,
  `CONCURRENT_MAP_CHECK_THEN_ACT` and `CONCURRENT_MODIFICATIONS` are deliberately not: their pairs
  are two different classes, so what separates fire from silence is the class as much as the
  defect. A build gated on `minTrust = TrustTier.VERDICT` now acts on 18 detectors rather than 10.

- **A 45th subject: Jackson's `SequenceWriter`, the first whose hazard is its own cursor.**
  Jackson is explicit - *"Instances of `SequenceWriter` are stateful, and not thread-safe"*. Every
  other Jackson subject is either immutable (`ObjectReader`, `ObjectWriter`) or safe once
  configured (`ObjectMapper`), so this is the library's only subject whose hazard is mutable
  position rather than reconfiguration. 24,949 accesses, detected by `AtomicityValidator` and
  `SharedCollectionDetector`, and **239 recorded crashes** - the documented hazard demonstrating
  itself rather than being taken on trust.

- **A 44th subject, and the first two-dimensional one: guava's `HashBasedTable`.** Guava documents
  it as *"not synchronized. If multiple threads access this table concurrently and one of the
  threads modifies the table, it must be synchronized externally"*. Every other collection subject
  is one-dimensional, and a `Table` put reaches through a backing map into an inner one - so this
  is also the first subject where the mutation the agent has to see is nested rather than direct.
  It saw it: 3910 accesses, detected by `SharedCollectionDetector`, taking documented-unsafe
  detections from 20 to 21 with no false positive anywhere in the lane.

- **A 43rd subject for the agent-on lane: guava's `LoadingCache`.** Guava documents it as
  "expected to be thread-safe, and can be safely accessed by multiple concurrent threads", and the
  loading path is the interesting one - a miss makes one thread compute while the others wait on
  the same entry, which is where a cache looks most like a race to anything watching. It is not
  one, and the run observed 10,670 accesses through it with zero findings. Guava's cache was the
  one obvious documented-safe class in the corpus libraries that was not yet a subject; Jackson's
  `ObjectReader` and `ObjectWriter` were checked first and are already covered.

- **A twelfth detector gets a denominator, and it is the lane's tightest pair.**
  `MutableMapKeyDetector`: both rows file the same commons-lang3 `MutableInt` as a key in the same
  map, and differ only in whether the body then mutates it. Nothing about the subject separates
  them, so only the detector's model can. It is also the lane's first row whose hazard is not a
  race - a key mutated after insertion moves its hash away from the bucket it was filed under, and
  synchronization does not repair that.

- **An eleventh detector gets a denominator, and the row documents its own limit.**
  `ConcurrentModificationDetector` now has a pair: commons-collections4's `CursorableLinkedList`,
  which says in bold that it is not synchronized, fires; a JDK `CopyOnWriteArrayList` stays silent.
  The silent twin is JDK rather than third-party for a reason worth stating - the detector
  recognises safety by package prefix, so until #395 is settled *no* third-party collection can
  hold that row, because every one of them reports.

- **A sleep inside a `synchronized` method is caught** (#388). A synchronized *block* compiles to
  a `MONITORENTER` the field weaver rewrites, so the lockset learns the monitor; a synchronized
  *method* takes its monitor from the `ACC_SYNCHRONIZED` access flag and compiles to no instruction
  at all, so `HeldLocks.topHeld()` answered `null` inside a method that plainly held a lock. Same
  bug, and only one of the two shapes was visible.

  It was filed as blocked, on the reasoning that the lockset would have to learn the monitor - a
  push on method entry and a pop on every exit including the exceptional one, which needs a handler
  and a branch, which needs new stack map frames, which `AsyncTestAgent`'s
  `COMPUTE_MAXS, never COMPUTE_FRAMES` note rules out.

  The lockset does not have to learn it. The weaver already knows at weave time that the enclosing
  method is synchronized and what it locks, so it loads that monitor and calls a hook taking it -
  `this` for an instance method, the class for a static one. One more value on the stack, no branch
  and no handler, which is precisely what that note permits.

- **`ConcurrentModificationDetector` stops reporting every thread-safe collection outside
  `java.util.concurrent`** (#395). It decided safety from the package prefix, so only the JDK's own
  concurrent collections were recognised and every correct third-party one was reported - measured
  on guava's `ConcurrentHashMultiset` and commons-collections4's `SynchronizedCollection`, both
  documented thread-safe and both firing.

  Fixed by reading the naming convention rather than the package: `Concurrent*`, `CopyOnWrite*`,
  `Synchronized*`. A denylist would also have closed it, at the cost of going silent on
  commons-collections4's documented-unsafe maps - a worse trade for a detector whose job is
  finding those. Both false positives are gone and every unsafe subject still fires, including
  ones a denylist would have lost.

  A convention is not a proof, and the residue is pinned rather than hidden: a collection that is
  thread-safe and says so nowhere in its name is still reported.

- **A fifth false positive is pinned rather than left invisible.**
  `ConcurrentModificationDetector` decides whether mutation is safe from the collection's package
  name, so guava's `ConcurrentHashMultiset` and commons-collections4's `SynchronizedCollection` are
  both reported while the JDK equivalents stay silent - measured, not inferred. There is no clean
  fix by interface (Java has no thread-safe-collection marker, and the API is `Collection`-typed so
  `ConcurrentMap` does not apply), and inverting the allowlist into a denylist trades these for
  false negatives, which is a decision about the detector's stance. Filed as #395 and pinned by a
  test using a local thread-safe collection, so it measures the model rather than a dependency.

- **The corpus recording lane gives a tenth detector a denominator.** `SharedIteratorDetector`
  now has a pair against Guava's `ConcurrentHashMultiset`, documented as supporting "concurrent
  modifications" with "atomic versions of most `Multiset` operations". The detector's message
  claims the hazard stands "even when that collection is itself a concurrent collection", and this
  is the row that holds it to that: both rows call `hasNext()` on an iterator of the same
  collection and differ only in whether the iterator object is shared. The shared row fired, the
  per-thread row stayed silent.

- **The corpus recording lane gives a ninth detector a denominator.**
  `SynchronizedCollectionIterationDetector` now has a both-directions pair against
  `org.apache.commons.collections4.collection.SynchronizedCollection`, whose class javadoc states
  the contract outright: *"Iterators must be manually synchronized"*, with the code. Both rows
  traverse an identical decorator and differ in one bit - whether the lock was held - so the
  detector gets the same evidence apart from the thing its model turns on. The unlocked row fired,
  the locked row stayed silent, and the class is documented thread-safe in both, which puts this
  with the check-then-act pair: the class is right and the caller is wrong.

  Writing the row is what found the registration defect below. `recordIterationStarted` ignores a
  wrapper it was never told about, so registration is load-bearing, and the row could not have
  been written without hitting it.

### Fixed

- **The accuracy eval's harness no longer swallows a worker death** (#413). The one-off Gradle
  failure of `CONCURRENT_MODIFICATIONS`'s `MUST_FIRE` case was never the detector: the scenario's
  two locks deliberately do not exclude each other, so the raced `ArrayList` itself can throw from
  `add` - reproduced at 5 in 3 million barrier collisions - and the dying worker skipped the
  recording that followed. `onTwoThreads` now rethrows a worker's failure after the join, with the
  worker's own exception as the cause, and the raced mutation is recorded whether or not the raced
  object crashed. The detector and its lockset were sound throughout.

- **Three detectors erased what they had already seen, every time a worker re-declared its
  subject.** `recordWrapperCreated`, `recordFutureCreated` and `recordExecutorCreated` each
  installed a fresh state object with `map.put`, so the unsafe-iteration count, the
  handler-registered flag and the submitted-task count were reset on every call. An `@AsyncTest`
  body runs once per worker per invocation, and
  `SynchronizedCollectionIterationDetector`'s own usage example calls it from inside one - so a
  user following the documentation lost every observation made before the last worker got there.
  All three now use `computeIfAbsent`.

  `RegistrationIsIdempotentTest` exists precisely for this and did not catch it, because it scans
  `register*` and these are named `record*`. It now also scans `record*Created`: a name ending in
  `Created` declares that a subject exists and never begins an episode, which is what makes the
  suffix safe to gate on.

- **The idempotence gate had two holes that let a broken registration read as correct.** Its
  checks are substring tests over the method body, so a comment explaining *why* a method uses
  `computeIfAbsent` contained the word `computeIfAbsent` and the method passed while still calling
  `put` - the comment documenting the rule switched the rule off. Comments are now stripped before
  the checks run. Separately, accepting any `!= null` plus any `return` as a lookup-then-return
  guard let an unrelated `name != null` ternary count; requiring `.get(` instead went too far and
  flagged `VolatileArrayDetector.registerArray`, the pattern the gate recommends. It now requires
  the null-check to be on a call result, which a parameter cannot be.

- **A lock you declared bought nothing from `ConcurrentModificationDetector`.** Two threads
  mutating an `ArrayList` is the finding, and it stood even when one lock covered every mutation
  and the caller had said so through `AsyncTestContext.holdingLock`. The detector had no lock
  model at all - not one reference to `HeldLocks` or `SelfGuard` - so correct code that took the
  trouble to describe itself was reported anyway. It now intersects the held lockset per mutation
  and stays silent when one visible lock covered all of them. Hand-rolled
  `synchronized (theList)` counts too, with no declaration.

  An **undeclared** lock still reports, and that is deliberate rather than a leftover:
  `HeldLocks.members(0L)` returns the empty set, so an unlocked access collapses the intersection
  and the finding stands. Silence bought by a lock nobody can see would be silence bought by
  nothing. `DetectorAccuracyEvalTest` pins both directions, plus the case a weaker model would get
  wrong - two threads each holding their *own* declared lock are still racing.

### Changed

- **The lockset intersection is one implementation instead of a candidate for two.** It lived as a
  private class nested two levels inside `AtomicityValidator`, so the next detector that needed it
  would have copied it, and a copied lockset is the twin-kept-in-agreement-by-convention this repo
  gates against elsewhere. It moves to a package-private `Lockset`. Pure extraction, and verified
  as one: `AtomicityValidatorTest` and all 70 accuracy-eval cases passed unchanged before any
  behaviour was added.

## [1.10.0] - 2026-08-28

### Added

- **An explicit `System.gc()` is caught with no instrumentation, and the static path has a second
  user.** `ExplicitGcDetector` reports a call that requests a full stop-the-world pause in the
  middle of a concurrent run: it inflates every latency the run measures, invents timeouts nothing
  else would have caused, and reschedules the very interleavings the run exists to explore. It was
  reachable only through a hand-written `recordGcInvocation` call, so it found the pause only for
  someone who already suspected it.

  `System.gc` is an `invokestatic`, so it needed the path `Thread.sleep` opened - and cost one
  table entry and one hook rather than another visitor, which is the argument for having built that
  path as a mechanism instead of special-casing one call. **21 of 146 detectors now work on code
  the user did not modify**, against 5 at the start of this series.

  Unlike the sleep, this one takes no lockset guard: a sleep is rate limiting, back-off or polling
  far more often than it is a bug, while an explicit collection is the finding whoever asked for
  it. The negative direction therefore pins something else. `ExplicitGcWeavingSparesGcFreeCodeTest`
  exercises the *other* static entry - a bean that sleeps and never collects - and requires
  silence, because a table whose two static entries were bound to each other's hooks is a fault no
  test calling only `System.gc()` could reveal: in that direction both bindings give the same
  answer.

- **A sleep inside a lock is caught with no instrumentation, through the agent's first static
  substitution.** Whether a `Thread.sleep` is a bug depends entirely on whether a lock was held,
  which no stack trace records and `Thread.holdsLock` can only answer about an object you already
  named. `HeldLocks` has known it all along, so the two halves only had to be introduced - except
  that the substitution rewrote `invokevirtual` and `invokeinterface`, and `Thread.sleep` is
  `invokestatic`, so the one call the detector exists for was the one it could not see (#386).

  The weaver now has a static path. It is simpler than the virtual one rather than riskier: no
  receiver on the stack, so the hook's descriptor is the call site's unchanged, and a static does
  not dispatch on subtype, so the owner is matched exactly instead of by assignability.
  **20 of 146 detectors now work on code the user did not modify**, against 5 at the start.

  Two things had to be found by probing rather than reasoning. The hook first called
  `recordSleep(millis)`, which resolves held monitors through `ThreadMXBean` - blind to virtual
  threads, which the runner uses by default, so it answered "none" for every worker; it now names
  the monitor and routes through `Thread.holdsLock`. And the positive fixture used a
  `synchronized` method, which compiles to an access flag and emits no `MONITORENTER`, so the
  lockset never learned the monitor was held. The fixture uses a `synchronized` block; the gap is
  #388.

  Both directions measured, and the negative decides whether this can ship at all: rate limiting,
  back-off and polling are all sleeps outside a lock and vastly outnumber the bug, so
  `SleepInLockWeavingSparesSleepOutsideLockTest` requires silence on the same substituted call with
  the lock released first.

- **A leaked semaphore permit and a dropped queue offer are now caught with no instrumentation.**
  `Semaphore`, `CountDownLatch` and `BlockingQueue` are plumbing: a test author instruments a
  domain object because they suspect it, and nobody instruments a semaphore three layers down in
  the class under test. That is why the four detectors for them were unreachable in practice rather
  than merely inconvenient.

  `AgentConcurrencyUtilHooks` substitutes `acquire`, `tryAcquire`, `release`, `countDown`, both
  `await` overloads, `offer`, `poll` and `put`. Unlike the shared-instance family, sharing is the
  whole point of these objects, so what the hooks record is the operation and its outcome: the
  boolean an `offer` discards, and the timed `await` that expired, are the entire finding.

  **19 of 146 detectors now work on code the user did not modify** - 16 agent-fed and 3
  zero-config - against 5 at the start of the day. The corpus eval reports 0 findings from all 19
  across 22 documented-thread-safe classes from seven third-party libraries.

  The first version of the fixture proved something else by accident. It gave the semaphore four
  permits and leaked every one, so the fifth `acquire` blocked forever and the round timed out
  instead of reporting. The timeout message named the finding anyway - "1 detector finding(s)
  recorded before the timeout: SemaphoreMisuseDetector" - which is the summary added earlier in
  this release doing exactly its job. The fixture now holds far more permits than the run consumes,
  because a leak demonstrated by deadlocking is demonstrated in the least useful way available.

- **A cached `Calendar`, `StringBuilder`, `DecimalFormat` or `java.util.Formatter` is now caught
  too.** Second tranche of the same shape: each is expensive or awkward to build, so it gets
  hoisted to a field, and the class quietly stops being safe to call concurrently. Each had a
  detector already, and each of those was reachable only through a hand-written `record` call.

  With this, **15 of 146 detectors work on code the user did not modify** - 12 agent-fed and 3
  zero-config - against 5 at the start of the day. The corpus eval reports 0 findings from all 15
  across 22 documented-thread-safe classes from seven third-party libraries.

  `StringBuilder` deserves its own note, because it is used constantly and correctly. Only an
  explicit builder is woven: javac has compiled string concatenation to `invokedynamic` since JDK
  9, so `"a" + b` never reaches the substitution. `NumberFormat` rather than `DecimalFormat`
  anchors the number entry, because the abstract parent is what a field is usually typed as and no
  JDK subclass of it is thread safe. `RunnerAllocationBudgetTest` still passes, which is the gate
  that matters for six new entries on call sites this common.

- **A `SimpleDateFormat` cached in a field is now caught with no instrumentation, and so are a
  shared `Matcher` and `MessageDigest`.** Hoisting a formatter to a field because constructing one
  is expensive, and thereby making the class unsafe to call concurrently, is one of the oldest bugs
  in Java. The library has had a detector for it throughout, and it was reachable only through a
  hand-written `recordFormat` call, so it found the bug only for a test author who already
  suspected it.

  `AgentSharedInstanceHooks` and a third weaver table substitute the call sites - `format`,
  `parse`, `find`, `matches`, `group`, `update`, `digest` - which is the one place the instance and
  the calling thread are both in hand. Agent-fed goes from 5 detectors to 8, and with the three
  zero-config ones **11 of 146 detectors now work on code the user did not modify, against 5 at the
  start of the day**.

  The table is deliberately short. Each entry costs a rewritten instruction in every woven method
  that calls it, and these three earn it by being common and unambiguous: none has a thread-safe
  subclass that a call site could be holding. `Random` is absent for exactly that reason -
  `ThreadLocalRandom` extends it, and substituting there would record instances that were safe all
  along.

  Both directions measured. `SharedInstanceWeavingTest` shares one formatter across four threads
  and requires the finding; `SharedInstanceWeavingSparesConfinedUseTest` constructs one per call -
  the standard fix - and requires silence, because a false positive on the fix would be worse than
  not detecting the bug. Verified failing first: removing the substitution fails the positive test.
  The corpus eval agrees: 22 documented-thread-safe classes from seven third-party libraries, 0
  findings from all eight agent-fed detectors.

  The corpus module's `DetectorExposure` needed a correction the change exposed. It read agent-fed
  as "fed in the attached lane only", which stopped being true the moment a detector with an
  existing hand-recording subject moved from `RECORDING` to `AGENT`: the subject then recorded into
  a denominator the table called zero. Agent-fed now means the woven streams can feed it, not that
  a hand-written call is impossible.

- **Attaching the agent now catches a lock-order inversion with no instrumentation.** The agent has
  substituted every `Lock.lock()`, `unlock()` and `tryLock()` call site since collection weaving
  shipped, and handed all of it to `HeldLocks`, which answers exactly one question: was this access
  guarded. `LockOrderValidator` asks a different question of the identical event stream - while
  holding one lock, which other did this thread want - and was reachable only through a
  hand-written `recordLockAcquisition` call. So a user who attached the agent, wrote a plain
  `@AsyncTest` and inverted their lock order got silence, while the data that would have caught it
  was already flowing past. The same held for `LockLeakDetector` and `TryLockMisuseDetector`, whose
  whole input the substitution also already carries.

  `AgentLockHooks` now delivers to all three, so the agent-fed set is 5 rather than 2, and two of
  the three additions are `VERDICT` tier - the tier whose findings mean the code is wrong. That
  matters beyond three detectors: of 146, five now work on code the user did not modify, against
  two before, and the rest still need a `record` call the user writes by hand.

  Measured both directions, because a detector that fires on correct code is worse than one that
  stays quiet. `LockWeavingFeedsLockDetectorsTest` drives two `ReentrantLock`s in opposite orders
  through woven call sites and requires the finding;
  `LockWeavingDoesNotFlagConsistentOrderTest` drives the same shape with one consistent order and
  requires silence. They are separate classes on purpose: a `Violation` carries no test identifier,
  so two fixtures sharing one `AsyncFindings` scope cannot be told apart and the negative assertion
  would pass whether or not the detector ever ran. The corpus eval agrees on the safety half - 22
  documented-thread-safe classes from seven third-party libraries, 0 findings from all three.

  `DetectorFeedCoverageTest` had a hole this change walked through: it derived the agent-fed set
  reflectively from `TelemetryBridge` and `AgentCollectionHooks`, and no third wiring class existed
  when it was written, so a stream could be routed into a detector with the table still calling it
  `RECORDING`. It now reads `AgentLockHooks` too and fails if the delivery is removed without the
  detector being reclassified.

- **A weekly job runs the disabled example demonstrations, which nothing did.** Each one says, in
  its `@Disabled` reason, "Remove @Disabled to see X detected by YDetector", and that sentence was
  unchecked: an audit on 2026-08-25 enabled all 97 by hand and 72 passed. `ExampleDisabledDemoTest`
  closed the static half - every disabled `@AsyncTest` sets `failOn`, so it *can* fail - but all 27
  in #346 passed that check while reporting nothing.

  `example-demos.yml` enables every demonstration without editing a file, using JUnit's own
  `junit.jupiter.conditions.deactivate`, runs the examples reactor three times, and
  `.github/scripts/disabled_demo_report.py` sorts every demonstration by what happened to it. The
  inversion is the design: **a demonstration that passes is the finding**, which is why it cannot
  live in the examples pipeline, which asserts the opposite. Three runs, because a few
  demonstrations are inherently probabilistic and three was the minimum that separated "never
  fires" from "fires sometimes"; only a demonstration that passes in *every* run fails the job.

  The first measurement, over three full runs on 2026-08-26 across 98 demonstrations: 70 fired
  every run, 5 passed every run (#362), 2 passed in some runs, 21 failed for a reason other than
  their detector's finding (#363), 0 never ran. All 27 from #346 were in the first group. After
  #362 and #363, over three runs of the same shape: 86 fire on the `failOn` gate, 8 hang with the
  timeout naming their finding, 1 is JDK-bounded, and the other four rows are empty across 95
  demonstrations. `.github/known-silent-demos.txt` is empty and keeps the record of what its five
  entries turned out to be. The script carries a `--self-test` the workflow runs first, because a
  job whose entire output is "nothing passed" is worthless if its parser has quietly stopped
  matching (#359).

- **`LockDowngradeDetector` detects the unsafe downgrade, which is what its name promised and
  nothing did.** It reported read-to-write upgrades only — the condition
  `LockUpgradeDeadlockDetector` already covers — and its own javadoc listed the correct downgrade
  as "not flagged" without mentioning the incorrect one. The missing case is releasing the write
  lock *before* acquiring the read lock: the lock is free in between, so what comes back from the
  read need not be what was written. The correct downgrade takes the read lock while the write
  lock is still held.

  The finding is evidence-gated on purpose. "Released write, then acquired read" is also what
  correct code produces when a thread writes one thing and later reads something unrelated, and
  nothing in the recorded events distinguishes the two, so reporting on the shape alone would
  flag correct code. It is reported when another thread is observed taking the write lock inside
  the gap — a fact about the run, and the exact condition that makes the downgrade unsafe. The
  cost is a false negative on a gap nobody entered, which is the trade this library states rather
  than hides. Three directions are pinned in `DetectorAccuracyEvalTest`: fires with a writer in
  the gap, silent on the correct downgrade however contended, silent on the shape alone.
  `examples/56-lock-downgrade` has its demonstration back, and it fails when enabled: 40, 45 and
  44 of 160 downgrade-shaped sequences had a writer inside the gap, over three runs.

  The upgrade finding stays, and now says in the javadoc that it duplicates
  `LockUpgradeDeadlockDetector`; the duplicate report is gone (see Fixed, #361), while retiring
  one of the two `DetectorType` constants is an API change, since `DetectorType` is locked, and is
  still tracked separately. Upgrade findings also collapse to one line per lock with a
  count, the way #351 required of the common-pool detector (#355).

- **The corpus recording lane gives seven detectors a denominator instead of four.**
  `SharedMessageDigestDetector`, `SharedStatefulCryptoDetector` and `ResourceLeakDetector` each
  gain a `MUST_FIRE` / `MUST_STAY_SILENT` pair over unmodified JDK and Netty subjects. The three
  vary the axis the first four did not: the digest pair differs by a lock (one instance, six
  threads, one row holding the digest's own monitor), the crypto pair by confinement (one shared
  `Mac` against one per thread), and the resource pair by the release call itself (a Netty
  `ByteBuf` acquired and released against the identical lifecycle without the release). Each
  silent row was driven red first, by removing exactly the thing it is about.
  `ConcurrentMapComputeRecursionDetector` was a named candidate and is deliberately absent: a
  nested same-key `computeIfAbsent` throws before the inner mapping function runs, so the
  recording it needs cannot be observed, only constructed (#338, follow-up in #341).

### Changed

- **`ConcurrentMapComputeRecursionDetector` now reports a mapping function that re-enters its
  own map under any key, not only the key it is computing.** The rule was keyed on map, key and
  thread together, and `ConcurrentHashMap`'s contract is not key-scoped: "the mapping function
  must not modify this map". The cost was visible in this repository.
  `examples/40-concurrent-map-recursion` is the detector's own example, its bug is a
  different-key re-entry, and its detection test is `@Disabled`, so nothing had noticed that
  removing `@Disabled` would not produce the finding its README promised. Measured over 200
  fresh maps, that shape ran and returned 198 times and threw twice, on the runs where both keys
  landed in the same bin, so the wider shape is also the quieter one. Nesting into a *different*
  map is still not reported, and has a corpus row and a unit test holding that boundary: a
  mapping function that fills some other cache is ordinary layered-cache code. The two findings
  are listed separately in the report because their consequences differ (#343).

- **Example 40 now demonstrates what it claims.** Its test recorded around `getNeighbors("A")`
  rather than inside the mapping function, which is one balanced start and end per body
  execution and no nesting at all, so it would have reported nothing under either rule.
  `GraphService` exposes two no-op `Consumer<String>` hooks, the test wires them to the
  detector, and the test sets `failOn = FailOn.HIGH, minTrust = TrustTier.PROMPT` because
  `failOn` defaults to `NONE` and this detector is `PROMPT` tier. With `@Disabled` removed the
  run now fails with the report naming both keys, which is what the README always said it
  would (#343).

- **A static reference store now carries the value it published, and a static single-check cache
  can earn the settle excuse.** The weaver reached the stored value for `PUTFIELD` only; a
  `PUTSTATIC` of a reference type reported "not known", because a static store has just the value
  on the stack with the class constant pushed above it, and reaching it needs
  `DUP; LDC class; SWAP` rather than `DUP2`. Two things followed. The narrowing #326 added never
  reached `if (INSTANCE == null) INSTANCE = create()` at class scope, which is the same
  double-submit defect one scope up. And the per-instance excuses were gated on a non-zero
  receiver identity, which a static field never has, so the settle rule was not consulted for one
  either: every raced static field reported, whatever it published. `AtomicityValidator` now lets
  the identity-0 group reach those excuses when the group carries stored-value evidence, which
  only a weaver-observed static reference store can produce. A caller that records nothing about
  the value, an older agent, a primitive store and every pre-agent overload all report 0 and keep
  the answer they had (#337).

### Fixed

- **`SleepInLockDetector` was inert in every real run, and nothing said so.** Every `recordSleep`
  returns early on a `monitoring` flag that defaults to `false`, and the only caller of
  `startMonitoring()` anywhere was the detector's own unit test. `DetectorRegistry` constructed it,
  `ifIssue` wired its report, `detectSleepInLock` defaulted to `true` - and it recorded nothing,
  ever. A clean report meant only that nobody had asked. The registry now starts it.

- **`docs/DETECTOR_CATALOG.md` said "the sixteen above" over a list of seventeen.** The heading and
  the list were updated when `SleepInLockDetector` joined; the numeral in the prose below them was
  not, and no gate reads it - `DetectorFeedCoverageTest` checks the heading and the membership.
  It now reads eighteen, with the entry this release adds.

- **The demo GIF workflow had failed on every run since branch protection went on, and two faults
  hid the fact.** `demo.yml` re-recorded the README demo and pushed the result straight to `main`,
  which branch protection rejects outright:

  ```
  remote: error: GH006: Protected branch update failed for refs/heads/main.
  remote: - Changes must be made through a pull request.
  ```

  That push could not have succeeded on any run, and its retry loop could not have rescued it: the
  step that stamps a version into `tools/demo/pom.xml` leaves the tree dirty, so the rebase died on
  `cannot rebase: You have unstaged changes`. The workflow now commits to its own branch and opens
  a pull request, and reverts the version stamp first.

  The second fault is why nobody noticed the first. The same workflow filtered on `paths: src/**`,
  and there has been no top-level `src/` since this repository became a reactor, so a library
  change never re-recorded the demo the library is the subject of. It now watches
  `async-test-lib/src/main/**`.

  Neither is visible from the pipeline. A push to a protected branch fails *after* the merge, so no
  pull request goes red for it, and a dead path filter produces no run at all - which looks exactly
  like nothing to do. `WorkflowPushTargetAndPathsTest` now fails on either.

- **The 2.0.0 roadmap said `AsyncTestConfig`'s boolean surface was deprecated. It never was.**
  Train 3 lists "remove the deprecated public boolean fields/builder setters from
  `AsyncTestConfig`", and the same document's Consumers rule requires every Train 3 removal to ship
  deprecated first. Measured: ~146 `public final boolean detect*` fields and 140
  `detect*(boolean)` builder setters, and not one of them carries `@Deprecated`. The clock the plan
  depends on has never started, and the plan did not know it (#383).

  The roadmap now says so, and says what the other items cost. The `@AsyncTest` attributes and the
  `AsyncTestContext` accessors are ready - both deprecated, both naming their replacement - so a
  smaller 2.0.0 is available without settling the `AsyncTestConfig` question at all. Its stale
  "~110 deprecated boolean attributes" is now 146. The japicmp bullet is marked done rather than
  planned, with what was measured.

- **The migration guide migrated readers onto the API 2.0.0 removes.** Every detector example in
  `docs/MIGRATION.md` used the deprecated boolean attributes - `validateLockOrder`,
  `detectFalseSharing`, `detectABAProblem`, `validateConstructorSafety`, `monitorThreadPool` - so
  the document whose job is to move people forward was teaching the surface with the shortest
  remaining life. The examples now use `preset`, `includes` and `excludes`.

  It also gained the migration it was missing. 2.0.0 removes what 1.x deprecated, and every
  replacement already works in 1.x, so the whole migration can be done on the current version and
  verified green before the version bump - which is the single most useful thing to know and was
  written down nowhere. Alongside it, the cases where the obvious rewrite is wrong: four of the 42
  `*Monitor()` accessors do not simply gain a `Detector` suffix (`semaphoreMonitor` becomes
  `semaphoreMisuseDetector`, not `semaphoreDetector`), and `nestedMonitorLockoutMonitor` defeats a
  global `Monitor` to `Detector` replace, which would rewrite the first occurrence too. Every
  identifier and link in the guide was checked against the source rather than written from memory.

- **The japicmp gate made 2.0.0 unbuildable.** It ran with
  `breakBuildOnBinaryIncompatibleModifications`, which fails on any binary-incompatible change
  whatever the version number says. 2.0.0 exists to remove what 1.x deprecated, so the gate would
  have refused its first removal, and nothing would have found that out before release day.

  Measured on 2026-08-27 rather than reasoned about: setting the version to 2.0.0 and deleting one
  deprecated accessor - `AsyncTestContext.semaphoreMonitor()`, which the roadmap names as a Train 3
  removal - gave `BUILD FAILURE`, `There is at least one incompatibility:
  AsyncTestContext.semaphoreMonitor():METHOD_REMOVED`.

  `breakBuildBasedOnSemanticVersioning` replaces it and permits exactly what semver permits. The
  same removal, measured the same way: 2.0.0 passes, 1.10.0 fails with "indicate a minor change but
  binary incompatible changes found", 1.9.9 fails with the patch wording. Adding public API in a
  patch release still passes, which matters here because new detectors have shipped as patch
  releases four times. `JapicmpBaselineFreshnessTest` gained a second test so restoring the
  unconditional flag fails rather than quietly re-blocking the major release.

- **Seven deprecated `@AsyncTest` attributes told a caller to move without saying where to.**
  `detectSharedByteBuffer`, `detectSharedCharsetCoder`, `detectSharedChecksum`,
  `detectFileChannelPositionRace`, `detectSharedIterator`, `detectHighContentionAtomic` and
  `detectSharedJsonMapperReconfig` carried `@Deprecated` with no `@deprecated` javadoc tag at all,
  so the compiler warned about a removal the javadoc never explained. The other 139 attributes and
  all 42 deprecated `AsyncTestContext` accessors already named their replacement; these seven were
  added later and missed it.

  Nothing was red, because this is not a question javadoc's own tooling asks: doclint checks that
  tags are well formed, not that a deprecation has a destination.
  `DeprecationsNameTheirReplacementTest` asks it, over all 188 deprecated public elements in the
  published modules, and fails both when the tag is absent and when it announces a removal without
  pointing at a successor. It matters more than usual here because 2.0.0 removes what 1.x
  deprecated: the tag is the whole migration path.

- **`StaticInitDeadlockDetector`'s live sample reported nothing, ever.** Its javadoc offers that
  path as the one that works "with no instrumentation at all", and it filtered to threads whose
  state is BLOCKED, WAITING or TIMED_WAITING. A thread stuck in a class-initialization deadlock is
  inside its own `<clinit>` calling into the other class, which puts it in a native frame, and the
  JVM reports that as RUNNABLE. Measured on the canonical A-waits-for-B pair, on JDK 21 and JDK 26,
  platform and virtual threads alike: every case reports RUNNABLE with `<clinit>` on the stack. So
  the filter excluded precisely the condition the detector is named for, and this was never a
  virtual-thread problem alone.

  Removing the filter on its own would have traded a false negative for a false positive, because
  two threads each initializing a different class at the same instant is ordinary startup. What
  separates that from a deadlock is not the state but whether it persists: normal initialization
  finishes in microseconds. The sample is now taken twice, 150ms apart, and only threads still
  inside the same class's initializer both times survive. The second sample is taken only when the
  first already found two threads in two different initializers, so the ordinary case costs
  nothing.

  Virtual threads now reach the sample too, through the JSON thread dump `VirtualThreadLockGraph`
  reads (#367); on a JDK whose dump omits thread state they are left out rather than guessed at,
  because without a state a thread running an initializer cannot be told from one parked in it.
  Both directions are pinned: a virtual-thread class-init deadlock is named in the report, and two
  classes merely initializing concurrently are not (#376).

- **Two classes that looked like detectors and were never analyzed now say so, and a gate keeps
  the list honest.** `diagnostics/` holds 149 public classes named `*Detector`, `*Validator` or
  `*Monitor`. 146 are a `DetectorType`, are built by `DetectorRegistry` and can fail a test through
  `failOn`. `LazyInitValidator` and `NotifyAllValidator` have the same shape and the same package
  and the runner never calls `analyze()` on them, so instrumenting one and getting a clean report
  from an `@AsyncTest` means only that nobody asked. `examples/28-lazy-init` promised a detection
  from `LazyInitValidator` and lost its demonstration over it in #363; the cause took a while to
  find precisely because the class looks like every other one in the directory.

  Both javadocs now say the runner never analyzes them and name the wired detector to use instead.
  `DetectorShapedClassesAreReachableTest` is the gate: every detector-shaped class is constructed
  by `DetectorRegistry` or `ConcurrencyRunner`, or is on an allowlist that carries a reason and
  whose entries must repeat that reason in their own javadoc. The existing coverage gates could not
  catch this, because all three iterate `DetectorType.values()` and a class with no `DetectorType`
  is invisible to them (#374).

- **`SleepInLockDetector` works on the default runner.** Its question is "does the calling thread
  hold a monitor", and it asked `ThreadMXBean.getThreadInfo(id, true, true)`, which does not report
  virtual threads. `@AsyncTest` runs its workers on virtual threads by default, so the detector saw
  no lock however deep inside a `synchronized` block the caller was. Measured on
  `examples/74-sleep-in-lock`: silent by default, reported with `useVirtualThreads = false`, same
  subject and same seam.

  `recordSleep(long, Object)` names the monitor and lets `Thread.holdsLock` answer, which works on
  any thread and any JDK for nothing. It is also stronger evidence than the old path rather than
  weaker: the JVM confirms the specific claim, where the JMX path infers from whichever monitor
  `getLockedMonitors()` returns first, and a caller naming a monitor it does not hold records
  nothing. The existing overload is unchanged, with its platform-thread limit now stated.
  `examples/74-sleep-in-lock` no longer needs `useVirtualThreads = false` (#373).

- **`LivelockDetector` is documented as what it is.** The catalog said it detects "livelock
  (threads repeatedly changing state in response to each other without making progress)". It does
  not: `madeProgress()` treats any RUNNABLE thread as making progress, on purpose, so a spin-retry
  loop burning attempts is not a finding. What it reports is starvation and rapid state cycling.
  The catalog and the class javadoc now say so, and `LivelockDetectorTest` pins the busy-spin limit
  so the prose cannot drift back. `examples/07-livelock` was retired over the same gap in #362
  (#373).

- **CI no longer resolves the Maven Central publishing plugin before it can read the POM.**
  `central-publishing-maven-plugin` sat in the root `<build><plugins>` with
  `<extensions>true</extensions>`. A build extension is resolved while the project model is being
  assembled: before any goal, before the transfer-retry settings #342 added, and before a single
  test runs. So all 38 checks, on every OS and JDK, had to reach Maven Central for a plugin whose
  only job is publishing to Maven Central, and one transient read killed the job outright with
  `Unresolveable build extension` and `ProjectBuildingException`, which nothing inside the build
  can recover from.

  It cost three CI jobs in three days on three different runners: the Examples Reactor shard 1/4 on
  2026-08-25, `Test Suite (21, ubuntu-latest)` on #370 and `Test Suite (21, windows-latest)` on
  #375. Each time nothing was blocked, so it was a genuine transient that happened to be fatal
  because of where the dependency sat. #342 made the fetch more likely to survive; this makes 37 of
  the 38 jobs not need it.

  The plugin moves to the `release` profile, which `publish.yml` already activates with
  `mvn --batch-mode clean deploy -P release`. Verified from Maven's own debug output rather than by
  reading the POM: `mvn -X -N validate` never mentions the plugin, and the same command with
  `-P release` logs `Created new class realm extension>org.sonatype.central:central-publishing-maven-plugin:0.11.0`.
  `NoBuildExtensionOutsideAProfileTest` pins both halves, including that `waitUntil=uploaded` from
  #250 survived the move (#377).

- **A leaked `ReentrantLock` hold recorded through `ReentrantLockDetector` is now reported.** That
  detector has `recordLockAcquired` and `recordLockReleased`, keeps counts from them, prints those
  counts, and gates on neither: `hasIssues()` is timeouts or starvation. A caller who instrumented
  the pair the method names invite, and whose code leaked a hold, got a clean report and a
  `failOn` gate that never tripped, and the class javadoc listed "Lock not released in finally
  block" among what it detects.

  `LockLeakDetector` already reports exactly that, both the imbalance and a lock still held when
  analysis runs, so adding the finding here would have duplicated it - which is what #361 was
  about. The records are forwarded instead: when both detectors are enabled, which `detectAll`
  makes the default, every registration and record made through `ReentrantLockDetector` also
  reaches `LockLeakDetector`, and the finding comes out once under the name that owns it. The
  javadoc now says what this detector reports, what it only records as context, and where the leak
  question is answered (#368).

- **The two read-write lock detectors are pinned as covering one condition each, in every
  enablement combination.** #361 removed the duplicate upgrade report; #369 asked whether the two
  should then be merged into one `DetectorType`. They should not. Since #355 `LockDowngradeDetector`
  owns the unsafe write-to-read downgrade, which nothing else reports, and
  `LockUpgradeDeadlockDetector` owns the read-to-write upgrade. Those are different bugs with
  different consequences and different fixes, and neither existing name describes both, so a merge
  would mean deprecating two constants and adding a third for one fewer entry in a set of 146.
  `LockUpgradeReportedOnceTest` now covers the matrix in both directions - an upgrade must not
  appear under the downgrade detector's name, and a downgrade must not appear under the upgrade
  detector's - so the separation is enforced rather than asserted in prose (#369).

- **`DeadlockDetector` can now see a deadlock between the runner's own workers.** It asked
  `ThreadMXBean.findDeadlockedThreads()`, which reports platform threads, and `@AsyncTest` runs
  its workers on virtual threads by default, so the eight threads colliding on the code under test
  were exactly the ones it could not put in a cycle. `examples/06-deadlock` deadlocks two accounts
  on a lock pair and the report came back clean.

  The JVM's own JSON thread dump does include virtual threads, and on JDKs whose dump names the
  monitors each thread holds and is blocked on it carries the whole wait-for graph.
  `VirtualThreadLockGraph` reads it, finds the cycles and reports them with both thread names and
  both monitors, which is more than the old boolean said even when it worked. On the default
  runner `06-deadlock` now reports
  `async-test-worker-0 -> async-test-worker-1, each waiting for a monitor the next one holds
  (BankTransferService$Account@724f138e, BankTransferService$Account@37eeec90)`.

  Capability, not version: the lock fields are measured absent on JDK 21 and 24 and present on 26,
  so the scan looks for them and says "cannot tell" when they are missing rather than carrying a
  version table that goes stale. `DeadlockDetector.canSeeVirtualThreadDeadlocks()` exposes that
  answer, and the `runner.detector.inert` announcement now fires only where it is false - on a JDK
  that can see, claiming the detector is inert would be its own false statement. Monitors only: a
  `ReentrantLock` deadlock parks rather than blocks and the dump names the blocker but not its
  owner. Costs two thread dumps per run on virtual-thread runs, about 3ms each here; turn it off
  with `-Dasync-test.deadlock.virtual-scan=false` (#367).

- **A round timeout now says what the detectors saw.** The `failOn` gate is success-path-only, so
  a run that times out never reaches it: the failure was "Test timed out after 5000ms. Possible
  deadlock, starvation, or visibility issue." and nothing in it said whether any detector had an
  answer. The reports were flushed to stderr on the way out, which in a `-T 1C` reactor build is
  hundreds of interleaved lines away from the failure. `RoundTimeoutError` now carries the names
  of the detectors that produced a finding, or says plainly that none did. Names only; the reports
  are still printed in full above. This is what split #363's bucket of 21 into nine hangs that had
  a finding waiting and five that had nothing (#363).

- **Three detectors were inert under the default runner, and now say so.** `DeadlockDetector` asks
  `ThreadMXBean.findDeadlockedThreads()` and `SleepInLockDetector` asks
  `ThreadMXBean.getThreadInfo(id)`; neither reports virtual threads, and `useVirtualThreads`
  defaults to `true`, so the workers colliding on your locks are not in any cycle JMX can close.
  Measured both ways on `examples/06-deadlock` and `examples/74-sleep-in-lock`, same subject each
  time: silent with the default runner, `CIRCULAR DEADLOCK DETECTED` and `SLEEP-IN-LOCK PATTERNS
  DETECTED` with `useVirtualThreads = false`. Both detectors' javadoc now says what they cannot
  see, and the runner announces each once per JVM at INFO as `runner.detector.inert`, next to the
  `DaemonThreadHygieneDetector` announcement from #352. `LivelockDetector` is the third, through
  `dumpAllThreads`, and gets the same treatment; it is also documented as not reporting a busy
  RUNNABLE spin at all, which is a separate limit and the reason `examples/07-livelock` measures
  its retry burn directly instead (#363).

- **21 example demonstrations failed for a reason other than their detector's finding, and none
  do now.** Ten let the subject's own corruption escape the test body - a shared
  `SimpleDateFormat` throwing `NumberFormatException`, a shared `Mac` throwing "arraycopy: length
  -21 is negative", an unguarded `ArrayList` throwing `ConcurrentModificationException` - which
  failed the run before the gate could report, so the reader got a `java.util` stack trace where
  the detector's report should be. Those are evidence and are now recorded or absorbed. Eleven
  hung: five of those were real defects (a balanced acquire/release pair
  `ReentrantLockReport.hasIssues()` never gates on, a test body that took a `StampedLock` write
  lock and then called a method that takes it again, a starvation wait measured as zero, and the
  two JMX-blind detectors above), and the rest demonstrate a hang, keep it, and say so in their
  `@Disabled` reason (#363).

- **The five demonstrations on the known-silent list all fired, and not one was what the list said
  it was.** `30-false-sharing` was structural: `FalseSharingDetector`'s findings are off unless
  `-Dasync-test.experimental.false-sharing=true`, and `docs/DETECTOR_CATALOG.md` says its offsets
  are estimates the JVM's layout does not follow, so the demonstration is gone and both directions
  of the gate are pinned by ordinary `@Test`s instead. `07-livelock` was three structural faults,
  not timing: `LivelockDetector` treats RUNNABLE as progress on purpose, it reads `dumpAllThreads`
  which excludes virtual threads, and the subject does make progress under contention; the retry
  burn is now measured directly. `112-try-lock-misuse` is deterministic now that a thread outside
  the run holds the lock. `92-virtual-thread-pinning` was JDK 24's JEP 491, not timing.
  `90-virtual-thread-carrier-exhaustion` fired at 8 threads on a 4-core runner and never on a
  16-core one, because the detector's threshold is `availableProcessors()`; 64 threads clears any
  machine this is likely to run on. `.github/known-silent-demos.txt` is empty (#362).

- **`LockDowngradeDetector` and `LockUpgradeDeadlockDetector` no longer report the same upgrade
  twice.** Both saw a thread taking the write lock while holding the read lock, and `detectAll`
  enables both, so a run that fed either reported the condition twice, the second time under a
  name that describes the opposite operation. Deleting the finding from `LockDowngradeDetector`
  on its own would have been worse: the two have separate recording APIs, so a caller who
  instruments only that one would have gone from a finding to a clean report with nothing to say
  why. Instead the registry hands it the peer when both are enabled; from then on its recordings
  are forwarded there and the upgrade is reported once, under the name that describes it. With
  only `LockDowngradeDetector` enabled nothing changes and it keeps reporting. No API was removed:
  retiring one of the two `DetectorType` constants is still an API change for a version that can
  carry one (#361).

- **Two more demonstrations recorded into a detector the runner never reads**, the last instances
  of #346's first cause. `26-future-blocking` and `28-lazy-init` each fed a locally constructed
  detector and then analyzed it in the test body and asserted on the result - an assertion the
  first thread through always loses, because its peers have not recorded anything yet. They
  escaped the #346 audit because that audit looked for demonstrations that *passed*, and these
  failed. `ExampleDisabledDemoTest` now refuses the shape: a demonstration must not both run the
  analysis and judge it (#363).

- **`ConstructorSafetyValidator` reported "possibly incomplete construction" for every fast
  constructor.** Any construction that finished in under a microsecond was added to
  `possiblyIncompleteConstructions`, and a constructor that assigns three fields takes tens of
  nanoseconds — so anyone who instrumented an ordinary constructor got a finding, next to which
  the real one (`unsafeObjects`, another thread reaching the object before the constructor
  returned) was buried. The rule was backwards in its own terms: the branch only ran when
  `constructionComplete` was already true, so the construction demonstrably did complete, and
  elapsed time cannot distinguish a completed construction from an incomplete one either way.
  Removed. `possiblyIncompleteConstructions` keeps its other case, a construction started and
  never completed, and its guard no longer depends on `System.nanoTime()` being positive, which
  it is not required to be. `DetectorAccuracyEvalTest` pins both directions (#357).

- **`ThreadLocalMonitor` counted body executions as threads, and called virtual threads
  reused.** `threadsThatUsed` accumulated thread ids across the whole run, and the default
  `useVirtualThreads = true` runner gives every body execution a fresh virtual thread — so
  `threads = 8, invocations = 20` reported "160 reused thread(s)" for eight configured threads,
  and the word "reused" described a mechanism that had not happened, since a virtual thread's
  ThreadLocal map dies with the thread. The monitor now folds thread ids per invocation round
  and reports the widest round, the way `SharedCollectionDetector` already did, and the finding
  argues from the evidence it actually has: "set on N thread(s) with no matching remove(); on a
  pooled thread the value outlives the task and the next task sees it". Both directions pinned
  in `DetectorAccuracyEvalTest` (#349).

- **`CompletableFutureCommonPoolBlockingDetector` emitted one report line per blocking call.**
  A `threads = 8, invocations = 50` run printed the same sentence 400 times with a different
  worker number. Findings now collapse on their text and carry a count (`... (x400)`), and the
  number of distinct findings is bounded, with the drop reported rather than silent. The
  recording path was also quadratic: `violations` was a `CopyOnWriteArrayList` appended to on
  the very threads the detector watches, so N calls cost O(N²) element copies with nothing
  capping N. `examples/38-cf-common-pool-blocking` goes back to `invocations = 50`, which had
  been lowered to 5 only to keep the output readable (#351).

- **`DaemonThreadHygieneDetector` is inert under the default runner, and now says so.** A
  platform thread inherits its daemon flag from its creator and virtual threads are always
  daemon, so with `useVirtualThreads = true` every `new Thread(...)` started from a test body is
  already daemon and the detector's rule ("skip anything registered as daemon") never has
  anything left to judge. The rule is correct; the configuration makes it silent. The runner now
  logs `runner.detector.inert` at INFO, once per JVM and on the same terms as
  `runner.agent.absent`, and the detector's javadoc and the `detectDaemonThreadHygiene`
  attribute both say that a clean report from a virtual-thread run means "not observed" rather
  than "clean". Pinned in `ConcurrencyRunnerLogContractTest`, in both directions: a
  virtual-thread run announces it, a `useVirtualThreads = false` run does not (#352).

- **`PerFindingTierGateTest.observedMutationTripsAVerdictOnlyGate` was flaky because its own
  fixture raced an `ArrayList`.** Two threads calling `add` can leave the size counter and the
  backing array disagreeing, and the body then died with `Index 1 out of bounds for length 0`
  before the `failOn` gate could speak — so the assertion saw a fixture exception instead of the
  gate message, and the test failed precisely when its subject misbehaved most. The record's
  component is now a `Collections.synchronizedList`: still a mutable component held by a record,
  still written through while shared, which is all the detector needs. The unsafety was never
  part of what the test proves (#353).

- **`ForkJoinPoolDetector`'s javadoc named `recordTaskException`, a method that does not
  exist.** The method is `recordException`. That javadoc block is the authoritative statement of
  what the detector reports — it was rewritten to drop two claims that had no code path — so a
  reader instrumenting the exception path from it called a method that was not there. It is now
  a `{@link}` with the full signature, which the javadoc build resolves, so the same mistake
  cannot be made silently again (#360).

- **The harden-runner egress policy was doing nothing, and was breaking CI while it did.**
  Three workflows wrote `allowed-endpoints` as a YAML folded scalar with explanatory `#` lines
  indented inside the block. A block scalar has no comments, so the agent received
  `... objects.githubusercontent.com:443 # Only the JDKs ... so # setup-java downloads it ...`
  and tried to resolve the prose as domains. On `setup-java` it got NXDOMAIN and exited
  `status=1/FAILURE`, reverting its network changes. Two consequences. The agent blocks nothing
  once dead, so the step named "Block unexpected outbound calls" had no effect in `tests.yml`,
  `e2e-tests.yml` and `fuzzing.yml` on every run. And the teardown often leaves DNS unusable
  for the rest of the job, which is the real cause of the failures read as network flakes:
  `Unresolveable build extension: central-publishing-maven-plugin` about a second into the
  build, and `getaddrinfo EAI_AGAIN api.adoptium.net` in `Set up Java`. The transfer-retry
  settings added for #339 address a different layer and cannot help a build whose DNS is gone;
  they are kept, since they are correct on their own terms, but they were not the fix.
  `HardenRunnerEndpointsTest` now requires every entry in every list to be a `host:port` pair.

- **Every disabled example demonstration can now fail when it is enabled.** `failOn` defaults
  to `NONE`, which reports a detector finding without failing the run, and no example set it.
  Measured by enabling all 97 `@Disabled` demonstrations and running the examples reactor three
  times: **72 of 97 passed**, while telling the reader "Remove @Disabled to see X detected by
  YDetector". With `failOn = FailOn.LOW` on each, the number that fail reliably goes from 25 to
  66. `ExampleDisabledDemoTest` now requires `failOn` on every disabled `@AsyncTest`
  demonstration, so a new example cannot reintroduce a demo that proves nothing. `minTrust` is
  deliberately not required: its default is `ADVISORY`, the lowest tier, so it filters nothing
  (#346).

  27 demonstrations still produce no finding at all in three runs and are tracked in #346; the
  cause differs per example and none of them is fixed by `failOn`.

- **`ConcurrentMapComputeRecursionDetector` described a failure mode that no longer happens, and
  now describes the one that does.** Its report claimed the consequence of a recursive
  `compute*` was an infinite loop (Java 8) or a thread deadlocking against its own bin lock.
  Measured on JDK 26, neither occurs: on an absent key `ConcurrentHashMap` parks a reservation
  node and throws `IllegalStateException("Recursive update")` before the nested mapping function
  runs, and on a present key the bin holds a real node whose monitor the re-entry re-acquires,
  monitors being reentrant, so the nested call completes and the outer return value silently
  overwrites what it stored. Guava's `Cache.asMap()` is a third outcome and does hang.
  The detector can only ever observe the middle case, because its evidence is a
  `recordComputeStart` raised from inside a nested mapping function that ran, and that turns out
  to be the case worth having: the other two announce themselves with a stack trace or a hung
  build. The javadoc, the report text, the `@AsyncTest` attribute doc, `docs/USAGE.md` and the
  example's README now state the measured split (#341).

- **The recording lane gives that detector a real denominator, taking the lane to eight.** The
  pair uses `merge` on a seeded key, which is the only same-key shape that reaches the nested
  mapping function, so both recordings come from a function that actually executed rather than
  from a hand-written call at the site. 240 of 240 nested functions ran with nothing thrown at
  the lane's own six threads and forty invocations (#341).

- **Example 40's README and test no longer promise an outcome that does not occur.** Its
  re-entry is on a *different* key, which the detector does not report and which, measured over
  200 fresh maps, ran and returned 198 times and threw twice. The prose says so, and the
  detection gap is tracked in #343.

- **CI Maven invocations retry a transfer whose bytes already went out.** A build-extension
  resolution failed on one examples shard while three others succeeded in the same run against
  the same pom, and Maven resolves extensions before the reactor is read, so nothing in the build
  could recover. Both transports already retried three times, so raising the count would have
  changed nothing; what both default to off is `retryHandler.requestSentEnabled`. It is set in
  `.mvn/maven.config`, for both the `aether.connector.http.*` family Maven 3.9 reads and the
  `maven.wagon.http.*` family Maven 3.8 reads, so no job has to remember it (#339).

## [1.9.8] - 2026-08-25

> Versioning note: as in 1.9.1, 1.9.4 and 1.9.5, this ships as a patch by explicit owner
> decision. Strictly it is additive - four new detectors with their `@AsyncTest` attributes,
> config fields and `AsyncTestContext` accessors, the `collections=true` agent option,
> `JdbcConnectionSharedDetector.recordRelease`, and new overloads on `TelemetryRegistry`,
> `TelemetryEventBuffer` and `AtomicityValidator` - which the SUPPORT_POLICY.md table would make
> 1.10.0. Nothing was removed or changed incompatibly; the `@since` stamps written as 1.10.0 and
> 1.11.0 while these were unreleased now read 1.9.8, and the japicmp baseline is re-pinned to
> 1.9.7 (#336), which makes this the first release in five whose compatibility statement was
> actually machine-checked against the version users are upgrading off.

### Added

- **A recording lane in the corpus eval, so some of the 141 get a denominator.** The corpus
  records nothing by hand, which is what makes its findings attributable to unmodified third-party
  code and also what left 141 of the 146 detectors with an exposure of zero: for 96% of the roster
  "no false positive from detector X" and "X never ran" were the same row. A third lane runs the
  same libraries with bodies that call the recording API the way a user following
  `AsyncTestContext` does. It attaches no agent on purpose - with both feeds live a finding could
  have come from either - and writes its own report, never merged into the other two.

  Its ground truth is not the class contract, because the body cooperates: Spring's
  `ConcurrentReferenceHashMap` used with a get-then-put is a thread-safe class and a wrong caller,
  and counting that as "a safe subject with a finding" would read as a false positive when it is
  the opposite. Each subject states `MUST_FIRE` or `MUST_STAY_SILENT` with the argument for why
  that follows from its recorded calls, and every detector gets both halves - a `MUST_FIRE` row
  alone is passed by a detector that fires on everything, and its twin by one that was never wired
  up. Those expectations are assertable per subject, unlike the unmodified lanes': a
  recording-fed detector's verdict is a function of the recorded calls, not of how the scheduler
  interleaved them. Four detectors, eight rows, 8 of 8 as stated.

- **`JdbcConnectionSharedDetector.recordRelease(resource, thread)`.** The JDBC rule is one thread
  at a time, not one thread ever, and the detector could only see the second. A connection pool -
  the fix its own message recommends - hands the same physical connection to different threads over
  its lifetime by design, and drew a HIGH finding for it. Recording a release says when a thread
  let go, and once ownership is modelled only threads that held the resource simultaneously are
  reported. A caller that never records a release keeps today's behaviour exactly: a test that
  never said when a thread let go has said nothing about overlap, and the safe reading of that
  silence is the stricter one. Proved both ways on a real HikariCP pool in the recording lane.


- **Four detectors for the JDK 26 concurrency surface (142 -> 146).** JEP 525 (Structured
  Concurrency, sixth preview) and JEP 526 (Lazy Constants, second preview) both moved work out of
  the JDK and into the application, and each new extension point brought a hazard the existing
  detectors could not see. `SCOPE_JOINER_MISUSE` models the `Joiner` contract: `onComplete` runs on
  whichever subtask thread finished, concurrently with its peers, while `result()` and the new
  `onTimeout()` run on the owner - so a joiner accumulating into a plain `ArrayList` races, and
  JEP 525's recommended "return a partial result on timeout" pattern turns that latent race into
  the value the caller gets back. `SCOPE_CONFIGURATION_MISUSE` covers the
  `UnaryOperator<Configuration>` that replaced the scope constructors: `Configuration` is immutable,
  so a lambda that does not return what it derived from its own parameter applies no timeout at all
  and compiles fine. `SCOPE_RESULT_ESCAPE` covers the switch from `Stream` to `List` return types -
  a stream held past `close()` failed loudly, a `List` stores happily in a field and is read after
  the scope is gone. `LAZY_COLLECTION_MISUSE` covers `List.ofLazy` / `Map.ofLazy`, where *n*
  elements compute independently and a mapping function that reads its own collection can deadlock
  two threads that the JDK's single-thread cycle check never sees.

  Each detector is evidence-gated: every finding is a recorded count or a comparison of two
  recorded values, and each has a test asserting the corrected twin stays silent. There is no
  detector for JEP 522 (G1 GC synchronization reduction) - it changes how application threads and
  GC workers coordinate over the card table and exposes no API a test can record against.


- **The woven lockset sees `synchronized` methods.** `ACC_SYNCHRONIZED` compiles to a flag and no
  monitor instruction, so a class guarding its fields the most ordinary way in Java read as
  unguarded and drew an `AtomicityValidator` finding; Guava's `FileBackedOutputStream`, documented
  thread-safe with every field `@GuardedBy("this")`, was the corpus proof. Each woven field access
  now passes its receiver, whose monitor is probed with `Thread.holdsLock`, and the monitor of an
  enclosing `synchronized` method outright. Pinned both ways by `LockModelWeavingEndToEndTest`:
  `SynchronizedMethodBean` stays silent, a bare `count++` keeps firing.

- **Lockset intersection instead of digest equality on the agent path.** The ring buffer carries a
  lockset as one `long`, and the only question the drain side could ask was "same digest?", which
  reports a field guarded by `A` as soon as one path also holds `B`: Guava's cache writes an entry
  under its segment lock and, on the load path, under the entry's monitor as well, and that shape
  kept `LocalCache$WeakEntry.valueReference` a finding through every earlier fix. `HeldLocks` now
  registers each distinct set once (`LocksetRegistry`, bounded, cleared per run) so the validator
  intersects real members; an unregistered digest degrades to the old equality model.
  `LocksetIntersectionTest` pins `{A}` versus `{A, B}` silent and `{A}` versus `{B}` firing.

- **StampedLock joins the lock model.** It implements no locking interface and hands back a
  `long`, so code guarded by one read as unguarded and drew a `PROMPT`-tier finding. Its call
  sites now have their own hooks: the lock object is the lockset identity, exclusive for a write
  stamp and shared for a read stamp, with the `unlock*` and `tryConvertTo*` shapes moving the
  thread's single entry between modes and the `asReadLock()`/`asWriteLock()` views resolving to
  their owner. An optimistic read records nothing on purpose: it holds nothing, and its
  correctness lives in the `validate()` protocol a lockset cannot judge. Pinned both ways by
  `StampedLockBean` (silent) and `StampedReadLockWritingBean` (fires).

- **Read-write locks resolve to one lock with two modes.** The two views of a
  `ReentrantReadWriteLock` are two objects, so a reader and a writer could never share a lockset.
  Woven `readLock()`/`writeLock()` call sites remember view-to-owner, acquisition records the
  owner (shared for the read view), and a shared-mode lock guards reads and never writes, so
  correct read-write usage goes quiet while `count++` under the read view keeps firing
  (`ReadWriteLockBean` versus `ReadLockWritingBean`).

- **Agent option `collections=true`: the detectors can see state a class does not own.** Field
  weaving observes a class's own fields, which does nothing for a class whose state lives in a
  `HashMap` behind a final field: there is no field instruction to weave, and the write that races
  happens inside `java.util`, where the agent deliberately never looks. `collections=true` rewrites
  the collection call itself, so the instance reaches `SharedCollectionDetector` and the other
  instance-keyed detectors. Off by default. `AgentCollectionHooks` (new, `INTERNAL`) holds the
  rewritten call targets; `CollectionAccessWeaver` holds the table of what is rewritten:
  `Map.put/get/remove/containsKey`, `Collection.add/remove/contains/clear`, `List.get/set`,
  `Queue.offer/poll/peek`.

  Measured on the corpus eval's 19 third-party classes: documented-not-thread-safe classes producing
  a finding went from **6 of 9 to 9 of 9**, with no new VERDICT-tier finding on any of the ten
  documented as thread-safe. One additional `PROMPT`-tier finding did appear there, on Guava's
  `EventBus`, whose internal `ArrayList` and `HashMap` are written by several threads under
  synchronization the weaver cannot see.

### Changed

- **CI builds and tests on JDK 26.** `tests.yml` (test and build jobs) and the e2e consumer-fixture
  job now matrix 21, 25 and 26, joining the corpus eval which already ran all three. `QUALITY_GATES.md`
  said the suite had never been exercised on 26; it now is, so 26 is supported rather than a
  static-analysis footnote. The JDKs the runner image caches are free, and 26 is not one of them, so
  each new leg's `harden-runner` allowlist gains `release-assets.githubusercontent.com` - without it
  `setup-java` fails before anything runs. Gradle stays on 21: Gradle 8.13 requires a Java 21 or
  earlier daemon.

- **With `fields=true`, the accessor Advice stands down.** A getter's body contains the `GETFIELD`,
  so weaving both the accessor entry and the field instruction reported every accessor-shaped
  method twice, and the Advice copy was the weaker one: no receiver identity, no volatile flag, no
  enclosing monitor. That identity-0 duplicate re-merged every instance of a field under one
  unguarded key, which is why Guava's cache entries kept a finding the per-instance stream had
  already cleared. The default accessor-only attach is unchanged.

- **`SharedCollectionDetector` counts threads per round.** Rounds are ordered by the runner, so
  accesses from different rounds cannot race, yet thread ids accumulated for the whole run: with
  virtual threads (the default) every round brings fresh ids, and the corpus eval's EventBus
  finding read "write operations from 240 threads" on a six-thread test. A collection written by
  one thread per round now reports nothing, and a finding names the widest single round.
  `ConcurrencyRunner` drives it through the new `AsyncTestContext.markInvocationStart()`.

- **Collection hooks record only receivers with state the weaver cannot see.** A receiver is
  recorded when a bootstrap-loaded class in its superclass chain declares an instance field:
  `HashMap`, `ArrayDeque` and `extends ArrayList` stay recorded, while a subclass of
  `AbstractQueue` or `AbstractCollection` is judged by its own woven fields. Guava's stateless
  discarding queue, reported as a data-corruption risk on `EventBus`, is the case this closes.
  `Hashtable` and `Vector` join the never-recorded types for the reason `ConcurrentHashMap` is
  there. Detection on the corpus stayed 19 of 19; the four subjects whose state lives in a JDK
  collection are still reported through their inner `HashMap`, `ArrayList` and `ArrayDeque`.

- **Construction is no longer read as mutation.** A constructor's writes to its own object happen
  before that object is published, so they cannot be half of a check-then-act, and no other thread
  could have seen the field's earlier value. Recording them made every immutable object look
  mutated: a final `seed` on a hash function or `elements` on an `ImmutableSet`, written once and
  read by every thread, reads as one writer and six readers on shared state. Writes to `this` inside
  a constructor are no longer recorded. What this gives up is the unsafe-publication bug, where a
  reference escapes mid-construction, which is a different defect from the one this detector claims.

- **Fields under a lock-free protocol are left alone.** A class that binds a field to a `VarHandle`
  or an atomic field updater is running a compare-and-swap protocol whose correctness never rests on
  a lock, so a lockset has no basis for a verdict. The weaver spots the binding, and because that
  binding sits in a static initializer that can run after the first accesses were already recorded,
  learning it also retracts what was recorded for that field (`AtomicityValidator.forgetField`).
  Guava's waiter list is the case that motivated it, and its own source says why: "non-volatile
  write to the next field. Should be made visible by a subsequent CAS".

- **A receiver that declares itself concurrent is trusted by its interface, not its package.** The
  collection path skipped `java.util.concurrent` by name; it now also skips any receiver that
  implements `ConcurrentMap`, `BlockingQueue` or `BlockingDeque`, which is a contract its
  implementor has to keep wherever the class lives, including a user's own.

- **The lock model is tracked per instance.** Two objects of the same class guarded by their own
  locks used to share one lockset, so consistent per-object locking looked inconsistent.

- **A plain field published by a volatile write is recognised.** Writing a field under a lock and
  then assigning a `volatile` field to expose it is how `Suppliers.memoize` and most lazy holders
  work: the plain field is safe because every reader reads the volatile guard first. The weaver sees
  both halves in program order, so the rule is checked rather than assumed. It marks the plain
  field as published only when a volatile write of the same object follows it in the same method,
  and marks a read as ordered only when that method already read a volatile field of that object.
  A field written and never published, or read without the volatile read in front of it, keeps its
  finding.

- **Field accesses are attributed to the object they belong to.** Every agent-fed field event
  carried a field *name* and no instance, so accesses to different objects of the same class merged.
  Six threads each using their own per-call object read exactly like six threads racing on one, and
  that is not a corner case: a hasher, a matcher, an iterator or any short-lived helper created
  inside a method hits it. The weaver now lifts `System.identityHashCode` of the receiver onto the
  stack before each field instruction, using duplication only, so the sequence stays branch-free,
  needs no local variable, and leaves the operand stack exactly as the field instruction expects.
  Static fields report identity 0, as does every non-agent caller, so their behaviour is unchanged.
  `AtomicityValidator` analyses each instance separately; `PerInstanceAnalysisTest` pins that one
  shared instance still reports.

- **A constant written by a method that never read the field is no longer a check-then-act.** The
  weaver tags a write when its value came from a constant instruction *and* the writing method had
  not already read that field. Both halves matter: a field every thread writes the same constant to
  settles at that value however they interleave, while a write preceded by a read of the same field
  may be `if (!initialized) initialized = true`, which is a real bug and keeps its finding.
  `SafePublicationRuleTest` pins all three directions, including two threads writing *different*
  constants.

  Measured on the corpus eval: `commons-collections4`'s `FixedOrderComparator`, whose `compare`
  writes `isLocked = true` on every call, stopped being a false positive. Documented-thread-safe
  classes with any finding went from 4 of 14 to 3 of 14, detection held at 19 of 19.

- **Architecture diagrams regenerate on code-karta 0.3.0** (`tools/generate-architecture-diagrams.sh`).

- **`ReentrantLock` is visible to the lock model.** A `synchronized` block compiles to
  `MONITORENTER`, which the agent weaves; a `java.util.concurrent.locks.Lock` compiles to an
  ordinary method call and looked like nothing, so code guarded by one was reported as unguarded.
  `AgentLockHooks` (new, `INTERNAL`) substitutes `lock`, `lockInterruptibly`, `tryLock` and
  `unlock`, recording after acquisition and before release so the recorded interval is always
  contained by the real one. A failed `tryLock` records nothing.

- **`volatile` fields with guarded writes are no longer reported as check-then-act.** Double-checked
  locking is indistinguishable from a check-then-act bug to a lockset: reads take no lock, writes
  take one. What separates them is `volatile`, which the weaver now resolves at weave time and
  bakes into the recording call, so the hot path pays nothing. `AtomicityValidator` tracks the
  write-only lockset separately and treats "volatile, and every write held the same lock" as safe
  publication. A volatile field written with **no** lock held is still reported, so `volatile
  count++` remains the finding it should be; `SafePublicationRuleTest` pins all three directions.

  Measured on the corpus eval: `commons-lang3`'s `LazyInitializer` stopped being a false positive,
  taking documented-thread-safe classes with any finding from 5 of 14 to 4 of 14, while
  documented-not-thread-safe detection stayed at 19 of 19.

- **Monitor weaving no longer rides on `fields=true` alone.** `FieldAccessWeaver.visitor(boolean)`
  separates the two: monitor instructions are woven whenever anything is being recorded, field
  instructions only when `fields=true` asked for them. Without this, `collections=true` reported a
  `HashMap` guarded by a `synchronized` block as racing, which `CollectionWeavingEndToEndTest` now
  pins in both directions.

### Fixed

- **A dynamic attach silently missed the classes it loaded itself.** Three sets exist, not two:
  the classes loaded before the attach, the ones loaded after it, and the ones the attach's own
  retransformation pass loads while running. Byte Buddy describes an already-loaded class through
  the reflection API, and reflection eagerly resolves every field and method signature type, so
  describing a class *loads the types it names* - on the attaching thread, inside the circularity
  lock, where the transformer declines without calling any listener, and after the default
  `SinglePass` discovery already took its snapshot. Woven by nothing, with no error and no log
  line. In `corpus-eval`, running its two test classes in the other order took detection from 20 of
  20 to 6 of 20 because the missing types were the test class's own field signatures. The install
  now discovers with `RedefinitionStrategy.DiscoveryStrategy.Reiterating`, and after a dynamic
  attach the agent diffs what the transformer was handed against `getAllLoadedClasses()` and names
  anything left, so the next such gap is a line in the log rather than an afternoon of probes.

- **`CacheConcurrencyDetector` asked for one implementation instead of the contract.** Thread
  safety was decided with `instanceof ConcurrentHashMap`, so Caffeine's `asMap()` view - whose
  javadoc says in as many words that it is a thread-safe map - Guava's cache, a
  `ConcurrentSkipListMap` and any user's own `ConcurrentMap` were all reported as a
  "non-thread-safe cache". The agent path had already learned to ask the interface; the recording
  path had not, and nothing compared the two. Found by the recording lane on its first run.

- **A double-submit shaped like a view cache is no longer excused as a settled cache.** The
  settled single-check rule reads convergence off the field, and convergence is a property of the
  field: `if (job == null) job = submit()` produces the same access stream as Jackson's serializer
  cache - same miss checks, same racing stores, same settled reads - and the work was done twice.
  The weaver now captures the identity of the value a reference store put in the field, which
  `DUP2` reaches in two instructions with nothing to undo, and the excuse additionally requires
  that no field of a published value was written after the round that published it. A stored
  identity of 0 - a primitive write, a shape the weaver could not reach, an older agent, or a JDK
  payload the agent does not weave - means nothing is known and keeps the previous answer. The
  corpus is the proof it did not overreach: 0 of 22 documented-safe subjects and 20 of 20
  documented-unsafe ones, unchanged.


- **The corpus eval now reads clean: zero findings on all 22 documented-thread-safe classes,
  with all 20 documented-not-thread-safe classes still detected, on every platform.** The three
  model gaps behind every remaining false positive each became a rule in `AtomicityValidator`,
  and each shipped with twins in both directions in `DetectorAccuracyEvalTest`
  ([#311](https://github.com/PIsberg/async-test-lib/issues/311),
  [#312](https://github.com/PIsberg/async-test-lib/issues/312),
  [#313](https://github.com/PIsberg/async-test-lib/issues/313)):
  - *The locked re-read* (spring's `ConcurrentReferenceHashMap`): when every write to a field
    holds a consistent lock and the same thread demonstrably re-reads the field under that lock
    after an unlocked read, the unlocked reads are hints, not TOCTOU windows. A hint that is
    never re-established, or re-read under some other lock, still fires.
  - *The corroborated construction write* (netty's pool chunks): accesses made while the
    receiver is still exclusive to the thread building it are construction, not contention, so
    building under one lock and serving under another stops reading as a race — but only once
    the receiver's post-publication accesses span more than one round; a single-round stream
    keeps reporting. The exclusivity flips permanently at the first foreign access, so a write
    after escape is never excused.
  - *The settled single-check cache* (jackson's serializer caches): an unguarded field whose
    writes are confined to a warming prefix (never more rounds than there are writers), each
    preceded by that thread's miss check, and which then out-settles that warming — multi-thread
    reads, no writes, at least as many rounds as the warming took and never fewer than two — is
    the racy single-check idiom converging. A one-shot view field with nothing left to read
    (jackson's `PrivateMaxEntriesMap.entrySet`) settles on the run's own clock instead: the run
    must keep executing for the same required rounds with the field never raced again. Lost
    updates that keep writing, blind stores, warmings that outlast their writers, races in a
    run's closing rounds, and runs too short to show convergence all keep their finding.

  Measured on the 42-class corpus ([docs/analysis/corpus-eval.md](analysis/corpus-eval.md)):
  documented-safe classes with any finding at all went from 3 of 22 locally and 4 of 22 on CI to
  **0 of 22 on all four keyed platforms** — local JDK 26 on Windows plus the pipeline's corpus
  legs on JDK 21, 25 and 26 — with VERDICT-tier noise 0 throughout and detection at **20 of
  20** in every run. The CI legs earned their keep twice during the work: a two-core schedule
  spreads a cache's warm-up over two rounds and races views a six-core machine never touches,
  and two of the three rules took their final form only against that evidence.

- **`HeldLocks` documented a limit it no longer had.** Its javadoc said the agent "weaves field
  access rather than monitor instructions, so a lock only enters this set when the test declares
  it". Monitor weaving landed in the same 1.9.6 release that added the class, so agent-observed
  `synchronized` blocks have fed the lockset all along. The text now says what is actually
  discovered automatically (monitors, under the agent) and what still is not (`ReentrantLock`).

## [1.9.7] - 2026-08-23

> **Versioning note.** As in 1.9.1, 1.9.4, 1.9.5 and 1.9.6, this ships as a patch by explicit owner
> decision. It adds public API and changes what a merge gate fails on in both directions, which the
> SUPPORT_POLICY.md table would make a MINOR. The `@since` stamps written as 1.10.0 while these were
> unreleased now read 1.9.7.

> **Upgrading.** This release changes what `failOn` fails on, in both directions. Read this before
> taking it on a pinned build.
>
> **Fewer failures at `failOn = HIGH`.** 86 of the 142 detectors set no severity, and
> `IssueSeverity.fromReport` returned `HIGH` for all of them, so the gate could not tell a resource
> left open from a lost update. Every detector now states a severity, and nineteen of them declare
> `MEDIUM` or `LOW` rather than inheriting `HIGH`: the leak and shutdown detectors, the pool and
> contention monitors, busy-waiting, sleep-in-lock, starvation, common-pool blocking, and
> `System.gc()`. **A build gating on `failOn = HIGH` can go from red to green with nobody touching
> the code under test**, and a recorded baseline can go stale. Gate at `failOn = MEDIUM` to keep the
> old behaviour.
>
> **More failures at `minTrust = TrustTier.VERDICT`**, which is new in this release and off by
> default. Seven detectors that produce a verdict-grade finding on one path and a weaker one on
> another now grade each finding, so a verdict-only gate acts on the recorded cycle, the lost update
> or the observed mutation instead of being held back by the note beside it.
>
> Nothing is suppressed in either direction: every finding is still printed and still reaches every
> listener, the JSON and the SARIF output. What changed is only which ones can fail a build.

### Added

- **Trust tiers for every detector.** `TrustTier` (`ADVISORY`, `PROMPT`, `FACT`, `VERDICT`) and
  `DetectorTrust` classify all 142. The runner prints the tier above each finding and every
  `Violation` carries it as a `trustTier` attribute, so it reaches the JSON and SARIF output and
  every listener. A default run enables every detector, and until now a recorded deadlock and a
  pattern the library cannot fully model printed identically; a reader who cannot rank findings
  triages the whole report as noise.
- **`@AsyncTest(minTrust = ...)`.** `failOn` asks how bad a finding would be if it were real;
  `minTrust` asks whether it is real. `minTrust = TrustTier.VERDICT` restricts the gate to findings
  backed by a measured both-directions case. The default, `ADVISORY`, is the weakest tier and
  filters nothing, so existing behaviour is unchanged.
- **Every detector states its severity.** `DetectorDefaultSeverity` declares one for each of the 86
  that write no marker in their report, chosen against `IssueSeverity`'s own definitions: `CRITICAL`
  where the report's primary claim is that something will not make progress, `HIGH` for corruption
  or an incorrect result, `MEDIUM` for degradation and leaks, `LOW` for an inefficiency. A
  detector's own report always wins over the table.
- **Findings can carry their own trust tier.** A detector's report may implement `GradedFindings`
  and grade each finding it contains; the gate then fails when any single finding clears both
  `failOn` and `minTrust`, instead of judging the detector as one block. Seven detectors do this:
  `RECORD_MUTABLE_COMPONENT_LEAK`, `PLATFORM_THREAD_PER_TASK`, `VIRTUAL_THREAD_POOLING`,
  `STATIC_INIT_DEADLOCK`, `VAR_HANDLE_NON_ATOMIC_UPDATE`, `SHARED_MEMORY_SEGMENT_RACE` and
  `CONFINED_ARENA_THREAD_ESCAPE`.
- **Nine of the twelve `ESSENTIALS` detectors are measured in both directions.** `LockLeakDetector`,
  `CompletableFutureExceptionDetector`, `ResourceLeakDetector`, `InterruptMonitor`,
  `UncaughtExceptionHandlerDetector`, `CompletableFutureCompletionLeakDetector` and
  `ThreadLeakDetector` each fire on the bug and stay silent on the correct twin. Ten detectors hold
  `VERDICT`.
- **`IssueSeverity.markedIn(String)`** returns what a report explicitly marks, or empty. Separating
  "said HIGH" from "said nothing" is what made the severity work possible.
- **`AsyncTestContext.findingGrades()`** exposes the per-finding grades for a run.

### Changed

- **Tiers are earned rather than asserted.** `DetectorTrustCoverageTest` refuses a `VERDICT`
  classification without named both-directions tests it can resolve by reflection, refuses an
  unclassified detector, and refuses a row naming a detector class the factories do not construct.
  Detectors default to `PROMPT`, which states that their silent-on-correct-code direction has not
  been measured rather than that they are wrong.
- **Nothing infers a severity any more.** `DetectorSeverityMarkerTest` fails the build if a detector
  neither marks its report nor declares a default, if the table shadows a detector that marks its
  own, or if an `ADVISORY` tier detector claims `CRITICAL` or `HIGH`.
- The `failOn` gate, the JSON report and the SARIF output take a finding's severity from one place,
  `DetectorDefaultSeverity.of(detectorName, report)`, so they cannot disagree about what a finding
  was worth. Precedence: what the report marks, then what the detector declares, then `HIGH` for
  anything the library does not know, which is every third-party SPI detector.
- `docs/CI_INTEGRATION.md` recommends a trust floor alongside the severity threshold, and
  `docs/DETECTOR_CATALOG.md` changed seven entries from `HIGH` to `MEDIUM`. The catalog had drifted
  from `IssueSeverity`'s definitions and from itself, ranking one resource leak `HIGH` and another
  `MEDIUM`.

### Fixed

- **`ConcurrentModificationDetector` no longer reports thread-safe collections.** Two threads
  appending to a `CopyOnWriteArrayList` produced a finding, because `analyze()` flagged any
  collection touched by more than one thread whether or not the collection was thread-safe and
  whether or not an iterator had ever been live. It now consults the collection's own type:
  `java.util.concurrent` types suppress the iteration and mutation findings, and
  `Collections.synchronizedXxx` wrappers suppress the mutation one. A modification during iteration
  that the caller reported explicitly still stands whatever the type, because that is an observation
  rather than an inference. The detector stays `PROMPT`: an `ArrayList` guarded by a lock nobody
  declared still fires, and that limit is pinned by a test.
- **`FalseSharingDetector` no longer reaches the gate ranked `HIGH`.** Its report carried no
  severity marker, so `IssueSeverity.fromReport` fell through to its `HIGH` default and an advisory
  about cache-line adjacency arrived at `failOn = HIGH` ranked as though it proved data corruption.
  The detector is experimental, off unless `-Dasync-test.experimental.false-sharing=true`, and its
  findings are documented as uncorrelated with the phenomenon, so its report now opens with `LOW`.
- **A verdict-grade finding is no longer held back by a weaker one from the same detector.** A
  per-detector tier carries the weakest grade a detector can produce, so `minTrust = VERDICT`
  previously stayed green on an observed mutation of a shared record's component, a recorded
  class-initialization cycle and a segment used after its arena closed.

## [1.9.6] - 2026-08-20

> **Versioning note.** As in 1.9.1, 1.9.4 and 1.9.5, this ships as a patch by explicit owner
> decision, and this one stretches that convention further than its predecessors did. Those were
> additive: new API, nothing that changed for code already written. This release also **changes
> what existing detectors report**. Findings that used to fire on correctly guarded code no
> longer do, which is the entire point of the change, but it means a build gating on
> `failOn = HIGH` can go from red to green without anybody editing the code under test, and a
> baseline of recorded findings can go stale. Strictly, new API plus changed behaviour is a
> MINOR. Read the upgrade note below before taking this one on a pinned build.

### Upgrading

Detectors that watch a shared instance now recognise a lock and stay silent when one consistently
covers every access. You will see **fewer findings** than on 1.9.5 for the same code, and the
drop is larger than it looks: on 1.9.5 exactly two detectors (`SharedMessageDigestDetector` and
`SharedStatefulCryptoDetector`) recognised any lock at all.

Newly silent:

- `synchronized (theInstance)` — recognised by 17 of the 19 `Shared*` detectors now, against 2 on
  1.9.5, and by `RACE_CONDITIONS` and `ATOMICITY_VIOLATIONS`.
- Any lock declared with the new `AsyncTestContext.holdingLock(lock)`, which covers a
  `ReentrantLock` or a private lock object. Nothing recognised these before.
- A `synchronized` block in code woven by the agent with `fields=true`, which needs no
  declaration at all.

Still firing, and rightly: inconsistent locking. Two threads holding *different* locks have
excluded nothing from each other, and that is reported exactly as an unguarded race is.

`SHARED_RANDOM` and `SHARED_SECURE_RANDOM` are deliberately unchanged: `Random` and
`SecureRandom` are thread-safe, so their finding is about contention rather than corruption, and
holding a lock does not make it untrue.

If you keep a baseline of accepted findings, expect entries to disappear from it. Nothing new
starts firing, so a green build cannot turn red on this alone.

### Fixed

- **The `Shared*` family no longer reports correctly synchronized code.** 17 of the 19 detectors
  that watch a non-thread-safe JDK type now recognise the `synchronized (instance)` idiom and
  stay silent for it; before this change 17 of 19 fired on the guarded twin as loudly as on the
  bug, which `SharedTypeAccuracyEvalTest` had pinned since 2026-08-14. The probe is one shared
  `SelfGuard.TrackedInstance` rather than a copy per detector, and it also supplies the wording,
  so a report cannot claim awareness the code does not have. `SharedMessageDigestDetector` and
  `SharedStatefulCryptoDetector`, which carried hand-rolled copies of the probe, were migrated
  onto it. `SharedRandomDetector` and `SharedSecureRandomDetector` deliberately keep firing:
  `Random` and `SecureRandom` are thread-safe, so their finding is about contention rather than
  corruption, and wrapping the instance in a monitor makes that contention worse rather than
  untrue. Detector report wording changed accordingly - a build parsing the old
  "observes sharing, not locks" phrase should match on "own monitor count as guarded" instead.

### Added

- **Lock awareness beyond the instance's own monitor** (#283). Detectors could ask
  `Thread.holdsLock` about the instance they watch and about nothing else, so `synchronized (x)`
  was recognised while a `ReentrantLock` or a private lock object looked identical to no lock at
  all — the single remaining cause of every false positive the accuracy evals pinned. Three
  things now make a lock visible: it is the tracked instance's own monitor, as before; the test
  declares it with **`AsyncTestContext.holdingLock(lock)`**, a try-with-resources guard; or the
  agent is attached with `fields=true`, which now weaves `MONITORENTER`/`MONITOREXIT` and picks
  up `synchronized` blocks in woven code with no declaration at all.

  What the detectors compute from it is the Eraser lockset: per instance, the intersection of the
  locks held at every recorded access, reported only once that intersection is empty. Consistent
  guarding under any single lock is silent; two threads holding *different* locks still fire,
  because they have excluded nothing from each other. Measured in `SharedTypeAccuracyEvalTest`:
  17 of 19 detectors stay silent on a declared-`ReentrantLock` twin, and the same 17 keep firing
  when the two threads take different locks.

  Still invisible, and stated as such in the docs: an undeclared lock in unwoven code, a
  `synchronized` *method* (it carries `ACC_SYNCHRONIZED` and has no monitor instruction to
  weave), and ordering established by anything other than mutual exclusion.
- **`AtomicityValidator.recordFieldAccessUnderLocks(...)`** and a lock model for the agent-fed
  path (#284). Weaving captures a qualified field name and no objectref, so the owner-aware
  overload cannot serve it. The locks arrive from monitor weaving instead, captured on the worker
  thread at access time as a fingerprint and carried through the telemetry ring buffer, which is
  allocation-free by design and cannot pass a set. The model is coarser than the cooperative
  one — it compares whole lock sets rather than intersecting them, so a field one thread holds
  `{A, B}` for and another holds `{A}` for is still reported — and that is documented rather than
  smoothed over.
- **`AtomicityValidator.recordFieldAccessOn(owner, field, value, isWrite)`**, which records a
  field access together with the object that owns the field. The existing overloads see a field
  name and nothing else, which is why the eval pinned this detector as firing on the
  synchronized twin of the bug it looks for: with no object in hand there is nothing to ask
  about a lock. A field whose every access held the owner's own monitor now produces no finding,
  and the report only mentions locks when an owner was actually supplied. The older overloads
  behave exactly as before, which includes the agent-fed path: weaving captures a qualified
  field name but no objectref, so agent findings still carry no lock model — see
  [AGENT.md](AGENT.md).
- **`FalseSharingDetector` is now covered by `DetectorAccuracyEvalTest`** (#285). The eval
  document claimed its table could not drift without a red build while that test never
  constructed this detector, so its experimental gate could have been flipped in either
  direction with nothing going red. Both directions are now asserted: silent by default, and
  reporting once `-Dasync-test.experimental.false-sharing=true` is set.
- **`JapicmpBaselineFreshnessTest`**, which fails the build when the japicmp `<oldVersion>` is not
  the newest release in this changelog below the version being built. Re-pinning the baseline is a
  manual step in [RELEASE.md](RELEASE.md), it was missed at four consecutive releases, and missing
  it produces a green build rather than a warning — the baseline sat at 1.6.0 while six releases
  shipped past it, so the gate could not have failed on breaking any API those releases added. The
  test refuses the forward-bump too: pinning the baseline to the version being cut makes the gate
  compare the release against itself, against a coordinate that is not on Central yet.

## [1.9.5] - 2026-08-19

> Versioning note: as in 1.9.1 and 1.9.4, this ships as a patch by explicit owner decision.
> Strictly it is additive - seven new detectors with their `@AsyncTest` attributes, config
> fields and `AsyncTestContext` accessors, and `recordAcquireAbandoned` on the saturation
> detector - which the SUPPORT_POLICY.md table would make 1.10.0. Nothing was removed or changed
> incompatibly; the `@since` stamps written as 1.10.0 and 1.11.0 while these were unreleased now
> read 1.9.5, and the japicmp baseline is re-pinned to 1.9.4.

### Added: three virtual-thread scale detectors (139 -> 142)

The JEP 444 first-order hazards were already covered by six detectors: pinning (with the
JDK-version awareness JEP 491 made necessary), pooling, CPU-bound tasks, carrier exhaustion,
context leaks and thread-per-task. What was missing is the second-order category - failures that
only appear once virtual threads make concurrency unbounded, which the older detectors cannot
see because they were written when the thread count was the pool size. A grep for `isVirtual()`
returns zero matches in `LockContentionDetector`, `ThreadLeakDetector` and
`ThreadStarvationDetector`.

- **`VIRTUAL_THREAD_RESOURCE_SATURATION`** - a fixed pool was admission control nobody wrote
  down; removing it leaves the connection pool as bounded as it ever was. JEP 444 says to limit
  the resource with a `Semaphore` instead, and `VirtualThreadPoolingDetector:235` and
  `VirtualThreadCarrierExhaustionDetector:257` both printed that advice in their fix text while
  nothing detected the violation. Fires when more virtual threads were waiting at once than the
  resource can serve; the count is of virtual waiters, so a queue that platform threads made,
  with a virtual thread passing through at another moment, is `THREAD_POOL_DEADLOCK`'s ground and
  not attributed to a fan-out. It deliberately does not report on how many callers
  *held* the resource: a caller returns it and then records having done so, and in that window the
  next caller can legitimately be granted it, so a count above the capacity is instrumentation
  skew as often as a real breach. That rule was in the first draft and CI caught it reporting a
  correctly bounded pool - the false-positive direction this project does not accept. A caller
  that gives up records `recordAcquireAbandoned` and leaves the queue; without it a timed-out
  wait - the way this hazard actually surfaces - would be counted against every later round.
- **`VIRTUAL_THREAD_MONITOR_SERIALIZATION`** - the hazard JEP 491 left behind. Since JDK 24
  `synchronized` no longer pins, so `VIRTUAL_THREAD_PINNING` correctly reports those events as
  obsolete; one thread at a time is still one thread at a time, and nothing bounds the arrivals
  any more. The report says which side of JDK 24 it is on and cross-references the pinning
  detector. Fires on the peak number of virtual threads queued at once, with at least two distinct
  virtual waiters; a queue that platform threads made is `LOCK_CONTENTION`'s finding, not this one.
- **`THREAD_LOCAL_CACHE_DEGRADATION`** - `ThreadLocal<SimpleDateFormat>` is a cache only because
  the thread count is bounded; per task it is an allocator, and the code that changed meaning did
  not change at all. Counts distinct instances by identity, so a shared value, a pooled helper
  and platform-only usage are all silent. Distinct from `VIRTUAL_THREAD_CONTEXT_LEAKS`, which
  counts ThreadLocal keys per thread rather than instances per key.

Each ships with its arm of `Phase23VirtualThreadScaleDetectorsFixtureTest`, which asserts the
finding reaches `AsyncFindings`, and an example:
[143-vthread-resource-saturation](../examples/143-vthread-resource-saturation/),
[144-vthread-monitor-serialization](../examples/144-vthread-monitor-serialization/) and
[145-threadlocal-cache-degradation](../examples/145-threadlocal-cache-degradation/).

All three measure simultaneity, so every test and fixture holds its fan-out at a latch rather
than hoping the threads overlap. Detection was verified rather than assumed: disabling the three
rules turns 13 of their 38 unit tests red. Each pins its correct twin staying silent - a
semaphore-bounded fan-out, a monitor nobody queues on, and a shared immutable instance - and
example 145 also pins the same `ThreadLocal` staying silent on a fixed pool, which is why the
pattern was fine for years.

### Added: four CompletableFuture and lambda detectors (135 -> 139)

Six `CompletableFuture` detectors already shipped, but nothing read what `complete()` or
`completeExceptionally()` returned, nothing tracked `cancel()` on a `CompletableFuture`, and
`allOf`/`anyOf` appeared in `src/main` only inside a fix-hint string. Three bug classes were
therefore invisible, and the lambda side had accuracy rather than coverage missing.

- **`COMPLETABLE_FUTURE_COMPLETION_RACE`** — the loser of a completion race gets `false` back and
  drops its value, or its exception, unread. Reported only for attempts observed to lose, so a
  future completed by one thread stays silent; a lone recorded loser is reported too, with the
  winner marked not observed. `HIGH` when an exception or a differing value was discarded, or the
  winner was not seen, `MEDIUM` when the loser carried the winner's value.
- **`COMPLETABLE_FUTURE_CANCELLATION_PROPAGATION`** — `cancel()` completes one future and stops
  there, and the JDK documents that `mayInterruptIfRunning` has no effect on this type. Fires
  when a stage body was recorded finishing after the cancel, and separately on `cancel(true)`. A
  stage that merely started after the cancel is counted, not reported: `cancel()` dequeues
  nothing, so a cooperative body dispatched late begins, checks, and returns - and must stay
  silent.
- **`COMPLETABLE_FUTURE_COMBINATOR_MISUSE`** — `allOf`/`anyOf` return a future rather than
  waiting. Fires on a dropped combinator whose constituents were still outstanding, on a
  `getNow`/`isDone` read taken before the group finished, and on an `anyOf` loser failing after
  the read.
- **`LAMBDA_LOST_UPDATE`** — `StatefulLambdaDetector` reports co-occurrence (ran on several
  threads, mutated a capture) and so fires identically on a locked counter and a racy one. This
  one compares values: it fires only where two threads were observed reading the same pre-value
  before writing back *and* the recorded updates admit no serial order - a value that merely came
  round again under a `ReentrantLock` or an `updateAndGet` is a chain, not a loss - and suppresses
  the finding when every recorded update held one monitor. The number it reports is the minimum
  the values prove ("lost at least N"), not a sum over collision groups.

Each ships with its consumer fixture (`Phase22CompletableFutureAndLambdaCaptureFixtureTest`,
which asserts the finding comes back out through `AsyncFindings`, not merely that the detector is
reachable) and an example: [139-cf-completion-race](../examples/139-cf-completion-race/),
[140-cf-cancellation-propagation](../examples/140-cf-cancellation-propagation/),
[141-cf-combinator-misuse](../examples/141-cf-combinator-misuse/) and
[142-lambda-lost-update](../examples/142-lambda-lost-update/).

Detection was verified rather than assumed: disabling the completion-race and lost-update rules
turns 15 of their 26 unit tests red. Each detector also pins its correctly synchronized twin
staying silent — an elected single completer, a cooperative stage, a joined combinator, an atomic
increment, and a consistently held monitor.

### Fixed: the Phase 22/23 detectors reviewed against their correct twins

Two review passes over the seven detectors above (#277, #278) before any of them shipped:

- **`LAMBDA_LOST_UPDATE`** no longer calls a shared pre-value proof on its own. A value that
  legitimately recurs under a `ReentrantLock` or an `updateAndGet` shows the same evidence, so
  the finding now also requires that the recorded updates admit no serial order (the read-twice,
  written-once test), and its count is the minimum the values prove ("lost at least N") rather
  than a sum over collision groups. Two different monitors are reported as such.
- **`COMPLETABLE_FUTURE_CANCELLATION_PROPAGATION`** anchors its `HIGH` finding to a stage that
  *finished* after the cancel; a cooperative stage dispatched after the cancel starts, checks and
  returns, and is silent. Pipeline labels are per instance in the usage.
- **`COMPLETABLE_FUTURE_COMPLETION_RACE`** reports a lone recorded loser, with the winner marked
  not observed, instead of needing two attempts before it would speak.
- **`VIRTUAL_THREAD_RESOURCE_SATURATION`** gained `recordAcquireAbandoned` so a timed-out wait
  leaves the queue, and both it and **`VIRTUAL_THREAD_MONITOR_SERIALIZATION`** compare the peak
  number of *virtual* threads waiting at once against the capacity or threshold, so a queue that
  platform threads made is not attributed to a virtual fan-out.
- **`COMPLETABLE_FUTURE_COMBINATOR_MISUSE`** documents `whenComplete` (not `thenRun`, which is
  skipped when a constituent fails) as the way to record constituents, and why the anyOf-orphan
  rule reports only failures after the last read.

### Fixed: two dead static-analysis exclusions, and a Gradle gate CI never ran

Audited every rule the build suppresses by emptying each config in turn and reading what the
analysers then reported. Of 12 PMD exclusions, 11 still cover live violations; `AvoidCatchingThrowable`
covered none, because PMD 7.26.0's quickstart ruleset no longer contains that rule, and PMD had been
printing "Exclude pattern 'AvoidCatchingThrowable' did not match any rule" on every Maven and Gradle
run. Of 20 SpotBugs `Match` blocks, 19 are live; `DP_DO_INSIDE_DO_PRIVILEGED` matched nothing in any
module, which its own comment predicted (SecurityManager is gone on Java 21). Both are removed. The
`URF_UNREAD_FIELD` block covering the whole `runner` package fired on one class, `SpinContentionBarrier`,
so it is now scoped to that class and an unread field in any other runner class is reported again.
`CRLF_INJECTION_LOGS` said 24 findings and is now 36.

`gradle-tests.yml` gained a `./gradlew pmdMain spotbugsMain` step. Gradle hangs those tasks off
`check`, and the job ran `test`, `publishToMavenLocal` and `assemble`, so the Gradle PMD and SpotBugs
configuration had never been executed by any workflow. Maven ran the same rules over the same sources
throughout, so nothing was unchecked, but the comment in `build.gradle.kts` claiming the gate was
being exercised was wrong.

Verified with the analysers, not with the docs: 88 SpotBugs findings in `async-test-lib` and 2 in
`async-test-agent` with the filter emptied, 772 PMD violations with the exclusions removed, both back
to 0 with the trimmed configs. Checkstyle was checked the same way, by adding a star import to a main
source, and it failed the build as it should; its empty `checkstyle-result.xml` is the plugin's
incremental cache, not an inert gate.

### Fixed: `MemoryModelValidator` reported a scheduling delay as a happens-before violation

The first CI run of this branch failed `AdvancedAsyncTestsTest.testMemoryModelValidation`, 1 test
out of 1945 on the Gradle job, while all six Maven cells passed it on the same commit. Two of the
validator's four checks ordered their threads with `Thread.sleep`: the synchronization check slept
50ms and then read a value another thread was expected to have written by then, and the atomic
check slept 10ms for the same purpose. A thread that has not been scheduled inside that window has
not violated the Java Memory Model, but the validator recorded it as `✗ Synchronization
happens-before failed: expected 42, got 0`, so a JMM validator was reporting the exact contention
it exists to examine as a defect in the JVM.

Both checks now wait on a `CountDownLatch` the writing thread counts down after its write, and a
timeout is recorded as its own observation rather than as a happens-before failure, because the two
mean different things to whoever reads the report. The volatile check's 10ms sleep is gone as well;
its assertion always ran after `join()`, which is what orders that observation.

The regression test injects the condition directly through a package-private constructor seam that
delays the writing threads by 250ms, which is longer than either sleep ever was. Oversubscribing
the CPU with four spinner threads per core was tried first and passed against the unfixed code, so
it was dropped rather than shipped as a test that cannot fail. Against the unfixed validator the
seam test fails with both original messages; after the fix the suite is 1845/0.

## [1.9.4] - 2026-08-16

### Changed: every hand-pinned dependency bumped, and a skill that repeats it

Dependabot watches the reactor root and nothing else, so the satellites had drifted: the 137
examples were on JUnit 5.10.2, `consumer-fixture` on 6.0.3, the language fixtures one to five
toolchain releases behind. All of it now sits on the latest release: JUnit 6.1.3 everywhere,
Groovy 5.1.0 with gmavenplus 5.1.0, Scala 3.8.4 with scala-maven-plugin 4.9.10, Clojure 1.12.5,
Surefire 3.5.6 in the fixtures, logback 1.6.3 in the Gradle build, vibetags 1.2.2 in the reactor
(which regenerated one guardrail rule file). Held back on purpose and reported instead:
`intellij-plugin/` (no workflow builds it), the Gradle wrapper (already current), the japicmp
baseline and the library's own version pins. `.claude/skills/bumpdeps/` (`bump-deps.sh`,
`latest-version.sh`, `verify.sh`) is the repeatable pass: a rule table of every satellite pin,
pre-releases filtered, and the verification sequence that ran here: fast suite 1844/0, Gradle
build, both fixtures on both builds (consumer-fixture 273/0, langs 8/0 plus 2 clojure.test),
examples 01 and 128, load-tests compile.

### Added: `@AsyncTest` from Kotlin, Groovy, Scala and Clojure, proven on every build

`consumer-fixture-langs/` drives the published artifact from each of the four languages with
the same two classes: an unguarded write that `RaceConditionDetector` must report and a
guarded twin it must not, both asserted through `AsyncFindings` in `@AfterAll`. It runs on
JDK 21 and 25 in the e2e consumer-fixture job (Maven, all four) and in the Gradle job (Kotlin,
Groovy, Scala). [docs/JVM_LANGUAGES.md](JVM_LANGUAGES.md) records what each language needs:
Groovy 5 refuses the plugin's 1.8 bytecode default; Scala `var` accessors are `x()`/`x_$eq()`
and invisible to the agent's default accessor weaving; Clojure needs `#=(int N)` for `int`
annotation elements, `^{:static true}` on the signature vector for `@AfterAll`, and AOT plus a
Surefire include. No library code changed. The investigation and the two open items (a
programmatic runner for Spock/ScalaTest/kotest/`clojure.test`, and Scala accessor weaving)
are in [analysis/jvm-languages-plan.md](analysis/jvm-languages-plan.md).

The release bump script now rewrites only `<async-test.version>` / `<async-test-lib.version>`
property pins, not any `<foo.version>` that happens to equal the release: a dry run bumped
`clojure-maven-plugin` 1.9.3 to a 1.9.4 that does not exist.
### Added: `AsyncTestRunner`, the engine without the annotation

`AsyncTestRunner.run(config, body)` runs a body the way `@AsyncTest` runs a method: N threads, M
rounds, one barrier per round, the detectors the config selects, the same licence gate, timeout
and `failOn` semantics, and it returns the run's `AsyncFindings`. It exists for the test
frameworks a Jupiter `@TestTemplate` cannot run inside of: Spock, ScalaTest, MUnit, kotest and
`clojure.test`. It is an adapter over the unchanged `ConcurrencyRunner`, so the Critical engine
did not move. Two things a caller must know, both in [USAGE.md](usage/other-ways-to-run.md#running-without-the-annotation-asynctestrunner-194):
detectors are opt-in on the builder (the annotation defaults to `detectAll = true`, the builder
to nothing), and every programmatic run shares one identity,
`AsyncTestRunner$BodyHolder#run`, in the log events and the finding baseline. Pinned by
`AsyncTestRunnerTest` (N x M count on several threads, context installed, body failure as the
engine's `AssertionError` with the body's exception as cause, findings returned, collector
closed, `failOn` gate applies, timeout is the engine's `AssertionError`) and reachable from a
consumer by `ConsumerProgrammaticRunnerTest`. New public API; ships as patch 1.9.4 by owner
decision (as 1.9.1 did), so `@since` and the docs say 1.9.4.

### Added: a licence notice on unlicensed runs

A run that proceeds without a validated commercial key (mock mode, CI auto-mock, or a free-mail
address) now prints a three-line notice to stderr, once per JVM: the library is PolyForm
Noncommercial 1.0.0, business use needs a commercial licence, prices are at
<https://deversity.se/pricing.html> and the contact is peter.isberg@deversity.se. It goes on the
report channel rather than SLF4J so a consumer with no logging binding still sees it, and it has no
off switch: a validated key is the off switch. Runs granted by an offline file, a cached
validation, the outage grace policy or `LICENSE_VALID` stay silent, so paying customers never see
it. Pinned in both directions by `LicenseGuardTest` (mock prints once across two fingerprints) and
`KeygenValidateKeyContractTest`, `OfflineLicenseGuardTest` and `LicenseGuardLemonSqueezyTest` (a validated key or offline file does not print).

### Added: the guardrail layer can go red

A self-audit against the *Vibe Architecture* health scorecard
([analysis/vibe-architecture-scorecard.md](analysis/vibe-architecture-scorecard.md)) found the
usual shape: mechanisms that existed and nothing that checked them. Each is now a gate or a lane.

- **`guardrails.yml`**: `guardrail-drift` fails when a clean build regenerates any committed
  guardrail file differently; `locked-files` fails a PR that touches an `@AILocked` element
  (`lock-override` label for a reviewed detector wiring); `diagrams` regenerates the code-karta
  SVGs and fails on structural drift. The committed diagrams were 27 node titles stale.
- **`DocsIndexCoverageTest`**: every document under `docs/` is routed from `INDEX.md`, every
  relative link resolves. Five documents were unrouted. `DetectorCatalogCoverageTest` now scans
  the agent-facing files too, where the last stale detector counts lived.
- **`CoreFlowsBddTest`** executes `features/core-flows.feature` (five core `@AsyncTest`
  behaviours) against the real engine with a two-way scenario/binding match.
- **`mutation.yml`** runs PIT weekly and on demand against the pom's 74% threshold;
  `CONTRIBUTING.md` had claimed a schedule that did not exist.
- **Review lanes**: `inquisitor.yml` (adversarial reviewer against `.github/INQUISITOR.md`,
  skips loudly without a key), `copilot-review.yml` (verifies the request landed),
  `.github/MODEL-ROSTER.md` (model per lane, pinned).
- **`evals/`**: an instruction-eval task bank (four rules, deterministic detectors) wired to
  PRs that edit the instruction files.
- `CLAUDE.md` is on the context diet: 232 to 168 lines, opening with a 15-line invariant list
  that names the enforcing gate per line; the moved prose lives verbatim in `docs/BUILDING.md`
  and `docs/ARCHITECTURE.md`. `consultation-loop` skill; PR template asks for provenance and
  proposed-not-added dependencies.
- **Second pass, same day, Copilot Free as the only AI lane:** `WorkflowInputHygieneTest` (no
  untrusted event text in a `run:`/`script:`/`prompt:` block), `RunnerAllocationBudgetTest`
  (80,000 bytes per body execution ceiling, calibrated red-first at 3.0x), a nightly load-test
  trend comparison (`load-tests/tools/compare-baseline.sh`, warn-only), the Keygen validate-key
  contract replayed against a loopback stand-in, `Baseline` files carrying `# format-version: 1`
  with a data-at-rest rule in `SUPPORT_POLICY.md`, fuzzing on PRs that touch the config surface,
  and the eval bank measured on the Copilot CLI (two of four rules bind; the two that do not
  already had a build-failing gate). Required checks on `main` now include the three guardrail
  gates and the ubuntu test leg. Scorecard: 42 to 66 of 66.

## [1.9.3] - 2026-08-14

### Fixed

- **Eighteen `registerX` methods discarded everything observed about their subject.** They
  installed a fresh state object on every call, and an `@AsyncTest` body runs once per thread - so
  a consumer registering inside it registers once per worker, and each worker's accesses ended up
  in state that had seen a single thread. Every finding phrased as "more than one thread touched
  this" was then unreachable for those detectors. Because it depends on interleaving and on
  identity hash codes, it was not reliably absent either: three detectors surfaced it on one CI
  leg each while passing everywhere else, one only under JUnit 5.9.3. `BlockingQueueDetector`,
  `ConcurrentModificationDetector`, `ConditionVariableDetector`, `CountDownLatchDetector`,
  `CyclicBarrierDetector`, `ExchangerDetector`, `ForkJoinPoolDetector`, `PhaserDetector`,
  `ReentrantLockDetector`, `ScheduledExecutorDetector`, `SemaphoreMisuseDetector`,
  `SharedRandomDetector`, `SimpleDateFormatDetector`, `StampedLockDetector`,
  `ThreadFactoryDetector`, `ThreadPoolDeadlockDetector`, `ThreadStarvationDetector` and
  `VolatileArrayDetector` are now first-registration-wins, and
  `RegistrationIsIdempotentTest` fails on the nineteenth. `record*` methods that begin an episode
  were deliberately left alone: replacing state there can be correct, and changing them without
  evidence would be a guess.

- **`GathererConcurrencyMisuseDetector.registerGatherer` discarded earlier observations.** It did
  an unconditional `put`, so a consumer registering the gatherer inside the concurrent body -
  which is what an `@AsyncTest` body is, since it runs once per thread - had each worker's
  registration reset the previous one's `integratingThreadIds`. The "integrator ran on more than
  one thread" finding could never reach two threads, so the detector was silent under exactly the
  parallelism it polices. Now `putIfAbsent`, matching the first-registration-wins convention
  already documented in `SharedMessageDigestDetector` and `DaemonThreadHygieneDetector`.
- **`VirtualThreadPinningDetector` reported pinning that no longer pins on JDK 24+.**
  `PinningReport.hasIssues()` was made to delegate to `hasEffectivePinningIssues()` in 1.9.2
  precisely so that a `synchronized` event, non-pinning since JEP 491, is not reported as a
  defect a user cannot act on. `DetectorRegistry.analyzeAllNamed()` — the path that builds the
  report a user actually reads — bound `hasPinningIssues()` instead, which counts obsolete
  events, so the fix never reached the report. On JDK 24+ this surfaced a finding for correct
  code. Now binds `hasIssues()`.
- **Five detectors lost records when two threads raced to register a shared instance.**
  `SharedRandomDetector`, `SimpleDateFormatDetector`, `CacheConcurrencyDetector` (both record
  paths) and `LockLeakDetector.recordLockReleased` auto-registered per-instance state with
  `get`, a null check and a `put`. Two threads touching an instance for the first time both saw
  `null`, both built a state, and the second `put` discarded the first, so each thread
  accumulated into its own object and the surviving state recorded a single thread.
  `SharedRandomDetector` and `SimpleDateFormatDetector` therefore went **silent** under exactly
  the contention they exist to find; `LockLeakDetector` ran the other way and **invented a leak**
  in correct code, because a dropped release leaves acquires above releases.
  `LockLeakDetector.recordLockAcquired` had already been fixed, with a comment describing this
  hazard - the release path was missed. All five now use `computeIfAbsent`.

- **`RecordMutableComponentLeakDetector` was silent for every record a consumer declares.** It
  reads each component through `RecordComponent.getAccessor().invoke(...)`, which is rejected for
  a record declared outside this library's packages - and `read()` returned `null` on failure, so
  no component looked mutable, no component looked changed, and the detector reported nothing for
  a record two threads were plainly sharing. Its own unit tests could not catch it: they declare
  their fixture records next to the detector, where the accessor needs no widening. `read()` now
  widens access before invoking, and falls back to the previous behaviour if a module system
  refuses. Found by the consumer fixture asserting detection rather than reachability.

- **License tests wrote their validation cache to the developer's home directory.**
  `LicenseValidationCache` records each successful validation under `~/.asynctest` unless
  `license.cache.dir` says otherwise, and only two of the four license test classes set it. Every
  fork of the build and every previous run shared that directory - this machine had accumulated
  162 records - so a test asserting a denial could find a record on disk, take the outage grace
  path, and get no `SecurityException` at all. That is why
  `LicenseGuardLemonSqueezyTest.deniedGuidanceMentionsTheLemonSqueezyProperties` and
  `LicenseGuardNetworkModeTest.reachableButErroringValidator_failsClosedWhenNothingEverValidated`
  failed on a CI runner while passing everywhere else. `LicenseGuardLemonSqueezyTest` and
  `LicenseGuardTest` now use a `@TempDir` cache, and the network-mode test asserts its "nothing
  ever validated" precondition instead of assuming it. Verified: after deleting `~/.asynctest`,
  a full suite run leaves zero records behind.

### Added

- **Every consumer fixture file now asserts detection.** All 27 files in
  `consumer-fixture/.../detectors` record what their detectors watch for and assert the finding
  comes back out through `AsyncFindings` - or, where the fixture deliberately demonstrates the
  correct pattern, assert the detector stays silent. `FixtureDetectionContractTest`'s debt list
  is empty, and a new fixture file cannot be added without one assertion or the other.
  Detectors reporting across the fixture run went from 20 to the full set.
- **`SleepInLockDetector`'s virtual-thread blind spot is pinned.** It establishes whether a lock
  is held by asking `ThreadMXBean`, which returns nothing for a virtual thread, so on
  `@AsyncTest`'s default virtual-thread workers it cannot fire at all.
  `SleepInLockDetectorTest` records the limitation and its retirement condition; the fixture
  proves the firing direction with `useVirtualThreads = false` and says why it has to.
- Roughly thirty fixtures could never have failed and now can. The recurring causes, all worth
  knowing when writing a new one: the subject was allocated per invocation so nothing was
  shared; the fixture demonstrated the fix rather than the hazard; an id was invented where
  `recordScopeOpened` / `recordTaskStart` return the one the detector knows; a threshold was
  never crossed; or two halves of a finding were recorded against different identities.


- **Five more consumer fixture files assert detection** (Phase01, Phase03, Phase19, Phase20,
  Phase21), taking the debt list from 21 files to 16. Converting them surfaced one detector bug
  (above) and four fixtures that could never have failed: `visibility` allocated its flag per
  invocation so no value could diverge, `threadLocalLeaks` called `remove()` in a finally block
  and so demonstrated the fix rather than the leak, `platformThreadPerTask` created two unstarted
  threads against a churn threshold of 16, and `staticInitDeadlock` recorded one half of a
  wait-for cycle and then completed it.
- `DetectorFixtureSupport.assertNoneReported(...)`, the true-negative direction. Some fixtures
  deliberately demonstrate the correct pattern - `tryLock` released, an interrupt restored, a
  retry loop that makes progress - and for those, silence is the behaviour worth pinning;
  demanding a finding would demand that correct code be flagged. `DeadlockDetector`,
  `LivelockDetector` and `InterruptMonitor` now carry that assertion instead of a false one.

- **The consumer fixtures now assert detection, not only reachability.** Every file in
  `consumer-fixture/.../detectors` enables one `DetectorType` per fixture and runs a realistic
  workload for it, which reads like end-to-end coverage. It was not: the load-bearing assertion
  was `reachable(...)`, which proves the accessor resolves on the published artifact and says
  nothing about whether the detector still detects. Measured before the change: of 23 fixture
  files, 18 called no `record*` method at all, ~100 fixtures ran their hazard past a detector
  that observed nothing, and one test in the whole module asserted a finding. Phase05, Phase11
  and Phase17 are converted - they record the access a consumer would record and assert through
  `AsyncFindings` in `@AfterAll`. Detectors reporting anywhere in the fixture run went from 20
  to 34, 15 of them now asserted rather than incidental.
- **`FixtureDetectionContractTest`** holds the ratchet: a converted fixture file cannot drop
  back to reachability-only, and a new one cannot be added without either asserting detection or
  being argued onto the pinned debt list in review.
- `DetectorFixtureSupport.assertAllReported(...)`, the companion to `reachable(...)`. Its
  failure message names which detectors in the class did report, which is usually enough to
  locate a missing recording call.
- **`ReportingPathPredicateTest`**, gating the class of bug above: every `ifIssue(...)` line in
  `analyzeAllNamed()` must bind `hasIssues()`, the predicate `LegacyDetectorAdapter` resolves
  for the SPI `Violation` pipeline and `DetectorFiringContractTest` requires every report to
  expose. The reporting path picked its predicate by hand, once per detector across ~135 lines,
  and nothing made the two paths ask the same question. Three further bindings
  (`hasFairnessIssues`, `hasLeaks`, `hasDeadlockRisk`) were aliases of `hasIssues()` by
  coincidence rather than by contract, and are now bound canonically.
- **`SharedTypeAccuracyEvalTest`**, extending the buggy-vs-synchronized-twin eval to all 19
  detectors in the `Shared*` family, the largest cluster in the catalogue. Measured: 19 of 19
  fire on unguarded sharing, 2 of 19 stay silent on the `synchronized(instance)` twin. The 17
  that fire on correct code are pinned rather than hidden, and the pin can only shrink. This
  test is what found the lost-update bug above: the true-positive column was red on first run.
- **`DetectorRegistrationRaceTest`**, pinning the property that made those bugs findable - a
  detector's verdict must not depend on whether two threads raced to register the instance,
  compared by running the identical recordings barrier-released and then strictly sequenced.
  Carries an anti-vacuity guard requiring the sequenced run to fire, so the comparison cannot
  pass by both runs finding nothing.
- `docs/analysis/detector-accuracy-eval.md` gains the Shared* family table and the
  lost-update account; the evaluated set goes from 7 of 135 detectors to 26.

## [1.9.2] - 2026-08-13

> Versioning note: as in 1.9.1, this ships as a patch by explicit owner decision. Strictly it is
> additive — `TelemetryRegistry.clearCallbackIf(expected)` is new public API, and `fields=true`,
> `-Dasynctest.agent` and `-Dasynctest.validate.jmm` are new configuration — which the
> SUPPORT_POLICY.md table would make 1.10.0. Nothing was removed or changed incompatibly.
> This is also the release that re-pins the japicmp baseline to 1.9.1, so it is the first one
> whose API-compatibility gate actually compares against the preceding release.

### Added

- **Direct field weaving in the agent (`fields=true`).** The agent bound `Advice` to
  `isGetter()` / `isSetter()`, so a bare `counter++` inside a method — the shape of most real
  races, and the README's own headline example — produced no events under any configuration.
  `FieldAccessWeaver` now instruments the field instructions themselves. Opt-in, because it
  weaves every field access in every matched class; pair it with `includes=`. See
  [AGENT.md](agent/attaching.md#32-launch-flag-with-arguments).
- **`-Dasynctest.agent=<agentArgs>`** attaches the agent from inside the run, so field weaving is
  reachable without resolving a `-javaagent` jar path that differs per machine and changes every
  release. Degrades to a single `runner.agent.attach.failed` warning when the artifact is absent
  or the JVM forbids self-attachment.
- **`-Dasynctest.validate.jmm`** gates the JVM memory-model self-check, which previously ran on
  every test method.
- **`TelemetryRegistry.clearCallbackIf(expected)`** — a compare-and-clear so a finishing bridge
  releases only its own registration.

### Fixed

- **Six detectors could not emit a `Violation` under any input.** `LOCK_ORDER` and
  `CONSTRUCTOR_SAFETY` name their report methods `validateLockOrder()` /
  `validateConstructorSafety()` while the adapter looked up a method named exactly `analyze`;
  `VIRTUAL_THREAD_PINNING`, `THREAD_POOL_DEADLOCK`, `READ_WRITE_LOCK_FAIRNESS` and
  `COMPLETABLE_FUTURE_COMPLETION_LEAKS` had no `hasIssues()` on their reports. Every failure path
  in `LegacyDetectorAdapter.analyze()` returns an empty list, so all six looked healthy while
  being silently inert. New `DetectorFiringContractTest` fails on that shape.
- **A throwing `@AfterEachInvocation` destroyed the round's failure.** Hooks ran in a bare
  `finally`, and Java discards the in-flight exception when a `finally` throws, so a
  `RoundTimeoutError` with its thread dump and per-worker causes was replaced by "teardown method
  threw". The hook failure is now attached as suppressed. Workers are also quiesced before
  teardown on the failure path.
- **A finishing test could blind a concurrently running one.** `TelemetryBridge.close()` cleared
  the registry callback unconditionally, so the run that lost the single callback slot could, on
  finishing first, silence the run that legitimately held it — which then detected nothing and
  passed green.
- **Class-level `@AsyncTest` with plain `@Test` methods** ran single-threaded with no barrier, no
  detectors and no licence check, and passed. Now warns once per class, naming the method and the
  spelling that would have worked. It warns rather than fails because mixing async templates with
  ordinary unit tests is legitimate and indistinguishable at runtime.
- **False positives on correct code.** `BlockingQueueDetector` treated a rejected `offer()` and a
  null `poll()` as findings — both are what a bounded queue returns when working, and the
  canonical backpressure and drain-loop idioms produce them by construction; they are now counts,
  with saturation the only finding. `VisibilityMonitor` no longer asserts "Missing 'volatile'",
  a cause its value-only recording API cannot establish. `StaticPinningScanner` no longer reports
  `Selector.selectNow` or `Socket.get*Stream`, which the JDK documents as non-blocking.
- **`StaticPinningScanner` aborted the whole scan on one unparseable `.class` file**, failing the
  consumer's build over a stray artefact. Unreadable files are skipped.
- **`premain` could abort JVM startup.** `install()` had no exception handling and calls a class
  deliberately not shaded into the agent jar; a throw there kills the JVM before `main`. It also
  claimed the at-most-once gate before the fallible work, so a failure wedged the JVM with no
  transformer and every later `selfAttach()` silently no-opping.
- **Racy counters** in `ExchangerDetector`, `ForkJoinPoolDetector`,
  `DoubleCheckedLockingDetector` and `BlockingQueueDetector` are now atomics.
- **japicmp compared against 1.6.0** across six releases, leaving every API added in 1.7.0–1.9.1
  unguarded. Re-pinned to 1.9.1 with the obsolete excludes removed, and re-pinning is now a step
  in [RELEASE.md](RELEASE.md#2-bump-the-version).
- **`bump-version.sh` bumped the japicmp baseline along with everything else**, which would have
  undone that re-pin on the very next release: `<oldVersion>` moved to the version being cut, so
  the gate would have compared the release against itself, on a coordinate not yet on Central. The
  rewrite and the missed-pin check now both skip the `<oldVersion>` block. Verified by running
  the shipped script and the fixed one over the same clean checkout: the first moved the baseline
  to 1.9.2, the second left it at 1.9.1 while still moving all 285 other pins.
- **Load tests had never measured the current build.** The workflow pinned `1.6.0` on every
  automatic trigger and resolved it from Maven Central, making the preceding `publishToMavenLocal`
  dead weight; the Gradle-side fallback was `1.3.0`. Both literals are gone — the version comes
  from `pom.xml`.
- **A Jazzer crash could not turn anything red**, surfacing only as a 30-day artifact on a green
  weekly job. Findings now fail the run.
- **Documentation counts.** Documents variously claimed 35, 100, 111, 114, 127, 128 or 135 detectors;
  `DETECTOR_CATALOG.md` numbered only 128 of its 135 entries, leaving an apparent gap at 121–127
  that read as seven missing detectors when they were merely lettered A–F. All entries are now
  numbered 1–135, and `DetectorCatalogCoverageTest` pins both the catalog and the prose against
  `DetectorType`.

## [1.9.1] - 2026-08-11

> Versioning note: by the SUPPORT_POLICY.md table the new licensing configuration options
> (`license.file`, `license.network.mode`, `license.cache.*`, `keygen.base.uri`) would make this
> a minor release (1.10.0). It ships as patch 1.9.1 by explicit owner decision; docs and javadoc
> that said "since 1.10" while this work was unreleased now say 1.9.1. No public Java API
> changed. (This originally read "japicmp green against 1.9.0". It was not: `<oldVersion>` was
> pinned to 1.6.0 at the time, so the comparison against 1.9.0 never ran. Corrected in 1.9.2,
> which re-pins the baseline and adds the re-pin to the release checklist.)


### Added — enterprise licensing: offline files, outage grace, validation caching

- **Offline license files** (`-Dlicense.file=<path>`): Ed25519-signed, verified inside the JVM
  against the vendor key embedded in `OfflineLicense`, with no network and no provider account.
  The sanctioned path for air-gapped and egress-blocked CI. Product, expiry and email binding
  (`domain` / `exact` / `none`) are enforced; every anomaly fails closed with a named
  `OFFLINE_*` reason and never falls back to online validation or CI auto-mock. Files are issued
  with `tools/IssueOfflineLicense.java`; operator flow in docs/LICENSING.md Part 3.
- **Outage grace** (`-Dlicense.network.mode`, default `grace`): a `NETWORK_ERROR` fails a
  licensed build only when the provider is reachable and no prior successful validation of the
  same configuration is on record. A licensing-provider outage or an egress-blocked runner no
  longer fails paying customers' builds; fabricated or rejected credentials still do. `strict`
  restores unconditional fail-closed. Pinned by `LicenseGuardNetworkModeTest`, written failing
  first against the old behaviour.
- **Validation caching** (`license.cache.ttl.hours`, default 24; `license.cache.dir`, default
  `~/.asynctest`): successful online validations are recorded as a SHA-256 hash of the
  configuration (never the key) and honoured across JVMs, so `forkEvery = 1` suites stop making
  one licensing API call per test-class JVM.
- `keygen.base.uri` system property to point the Keygen validator at a stand-in host in tests,
  matching the existing `ls.api.base.uri`.

### Added — real-licensing end-to-end tests (operator machine)

- `RealKeygenLicenseE2eTest` and `RealOfflineLicenseE2eTest` exercise the real Deversity AB
  licence against the live Keygen account and the real Ed25519-signed offline file - the only
  tests that prove a genuine grant end to end (everything else is hermetic by design). Both run
  in strict network mode with the validation cache disabled, so neither CI auto-mock, outage
  grace nor a cached validation can produce the green; each pins the denial direction too
  (same-domain decoy, foreign domain, tampered file). They assume the `ATL_E2E_*` environment
  from `~/.config/deversity/e2e-license.env` and skip cleanly everywhere else, including CI.

### Changed — guard-on-self synchronization awareness for three flagship detectors

- `RaceConditionDetector`, `SharedMessageDigestDetector` and `SharedStatefulCryptoDetector`
  now probe `Thread.holdsLock(<tracked instance>)` on the accessing thread at record time.
  Accesses serialized by the shared object's own monitor — the `synchronized (theInstance)`
  idiom and synchronized methods of the instance — count as guarded: a fully guarded
  instance or round produces no finding, a partially guarded one still fires. Three pinned
  false positives in `DetectorAccuracyEvalTest` flipped to true negatives (the eval now
  measures 9 synchronized twins, 6 silent); guards on any other lock object remain
  invisible and are pinned as the remaining false-positive class in
  docs/analysis/detector-accuracy-eval.md. `AtomicityValidator` is unchanged because its
  recording API carries no object reference to probe; extending the probe across the rest
  of the Shared* family is the documented follow-up. The probe is a JVM intrinsic over the
  current thread's own lock records, so it adds no synchronization to the racing threads
  it observes.

## [1.9.0] - 2026-08-10

### Added — three virtual-thread-era detectors (Phase 21)

- **`VIRTUAL_THREAD_POOLING`** (`VirtualThreadPoolingDetector`) — flags virtual threads being
  pooled or reused across tasks, the anti-pattern JEP 444 calls out directly. A registered
  `ThreadPoolExecutor` whose factory manufactures virtual threads is identified by probing the
  factory with one unstarted, discarded thread; a virtual thread observed executing more than
  one recorded task is flagged as reuse. Pooling virtual threads caps concurrency at the pool
  size and carries `ThreadLocal` state across tasks.
- **`PLATFORM_THREAD_PER_TASK`** (`PlatformThreadPerTaskDetector`) — flags thread-per-task
  execution on platform threads: a registered `newThreadPerTaskExecutor` backed by a platform
  factory (learned from one no-op probe task), and recorded platform-thread churn of 16+
  creations with at least half already terminated. Long-lived pool workers stay silent; the
  fix is virtual threads or a bounded pool.
- **`SHARED_SPLITTABLE_RANDOM`** (`SharedSplittableRandomDetector`) — flags `SplittableRandom`
  and JEP 356 `RandomGenerator` instances accessed from more than one thread. Unlike
  `java.util.Random` (thread-safe but contended), these corrupt silently: the state update is
  a plain read-modify-write. `Random` subclasses are excluded — they belong to
  `SHARED_RANDOM`, `SHARED_SECURE_RANDOM`, and `THREAD_LOCAL_RANDOM_MISUSE`.

All three follow the record-and-analyze SPI shape, ship with `AsyncTestContext` accessors
(`virtualThreadPoolingDetector()`, `platformThreadPerTaskDetector()`,
`sharedSplittableRandomDetector()`), and are on by default under `detectAll`. The detector
count moves from 132 to 135.

### Added — an assertion surface for detector findings

- **`AsyncFindings`** — collects the structured `Violation` behind every finding and turns the
  common checks into one call: `assertReported(name)`, `assertReported(name, severity)`,
  `assertNotReported(name)`, `assertNone()`, plus `violations()` / `violationsFrom(name)` for
  anything else. Until now the only programmatic hook was `onDetectorReport(String, String)`, so
  a test asserting "this run reported a race" had to substring-match a report written for
  humans. Collect around the run and assert after it, with `failOn = FailOn.NONE` so the
  findings are assertable rather than fatal. A null or blank detector name is rejected with
  `IllegalArgumentException` rather than matching nothing, which would make `assertNotReported`
  pass forever on a typo. See
  [docs/ASYNC_ASSERT.md](ASYNC_ASSERT.md#asserting-on-detector-findings-asyncfindings-190).
- **`AsyncTestListener.onViolation(Violation)`** — the structured callback the collector is
  built on, fired for every finding alongside the two string callbacks. `Violation.attributes()`
  keeps the full report text under the key `"report"`. Default no-op, so existing listeners are
  unaffected. `AsyncTestListenerRegistry.fireViolation(violation)` publishes one directly.
- **`AsyncAssert.awaitUntil(condition, timeout, description)`** and the four-argument overload:
  the timeout message names the wait, counts the evaluations and reports the last exception the
  condition threw, which is now attached as the `AssertionError`'s cause instead of discarded.
- **`AsyncAssert.capture(CompletionStage)`**, and `FutureCapture.isSuccess()`, `isFailed()`,
  `requireResult()`. `getResult()` returns `null` for "still running", "failed" and "completed
  with null" alike; `requireResult()` separates the three.

### Fixed

- **`awaitUntil` no longer reports a timeout for a condition that was true inside the window.**
  The condition is now evaluated after the last sleep rather than only before it, and a poll
  interval longer than the remaining budget is clamped to it instead of slept through. It is
  therefore always evaluated at least once, including at `Duration.ZERO`, where the old loop
  could fail without ever calling it.
- **Repeated worker failures are grouped in the aggregate message.** N threads hitting one
  defect produced N identical lines and N identical suppressed stack traces, burying the
  failures that differed. Identical failures now collapse to one line with a count (`x3`), and
  one representative per distinct failure is attached. The thread count in the header is
  unchanged.
- `FutureCapture.awaitDone` timing out now says "Future did not complete within N ms" instead of
  "Condition not met within N ms".

## [1.8.0] - 2026-08-08

### Added — Phase 20: five detectors for FFM, VarHandle, record and class-init hazards (127 → 132)

- **`CONFINED_ARENA_THREAD_ESCAPE`** — a `MemorySegment` from `Arena.ofConfined()` (FFM API,
  final in JDK 22) touched by a thread that does not own the arena, or used after the arena
  closed. Confinement is asked of the JVM via `MemorySegment.isAccessibleBy` rather than inferred
  from the observed thread set, so the finding is a verdict at CRITICAL; where that method is
  unavailable the detector falls back to the recorded owner and reports at MEDIUM with wording
  that says what is unverified.
- **`SHARED_MEMORY_SEGMENT_RACE`** — overlapping byte ranges of a shared `MemorySegment` touched
  concurrently with at least one write. Carries an optional lock model: pass a `guard` label to
  `recordAccess` and overlapping accesses that agree on a monitor stay silent, so disagreeing
  locks report at HIGH while unguarded overlap reports at MEDIUM. Use after close is CRITICAL.
- **`VAR_HANDLE_NON_ATOMIC_UPDATE`** — the `VarHandle` counterpart of
  `ATOMIC_NON_ATOMIC_UPDATE`: a `get` followed by a `set` where `compareAndExchange` was needed.
  The access mode does not excuse it, and the detector says so — `getVolatile` then
  `setVolatile` loses updates as readily as the plain pair. A second rule reports plain-mode
  access to a location several threads share, which has no ordering even on a `volatile` field.
- **`RECORD_MUTABLE_COMPONENT_LEAK`** — records shared across threads whose components hold
  mutable state. Components are fingerprinted on first sight and re-read at analysis time, so a
  component that actually changed is reported at HIGH as an observed fact while an unexercised
  `ArrayList` component is reported at MEDIUM as a structural hole. `java.util.concurrent`
  components are deliberately not reported.
- **`STATIC_INIT_DEADLOCK`** — deadlocks between class initializers, which
  `ThreadMXBean.findDeadlockedThreads()` cannot see because a class initialization lock is
  neither a monitor nor an ownable synchronizer. A recorded wait-for cycle reports at CRITICAL;
  with no instrumentation the detector samples live threads for `<clinit>` frames and reports
  the shape at HIGH.

All five are wired into `detectAll`, the `DetectorType` enum, `@AsyncTest` flags,
`AsyncTestConfig`, the registry, the SPI factory list and `AsyncTestContext` accessors, and
carry both-direction tests: each fires on the buggy shape and stays silent on the correct twin
of that same code.

### Added — `SarifFormatter`: findings as SARIF 2.1.0 for code scanning

`new SarifFormatter().format(violations)` renders a report GitHub code scanning accepts, so a
concurrency finding lands as an annotation on the pull request rather than as text buried in a
job log. Severity maps to both `level` and `security-severity`, and each detector becomes a
distinct SARIF rule so findings can be triaged per detector.

A concurrency bug has no single location — the interleaving involves at least two sites — so the
first captured site becomes the SARIF location and the rest are attached as related locations. A
finding whose detector captured no site is emitted without a location rather than being pinned to
an arbitrary line that is not the problem. Marked `@API(status = EXPERIMENTAL)`: the output shape
may change while the mapping settles.

### Added — stable JPMS module names for the three published artifacts

`async-test-lib`, `async-test-agent` and `async-test-analysis` now declare
`Automatic-Module-Name` (`se.deversity.asynctest`, `se.deversity.asynctest.agent`,
`se.deversity.asynctest.analysis`). Without it the module name is derived from the jar file name,
which makes every consumer's `requires` clause hostage to an artifact rename.

### Added — a JUnit compatibility matrix, governance files and a Kotlin example

- `e2e-tests.yml` runs the suite against JUnit 5.9.3, 5.10.5, 5.11.4, 5.12.2, 5.13.4, 6.0.3 and
  6.1.2. The supported floor is 5.9.3 because that matrix passes on it, not because a release
  note says so. The job also asserts the resolved `junit-jupiter-api` version matches the
  declared one, so the matrix cannot quietly test a single version seven times.
- `CONTRIBUTING.md`, `CODE_OF_CONDUCT.md`, `docs/SUPPORT_POLICY.md`, issue templates and a pull
  request template.
- `examples/128-kotlin-lost-update` — a lost update in Kotlin, so the examples cover a second JVM
  language.
- `docs/CI_INTEGRATION.md` plus trust tiers and baselines in `docs/DETECTOR_CATALOG.md`,
  `docs/USAGE.md` and `docs/BUILDING.md`.

### Fixed — a supplied licence key is now validated in CI instead of auto-mocked past

`LicenseGuard` decided "this run has no credentials, mock it" from the presence of a Keygen
operator token. Customers are never issued one, so every paying customer's CI run took the mock
path and announced GRANTED without the key they had paid for ever being checked — an expired,
revoked or fabricated key passed identically, in the environment where builds actually run. The
decision is now keyed off the licence key itself, with an operator token still counting when
present.

A key supplied against the placeholder provider coordinates the library ships with is also no
longer granted. That state cannot be validated by anyone, and granting it is the worst of the
three outcomes: the customer believes they are licensed, the check never ran, and an invalid key
is indistinguishable from a valid one. The run now fails closed and names the missing property.

### Changed — VibeTags 1.0.0 → 1.0.3

Picks up the reactor fixes in the annotation processor that generates this repository's AI
context files. Build-time only; nothing in the published artifacts changes.

## [1.7.3] - 2026-08-07

### Fixed — six soundness holes in the detection engine

An audit of the core detection mechanics under JMM edge cases found six mechanical defects
that made the library miss, misreport, or mask the bugs it exists to catch:

1. The runner analyzed detector state while cancelled workers still ran. On a round timeout, a
   `ConcurrentModificationException` inside one detector was silently swallowed as an empty
   report, on exactly the timeout runs that need the diagnosis. `execute()` now quiesces the
   executor (`shutdownNow` plus a bounded 2s wait, tunable via `-Dasync-test.quiesce.grace.ms`)
   before any analysis, and logs each surviving worker's stack (`runner.quiesce.stuck-worker`)
   if quiescing doesn't finish in time.
2. `isTimeoutLike()` sniffed failure messages for "timed out", so a user assertion mentioning
   those words was rewrapped as a harness timeout and the replay-seed line was never printed.
   Runner timeouts now carry a `RoundTimeoutError` marker type and routing is instanceof-based.
3. `SpinContentionBarrier` livelocked under virtual threads: neither `onSpinWait()` nor
   `interrupted()` is a virtual-thread scheduling point, so with more participants than
   carriers the spinners held every carrier and the round burned its full timeout reporting
   zero detections. Virtual-thread runs now ignore the spin property.
4. `VisibilityMonitor` threw a `NullPointerException` into the user's test body on a recorded
   null — the canonical stale-read value. Nulls now map to a sentinel and participate in
   variation analysis normally. Its semantics were also inverted: it flagged any value change
   across rounds (a false-positive machine on ordinary counters) and could not flag two threads
   seeing different values within one round (the actual stale-read signature). It now reports a
   field only when two threads observed two distinct values within a single round.
5. `RaceConditionDetector` merged distinct objects on identity-hash collision (about 50% odds
   near ~54k live recorded objects); keys are now referent-identity (`==`) with the hash cached.
   Its record path also serialized racing threads on a shared lock, a probe effect that can mask
   the very race being hunted; per-field storage is now a `ConcurrentLinkedQueue`.
6. Telemetry `publish()` into a full ring with no consumer spun forever, hanging every woven
   thread and, once the shutdown hook had stopped the drain, JVM shutdown itself. Producers now
   claim slots with a compare-and-set and drop after 1s of zero consumer progress
   (`droppedCount()` exposes it); the periodic drain also survives a callback
   `StackOverflowError` instead of being cancelled.

Both `RaceConditionDetector` and `AtomicityValidator` also paired accesses *across* rounds and
reported them as races, even though the runner totally orders rounds through the runner thread
- the common case under virtual threads, where every round brings fresh thread ids. Both
detectors now stamp each record with a per-round invocation epoch and only pair same-epoch
accesses; same-round pairs still flag correctly.

### Removed — `UNCOMMITTED_CHANGES`: the git-status environment check leaves the detector set

**Breaking.** `UncommittedChangesDetector` inspected the working tree (`git status
--porcelain`), an environment-hygiene property rather than a concurrency one, and its
subprocess once accounted for 99% of the whole analysis sweep. Removed across the full
synchronized set: the `DetectorType` constant, the deprecated `detectUncommittedChanges`
annotation attribute, the config field/builder/resolution line, both registries, the SPI
factory and its `builtin-detector-factories` entry, the `AsyncTestContext` accessors, the
consumer fixture and its Phase 9 coverage class, `examples/09-uncommitted-changes-detection`,
and the documentation (catalog renumbered). Suites that want the old behavior can run
`git status --porcelain` as a build step outside the test JVM.

## [1.7.2] - 2026-08-07

### Added — `FLOW_PUBLISHER_CONCURRENCY`: the first Flow API detector (detector 128)

`java.util.concurrent.Flow` was the one JDK concurrency API with no detector at all.
`FlowPublisherConcurrencyDetector` records `onSubscribe` / `request` / bracketed `onNext` /
terminal signals and reports three reactive-streams contract violations: overlapping `onNext`
delivery (rule 1.3, HIGH — observed via a concurrent-delivery high-water mark, not inferred),
signals after a terminal signal (rule 1.7, HIGH), and deliveries exceeding recorded demand
(rule 1.1, MEDIUM with conditional wording, and only when at least one `request()` was
recorded, so partial instrumentation cannot fake an overrun). Wired through the full
synchronized set (enum, annotation attribute, config, both registries, SPI factory list,
`AsyncTestContext.flowPublisherConcurrencyDetector()` accessor) and verified by the existing
wiring gates.

### Changed — local `mvn test` runs the plain-JUnit tier; CI still runs everything

The 22 `EngineTestKit` meta-test classes plus the two agent end-to-end classes now carry
`@Tag("e2e")` (via the `@E2E` meta-annotation) and are excluded from the default local
`mvn test` / `gradlew test` run — measured on 2026-08-05 they were 48.5% of in-test time for
4.9% of the tests. The `e2e` Maven profile clears the exclusion and auto-activates on the `CI`
environment variable, so every GitHub Actions workflow (tests, publish, gradle) still runs the
full suite with no flag changes; locally `-P e2e` / `-Pe2e` opts in. The jacoco check gate is
skipped (and logs the skip) when the e2e tier is excluded, because that tier carries most
`runner/` and `extension/` coverage; CI always enforces it. `E2eTagGuardTest` pins the tag set
in both drift directions. See `docs/analysis/test-profiles-and-detector-gaps.md` for the
measurements and design.

## [1.7.1] - 2026-08-05

### Added — a LemonSqueezy licence can now actually license a run

`@AsyncTest` accepted a `lemonSqueezyStore` attribute and an `-Dls.store.subdomain` property, but
neither had any effect on whether a run was licensed. Both fed `LicenseConfig`'s checkout-URL
builder, which by its own javadoc never calls the LemonSqueezy API. `LicenseGate.check` had a
single validation path — Keygen — so a real LemonSqueezy key was posted to Keygen and denied.
Selling a licence on LemonSqueezy therefore did not produce a licence this library would accept.

Requires **common-license-lib 0.4.0**, which adds the validator this release drives.

Opt in with `-Dlicense.provider=lemonsqueezy`:

| Property | Meaning | Default |
|---|---|---|
| `license.provider` | `keygen` or `lemonsqueezy` | `keygen` |
| `ls.store.id` | Numeric store id; **required** for LemonSqueezy | — |
| `ls.product.id` | Optional narrower product scope | unset |
| `ls.email.binding` | `domain` or `exact` | `domain` |
| `ls.api.base.uri` | Override the API host; for tests | LemonSqueezy |

`ls.store.id` is not optional, because `POST /v1/licenses/validate` is unauthenticated and
answers for every store on LemonSqueezy — without a store scope, a key bought from an unrelated
vendor validates. Default binding is by **email domain**, so one company purchase covers every
developer on the buyer's domain; `exact` narrows it to the buying address for per-seat licensing.

[docs/LICENSING.md](LICENSING.md) is the new end-to-end runbook: issuing a licence, the flags to
send a customer, what an expiry looks like, and how renewal works. The `/newcustomerlicense`
skill automates the issuing side.

### Fixed — CI auto-mock could report GRANTED without validating anything

`LicenseGuard`'s zero-config CI path mocks the licence when `GITHUB_ACTIONS`/`CI` is set and no
key is present, where "no key" was tested as *no Keygen API key*. A correctly configured
LemonSqueezy run supplies no Keygen key, so that run would have silently mocked itself in CI and
logged `LICENSE GRANTED` while validating nothing. The test is now per-provider: LemonSqueezy
counts as configured when a store id and licence key are present. The Keygen path is unchanged.

`license.provider`, `ls.store.id`, `ls.product.id` and `ls.email.binding` are part of
`LicenseGuard`'s cache fingerprint, so changing a provider or store within one JVM recomputes the
decision rather than reusing a cached grant.

### Compatibility

No change for existing users. The provider defaults to `keygen`, so a build that names no
provider behaves exactly as it did in 1.7.0. No public API was added, removed or changed — the
whole surface is system properties.


## [1.7.0] - 2026-08-04

### Added — a dependency inventory with a reasoned entry per library

[docs/DEPENDENCIES.md](DEPENDENCIES.md) lists every third-party library ordered by how far it
travels toward a consumer's classpath, names each version's `pom.xml` property instead of
repeating the number, and replaces the stale dependency section in DISTRIBUTION.md (which still
claimed JUnit 5.10.2 and zero runtime dependencies). ArchUnit moved 1.4.2 → 1.5.0 and PITest
1.25.8 → 1.25.9 — the only two of sixteen third-party versions Dependabot had not already
caught up.

### Changed — supply-chain hardening closed or resolved all 19 Scorecard alerts

Workflow actions in demo.yml, gradle-tests.yml and load-tests.yml now pin to commit SHAs like
the rest of the repo; the demo workflow's pip install is hash-verified via
`tools/demo/requirements.txt` and its agg binary pins a release version checked against the
published sha256; demo.yml's token is read-only at workflow level; sbom.yml dropped an unused
`packages: write`. The eight structural alerts (wrapper jars, branch protection, solo-maintainer
code review, external registrations, required job-level writes) are dismissed with recorded
reasons.

### Fixed — the published agent jar aborted every consumer JVM it was attached to

`-javaagent:async-test-agent-<version>.jar`, the attach flag AGENT.md documents, was fatal in
every 1.7.0 release candidate: the jar shipped without Byte Buddy, the JVM resolves
`AsyncTestAgent`'s method signatures before `premain` runs, and the resulting
`NoClassDefFoundError: net/bytebuddy/matcher/ElementMatcher` escalates to `FATAL ERROR in native
method: processing of -javaagent failed` — the consumer's test JVM never starts. Nothing caught it
because no gate ever attached the packaged jar standalone: the agent's own tests run with Byte
Buddy on the module test classpath, and downstream suites use the library without the agent.

The agent jar now bundles `byte-buddy` and `byte-buddy-agent`, relocated to
`se.deversity.asynctest.agent.shaded.bytebuddy` (11.7 KB → ~5.2 MB). Relocation rather than plain
bundling, so the copy cannot collide with a consumer's own Byte Buddy — Mockito's, typically. The
published pom no longer declares Byte Buddy at all (dependency-reduced pom), so `selfAttach()`
consumers also stop pulling it transitively; the relocated copy inside the jar serves both attach
modes. The ignore-matcher prefix for `net.bytebuddy.` is now assembled at runtime so relocation
cannot rewrite the literal — consumers' unrelocated Byte Buddy stays unwoven, pinned by the
existing `ignoreMatcher_ignoresByteBuddyClasses`.

The gate is `AgentJarPremainIT` (Failsafe, so it runs against the packaged artifact in
`mvn verify` and CI's `mvn clean install`): it launches a fresh JVM whose classpath contains
async-test-lib but no Byte Buddy — a consumer's classpath — and attaches the packaged jar via
`-javaagent:` in one scenario and `selfAttach()` in the other, requiring both children to reach
`main`. Verified failing-first: against the unshaded jar the premain scenario reproduces the fatal
abort verbatim; with shading both scenarios pass and the agent's 43 unit and end-to-end tests are
unchanged. Also corrected AGENT.md and contention-engine.md, which still claimed the library JAR
carries the premain manifest — it moved to the agent jar in the module split.

## [1.7.0-RC8] - 2026-08-04

### Fixed — 17 shared-instance detectors asserted corruption they cannot observe

The `Shared*` detectors track which threads touched an instance and fire when more than one did.
They carry no representation of locks, so a correctly synchronized shared instance fires exactly
like a raced one. That is now measured and pinned in `DetectorAccuracyEvalTest`. Every report none
the less asserted that corruption had happened ("concurrent update()/digest() calls silently corrupt
the hash state"), which turned the library's most common false positive into a confident wrong claim
about the user's most careful code.

Each violation message now states the conditional fact (unsynchronized concurrent use corrupts X)
and closes with "the detector observes sharing, not locks — verify external synchronization or use a
per-thread instance". The class javadoc says the same. Severities, report headers and `Fix:` lines
are unchanged, and no added prose contains an uppercase severity token, so the regex-scraped
`failOn` gate reads what it read before.

`SharedSecureRandomDetector` drops from HIGH to MEDIUM, with an explicit `Severity: MEDIUM` marker
in the rendered report. `java.security.SecureRandom` documents its instances as safe for concurrent
use and the JDK providers synchronize internally, so a shared instance is the documented-safe idiom
and HIGH was failing `failOn=HIGH` builds over correct code. `failOn=MEDIUM` restores the old gating
for anyone who relied on it. The other two security-listed crypto detectors keep HIGH and their
concrete consequences, now qualified by "unsynchronized"; detection fires on identical inputs, so
the change adds no false negatives.

Verified failing-first for the severity change, both new `SharedSecureRandomDetector` assertions
were red at HIGH before the edit, then across the full surface after: 180 tests over the 17 detector
test classes, `DetectorAccuracyEvalTest`, `DetectionCoverageTest`, `IssueSeverityTest` and
`FailOnGateTest`, 0 failures.

### Added — a detector-accuracy eval, so a finding's meaning is measured rather than assumed

Nothing in the repo measured whether a detector finding means the code is wrong. The
buggy-versus-synchronized-twin eval now runs in CI as a characterization suite of 12 assertions, and
[docs/analysis/detector-accuracy-eval.md](analysis/detector-accuracy-eval.md) publishes the table it
produces.

Measured: 6 of 6 buggy variants fire. 3 of 6 correctly synchronized twins stay silent
(`LockOrderValidator`, `AtomicNonAtomicUpdateDetector`, `DeadlockDetector`). The three that fire on
correct code (`RaceConditionDetector`, `AtomicityValidator`, `SharedMessageDigestDetector`) share
one cause: their input is `(thread, access)` tuples with no representation of locks. Those false
positives are pinned deliberately, in the `DetectionCoverageTest` tradition. If a detector gains
synchronization awareness the assertion goes red, and the document says to flip it and move the row
up.

### Changed — `FalseSharingDetector` findings now require `-Dasync-test.experimental.false-sharing=true`

The detector's findings are uncorrelated with the phenomenon it names. Field offsets are estimated
by summing nominal type sizes in declaration order, while the JVM reorders fields, compresses
references and honors `@Contended` padding; keying is per class, so thread-confined instances, the
standard fix, look identical to genuine sharing; and the pair predicate requires unequal thread
sets, which excludes the textbook case of every thread hammering both adjacent fields. Cache-line
effects are not observable from pure Java without PMU counters.

`analyze()` returns an empty report unless the property is set. Recording is unaffected, so opting
in needs no re-run. The catalog entry says the same.

Verified in both directions: with the gate active, the fixture that fires the pre-gate analysis
reports nothing (11 of 11 green); with the property forced on globally, the gate test goes red,
which proves the test detects the detector firing.

### Added — one INFO line when agent-backed detection is inactive

A first-time user adds the dependency, writes `@AsyncTest`, and sees a green suite under a "127
detectors" banner, while the telemetry pipeline that feeds `AtomicityValidator` is not running
because the agent was never attached. Nothing said so. `DetectionCoverageTest` already pins that a
bare `@AsyncTest` detects almost nothing without instrumentation; the runtime now admits it.

One `runner.agent.absent` event per JVM, at INFO, because the affected user is exactly the one
without DEBUG on. It names the test, the affected detector, and the `async-test-agent` artifact that
closes the gap. Once per JVM rather than per test, so a large suite is not drowned in repetition.

Verified failing-first: the new `ConcurrencyRunnerLogContractTest` assertion saw 0 announcements
before the log line existed and exactly 1 across two engine runs after.

### Fixed — a round timeout discarded the worker failures that explain it

When `latch.await` expired, `runSingleInvocationRound` threw "Invocation round timed out" before
ever reading the failures list. A round where 5 of 8 workers threw real assertion errors and 3 hung
reported only a thread count, and the thrown failures, which usually explain why the peers never
arrived, were dropped on exactly the path where diagnostics matter most.

The collected failures now ride along as suppressed exceptions on the round-timeout error, and the
message says how many are attached. They stay reachable through the cause chain of the "Test timed
out after ..." error the user sees.

Verified failing-first: `RoundTimeoutFailurePreservationTest` (one worker throws, one hangs) failed
on the unpatched tree because the worker's `IllegalStateException` was unreachable from the reported
error, and passes after.

### Fixed — `invocations = 0` reported a green test whose body never ran

`@AsyncTest(invocations = 0)` passed. The interceptor had already called `invocation.skip()`, so
JUnit counted the test as executed while the runner's round loop never entered. `threads = 0` failed
loudly, but only as `new CyclicBarrier(0)` deep inside the first round, naming the barrier rather
than the configuration mistake.

Both bounds now fail in `Builder.build()`, naming the offending parameter, before any thread exists.
The annotation path is covered because `AsyncTestConfig.from()` resolves through the same `build()`.

Verified failing-first: `AsyncTestConfigValidationTest` showed 4 failures ("nothing was thrown") on
the unpatched tree, and 5 of 5 pass after the guard.

### Fixed — the tool comparison table had ThreadSanitizer's capabilities inverted

The table scored ThreadSanitizer "no" on race detection, deadlock detection and lock-order
validation. Happens-before race detection is precisely what ThreadSanitizer does; its real
limitation for this audience is that it does not instrument JVM bytecode at all. Anyone who knows
the tooling space read that table as a credibility problem for every claim near it.

Rewritten with the capabilities each tool actually has, jcstress added as the honest Java-side
comparison, and async-test's differentiators stated as what they are: the JUnit-5-native harness,
zero-config deadlock detection, and the report and gate pipeline. Not race proof. It links ahead to
the detector-accuracy eval.

### Changed — every module pom declares the PolyForm Noncommercial license explicitly

The parent pom and the Gradle publishing block already declared it, and the three module poms
relied on Maven inheritance, which leaves the license absent from the raw pom a consumer or a
scanner reads without resolving the parent. Each module pom now states it, byte-identical to the
parent's block. `BuildMetadataSyncTest` stays green.

### Fixed — 733 published javadoc descriptions said nothing, and a test now says so

The previous entries in this release closed every doclint warning. Doclint answers exactly one
question, is the tag present, so closing its warnings does not mean a reader learns anything. It
cannot tell `@param timeout the timeout` from a description. Counting what the mechanical pass had
actually produced:

| Restatement | Count | All on public members |
|---|---|---|
| `@param` tags | 432 | yes |
| `@return` tags | 166 | yes |
| one-line summaries | 135 | yes |

Every one restated the identifier it documented and nothing else. `@param lockName the lock name`.
`@return the size` on `size()`. The worst read `/** The totcou races. */` over a public field
recording time-of-check-to-time-of-use races, where the generated prose had respelled a misspelled
acronym into a non-word. All 733 now describe something a caller cannot read off the signature: the
unit on `sleepDuration` (nanoseconds), the null rule on `SiteCapture.capture()`, that detectors
track subjects by identity rather than equality, that `distanceInBytes` under a cache line is what
makes two fields share one.

Two defects surfaced while doing it, both invisible to doclint because it checks nothing below
`protected` by default:

- `SpinContentionBarrier`'s constructor javadoc had been placed between two cache-line padding
  fields, documenting `pad7`. The public constructor had no javadoc at all, and the build was
  silent about it. Reattached, and it now states the contract that matters, that arriving threads
  spin rather than park so the collision stays tight enough to reproduce a race.
- 183 stray blank lines sat between a javadoc block and the member it documents.

`totcouRaces` keeps its misspelled name. It is a public field and renaming it would break binary
compatibility against the 1.6.0 baseline; the javadoc now spells out what it records and notes the
name is kept deliberately.

`JavadocDescribesRatherThanRestatesTest` pins all of this. It asks the question doclint cannot:
whether a description, ignoring a leading article, is anything more than its identifier respelled.
It does not measure length or style, because a short description can be complete (`@return this
builder`) and no prose rule survives contact with 127 detectors. It was verified in both
directions: it failed on the real tree before the fix, naming
`ABAProblemDetector.java:197  * @return the analyze ABA` and one other that the initial sweep's
acronym handling had missed, and putting a single placeholder back afterwards turned it red again
with the exact file and line. It also asserts it scanned more than 100 files, so it cannot pass by
looking in the wrong directory and finding nothing.

### Added — DetectorType's 127 constants documented, and its lock text corrected

The enum a user types into `@AsyncTest(excludes = ...)` had no documentation on any of its 127
constants, so the published javadoc listed 127 bare names. Each now carries the first sentence of
the detector it selects, taken from that detector's own class javadoc rather than invented, so
`DEADLOCKS` reads "Enhanced deadlock detector that analyzes thread dumps and identifies circular
lock dependencies..." The mapping is derived, not hand-maintained: `AsyncTestConfig.build()` gives
constant to flag, `DetectorRegistry`'s constructor gives flag to detector class, and all 127 resolve
with none left over.

The file is `@AILocked`, and the lock was waived for this deliberately. Its own reason says a
constant needs synchronized edits in five places; a comment adds no constant and cannot break that.
The annotation now says so, so the next reader does not have to ask: the lock is on the constant
set, not on the file.

Two pieces of that guardrail had also gone stale and are corrected in the same change. It still
described "both branches of `AsyncTestConfig.build()` (detectAll block + excludes block)", which has
been a single expression per detector for some time, and `@AIKeepInSync` still listed
`META-INF/services/…DetectorFactory` as the file that must agree, which stopped being true when the
built-in factories moved to `META-INF/async-test/builtin-detector-factories`. Both feed the
generated `CLAUDE.md`, so a stale guardrail misdirects every future contributor.

### Added — 295 `@param` and 122 `@return` tags on already-documented members

Tags were appended to existing blocks rather than blocks being rebuilt. That distinction is the
whole change: an earlier attempt rebuilt each block and replaced real prose with a generated stub,
turning `ConcurrencyRunner.execute`'s detailed javadoc into "Execute.". Appending cannot lose text.
287 single-line comments were expanded to multi-line first, as a separate pass, so no insertion had
to reason about indices that another insertion had already moved.

### Documented — what happens on a first run with no licence key

`LicenseGuard` denies a developer who has no key and has not set `-Dlicense.mock.mode=true`; mock
mode turns itself on only in CI. That is intended behaviour for a PolyForm Noncommercial library and
is left alone, but the README described it as "outcome depends on the configured backend", which
does not prepare anyone for a `SecurityException` before a single test body runs.

The README now shows the actual error and says plainly that CI is silently mocked while a laptop is
not, which is why the same suite can pass in CI and stop locally. `TROUBLESHOOTING.md` gains a
section with the fix for Maven, Gradle and the IDE, and with the reason the gate is loud rather than
silently degrading: a run that was not licensed must never look like a run that found no bugs.

Not changed: the 51 default-constructor javadoc warnings. Clearing them means adding 51 public
constructors to satisfy a style rule, which widens the documented API surface for no functional
gain, so the warnings stay.

### Fixed — javadoc reaching consumers was missing ~260 tags, and the build was configured not to notice

`maven-javadoc-plugin` ran with `<doclint>all,-missing</doclint>`: every check except `missing`. So
syntax, HTML, references and accessibility were enforced, while missing `@return`, missing `@param`
and entirely undocumented members were not. A javadoc run reported zero problems, which read as
"clean" and meant "not looking".

`@AsyncTest` is the type every consumer touches, and it carried **zero** `@return` tags across its
148 attributes. `AsyncTestContext`'s detector accessors carried none either. Both are now complete:
127 detector flags share accurate semantics (`{@code true} to enable this detector, {@code false} to
skip it`), the other 21 attributes and all 180 context accessors have individually derived text,
nullable accessors say so, and `SiteCapture.Site` documents its four record components.

Two traps worth recording, because both make a measurement look better than it is:

* **Javadoc caps warnings at 100.** Each round of fixes simply refilled the list from the next file,
  so the total never moved. This is the same truncation the pom's own `-Xmaxerrs 20000` comment
  warns about for javac. `<additionalOptions>` breaks this plugin's invocation whether the option is
  passed as one string or two, so `-Xmaxwarns` is not available here; the counts below come from
  parsing the sources directly rather than from the capped output.
* **Single-line `/** … */` blocks.** The first attempt at bulk insertion put the new tag *before* the
  opening `/**` on the six single-line comments in `AsyncTest`, producing a file that did not parse.
  The compile check caught it; the fix expands those blocks to multi-line first.

`doclint` is now `all`. The remaining gap is therefore visible on every build instead of hidden, and
the javadoc jar still builds, since doclint warnings do not fail it.

### Fixed — 611 more public members documented, taking the gap from 30% to 10%

`AsyncTestConfig` is now complete: its 141 public flag fields and 145 builder setters each point at
the `@AsyncTest` attribute they resolve, via `{@link}`, rather than restating 286 descriptions that
would then drift from the originals. Elsewhere, 95 `get*`, 92 `has*` and 6 `is*` accessors and 132
public final fields gained descriptions derived from their own names.

Derivation quality was checked rather than assumed. The first pass produced "the successful aba
cases" and "the total execution time nanos"; runs of capitals are now preserved and unit suffixes
expanded, so those read "the successful ABA cases" and "the total execution time in nanoseconds".

Two mistakes are worth recording because neither was caught by compilation:

* A pass intended to cover interface methods and constructors used a loose pattern that matched
  method *calls* and control flow as well as declarations, inserting 6,034 javadoc blocks inside
  method bodies across 176 files. It compiled cleanly, because a javadoc comment is legal anywhere;
  what exposed it was the diff being 40,860 lines for a few hundred intended members. Reverted
  whole, and only the passes with verified output were redone.
* Fields carrying an annotation had their new comment inserted *between* the annotation and the
  field. Javadoc has to precede annotations, so PMD's `DanglingJavadoc` rule failed the build on
  two of them. Fixed, and the fix scans for the pattern everywhere rather than at the two known
  sites.

### Known gap — 171 of 1614 public members have no javadoc at all

Now that `missing` is on the number is measurable, and after the work above it stands at **10% of
the public API**. The earlier figure quoted here, 53%, was wrong in the assistant's favour: it
counted `@Override` methods, which inherit their documentation and which doclint therefore never
reports. Excluding those, the gap was 484 of 1603 and is now 171 of 1614.

What remains is `analyze*` and `record*` methods that take parameters, where a name-derived
description would be filler rather than documentation. `DetectorType` accounts for a further ~58
warnings across its 127 enum constants and is deliberately untouched: it is `@AILocked`, and while
adding comments would not trip the five-place sync hazard the lock exists for, the rule is
unconditional.

This is deliberately not auto-filled. The `AsyncTestConfig` members are mechanically documentable by
cross-referencing the authoritative `@AsyncTest` javadoc, which would be accurate rather than filler,
but it is a large generated change to a `Critical` file and a house-style decision — link-and-defer
(`@see AsyncTest#detectDeadlocks()`) versus prose on each member — that belongs to the maintainer,
not to a bulk edit.

Reproducing the count:

```bash
# public members, and how many have no preceding javadoc block
python - <<'PY'
import re, os
base='async-test-lib/src/main/java/'
member=re.compile(r'^(\s+)public\s+(?!class|interface|enum|record|@)(?:static\s+)?(?:final\s+)?(?:@Nullable\s+)?[\w.<>\[\],\s]+\s+(\w+)\s*[\(;=]')
tot=undoc=0
for dp,_,fs in os.walk(base):
    for fn in (f for f in fs if f.endswith('.java')):
        lines=open(os.path.join(dp,fn),encoding='utf-8').read().split('\n')
        for k,l in enumerate(lines):
            if not member.match(l): continue
            tot+=1
            j=k-1
            while j>=0 and (lines[j].strip().startswith('@') or lines[j].strip()==''): j-=1
            if j<0 or not lines[j].strip().endswith('*/'): undoc+=1
print(tot, undoc)
PY
```

One case is left alone on purpose. `AsyncAssert`'s implicit constructor is flagged, and the clean fix
for a static utility class is a private constructor — but that removes the implicit *public* one,
which is a binary break on an `@API(STABLE)` type and exactly what the japicmp gate exists to stop.

### Fixed — 37 `@since` tags named a version that does not exist

Thirty-five API elements were tagged `@since 1.8.0` and two `@since 1.9.0`, across 13 files. The
line is 1.7.0, so all of that code ships in 1.7.0: published javadoc would have told every reader
that API present in the artifact they were holding arrived in a later release.

The same mislabelling had spread into the prose. `docs/AGENT.md` said the agent became "a separate
module since 1.8.0"; `docs/DETECTOR_CATALOG.md` marked Phase 15 and three Phase 18 detectors
"(1.8.0+)"; `docs/architecture/detector-architecture.md` and `README.md` said the same of the
JDK-version-aware pinning detector.

Checked against the tags rather than assumed. `SharedKdfDetector`, `LazyConstantMisuseDetector`,
`FinalFieldMutationDetector`, `CompletableFutureObtrudeDetector` and `SpuriousWakeupDetector` all
exist at `v1.7.0-RC6`, which is on Maven Central. `async-test-agent/pom.xml` is absent at `v1.6.0`
and present at `v1.7.0-RC6`, so the module split landed in 1.7.0 too. Every one of these now reads
1.7.0.

Left alone: `docs/RELEASE.md` uses `1.8.0` as a semantic-versioning example, and
`docs/analysis/roadmap-v2.md` plans future 1.8.x and 1.9.x trains. Neither is a claim about what
shipped.

### Fixed — `maven-jar-plugin` was unpinned, and silently resolving a 2013 release

`async-test-agent/pom.xml` declared `maven-jar-plugin` with no version and nothing supplied one, so
Maven fell back to its built-in default binding: **2.4**, released in 2013. Maven says as much on
every build, in a warning that had become part of the noise:

```
'build.plugins.plugin.version' for org.apache.maven.plugins:maven-jar-plugin is missing
It is highly recommended to fix these problems because they threaten the stability of your build.
```

It matters more here than the generic wording suggests. That plugin writes the agent's
`Premain-Class`, `Agent-Class` and `Can-Retransform-Classes` manifest entries, which are the entire
mechanism by which `-javaagent` works. An unpinned version means a different Maven can write that
manifest differently, and nothing in the build would say so. Being unpinned also made it invisible
to Dependabot, which cannot track a plugin that declares no version.

Now pinned to 3.5.1, the current stable, through a `maven-jar-plugin.version` property alongside the
other plugin versions. 4.0.0-beta-1 is the latest published release and was not chosen: a beta has
no place in a GA build.

Verified by rebuilding the agent jar and reading its manifest: `Created-By: Maven JAR Plugin 3.5.1`,
with `Premain-Class`, `Agent-Class`, `Can-Retransform-Classes` and `Can-Redefine-Classes` all
intact. The agent module's 43 tests pass, including `SelfAttachTest`, which attaches the rebuilt
agent to a live JVM, and the end-to-end test that runs the real weaver into a real detector. The
Maven warning is gone.

`jacoco-maven-plugin` is also declared without a version in `async-test-lib/pom.xml`, and is
deliberately left that way: the parent declares it in `<build><plugins>` with
`${jacoco-maven-plugin.version}`, so the child inherits the version by merge. That is why Maven
warned about one and not the other.

### Fixed — contributor docs described a `build()` shape that no longer exists

`docs/architecture/adding-a-detector.md` told anyone adding a detector to edit "**both branches of
`build()`** (the `detectAll` if/else pair and the non-`detectAll` excludes line)", and
`configuration-resolution.md` described the same two branches. There is one expression per detector
and has been for some time:

```java
detectDeadlocks = (detectAll || detectDeadlocks) && !excludes.contains(DetectorType.DEADLOCKS);
```

Someone following the old instruction would go looking for a second place that is not there. Both
documents now describe the single line, and `configuration-resolution.md` keeps the history that
explains why it is one line: ten types were once missing from a separate excludes branch, and
folding the branches together removed the possibility of a type being in one and not the other.

### Changed — `roadmap-v2.md` counts re-measured, and one of its premises corrected

The roadmap opened with approximate counts that had drifted far enough to change what the findings
say: "~85 public boolean detector flags" is **132**, "~121 detectors" is **127**, "~83 detectors"
keyed by identity hash is **84**.

One premise was not merely stale but wrong. The document said the ServiceLoader SPI "is never
invoked at runtime". It is: `AsyncTestContext` calls `spi.DetectorRegistry.buildExternal` on every
construction, and that is how a third-party detector reaches the reports and the `failOn` gate. What
is not live is the built-in half, `DetectorRegistry.build(config)`, which only tests call. That makes
the 2.0 decision narrower than "delete whichever registry lost": the SPI stays, and the open question
is only what to do with the built-in bridge shims.

Each count now carries the command that reproduces it, so the next reader can check rather than
trust.

## [1.7.0-RC7] - 2026-08-03

### Performance — detector discovery no longer loads 127 classes it discards, saving ~360 ms per forked JVM

`AsyncTestContext` builds an SPI registry of third-party detectors on construction, through
`spi.DetectorRegistry.buildExternal`. That call enumerated `ServiceLoader.load(DetectorFactory)` and
skipped the built-in bridge factories by package name. The filter was correct and the cost was not
visible in it: `ServiceLoader` must load a provider class before it can report that provider's type,
so every enumeration loaded all 127 built-in factory classes in order to reject all 127 of them. In
the common case, where no third-party detector is installed, the work produced an empty registry.

Because `forkEvery = 1` gives each test class its own JVM, that class-loading was charged once per
test class rather than once per suite.

#### Measured

Cold, in a fresh JVM, on one developer machine (Windows, JDK 21):

| | before | after |
|---|---|---|
| `buildExternal`, no third-party detectors installed | 382.8 ms | **23.1 ms** |

The attribution was established by control rather than inference: emptying the services file
entirely, with no other change, brought the same call to 42.5 ms, placing ~340 ms of the original
383 ms on loading the built-in factory classes.

The same measurement also disposes of a related assumption. Cold cost is not a function of how many
detectors are enabled: a full `detectAll` context and a four-detector context cost 1558 ms and
1580 ms respectively, within noise of each other. Reducing the enabled detector set was therefore
never going to address this, and the `async-test.timeout.multiplier` machinery, whose javadoc
attributes CI timeout pressure to "detectAll's ~120 detectors finish their setup", is compensating
for something other than the detector count.

#### Change

Built-in factories are listed in `META-INF/async-test/builtin-detector-factories`, read directly by
`DetectorRegistry.build(AsyncTestConfig)`, instead of being registered for `ServiceLoader`
discovery. Runtime discovery now sees only genuine third-party providers, and the built-in classes
are loaded only by callers that ask for them.

The built-ins were always addressability shims rather than a live detection path. They construct
fresh legacy detector instances disconnected from the ones a running test records into, which is why
`buildExternal` excluded them in the first place; the registry javadoc has said so since 1.7.0.

#### Compatibility

No binary or source break: no signature changed, and japicmp is green against the 1.6.0 baseline.

One behavioural change is worth stating plainly. Code that enumerates
`ServiceLoader.load(DetectorFactory.class)` directly previously observed the 127 built-in factories
and now observes only third-party providers. `DetectorRegistry.build(AsyncTestConfig)`, the public
API for that view, is unchanged and still returns every `DetectorType`. The SPI's documented purpose
is shipping detectors from outside the library, and that path is untouched:
`ExternalDetectorSpiWiringTest` continues to assert that a user-supplied factory is discovered,
instantiated, and reaches the reports and the `failOn` gate.

#### Verification

`AllDetectorsSpiCoverageTest` still fails with a precise list when a `DetectorType` has no factory,
now checked through `DetectorRegistry.build`; removing the `Deadlocks` entry from the new resource
was confirmed to fail with `DetectorType values without a registered DetectorFactory: [DEADLOCKS]`.
`DetectorRegistrySpiTest` additionally asserts the inverse, that no factory in
`se.deversity.asynctest.spi.adapters` is registered for `ServiceLoader` discovery, so the saving
cannot be silently given back. A mistyped or renamed entry fails at `build()` with the offending
class name rather than yielding a quietly smaller registry.

Figures above are from a single machine and include one-time `ServiceLoader` machinery that is not
purely per-provider; the before/after and the emptied-file control were taken under identical
conditions.

### Added — an end-to-end test of the automatic detection path, with the real agent attached

Every piece of the agent-to-detector chain had a test and the chain itself had none.
`SelfAttachTest` proves the weaver emits an event and stops at the identifier string.
`TelemetryBridgeTest` and `AgentTelemetryReachesDetectorsTest` prove the bridge forwards events and
that the runner attaches it, but both publish those events by hand, because `ArchitectureTest` keeps
byte-buddy off the library module's classpath. Nothing ran the real weaver's output through the real
bridge into a real detector, which is the only thing a user running with `-javaagent` cares about.

The gap mattered because the two halves assume something about each other. The advice identifies an
access as `declaringType.methodName`, and `TelemetryBridge` maps that onto the field it accesses by
stripping the accessor prefix, so that a getter and its setter land under one key and
`AtomicityValidator` can see a field one thread read and another wrote. Had the weaver's identifier
format been anything other than what the mapping expects, the mapping would have quietly done
nothing, reads and writes would have stayed in separate buckets, and the finding would never have
fired while every individual test still passed.

`AgentFeedsDetectorEndToEndTest` self-attaches the agent, has one thread call only the getter and
another call only the setter of a woven bean, and requires the resulting cross-thread read/write to
be reported. It is not an `@AsyncTest`: driving the threads directly keeps it independent of the
JUnit engine and of `ConcurrencyRunner`, so a failure points at the agent-to-detector chain rather
than at the runner.

Verified by disabling the accessor mapping in `TelemetryBridge` and confirming the test failed with
`Findings were: []`, then restoring. The chain works, and now something says so if it stops.

### Added — the agent's observation boundary is now a checked fact rather than a sentence

The weaver matches `isGetter()` and `isSetter()`, so a field reached only from inside a method body,
the `count++` in an `increment()`, produces no event however racy it is. That is the most common
shape of a real race, and it was documented in `AGENT.md` and the `AsyncTestAgent` javadoc but
checked nowhere.

The second test in `AgentFeedsDetectorEndToEndTest` pins it. The assertion that matters is a
negative one, and a negative is worthless on its own, because "no finding" also holds when the agent
never attached, the bridge never forwarded or the flush never ran. Each thread therefore also
exercises a woven accessor on a control bean in the same run, and the test requires that control to
be reported first. Only once the pipeline has demonstrably worked does the absence of a finding for
the directly-mutated field mean anything.

Verified the same way: with the mapping disabled, this test fails on its control assertion, "the
pipeline itself was not working", rather than passing silently on a negative that happened to hold.

If the observation surface ever widens, both the assertion and the two documents it names have to
change together, which is the point of pinning it.

### Changed — every shared version is declared once, in `pom.xml`, and Gradle reads it

Sixteen versions were written twice, once in `pom.xml`'s `<properties>` and once in
`build.gradle.kts`, kept equal by a comment asking people to remember. Two things went wrong with
that. It drifted: the comment in `build.gradle.kts` recorded that spotbugs, error-prone and pmd had
each already diverged, which means the two builds were running different analysers while both
stayed green. And it lagged by construction, because Dependabot raises its update PRs against
`pom.xml` only, so every accepted bump landed in Maven and left the Gradle copy on the old number
until somebody noticed by hand.

The previous release added a test that compared the two copies. That caught drift but did nothing
about the lag, and it still required two edits per bump. This removes the second copy instead.
`build.gradle.kts` now reads `pom.xml` at configuration time and derives every shared version from
its `<properties>` block:

```kotlin
extra["asmVersion"] = pomVersion("asm.version")
```

Verified by changing `<asm.version>` to `9.9.1` in `pom.xml` alone and confirming
`./gradlew :async-test-analysis:dependencies` resolved `org.ow2.asm:asm:9.9.1`, then restoring.

The project coordinates moved the same way. `group` and `version` were declared in both
`gradle.properties` and `pom.xml`, so a release bump was two edits that had to agree; Gradle now
reads both from the pom, `gradle.properties` declares neither, and `gradle.properties` is out of
`bump-version.sh`'s allowlist and out of the file table in [RELEASE.md](RELEASE.md).

`apiguardian-api` was the last version still written as a literal in both builds. It now goes
through `apiguardian.version` like the rest, which leaves zero shared version literals in any
Gradle file.

### Added — a `gradle` Dependabot ecosystem, for the versions nothing was watching

Four Gradle plugin versions (vanniktech publish, errorprone, spotbugs, cyclonedx) and the test-only
logback backend have no Maven twin, so the `maven` ecosystem never saw them and no update PR had
ever been raised for any of them. They are the one category the change above cannot centralise,
because there is nothing in `pom.xml` for them to point at.

The new ecosystem cannot raise competing PRs for anything already covered: the shared versions are
no longer literals in any Gradle file, so there is nothing there for it to bump.

### Changed — `BuildMetadataSyncTest` now enforces the single source rather than comparing copies

Comparing two copies is the right test when there are two copies. There are not any more, so the
test checks what actually has to hold:

- no shared version is restated as a literal in a Gradle file, whether as an `extra[...]`
  assignment or a pinned `group:artifact:version` coordinate, with `GRADLE_ONLY_VERSIONS` listing
  the exceptions and why each has no Maven twin;
- the derivation is still in place and every `pomVersion("...")` names a property `pom.xml` really
  defines, with a floor on how many are derived so an unwound derivation fails rather than passing
  quietly;
- `gradle.properties` declares neither `version` nor `group`, since a declaration there silently
  wins over the derived value and the two builds could then publish different coordinates.

The description and detector-count checks are unchanged: prose is genuinely duplicated, because
neither build can compute it.

Checked by reintroducing both mistakes at once, a literal `extra["asmVersion"] = "9.9.9"` and a
`version=` line in `gradle.properties`, and confirming the test failed on each independently.

### Fixed — every instruction for attaching the agent named a JAR that cannot attach

`Premain-Class` and `Agent-Class` are in `async-test-agent`'s manifest and nowhere else. Six current
instructions told the reader to attach `async-test-lib.jar`: the agent's own class javadoc, the
`AgentOptions` examples, the exception message the agent throws when self-attach fails,
`docs/USAGE.md` and `docs/architecture/contention-engine.md`. That JAR has no `Premain-Class`, so
following any of them produces "Failed to find Premain-Class manifest attribute" and no agent. Since
the agent is the only path that feeds detectors without hand-written hooks, the symptom a user sees
is not "the flag was wrong" but "the library found nothing".

The name moved to the agent module when the reactor was split and these references were left behind.
They now read `async-test-agent-<version>.jar`. Two mentions of the old flag survive on purpose, in
`docs/analysis/modularization.md` and `docs/DISTRIBUTION.md`, because those describe the split itself
and have to quote the old form.

`AgentAttachInstructionTest` fails on any new `-javaagent:async-test-lib` in source or docs, with the
two migration notes listed explicitly rather than pattern-excluded, and separately asserts that
`Premain-Class` is still declared by the agent module in both builds, so a manifest move cannot leave
the instructions silently pointing at the wrong artifact.

### Fixed — the agent said it instruments field access, which is more than it does

The weaver matches `ElementMatchers.isGetter()` and `isSetter()`, so the unit of observation is an
accessor *call*. A field reached only from inside a method body, the `count++` in an `increment()`,
produces no event at all. The class javadoc opened with "transparently injects field-access
telemetry into application classes" and the published description said "instruments field access",
both of which promise the thing that does not happen. The "Approach" section further down was always
accurate; the summary a reader stops at was not.

Both now say JavaBean accessors, and the javadoc states the boundary directly: code that goes
through getters and setters is covered, code that touches its fields directly is not and needs the
manual recording hooks. `BuildMetadataSyncTest` keeps the Maven and Gradle copies of the description
identical.

### Added — `DetectionCoverageTest`, the first test that asserts a detector reports anything

The suite had two kinds of detection test and neither asserted detection. The per-detector unit
tests hand a detector records and check the report it computes, which proves the analyser and says
nothing about whether anything feeds it. The meta-tests run genuinely buggy code under `@AsyncTest`
and assert the run failed, but they use the default `failOn = NONE`, and `FailOn.triggeredBy`
returns false unconditionally for `NONE`, so a detector finding cannot fail those runs. The failure
they observe is the dummy's own `@AfterEach` assertion. All of them would still pass with every
detector switched off. Nothing joined the two halves, which is the same seam where the agent's
telemetry turned out to be going nowhere.

`DetectionCoverageTest` watches `AsyncTestListener.onDetectorReport`, the channel the printed report
and the `failOn` gate are both built on, and pins three facts: a real deadlock is reported by
`DeadlockDetector` with no instrumentation at all; a race recorded through
`AsyncTestContext.raceConditionDetector()` is reported end to end; and the same race with nothing
recording it is **not** reported. The third asserts a limitation on purpose, so what a bare
`@AsyncTest` does not catch is written down and checked rather than assumed. If it ever fails
because the finding appeared, that is good news and it should become a positive assertion.

`AsyncTestLibraryMetaTest` now says what it proves. Its race and deadlock assertions state that they
pin the bug manifesting rather than a detector reporting, and point here.
`testVisibilityIssueIsCaught` asserted nothing at all, its only assertion being commented out, making
it a test that would have passed with the library deleted. It is now
`visibilityDummyExecutes_thoughItsOutcomeIsNotDeterministic` and pins what is actually decidable:
that the template produced one execution and did not abort. Whether the stale read happens is left
unasserted, visibly, because it depends on the JVM and the CPU.

### Changed — `examples/README.md` says what the examples pipeline proves

98 of the 127 examples have their `@AsyncTest` demonstration disabled. That is deliberate: they
demonstrate code that fails, and enabling them would make the pipeline permanently red. The
consequence was left to inference, so the README now states it: the pipeline proves the examples
compile and keep working against the current library, not that any detector fires, and
`DetectionCoverageTest` is the check that does the latter. The same section explains why the demos
contain explicit `recordWrite(...)`-style calls, since most detectors need the test body to tell them
what happened.

`ExampleDisabledDemoTest` requires every `@Disabled` under `examples/` to carry a reason. All 98
already did; the point is that a demonstration disabled because it broke is otherwise
indistinguishable from one disabled because it is meant to fail, and the pipeline stays green either
way. The count is not pinned, so adding an example does not fail the test, but disabling one
silently does.

### Fixed — the agent's field-access telemetry never reached a detector

The agent is the library's only automatic detection path. It weaves accessors, and every
intercepted access is published to the telemetry ring buffer; `TelemetryRegistry` drains that
buffer every millisecond and hands each event to the registered `DrainCallback`;
`TelemetryBridge` is the callback that forwards events into the run's `AtomicityValidator`.

Nothing registered it. `AsyncTestAgent.premain` calls the no-argument `TelemetryRegistry.start()`,
which leaves the callback null, and the drain then passes every event to a discard lambda. With
`-javaagent:async-test-agent.jar` attached, every captured access was drained and thrown away and
no detector ever saw one. The pipeline existed, was documented and was unit-tested; only the last
hop, from the runner to the bridge, was missing. Each half passing in isolation is why no test
caught it.

`ConcurrencyRunner` now attaches a bridge for the duration of a run and detaches it afterwards.
Three details matter:

- **The filter is live, not a snapshot.** The bridge forwards only events from this run's worker
  threads, but those threads do not exist when the bridge has to be attached, and under virtual
  threads each round brings new ones. `TelemetryBridge.activateWithFilter` takes a `LongPredicate`
  consulted per event, backed by a concurrent set each worker adds itself to as it starts.
- **Drain before detach.** `close()` clears the callback, so anything still in the ring buffer at
  that point is discarded. `analyzeAndGate` runs after the runner's `finally` block, so detaching
  first threw away the last round of every passing test. The order is now: shut the executor down,
  `TelemetryRegistry.flush()`, then detach, each step guarded on its own.
- **Nothing is paid when the agent is absent.** The bridge is attached only when
  `TelemetryRegistry.isRunning()`, which holds only between the agent's `start()` and `stop()`.
  Without it there is no worker-id set, no per-worker registration and no flush.

`TelemetryRegistry.flush()` is new and drains on the registry's own single-threaded executor rather
than on the caller, because the buffer is MPSC and `drain` may only run on one thread. It waits for
that drain, which is what makes the result deterministic: without it, whether the final round's
accesses were analysed depended on where the 1 ms tick happened to fall.

Verified with `AgentTelemetryReachesDetectorsTest`, which publishes the events the advice would from
the worker threads of a live `@AsyncTest` run and requires the run to fail on `failOn = LOW`. It
failed before the change and passes after, and it was re-checked by disabling the bridge attachment
and confirming it goes red again. It stands in for the agent rather than attaching one, so it needs
no `-javaagent` and no byte-buddy on a classpath the architecture rules keep it off.

### Fixed — a getter and its setter could never be recognised as the same field

Connecting the pipeline above surfaced a second reason agent data could not produce the finding it
was routed to. The advice identifies an access as `declaringType.methodName`, so
`Account.getBalance` and `Account.setBalance` arrive as two unrelated identifiers.
`AtomicityValidator` keys its history by identifier and reports a field that more than one thread
both read and wrote — and a getter identifier only ever carries reads while a setter identifier only
ever carries writes. The mixed read/write finding, the one that analysis exists for, was therefore
unreachable from agent data no matter how racy the code was; only the weaker write-only branch could
ever fire.

`TelemetryBridge` now maps accessor identifiers to the field they access before recording, so both
land under `Account.balance`. The mapping happens on the drain thread rather than in the advice,
which is deliberately allocation-free with a constant-pool identifier: stripping a prefix there
would put string work on every intercepted access.

It is conservative. Only `get`/`is`/`set` followed by an upper-case letter counts, so `getter()` and
`isolate()` — which the weaver's JavaBean matchers can also select — keep their own identifier
instead of being folded into a field called `ter` or `olate`. Anything unrecognised is returned
unchanged, which also leaves identifiers from manual `TelemetryRegistry.recordAccess` callers alone.

`TelemetryBridgeFieldIdentifierTest` pins both directions: that a getter and setter now correlate
into the finding, and that the same two accesses keyed by raw accessor name still produce nothing,
so the test states the behaviour the mapping exists to change rather than only its result.

### Fixed — the published descriptions told Maven Central three wrong things

`async-test-lib` described itself as having "121 problem detectors". `DetectorType` has 127. The
description is what a consumer reads on the artifact page
before deciding whether to depend on the library, so the number being six low is a wrong claim, not
a cosmetic one. It is now derived-and-checked rather than restated: `BuildMetadataSyncTest` reads
`DetectorType.values().length` and fails if the description does not name it.

`async-test-agent` and `async-test-analysis` each published a shorter description from Gradle than
from Maven. The agent's Gradle text stopped after "record reads and writes without manual hooks",
dropping the sentence that says how to attach it (`-javaagent:async-test-agent.jar`, or
`AsyncTestAgent.selfAttach()`), the one thing a reader of that description needs. The analysis
module's dropped "Standalone, it depends on no other module in the project", which is the reason to
pick it up separately. Whichever build runs the release decides what Central shows, so the two have
to say the same thing. Maven was canonical; Gradle now matches it.

### Added — `BuildMetadataSyncTest`, so Maven and Gradle cannot drift again in silence

Every version the two builds share is written twice, and the only thing keeping the copies equal was
a comment asking people to remember. The comment above the version block in `build.gradle.kts`
records that this already failed three times: spotbugs, error-prone and pmd each drifted. That kind
of drift is quiet. Both builds stay green; they just stop running the same analyser, and the one CI
uses is no longer the one a developer runs locally.

The gate reads the mapping the build files already declare. Each Gradle version names the pom
property it tracks in a trailing comment:

```kotlin
extra["asmVersion"] = "9.10.1"        // pom: asm.version
```

A version with no `// pom:` comment is deliberately unpinned (logback is test-only and has no Maven
twin) and is skipped. A comment naming a property the pom does not define fails, so renaming a pom
property cannot orphan its Gradle copy. The test also pins the project version across `pom.xml` and
`gradle.properties`, and the description of each published module across its pom and its Gradle
script. It asserts a floor on how many mappings it parsed, so a change to the comment format makes
it fail rather than pass while checking nothing.

`common-license-lib` was the one shared version written outside that mapping: a literal `0.3.0` in
`async-test-lib/build.gradle.kts` and an inline `<version>` in the reactor pom, exactly the shape the
three earlier drifts had. It is now `common-license-lib.version` in the pom properties and
`commonLicenseLibVersion` in the Gradle block, covered by the same check.

Verified by writing the gate first and watching it fail on the real drift (the 121 count), fixing
that, then changing `asmVersion` to `9.10.0` in `build.gradle.kts` alone and confirming it failed
with "Maven and Gradle disagree on asm.version", then restoring. It passes under both `mvn` and
`./gradlew`.

### Changed — `common-license-lib` 0.2.1 to 0.3.0, which fixes a license contradiction

This project is PolyForm Noncommercial and its README promises "free for non-commercial use".
It declares `common-license-lib` with no scope in Maven and as `implementation` in Gradle, so the
jar reaches every consumer's runtime classpath either way.

Up to 0.2.1 that library was published under PolyForm **Free Trial**, which grants 32 consecutive
days and only for demonstration, testing and evaluation. A noncommercial user of this project
therefore lost their license to the transitive dependency on day 33, and never held one for
production use at all. Free Trial's *No Other Rights* clause forbids sublicensing, so this project
could not grant those rights on their behalf either.

`common-license-lib` 0.3.0 is published under PolyForm Noncommercial, with no time limit, matching
this project. The promise on the README is now true rather than contradicted by a dependency.

Verified against the artifact on Maven Central rather than the source: the published
`common-license-lib-0.3.0.pom` carries `PolyForm Noncommercial License 1.0.0` in its `<licenses>`
block.

### Removed — a stale copyright notice from another project in `LICENSE`

The `Copyright Notice:` example under *Notices* read `isberg.peter+cl_light@gmail.com`, copied
from `claude_light`, while the governing notice at the top of the file reads `+atl`. The Notices
section instructs redistributors to propagate every `Copyright Notice:` line, so the wrong address
was the one they were being told to carry forward.

The example block is gone rather than corrected. The line at the top of the file is the notice
that governs; restating it in an example bought nothing and gave a stale address somewhere to
hide.

## [1.7.0-RC6] - 2026-08-02

### Fixed — a library-only PR ran none of the 127 examples

The PR-time example filter watched `examples/**` and nothing else, so it answered "did you edit an
example?" when the question that decides whether the check is worth anything is "could you have
broken the examples?". All 127 examples consume the built artifact. A PR that changed only
`async-test-lib/src/main/**` therefore ran zero of them, went green, and any breakage surfaced
after merge or in the nightly reactor.

`examples-detect` in `e2e-tests.yml` now also watches `async-test-*/src/main/**` and the root build
files. A library change runs a deterministic every-4th sample (32 of 127) rather than the whole
reactor — enough to catch a systemic break at PR time, cheap enough to afford on every library PR.
A PR touching both examples and library gets the union, deduplicated. `gradle-tests.yml` mirrors it.

Job names are untouched, since they are required checks. The `E2E Tests` summary job keeps treating
`skipped` as acceptable — it has to, because the full reactor is always skipped on a PR — and still
fails on `failure` or `cancelled` in any leg, including `examples-detect` itself.

The sample is a sample, not coverage. The full reactor on push and nightly remains what proves all
127 build; this only moves discovery of the common failure earlier. Verified by replaying the
compute step locally against all four filter outcomes: docs-only → 0 modules, one example edited →
1, library-only → 32, both → 33 with no duplicates and every sampled module resolving to a real
project.

### Added — find-sec-bugs inside the SpotBugs gate

121 security detectors covering 144 bug patterns (counted from the plugin jar's own
`findbugs.xml`), added as a SpotBugs plugin rather than as a new gate: one
`<plugins>` entry under `spotbugs-maven-plugin`, mirrored in `build.gradle.kts` through the
`spotbugsPlugins` configuration, sharing the existing `spotbugs-exclude.xml`. The library holds
three cryptography detectors, a Java deserialization path and a security-critical `LicenseGuard`,
and CodeQL already covers similar ground from a different angle — two independent security
analysers disagreeing is information.

**It found 41 things and none of them were bugs**, which is worth stating plainly rather than
dressing up. The most interesting near-miss was `POTENTIAL_XML_INJECTION` on
`JUnitXmlReportListener.writeXml`, which does write XML from runtime-captured data: it turned out
to escape correctly already, attributes through `xmlEscape` and the report body through
`cdataEscape`, which splits the `]]>` terminator across two CDATA sections. The `OBJECT_DESERIALIZATION`
finding is a genuine CWE-502 sink and was already hardened with a strict `ObjectInputFilter`
allow-list. The full triage, pattern by pattern with the reasoning for each, is in
[QUALITY_GATES.md](quality-gates/static-analysis.md#find-sec-bugs).

Exclusions are scoped on purpose: the deserialization one names a single class *and* method, the XML
ones name the writer method, the predictable-random one names one class — so a new instance of the
same pattern elsewhere still fails the build. Only `CRLF_INJECTION_LOGS` is excluded by pattern
alone, because the reasoning (the log input is the developer's own test names, in their own build
log) holds at every call site in a test library.

Verified live rather than assumed: `new java.util.Random().nextInt()` added to a class outside the
exclusion scope fails both builds — Maven reports `PREDICTABLE_RANDOM`, Gradle reports `SECPR` —
which confirms the plugin loads in both and that the scoping does what it claims.

### Added — strict detector mode, so a broken detector cannot pass as a clean run

Both analysis sweeps catch around each detector so one failure cannot discard the findings already
collected. That containment is right for a consumer's build and wrong for this one: a detector that
throws reports nothing, and nothing reported looks exactly like nothing found. It is how the five
NPEs below survived several releases — the only trace was one stderr line.

`se.deversity.asynctest.DetectorFailurePolicy` keeps the containment and adds a switch. With
`-Dasync-test.strict-detectors=true` the swallowed failure becomes an `AssertionError` naming the
detector, with the original throwable as its cause. The library's own surefire and Gradle test
configurations set it; consumers are unaffected and need do nothing.

Verified by breaking a detector on purpose rather than by inspection — the same
`IllegalStateException` thrown from `SharedRandomDetector.analyze()` gives `BUILD SUCCESS` with the
flag off and `BUILD FAILURE` with it on. `DetectorSweepResilienceTest` now pins both halves: the
containment (with the flag cleared for the duration) and the promotion.

The class is `@API(status = INTERNAL)` — it is a build-configuration hook, not something a consumer
should call.

### Fixed — five detectors silently reported nothing after a `record*` without a `register*`

`CountDownLatchDetector`, `CyclicBarrierDetector`, `ExchangerDetector`, `PhaserDetector` and
`ReentrantLockDetector` each expose a `register*` that names a subject and `record*` methods that
flag what happened to it. Nothing required the first — no Javadoc precondition, no runtime check —
and the two are written at different places in a test, the registration in setup and the recording
wherever the timeout is actually caught. Skip the registration and the report had a finding to tell,
looked the subject up in a registry that never received it, and dereferenced the `null` inside
`toString()`.

The NPE never reached anyone, which is exactly why it survived: `DetectorRegistry.ifIssue` catches
`RuntimeException` around `report.toString()` so one bad detector cannot discard the rest of the
sweep. The detector printed a one-line "failed during analysis and was skipped" to stderr and
reported nothing, so the concurrency bug the user had instrumented for went unreported.

A `record*` on an unregistered subject now renders a report that names it `<unregistered latch>`,
`<unregistered barrier>` and so on; registered subjects keep their registered names, which
`UnregisteredSubjectReportTest` also pins. `CyclicBarrierDetector` had already grown an ad-hoc
`"unknown"` fallback at one of its three sites, which is what the other four were missing.

Found by the new NullAway gate (below), which reported all of them as
`dereferenced expression 'info' is @Nullable`.

### Changed — `UncommittedChangesDetector` forks `git status` once per JVM, not once per test

The detector shelled out to `git status --porcelain=v1` on every `analyze()`, meaning once per
`@AsyncTest` method with `detectAll = true`. Profiling every detector's `analyze()` inside one
context put **99.2% of a 290 ms sweep in this one detector** (287.4 ms); the other 124 together came
to 2.5 ms. A test class with 20 `@AsyncTest` methods was spending roughly six seconds forking
processes to recompute the same answer.

Those numbers are one machine (Windows 11, JDK 21, 16 CPUs) with a dirty working tree, and process
creation is the expensive part rather than the scan: on the same box a bare `git --version` fork
costs ~150 ms, `git status --porcelain=v1` ~420 ms, and `-uno` (no untracked scan) ~400 ms. Expect a
smaller absolute cost on Linux. What is not machine-specific is the shape: one process fork per
`@AsyncTest` method, to answer a question whose answer cannot change between them.

The working tree does not change while a suite runs, and this detector asks about the tree rather
than about the test that just ran, so the result is now computed once per JVM and replayed. Each
call still gets its own report object, so a caller mutating one cannot corrupt what the next test
reads. Surefire's `reuseForks = false` gives one JVM per test class, so in this project's own build
the cache is effectively per test class.

Measured end to end by the new `DetectorLifecycleBenchmark.analyzeSweep_allDetectors`, same machine,
same JDK: **170 ms → 32.5 µs ± 6.6** per sweep.

**Caveat for long-lived JVMs.** In a runner that reuses one JVM across a whole session (an IDE, or
Gradle with the default `forkEvery = 0`), committing mid-session will not change what the detector
reports until the JVM restarts. That is the trade for not forking a process per test.

`UncommittedChangesDetectorTest` pins the at-most-once contract by counting forks rather than by
timing, because the thing to assert is the fork that no longer happens.

### Added — NullAway gates nullness, and a benchmark that can see detector cost

**NullAway** now runs as an Error Prone check on main sources in both builds, with
`@Nullable` from JSpecify (`provided` scope, CLASS retention — nothing new on a consumer's runtime
classpath, and japicmp confirms the annotations are binary-compatible). Nullness was the one defect
class none of Checkstyle, PMD, SpotBugs, Error Prone or CodeQL checked, in a codebase where all 127
detectors are `cfg.detectX ? new XDetector() : null` and every read site's guard was enforced by
convention alone.

The first clean run reported 119 findings across 51 files. Most were contracts that were already
true and merely unwritten. Eleven were `dereferenced expression is @Nullable`, five of which were
the live NPEs fixed above. Details, including where NullAway is wrong here and what to do instead of
suppressing it, are in [QUALITY_GATES.md](quality-gates/static-analysis.md#nullaway).

**`DetectorLifecycleBenchmark`** (in `load-tests`) measures the two per-test-method costs that scale
with the detector set — building the registry and sweeping it — plus the bare `EngineTestKit`
harness cost, so the floor under `AsyncTestBenchmark`'s numbers is measured rather than assumed.
The stored 1.7.0 `AsyncTestBenchmark` result moves by ~1.5% between no detectors and all 127
(188.9 ms vs 186.1 ms at 2 threads), which is inside its own spread — a gap far smaller than the
sweep measured here would predict, on the same OS and JDK. Whatever accounts for that difference,
the end-to-end benchmark plainly did not surface the cost, and a benchmark that isolates it does.
`./gradlew -p load-tests jmh -PjmhIncludes=<pattern>` scopes a run to one class while iterating.

### Changed — dependency refresh, and the two builds put back in sync

**vibetags 1.0.0-RC7 → 1.0.0-RC8.** RC8 fixes the lean reactor-root layout this repo uses: the root
`CLAUDE.md` kept *nothing* inline, so a locked file's guardrail only loaded once an agent opened the
very file it protects. Each module now contributes its always-on safety tier (`@AILocked`,
`@AICore`, `@AIPrivacy`, `@AIIgnore`, `@AIAudit`, `@AISecure`) inline, followed by the pointer. RC8
also emits guardrails in a deterministic order: `mvn test-compile` and `./gradlew build` now produce
a byte-identical `async-test-lib/CLAUDE.md`, so the recurring no-op reorder diff is gone and the
"known cosmetic churn" note has been removed from `CLAUDE.md`. `.claudeignore` lost 12 lines of
empty per-module sections.

**PMD is now pinned to 7.26.0**, independently of maven-pmd-plugin 3.28.0, which still defaults to
7.17.0. That is the version that could not resolve JDK types on a newer JDK than the build targets:
on JDK 26, `pmd:check` reports 243 bogus `LooseCoupling` violations on 7.17.0 and 0 on 7.26.0, and
`mvn verify -DskipTests` now passes there. CI stays on JDK 21 and 25 — the test suite has not been
exercised on 26 — but a red PMD gate is no longer explained by the toolchain. One consequence: PMD
7.26.0 widened `AvoidCatchingGenericException` to also report `catch (Throwable)`, duplicating
`AvoidCatchingThrowable`, which `pmd-ruleset.xml` already excluded for the `ConcurrencyRunner`
sites; both are now excluded, with the reasoning recorded next to the exclusion.

**The Gradle build had drifted behind the POM** on the three versions written as literals at the use
site rather than in the shared version block: SpotBugs 4.9.8 against the POM's 4.10.3, Error Prone
2.36.0 against 2.50.0, and PMD 7.9.0. Since both builds regenerate the same guardrail files, a
version split makes the output depend on which build ran last. All three now read from
`extra[...]` next to the POM property they track. Gradle wrapper 8.13 → 9.6.1, and three plugin
majors whose APIs changed with it: `net.ltgt.errorprone` 4.1.0 → 5.1.0 (`isEnabled` → `enabled`),
`com.vanniktech.maven.publish` 0.30.0 → 0.37.0 (the `SonatypeHost` argument is gone now that the
Central Portal is the only host), `com.github.spotbugs` 6.1.1 → 6.5.9, and `org.cyclonedx.bom`
2.1.0 → 3.3.0 (`CycloneDxTask` → `CyclonedxAggregateTask`, and the whole output property set was
replaced).

Also: maven-source-plugin 3.3.1 → 3.4.0, cyclonedx-maven-plugin 2.9.2 → 2.9.3, logback 1.5.18 →
1.6.1 (test-only; still built against slf4j 2.0.18), JMH plugin 0.7.2 → 0.7.3, and JUnit 6.0.3 →
6.1.2 in `consumer-fixture` and `load-tests`. The 127 example projects pinned
`junitPlatformVersion = "6.0.3"` — a launcher older than the engine the library exports, which is
the mismatch their own comment warns about — and now pin 6.1.2. Deliberately **not** taken:
slf4j 2.1.0-alpha1, maven-compiler-plugin 4.0.0-beta-4, maven-source-plugin 4.0.0-beta-1 and
surefire 3.6.0-M1 are prereleases, and `byte-buddy:1.18.11-jdk5` is a legacy-JDK variant of the
version already in use, not a newer one.

### Added — three of the newest vibetags annotations

`@AIKeepInSync` on `DetectorType` turns the synchronized multi-file change into a machine-visible
link naming `AsyncTest`, `AsyncTestConfig`, `DetectorRegistry`, `LegacyDetectorFactories` and the
`META-INF/services` entry, with `AllDetectorsSpiCoverageTest` recorded as what enforces it.
`@AILoadBearing` marks the two places most likely to be "cleaned up" into silent breakage:
`AsyncTestInvocationInterceptor.interceptTestTemplateMethod`, where replacing `invocation.skip()`
with `proceed()` runs the body once outside the barrier and every detector stops observing while the
suite stays green; and `ConcurrencyRunner.execute`, whose `timeoutAlreadyReported` flag and
per-step guarded cleanup each prevent a specific double-report or context leak. All three render
only into the lazily-loaded scoped rule files, so they cost nothing in always-loaded context.

`@AIThreadAffinity` was considered and rejected: the natural candidate, `AsyncTestContext`, already
carries `@AIThreadSafe(THREAD_LOCAL)`, and vibetags documents that pairing as a contradiction.

### Changed — less always-loaded context

The reasoning behind the vibetags config files, and the full logging conventions, moved out of the
always-loaded root `CLAUDE.md` into [docs/architecture/guardrails.md](architecture/guardrails.md)
and [docs/architecture/logging.md](architecture/logging.md), leaving the operative rules and a link.
Hand-written prose in the root file went from 112 to 86 lines. The file still grew overall, 123 to
189 lines, because RC8's safety-tier fix inlines a 103-line generated region that previously
collapsed to three pointer sentences — content that was loading too late to be useful.

## [1.7.0-RC5] - 2026-08-01

### Added — a consumer fixture for every detector, and an E2E workflow that runs it
`consumer-fixture` had four hand-written test classes covering the public API in general.
It now also has `se.deversity.asynctest.fixture.detectors`: **one `@AsyncTest` fixture per
`DetectorType`**, 127 of them, each scoped with `includes = {DetectorType.X}` so a failure
names exactly one detector, and each running a small workload of the kind that detector
watches.

The load-bearing assertion is reachability. Every `AsyncTestContext.xxxDetector()` accessor
throws when its detector is disabled for the round, so a non-throwing call inside an
`includes`-scoped round proves the enum constant resolves to a registered detector, that
`includes` enabled it, and that the accessor is on the *published* surface — the fixture
compiles against the JAR, not the sources. Seven detectors have no public per-detector
accessor and assert the weaker "inside a configured round" claim instead; the fixture says
so rather than implying more than it checks.

`DetectorCoverageTest` is the gate: it reflects over the fixture classes and fails unless
their `includes` sets union to exactly `DetectorType.values()`, with no detector covered
twice. Adding a `DetectorType` without a fixture now fails the build. It also gives
`LATCH_MISUSE`, `EXECUTOR_DEADLOCK` and `FUTURE_BLOCKING` — detectors that shipped
implemented and tested but were long unreachable through `@AsyncTest` — their first
consumer-side coverage.

### Added — public accessors for the last seven detectors that had none
`AsyncTestContext` exposes one accessor per detector, and seven had been missing since the
detectors themselves shipped: `deadlockDetector()`, `visibilityMonitor()`,
`livelockDetector()`, `raceConditionDetector()`, `threadLocalMonitor()`,
`busyWaitDetector()` and `interruptMonitor()`. Until now those instances were reachable only
through the `shared*` methods, which are documented as internal — "public only so
`Phase1DetectorSet` can call it" — and which return `null` rather than throwing when the
detector is disabled.

That mattered because six of the seven expose `record*` methods written for a test body to
call: `recordFieldRead`/`recordFieldWrite`, `recordThreadLocalInit`/`Access`/`Cleanup`,
`recordLoopIteration`/`reportSpinLoop`, `recordInterruptException`/`recordInterruptRestored`.
The API was there with no public door to it. `ATOMICITY_VIOLATIONS` sits in the same registry
group and had its accessor from the start, which is what makes this an oversight rather than
a design.

The new accessors follow the house pattern exactly — `require(flag, ...)`, throwing
`IllegalStateException` outside a round or when the detector is off — and the `shared*`
methods are unchanged, since `Phase1DetectorSet` wants the null. Purely additive; japicmp
passes.

`AsyncTestContextAccessorCoverageTest` gained the gate that would have caught this. It used
to discover accessors reflectively and exercise all three `require` outcomes — thoroughly,
for the accessors that existed, which is why it never noticed six were absent. The new test
starts from the registry side instead: every internal `shared*` method must have a public
static counterpart handing out the same instance.

Found while writing the per-detector consumer fixtures, which had to assert a weaker claim
for exactly these seven. They no longer do.

### Added — every detector has an example, and every example is in both reactors
The `examples/` tree had grown gaps that nothing checked, because nothing could: examples are
matched to detectors by directory name, and no example references a `DetectorType` in code.

- **Eight new modules**, one per detector that had none: `120-shared-byte-buffer`,
  `121-shared-charset-coder`, `122-shared-checksum`, `123-file-channel-position-race`,
  `124-shared-iterator`, `125-high-contention-atomic`, `126-shared-json-mapper-reconfig`,
  `127-shared-secure-random`. Each is a service demonstrating the hazard, a walkthrough test
  driving the detector's standalone API through clean / flagged / here-is-the-damage cases,
  and a README covering the fix and its trade-offs. Detector count and example count now
  agree at 127.
- **`04-virtual-thread-context-leak` had no `pom.xml`.** It was in the Gradle reactor and
  absent from the Maven one, so the Maven examples job had never built it. It has one now.
- **42 modules had no Gradle build.** They were absent from `examples/settings.gradle.kts`,
  so `gradle-tests.yml` never built them either — the Gradle examples job was covering 85 of
  127 modules while reporting green. Both reactors now list all 127.
- **`examples/README.md` was missing 15 rows** (05, 33, 109-113 predate this change, plus the
  eight new ones), and four modules had no README of their own: 02, 03, 04, 05.

### Changed — examples and the consumer fixture are one E2E suite, split out of `tests.yml`
New `.github/workflows/e2e-tests.yml` runs both suites that consume the *built artifact*:
the consumer fixture (Java 21 and 25) and the `examples/*` reactor (4 shards; changed-only
on pull requests, full on push and schedule). `tests.yml` keeps the library's own unit
tests, packaging, coverage and Javadoc, and no longer runs either. A broken example can no
longer mask a library regression, and `e2e-summary` gives the suite one stable required
check. The Gradle mirror in `gradle-tests.yml` is unchanged.

### Changed — the build is a three-module reactor; the agent ships as its own artifact
Every dependency in the old single-module POM was compile scope and none was optional, so a
consumer who only wrote `@AsyncTest` on a test method still pulled **byte-buddy, byte-buddy-agent
and asm** onto their test classpath. `AsyncTestAgent` and `StaticPinningScanner` were the only
users of those three, and nothing in the library referenced either class — they were already
leaves. They are now separate artifacts.

- **`async-test-lib` keeps its coordinate** and stays a jar. Existing consumers, the
  `consumer-fixture` and the `examples/*` builds need no change. A new `async-test-parent` POM
  aggregates the reactor; it is build configuration only.
- **New: `se.deversity.async-test-lib:async-test-agent`** — the Byte Buddy field-access agent, now
  carrying the `Premain-Class` / `Agent-Class` manifest entries.
- **New: `se.deversity.async-test-lib:async-test-analysis`** — the ASM Loom-pinning pre-scanner.
  Depends on nothing else in the project.

**Breaking, for agent and scanner users only.** The classes and their APIs are unchanged, but they
no longer live in `async-test-lib.jar`:

- attach with `-javaagent:async-test-agent-<version>.jar` (was `async-test-lib-<version>.jar`);
- add the `async-test-agent` or `async-test-analysis` dependency if you referenced
  `se.deversity.asynctest.agent` or `se.deversity.asynctest.analysis` directly.

The japicmp gate flags exactly these two package removals; they are enumerated in the plugin's
`<excludes>` rather than waived, so any *other* binary break still fails the build.

`ArchitectureTest` gained rules pinning the boundaries — nothing may depend on the agent or the
analysis module, and byte-buddy / asm may not leak out of them — added *before* the sources moved.
Gradle was split to match, and its version constants (which had drifted from the POM on junit,
byte-buddy and vibetags) were re-synced. Each module now generates its own `CLAUDE.md` and
`.claude/rules/`. See [modularization.md](analysis/modularization.md).

## [1.7.0-RC4] - 2026-07-29

### Fixed — three implemented detectors were unreachable; now wired into `detectAll`
`LatchMisuseDetector`, `ExecutorDeadlockDetector` and `FutureBlockingDetector` shipped with
full implementations and passing unit tests but no wiring: no `DetectorType` constant, no
`@AsyncTest` flag, no `AsyncTestConfig` field, no `DetectorRegistry` field and no
`AsyncTestContext` accessor. Nothing constructed them during a real `@AsyncTest`, so their
findings could never reach a report — while the green test suite made them look shipped.
- New `DetectorType` constants: `LATCH_MISUSE`, `EXECUTOR_DEADLOCK`, `FUTURE_BLOCKING`;
  addressable from `excludes` / `includes` / `Preset` like every other detector.
- New `@AsyncTest` flags (deprecated on arrival, matching the house convention):
  `detectLatchMisuse`, `detectExecutorDeadlock`, `detectFutureBlocking` — all default `true`.
- New accessors: `AsyncTestContext.latchMisuseDetector()`, `executorDeadlockDetector()`,
  `futureBlockingDetector()` — without them the detectors would run but never receive events.
- Registered as SPI factories in `LegacyDetectorFactories` + `META-INF/services`.
- Detector count is now **127** (`DetectorType.values().length`). README and the catalog
  previously disagreed (121 vs 124); both now state the verified count.
- Guardrail note: this edits `DetectorType`, which CLAUDE.md marks `<locked_files>`. The lock
  exists to prevent *isolated* enum edits that break the enum↔flag↔registry↔factory mapping;
  this change makes all of those edits together, plus the wiring test that pins them.

### Fixed — third-party `Detector` SPI now runs inside `@AsyncTest`
- `AsyncTestContext` builds an SPI registry per test via the new
  `spi.DetectorRegistry.buildExternal(config)`. Previously nothing on the execution path
  ever built one: a detector supplied through `META-INF/services` was discovered by
  nobody, never received `onTestStart()` / `onTestEnd()`, and its violations reached
  neither the printed reports nor the `failOn` gate. The published extension point was
  effectively documentation-only.
- `buildExternal` excludes the built-in bridge factories in `spi/adapters` — they wrap
  freshly constructed legacy detectors that observe nothing, so including them would
  allocate ~120 blind duplicates per test. Built-in detection is unchanged and still runs
  through the legacy registry.
- Third-party violations are merged into `AsyncTestContext.analyzeAllNamed()` keyed by
  `Violation.detector()` and prefixed with the severity label, so `failOn` classifies a
  finding at the severity its detector assigned instead of defaulting to `HIGH`.
- `AsyncTestContext.analyzeAll()` is now derived from `analyzeAllNamed()`, so the
  free-text and keyed views can no longer disagree about which detectors were consulted.
- New: `spi.DetectorRegistry.buildExternal(AsyncTestConfig)` and
  `spi.DetectorRegistry.isEmpty()`. No existing signature changed.

### Fixed — a timeout is reported once
- `ConcurrencyRunner`'s pre-round deadline check threw an error that `timeoutError` had
  already reported; its message then satisfied `isTimeoutLike` in the enclosing
  `catch (AssertionError)`, sending it through `timeoutError` a second time. One timeout
  fired two `AsyncTestListener.onTimeout` callbacks and printed the thread dump and every
  Phase 1 / Phase 2 report twice. Errors already reported are now rethrown as-is.

### Added — Phase 18: JDK 25/26 GA-era detectors
Three new pipeline detectors (each with a `DetectorType` constant, deprecated `@AsyncTest`
boolean flag, `AsyncTestContext` accessor, SPI factory, and example project):
- `LazyConstantMisuseDetector` (`DetectorType.LAZY_CONSTANT_MISUSE`) — JDK 26 Lazy
  Constants (second preview, successor of `StableValue`): reentrant suppliers
  (`IllegalStateException`), null-producing suppliers (NPE on JDK 26), computations
  running more than once in hand-rolled holders, non-deterministic suppliers, and
  compute convoys. Example: `examples/117-lazy-constant-misuse`.
- `FinalFieldMutationDetector` (`DetectorType.FINAL_FIELD_MUTATION`) — JEP 500 (JDK 26):
  reflective `Field.set` on `final` fields, warned on JDK 26 and denied in a future
  release; also a JMM final-field publication-guarantee violation today. Escalates to
  CRITICAL when foreign threads read the mutated field or multiple threads write it.
  Example: `examples/118-final-field-mutation`.
- `SharedKdfDetector` (`DetectorType.SHARED_KDF`) — JEP 510 (JDK 25): one
  `javax.crypto.KDF` instance shared across threads; the KDF javadoc documents the type
  as not thread-safe, so concurrent `deriveKey`/`deriveData` calls can silently derive
  wrong keys. Sibling of the `SHARED_MESSAGE_DIGEST` / `SHARED_STATEFUL_CRYPTO` family.
  Example: `examples/119-shared-kdf`.

### Changed — JDK 26 awareness in existing detectors
- `StructuredTaskScopeMisuseDetector` — models the JDK 26 sixth preview (JEP 525):
  new `recordJoinTimeout(scopeId, thread)` and `recordTimeoutSwallowed(scopeId, thread)`
  events; new findings for `Subtask.get()` after a join timeout (CRITICAL) and for
  `Joiner.onTimeout()` fallbacks returned while forked subtasks were cancelled mid-flight
  (LOW warning).
- `VirtualThreadPinningDetector` — JDK-version-aware pinning-cause classification:
  `synchronized`/`Object.wait` events no longer pin on JDK 24+ (JEP 491) and class-init
  waits no longer pin on JDK 26+; such events are kept but annotated as obsolete. New API:
  `PinningCause`, `classifyOperation(op)`, `stillPinsOn(cause, jdkFeature)`,
  `PinningReport.hasEffectivePinningIssues()` / `getObsoleteEventCount()`,
  `PinningEventSnapshot.getCause()` / `isObsoleteOnCurrentJdk()`.

## [1.7.0-RC3] - 2026-07-17

A detector-correctness release. Almost every change here fixes a detector that either missed
a real bug or reported one that wasn't there — no public API changes, so RC2 consumers can
upgrade in place. Expect **fewer false positives** and, in several cases, findings on code
that previously passed.

### Security
- **JUnit XML report writer** — neutralize a CDATA breakout: a violation message containing
  `]]>` could terminate the CDATA section early and inject arbitrary markup into the report
  consumed by CI dashboards.
- **Benchmark baseline store** — restrict Java deserialization to an allow-list filter,
  closing an arbitrary-class-loading sink (CWE-502) in `BenchmarkComparator.readStore`.

### Fixed — detectors that reported issues that weren't there
- `SleepInLockDetector` — no longer mistakes the executor's internal `Worker` AQS for a user
  lock, and now detects locks that are *actually held* rather than guessing from stack-frame
  names.
- `MemoryOrderingMonitor` — dropped a reordering rule that fired on ordinary, correct code.
- `InterruptMonitor` — stops reporting a correctly-restored interrupt as swallowed.
- `LivelockDetector` — only watches the test's own threads, and no longer starves a thread
  that is legitimately `RUNNABLE`.
- `LockOrderValidator` — derives lock edges from the locks actually held, instead of inferring
  them from adjacency in a list.
- `ConstructorSafetyValidator` — compares the accessing thread to the constructing thread,
  rather than flagging any cross-thread access.

### Fixed — detectors that missed real issues
- `BusyWaitDetector` — now reports spin loops that never yield.
- `OptimisticReadValidationDetector` — stops discarding evidence of reads that were never
  validated.
- `LockDowngradeDetector` — tracks read and write holds independently per thread.
- `AtomicityValidator` — no longer loses violations to a concurrently mutated `ArrayList`.
- `NotifyAllValidator` — detects a lost wakeup using evidence that outlives the waiting
  threads.
- `ABAProblemDetector` — recognizes the minimal `A → B → A` cycle instead of requiring three
  changes.
- `LockLeakDetector` / `ResourceLeakDetector` — lock and resource registration is now
  idempotent, so evidence survives repeated registration.
- `VirtualThreadContextLeakDetector` — `analyze()` is idempotent instead of accumulating
  leaks across invocations.

### Fixed — reporting and the failure gate
- **Deadlock findings are now `CRITICAL`**, so `failOn = CRITICAL` trips on a deadlock.
  Previously a detected deadlock could leave the test green. *If you rely on `failOn`, this
  may newly fail tests that were passing — that is the bug being fixed.*
- `ConcurrencyRunner` identifies a finding by its detector rather than by matching report
  text, so findings are no longer mis-attributed when messages collide.
- `DetectorRegistry` contains a throwing detector instead of losing the whole analysis sweep,
  so one broken detector can't silently suppress every other finding.

### Changed
- Example version pins are realigned to the current release across all 200 example builds.
  Examples resolve `mavenLocal()` before `mavenCentral()`, so a stale pin meant the example
  silently tested an *old release from Central* rather than the code in this repo.
- `docs/RELEASE.md` rewritten to describe the actual Maven Central pipeline; added a
  `/release` skill that automates the release flow.
- Dependency bumps: `junit-platform-testkit`, `spotbugs-maven-plugin`, `codeql-action`,
  and VibeTags to `1.0.0-RC2`.

## [1.7.0-RC2] - 2026-07-08

### Added — JDK 25/26 detectors (Phase 16), now wired into the pipeline
- **Three new concurrency detectors** for features introduced/finalized in JDK 24–26,
  **wired into the `@AsyncTest` `detectAll` pipeline** (Phase 16) — each has a `DetectorType`
  constant, an `@AsyncTest` flag, full `AsyncTestConfig` plumbing, legacy `DetectorRegistry`
  wiring, an `AsyncTestContext` accessor, and an SPI factory. Detector count: **111 → 114**.
  - `StableValueMisuseDetector` (`DetectorType.STABLE_VALUE_MISUSE`, `detectStableValueMisuse`)
    — `StableValue` (JEP 502, preview JDK 25 → 26): read-before-set, double-set, reentrant
    `orElseSet`, set-contention.
  - `StructuredTaskScopeMisuseDetector` (`DetectorType.STRUCTURED_TASK_SCOPE_MISUSE`,
    `detectStructuredTaskScopeMisuse`) — `StructuredTaskScope.open(Joiner)` (JEP 505,
    preview JDK 25 → final JDK 26): fork-after-join, result-before-join, owner-confinement,
    close-without-join.
  - `GathererConcurrencyMisuseDetector` (`DetectorType.GATHERER_CONCURRENCY_MISUSE`,
    `detectGathererConcurrencyMisuse`) — Stream Gatherers (JEP 485, final JDK 24): stateful
    gatherer on a parallel stream without a combiner, concurrent-integrator races.
- Record events via `AsyncTestContext.stableValueMisuseDetector()` /
  `structuredTaskScopeMisuseDetector()` / `gathererConcurrencyMisuseDetector()`; findings
  surface through the standard report and `failOn` gate like any other detector.
- Each detector compiles on the Java 21 baseline (modeled via `String` keys + `Thread`,
  no preview-API imports), with full JUnit 5 test suites plus a legacy-registry wiring test.
- Documentation: README detector table, `.claude/SKILL.md`, `docs/ARCHITECTURE.md`,
  `docs/DETECTOR_CATALOG.md`; examples **114–116** (`stable-value-misuse`,
  `structured-task-scope-misuse`, `gatherer-parallel-misuse`); and a
  `ConsumerJdk25And26DetectorsTest` public-surface fixture.

### Agent instrumentation (Byte Buddy) — auto-record field access, no source hooks

The `se.deversity.asynctest.agent.AsyncTestAgent` pipeline was hardened and completed so
agent-captured getter/setter access can drive detectors with zero manual `recordFieldAccess`
calls. All items ship with tests and full Javadoc (`@since 1.7.0`). See the new
[AGENT.md](AGENT.md) guide.

#### Fixed
- **Restored Byte Buddy default ignores + corrected scope Javadoc.** `AgentBuilder.ignore(...)`
  *replaces* Byte Buddy's built-in ignore matcher; the agent now re-establishes every default
  exclusion — name prefixes `java.` / `jdk.` / `sun.` / `com.sun.` / `net.bytebuddy.` /
  `se.deversity.asynctest.`, synthetic types, and bootstrap-class-loader types — preventing
  recursive instrumentation of the JDK and Byte Buddy itself. Matcher construction is extracted
  to package-private `ignoreMatcher()` / `typeMatcher(...)` for unit testing, and the class
  Javadoc now describes the real name-prefix mechanism (previously it falsely claimed
  `not(isBootstrapClassLoader())`).

#### Performance
- **Allocation-free advice hot path with compile-time origins.** The single `FieldAccessAdvice`
  is split into `ReadAccessAdvice` (`isGetter()`, `isWrite=false`) and `WriteAccessAdvice`
  (`isSetter()`, `isWrite=true`), moving the read/write decision to instrumentation time. Each
  advice supplies one `@Advice.Origin("#t.#m")` constant-pool identifier
  (`declaringClass.methodName`, e.g. `com.example.OrderService.setCount`) — a literal `.`
  separator because Byte Buddy's origin parser rejects a doubled `##` escape. New
  `TelemetryRegistry.recordAccess(long, String, boolean)` publishes with no string work; the
  legacy 3-arg `recordAccess(long, String, String)` overload is retained (non-hot-path) for
  tests/examples. The old `FieldAccessAdvice` is kept `@Deprecated` for binary compatibility.

#### Added
- **`agentArgs` include/exclude/debug package filters (`AgentOptions`).** `-javaagent:…jar=…`
  now accepts `includes=<prefix>[;<prefix>…]` (narrows the positive `type(...)` match),
  `excludes=<prefix>[;…]` (appended to the ignore matcher), and `debug=true`. Entries are
  separated by `,` or `;`; a bare token appends to the current key; keys are case-insensitive;
  unknown keys, empty entries, and whitespace are tolerated. Parsing never throws (an exception
  in `premain` would abort JVM startup). Absent/blank/null args preserve the fully
  backward-compatible `any()` behavior.
- **Transform-error listener with optional debug logging (`DiagnosticListener`).** An
  `AgentBuilder.Listener` now surfaces weaving failures Byte Buddy would otherwise swallow:
  one line per error to `System.err` —
  `[ASYNC-TEST-AGENT] Failed to instrument <type>: <throwable>` (message only). With
  `debug=true` it also logs `[ASYNC-TEST-AGENT] Instrumented <type>` per success and appends
  full stack traces on error.
- **Dynamic self-attach — no `-javaagent` flag (`selfAttach` / `agentmain`).** Adds the
  `net.bytebuddy:byte-buddy-agent` dependency and an `Agent-Class` manifest entry (Maven +
  Gradle). `AsyncTestAgent.selfAttach()` / `selfAttach(String)` attach the agent to the running
  JVM via `ByteBuddyAgent.install()` (e.g. from `@BeforeAll`). Dynamic attach installs with
  `RETRANSFORMATION` + `disableClassFormatChanges()`, so accessors of classes loaded *before*
  attach are re-woven in place (the `@Advice` adds no members — schema-safe; verified by
  `SelfAttachTest`). Idempotent and at-most-once per JVM via a shared `AtomicBoolean` CAS gate
  (a `premain` attach followed by `selfAttach` installs one transformer, never double-weaves).
  Throws `IllegalStateException` with `-javaagent` fallback advice when the JVM forbids
  self-attach (needs `-Djdk.attach.allowAttachSelf=true`).
- **`TelemetryBridge` — bridge agent events into live detectors.** New public
  `se.deversity.asynctest.telemetry.TelemetryBridge` registers as the `TelemetryRegistry` drain
  callback and forwards agent field-access events — filtered to the stress-test worker-thread
  ids — into an `AtomicityValidator` via the new explicit-thread-id overload
  `recordFieldAccess(String, Object, boolean, long)` (attributing access to the originating
  worker thread, not the drain thread). Routes to `AtomicityValidator` **only**;
  `VisibilityMonitor` is deliberately not routed (its analysis is value-based and the agent has
  no field values). `AutoCloseable` for try-with-resources, idempotent `close()` /
  `deactivate()`, plus `forCurrentContext(Set<Long>)` and
  `AsyncTestContext.atomicityValidator()`. `TelemetryRegistry` gains `setCallback(...)` as the
  clear attach/detach hook.

#### Changed
- **`TelemetryEventBuffer` overflow is spin-wait, not overwrite.** Corrected the stale class
  Javadoc: when the 16 384-slot buffer fills, producers spin-wait (`Thread.onSpinWait()`) in
  `publish()` until the consumer drains — events are never overwritten or dropped on overflow.

## [1.7.0-RC1] - 2026-06-13

### Added — Concurrency Detectors (Phases 11 & 12)
- **18 New Concurrency Detectors** — Synced the framework to support **111 total problem detectors**, including new checks for:
  - Stateful Lambdas, Shared Message Digests, Weak Reference Races, Shared Matchers, and Shared Decimal Formats (Phase 11).
  - Interrupt Swallowing, MDC Context Leaks, System Property Mutations, and Ignored Futures (Phase 12).
  - Corresponding unit tests, code examples, and downstream validation fixtures.

### Added — Failure Diagnostics & Documentation (Step 6 & 7)
- **Circular Deadlock ASCII Visualization** — Formatted deadlock diagnostic output as a circular ASCII graph mapping out cycles, lock acquisition order, holding threads, and waiting threads.
- **Educational Diagnostics & Recommendations** — Structured learning material and copy-paste ready auto-fix recommendations for all major concurrency bugs (visibility issues, false sharing, CompletableFuture leaks, thread-pool deadlocks, lock leaks, and busy-waiting).
- **Onboarding Guides** — Created comprehensive guides:
  - `docs/DETECTOR_CATALOG.md` detailing all 111 detectors with "Buggy Code" vs. "Fixed Code" examples.
  - `docs/TROUBLESHOOTING.md` addressing flaky tests, timeouts, and optimized thread allocations.
  - Updated `docs/CI_INTEGRATION.md` to include SonarQube Quality Gates configurations.

### Added — Release Automation & Security (Step 8)
- **Public API Stability Freeze** — Frozen public-facing APIs using `@API(status = Status.STABLE)` annotations and marked legacy per-detector boolean attributes as `@Deprecated`.
- **Binary Compatibility Checking** — Integrated `japicmp-maven-plugin` to verify zero breaking API modifications against the `1.6.0` release.
- **Central Staging Publishing** — Integrated publishing and GPG signing automated workflows using the new Sonatype Central Publishing Portal.
- **LicenseGuard Fallback Validation** — Added a unit test validating that invalid/expired licenses trigger a clean, informative `SecurityException` instead of thread lockups or test report corruption.

### Added — Detector selection & fail-gating (`@AsyncTest` extensions)

- **`@AsyncTest(includes = {DetectorType...})`** — enable exactly the listed
  detectors and nothing else. Takes precedence over `preset` / `detectAll` /
  the legacy per-detector booleans; `excludes` still layers on top and wins on
  conflict. Also available programmatically via
  `AsyncTestConfig.Builder.includes(...)`.  Prefer `preset` / `includes` / `excludes` over the 111 per-detector boolean attributes.

- **Class-level and composed `@AsyncTest`** — `@Target` now includes `TYPE`
  and `ANNOTATION_TYPE`:
  - a class-level `@AsyncTest` provides shared configuration for every
    `@TestTemplate` method in the class (a method-level `@AsyncTest` wins);
  - reusable composed annotations are now possible, e.g.
    `@AsyncTest(preset = Preset.ESSENTIALS) public @interface EssentialsAsyncTest {}`.
  `AsyncTestExtension` resolves the annotation meta-aware (method first, then
  class) via `AnnotationSupport.findAnnotation`.

- **`@AsyncTest(failOn = FailOn.X)`** — severity threshold at or above which
  detector findings fail the test (`NONE` / `LOW` / `MEDIUM` / `HIGH` /
  `CRITICAL`). The runner now analyzes all enabled detectors **after a passing
  run too** (previously findings only surfaced when the test body had already
  failed or timed out), prints reports, and fires them to registered
  listeners — so `JUnitXmlReportListener` / `JsonReportListener` /
  `StrictModeListener` now see findings from passing tests. The default
  `FailOn.NONE` preserves the legacy report-only behavior.

- **Known-findings baseline** (`se.deversity.asynctest.report.Baseline`) —
  adopt fail-gating on a legacy codebase without a red wall:
  - `-Dasync-test.baseline=<file>` suppresses baselined findings from the
    `failOn` gate (one diff-friendly line per finding:
    `com.example.MyTest#method | DetectorName`);
  - `-Dasync-test.baseline.update=true` records gate-failing findings into the
    file instead of failing, so the baseline can be generated in one run and
    ratcheted down over time.

### Production Readiness Pass

#### Added
- **slf4j-api** logging facade (`org.slf4j:slf4j-api:2.0.16`) — consumers bind their own backend; framework chatter (license banners, JMM warnings, benchmark comparator output, listener exception warnings) now routes through SLF4J instead of `System.out/err`.
- **JaCoCo coverage check** (`mvn verify`) — enforces ≥70% line / ≥65% branch coverage at the bundle level; ratchet up after measuring baselines.
- **Gradle build parity** — bumped to match Maven canonical versions (JUnit 6.1.0, Jazzer 0.30.0, Byte Buddy 1.18.8, ASM 9.10.1, vibetags 0.9.8); added PMD, SpotBugs, and CycloneDX SBOM tasks to Gradle build.
- **License documentation** — README now documents CI auto-mock, `-Dlicense.mock.mode=true` for local keyless runs, and `-Dlicense.user.email` for real-key usage.

#### Fixed
- **LicenseGuard** — hardcoded `"user@example.com"` identity replaced by `-Dlicense.user.email` sysprop; denial message now includes actionable guidance on enabling mock mode or supplying a key.
- **README agent claim** — corrected "no agent, no bytecode weaving" to accurately describe the Byte Buddy agent as optional/opt-in.
- **Detector count** — unified across README, pom.xml, build.gradle.kts to `93+` (was inconsistent: "51+", "100", "20+").
- **Stale docs** — replaced `yourusername` placeholder, GitHub Packages URL, old artifact coordinates (`se.deversity.asynctest:async-test:1.1.0`), and stale version strings across 8 docs files.
- **load-tests.yml** — `asyncTestVersion` default updated from `1.4.0` to `1.6.0`.


## [1.6.0] - 2026-05-28

The 1.6.0 release introduces the new high-precision contention engine, addressing thread collision precision, compiler-transparent telemetry logging, compile-time pinning scanning, and comprehensive correctness improvements.

### Added — High-Precision Contention Engine
- **`SpinContentionBarrier`** — Lock-free busy-spin barrier using VarHandle acquire/release semantics. Releases all threads within a sub-microsecond window instead of the 20–100 µs stagger of CyclicBarrier.
- **`TelemetryEventBuffer` / `TelemetryRegistry`** — MPSC lock-free ring buffer modeled after the LMAX Disruptor pattern. publish() is allocation-free and signals readiness via VarHandle setRelease. A background daemon thread drains it every 1 ms, eliminating Heisenbugs.
- **`AsyncTestAgent`** — Byte Buddy Java agent that injects FieldAccessAdvice into every getter/setter at class-load time, routing to TelemetryRegistry.recordAccess.
- **`StaticPinningScanner`** — ASM ClassVisitor that statically detects MONITORENTER + blocking-JDK-call patterns in compiled .class files.

### Fixed & Hardened
- **`StaticPinningScanner` implicit monitor detection** — Correctly parses method access flags to detect Loom pinning inside standard `synchronized` methods.
- **`SpinContentionBarrier` overflow immunity** — Uses subtraction sequence checks to prevent barrier lockups or bypasses on Integer.MAX_VALUE boundaries.
- **`TelemetryEventBuffer` overflow protection** — Uses lock-free spin-wait catch-up checks to prevent slot data corruption under high publisher pressure.
- **`TelemetryRegistry` cleanup** — Cleans up JVM shutdown hooks on stop and supports dynamic callback registrations.

### Performance & Throughput Improvements
Replacing intrinsic locking and OS-level thread scheduling with the lock-free MPSC event buffer and busy-spin barrier yielded significant latency and throughput improvements under full detector load:
* **Overhead reduction (4 threads)**: Under `threads=4, invocations=10, detectAll=true`, the median round execution latency dropped from **139 ms** (v1.4.0) to **125 ms** (v1.6.0), representing a **~11.2% throughput increase** (from 71 to 80 rounds/sec).
* **Overhead reduction (2 threads)**: Under `threads=2, invocations=10, detectAll=true`, the median round execution latency dropped from **123 ms** (v1.4.0) to **108 ms** (v1.6.0), representing a **~13.5% throughput increase** (from 81 to 92 rounds/sec).

![Framework & detector overhead by release](../load-tests/results/_plots/detector-overhead-by-release.png)
![Detector memory overhead vs invocations](../load-tests/results/_plots/memory-overhead-vs-invocations.png)


## [1.5.0] - 2026-05-20

The 1.5.0 release combines the originally-drafted CI/CD-native fail-gate work
(2026-05-16) with a substantial follow-up that introduced curated detector
presets, the schedule matrix, structured violation reporting, the Detector
SPI, source-line attribution, hardening of the runner cleanup path, the
process-wide LicenseGuard cache, replay-seed support, async-body helpers,
scoped listener registration, the Phase 13 detector category (5 new
detectors), and the 0.9.7 vibetags annotation upgrade.

### Added — Public API (`@AsyncTest` extensions)

- **`@AsyncTest(threadCounts = {1, 2, 4, 8, 16, 32})`** — schedule matrix.
  Each entry becomes its own JUnit invocation with display name
  `[AsyncTest] N threads x M invocations`. Bug-finding sensitivity is often
  thread-count-dependent; sweeping a range cheaply surfaces races that
  single-count runs miss. Empty array (default) keeps legacy `threads`
  behavior.
- **`@AsyncTest(preset = Preset.X)`** — curated detector bundles instead of
  editing ~90 individual flags. Five presets: `ALL` (default; every detector),
  `STRICT` (same set as ALL, named explicitly), `ESSENTIALS` (12 high-signal
  detectors for everyday CI), `CI_FAST` (pruned ESSENTIALS for PR gates),
  `NONE` (every detector off; pure N×M stress execution). `excludes = {...}`
  layers on top of any preset.
- **`@AsyncTest(replaySeed = N)`** + **`AsyncTestContext.replaySeed()`** —
  per-round seed exposed to the test body so RNG-driven choices (sleep
  jitter, payload selection, branch picks) become reproducible. Default
  `0L` draws a fresh seed per round and prints it on failure for
  paste-and-reproduce.

### Added — Public API (assertions & listeners)

- **`AsyncAssert.awaitAsync(stage, timeout)`** — block on a `CompletionStage`
  inside a test body and unwrap `ExecutionException` so chain failures surface
  with the original exception type. The supported way to exercise async APIs
  from `@AsyncTest`, since JUnit Jupiter rejects non-void `@TestTemplate`
  return types at discovery.
- **`AsyncTestListenerRegistry.registerScoped(listener)`** — returns an
  `AutoCloseable Registration`; closing it unregisters the listener. Pair
  with try-with-resources to bind a listener's lifetime to a single test
  and avoid JVM-wide listener leakage.
- **`AsyncTestListenerRegistry.snapshot()` / `restoreSnapshot(s)`** —
  capture/restore the full registry around a block.

### Added — Structured reporting (`se.deversity.asynctest.report`)

- **`Violation` record** — `(detector, severity, message, sites, attributes,
  when)` with defensive defaults and validation. Replaces flat strings for
  tooling that needs to parse violations.
- **`Formatter`** functional interface (`List<Violation> → String`).
- **`MarkdownFormatter`** — Markdown for PR comments and CI logs (`##`
  header, `###` per-violation sections, "Access sites" and "Details"
  sub-blocks).
- **`JsonFormatter`** — compact JSON array, no external dependency, with
  proper string escaping. Stable schema.

### Added — Detector SPI (`se.deversity.asynctest.spi`)

- **`Detector`** — `type() → DetectorType`, `analyze() → List<Violation>`,
  optional `onTestStart()` / `onTestEnd()` lifecycle hooks.
- **`DetectorFactory`** — `type()`, `isEnabledFor(config)`, `create(config)`.
  Discovered via `ServiceLoader` from
  `META-INF/services/se.deversity.asynctest.spi.DetectorFactory`.
- **`DetectorRegistry`** (new package) — `build(config)` instantiates enabled
  factories, `get(Class<T>)` typed lookup, `get(DetectorType)` enum lookup,
  `analyzeAll()` aggregates structured violations.
- **`LegacyDetectorAdapter<D>`** — generic SPI `Detector` that wraps any
  legacy detector via reflection and projects its `analyze()` into a
  `Violation`.
- **`LegacyDetectorFactories`** — 99 inner-class factories registering every
  pre-existing `DetectorType` through the SPI (plus the dedicated typed
  `SharedMessageDigestDetectorFactory` for the canary). Coexists with the
  legacy `se.deversity.asynctest.DetectorRegistry`.
- **`AllDetectorsSpiCoverageTest`** — guards against drift: a new
  `DetectorType` value without a matching factory fails the build.

### Added — Phase 13 detectors (5 new categories)

Each ships with full framework wiring: `DetectorType` enum value, `@AsyncTest`
flag, `AsyncTestConfig` field+builder+from()+build() blocks, legacy
`DetectorRegistry` instantiation + `analyzeAll()`, `AsyncTestContext` static
accessor, SPI factory, `META-INF/services` registration, and dedicated tests.

- **`DaemonThreadHygieneDetector`** (`detectDaemonThreadHygiene`,
  `DAEMON_THREAD_HYGIENE`) — flags non-daemon `Thread` instances still alive
  at analyze time. Severity MEDIUM. Complements `ThreadLeakDetector`.
- **`NotifyWithoutMonitorDetector`** (`detectNotifyWithoutMonitor`,
  `NOTIFY_WITHOUT_MONITOR`) — samples `Thread.holdsLock(monitor)` when a
  notify attempt is declared; flags calls without the monitor held.
- **`SharedSecureRandomDetector`** (`detectSharedSecureRandom`,
  `SHARED_SECURE_RANDOM`) — flags `java.security.SecureRandom` shared across
  threads. Provider-dependent thread safety. Reports carry algorithm +
  provider names.
- **`WeakHashMapSharedDetector`** (`detectWeakHashMapShared`,
  `WEAK_HASH_MAP_SHARED`) — flags `WeakHashMap` / `IdentityHashMap` shared
  across threads. GC-driven removal and linear-probing-specific hazards
  beyond the regular `HashMap` family.
- **`JdbcConnectionSharedDetector`** (`detectJdbcConnectionShared`,
  `JDBC_CONNECTION_SHARED`) — flags `java.sql.Connection` / `Statement` /
  `PreparedStatement` / `ResultSet` shared across threads. JDBC spec doesn't
  require any to be thread-safe; most drivers aren't.

A sixth detector (`ThreadLocalRandomCachedDetector`) was prototyped but
removed: `ThreadLocalRandom.current()` is intentionally safe to share
because each thread reads its own seed slot.

**Total: 95 → 100 detectors across 12 → 13 phases.**

### Added — Diagnostics

- **`SiteCapture`** helper (`se.deversity.asynctest.diagnostics`) — captures
  the first non-framework stack frame for any detector access event via
  `StackWalker`. Reports now carry `Access sites:` blocks pointing at the
  user-code line that produced the issue. Canary: `SharedMessageDigestDetector`.

### Added — CI/CD-native fail gates (`se.deversity.asynctest.report`)

Three listener implementations make it straightforward to wire async-test into
CI pipelines and IDE tooling without writing custom code.

- **`JUnitXmlReportListener`** — accumulates detector findings during a test
  run and writes a JUnit-compatible XML report to
  `target/async-test-reports/TEST-AsyncTestConcurrencyReport.xml` (Maven) or
  `build/async-test-reports/…` (Gradle). GitHub Actions, Jenkins, and GitLab
  CI parse this file and surface each finding as a named test-case failure.
  Flushed automatically via a JVM shutdown hook, or immediately via `flush()`.
- **`StrictModeListener`** — converts any detector report into an immediate
  `AssertionError`. Register this in zero-tolerance pipelines where
  concurrency findings must always break the build.
- **`JsonReportListener`** — writes a structured JSON file
  (`async-test-report.json`) consumed by the IntelliJ IDEA plugin and
  dashboards.
- **`DetectorFinding`** — immutable value object shared by both report
  listeners.

See [CI_INTEGRATION.md](CI_INTEGRATION.md) for GitHub Actions, Jenkins, and
GitLab CI snippets.

### Added — Structured listener event: `onStructuredReport`

`AsyncTestListener` gains a new default method:

```java
default void onStructuredReport(String detectorName, IssueSeverity severity, String report) {}
```

`AsyncTestListenerRegistry.fireDetectorReport` now also parses severity from
the report text and fires `onStructuredReport` alongside the existing
`onDetectorReport`. Existing implementations that do not override the new
method receive a no-op default — **no migration required**.

### Added — IntelliJ IDEA plugin

A standalone Gradle module (`intellij-plugin/`) targeting IntelliJ IDEA
2024.1+:

- **async-test Findings tool window** — docked at the bottom panel; shows a
  severity-coloured table of findings (CRITICAL = red, HIGH = orange,
  MEDIUM = yellow, LOW = green).
- **Expandable detail pane** — click any row to see the full detector report.
- **Summary bar** — finding counts broken down by severity level.
- **Refresh action** — re-reads the JSON report file on demand after tests
  are re-run.
- **Settings panel** — Settings → Tools → async-test; configurable report
  file path for both Maven and Gradle outputs.

Build and install: `cd intellij-plugin && ./gradlew buildPlugin`, then
install from disk. See [intellij-plugin/README.md](../intellij-plugin/README.md).

### Changed

- **`AsyncTestListenerRegistry.fireDetectorReport`** now also parses
  `IssueSeverity` from the report text and calls
  `listener.onStructuredReport(detectorName, severity, report)` for every
  registered listener. The existing `onDetectorReport` call is unchanged.
- **`ConcurrencyRunner` workers — `latch.countDown()` is now guaranteed
  under every failure mode**. Previously an exception from
  `AsyncTestContext.install`, `uninstall`, or
  `phase1.livelock.captureSnapshot()` inside the worker's `finally` block
  would skip `countDown()`, causing the runner to block on
  `latch.await(roundTimeoutMs)` and surface a misleading "timed out —
  possible deadlock" report instead of the real cause. Each cleanup step
  is now independently guarded; `countDown()` is the last statement in
  the outermost finally.
- **License gating moved out of `ConcurrencyRunner.execute()`** into a new
  `LicenseGuard` class with a process-wide `ConcurrentHashMap` cache keyed
  on the resolved license-config fingerprint. The gate is now a
  `ConcurrentHashMap.get()` after the first call per JVM, not a fresh
  `LicenseGate` construction + `gate.check(...)` per test. "Zero-Config CI"
  announcement and "LICENSE GRANTED" message print once per JVM instead of
  once per test.
- **`SharedMessageDigestDetector.recordAccess` hot path** restructured with
  a double-check: cheap `ConcurrentHashMap.get()` first; only on miss does
  the `instanceof Cipher/Mac/Signature` chain and label-string construction
  run, inside the `computeIfAbsent` factory.
- **`AsyncTestListenerRegistry` javadoc** rewritten to lead with a "Lifetime
  warning" block making the JVM-wide static reality obvious, with two
  recommended scoped patterns shown before the legacy unscoped `register`.

### Fixed

- **Async-body failures no longer surface wrapped in `ExecutionException`**
  — `ConcurrencyRunner.unwrap()` now also strips `ExecutionException` so
  user assertions/exceptions from `CompletionStage` chains surface with the
  original type.

### Performance

- Hot-path detector `recordAccess` calls no longer allocate per-invocation
  when the detected instance is already registered (the common case).
  Targeted at the `@AIPerformance` constraint documented on
  `BenchmarkRecorder`; same pattern is the template for migrating the
  other detectors that call framework helpers on the hot path.

### Build / workflow

- **vibetags** bumped `0.8.0 → 0.9.5 → 0.9.7`. Three new annotation types
  applied across the codebase:
  - `@AIIdempotent` on operations that must remain side-effect-stable
    (`Registration.close`, `unregister`, `clearAll`,
    `AsyncTestContext.uninstall`, `LicenseGuard.check`, SPI
    `DetectorRegistry.analyzeAll`).
  - `@AIFeatureFlag` on runtime-flag-gated surfaces
    (`AsyncTestConfig.enableBenchmarking`, `AsyncTestConfig.licenseMockMode`,
    `BenchmarkRecorder` class).
  - `@AISecure` on security-critical code (`LicenseGuard` =
    authorization; `SharedSecureRandomDetector` = cryptography / RNG quality;
    `SharedMessageDigestDetector` = cryptography / hash integrity).
- **Demo-GIF workflow** (`.github/workflows/demo.yml`) switched from
  branch + `gh pr create` ceremony to a direct push to `main`. The
  default `GITHUB_TOKEN` cannot create PRs without explicit repo-setting
  authorisation; the workflow's `paths:` filter prevents recursion.
  Commit also carries `[skip ci]` as belt-and-suspenders.
- **README** gains a tokei lines-of-code badge.

### Originally drafted as 1.5.0 (2026-05-16, never released)

### Added

#### CI/CD-native fail gates (`se.deversity.asynctest.report`)

Three new listener implementations make it straightforward to wire async-test into CI pipelines
and IDE tooling without writing custom code.

- **`JUnitXmlReportListener`** — accumulates detector findings during a test run and writes a
  JUnit-compatible XML report to `target/async-test-reports/TEST-AsyncTestConcurrencyReport.xml`
  (Maven) or `build/async-test-reports/…` (Gradle). GitHub Actions, Jenkins, and GitLab CI
  parse this file and surface each finding as a named test-case failure in their dashboards.
  The report is flushed automatically via a JVM shutdown hook, or immediately via `flush()`.

- **`StrictModeListener`** — converts any detector report into an immediate `AssertionError`.
  Register this in zero-tolerance pipelines where concurrency findings must always break the build,
  not just log to stderr.

- **`JsonReportListener`** — writes a structured JSON file (`async-test-report.json`) containing
  detector name, `IssueSeverity` enum value, full report text, and a Unix timestamp for each
  finding. Consumed by the new IntelliJ IDEA plugin and any dashboard or alerting webhook that
  understands JSON.

- **`DetectorFinding`** — immutable value object shared by both report listeners. Captures
  detector name, severity (parsed from `IssueSeverity` emoji/keyword markers in the report text),
  full report, and timestamp.

See [CI_INTEGRATION.md](CI_INTEGRATION.md) for GitHub Actions, Jenkins, and GitLab CI snippets.

#### Structured listener event: `onStructuredReport` (v1.5.0)

`AsyncTestListener` gains a new default method:

```java
default void onStructuredReport(String detectorName, IssueSeverity severity, String report) {}
```

`AsyncTestListenerRegistry.fireDetectorReport` now also parses severity from the report text and
fires `onStructuredReport` alongside the existing `onDetectorReport`. Existing implementations
that do not override the new method receive a no-op default — **no migration required**.

#### IntelliJ IDEA plugin

A standalone Gradle module (`intellij-plugin/`) targeting IntelliJ IDEA 2024.1+:

- **async-test Findings tool window** — docked at the bottom panel; shows a severity-coloured
  table of findings (CRITICAL = red, HIGH = orange, MEDIUM = yellow, LOW = green).
- **Expandable detail pane** — click any row to see the full detector report.
- **Summary bar** — displays finding counts broken down by severity level.
- **Refresh action** — available in Tools menu and the tool window toolbar; re-reads the JSON
  report file on demand after tests are re-run.
- **Settings panel** — Settings → Tools → async-test; configurable report file path supporting
  both Maven and Gradle output directories.

Build and install: `cd intellij-plugin && ./gradlew buildPlugin`, then install from disk in
IntelliJ's Plugin settings. See [intellij-plugin/README.md](../intellij-plugin/README.md).

#### Documentation

- [CI_INTEGRATION.md](CI_INTEGRATION.md) — full setup guide with workflow snippets for GitHub
  Actions, Jenkins, and GitLab CI; covers all three listener types and combining strategies.
- [intellij-plugin/README.md](../intellij-plugin/README.md) — plugin installation, setup,
  tool window walkthrough, settings reference, and troubleshooting.

### Changed

- `AsyncTestListenerRegistry.fireDetectorReport` now also parses `IssueSeverity` from the report
  text and calls `listener.onStructuredReport(detectorName, severity, report)` for every
  registered listener. The existing `onDetectorReport` call is unchanged.

## [1.4.0] - 2026-05-15

### Added

#### Phase 1 & Phase 3 detectors now wired through `DetectorRegistry`

Phase 1 detectors were previously always-active via a direct `Phase1DetectorSet` hand-off
to `ConcurrencyRunner`. They are now also registered in `DetectorRegistry`, making them
subject to the same `AsyncTestConfig` flag and `excludes` opt-out mechanism as every other
detector. Phase 3 detectors existed as classes but had no registry wiring — they are now
fully integrated.

**Phase 1 (newly config-controlled):**
- **Deadlock detection** (`detectDeadlocks`) — circular lock chain detection with thread
  and lock ownership report; previously always-on, now opt-outable via `excludes`
- **Memory visibility** (`detectVisibility`) — tracks field values across invocations to
  detect missing `volatile` or synchronisation; now config-controlled
- **Livelock detection** (`detectLivelocks`) — recognises threads spinning without making
  forward progress; now config-controlled

**Phase 3 (newly wired):**
- **Race condition** (`detectRaceConditions`) — barrier-synchronised thread collisions that
  force concurrent field access and expose data races standard sequential tests miss
- **ThreadLocal leak** (`detectThreadLocalLeaks`) — detects `ThreadLocal` values set but
  never removed, causing stale values to propagate to the next task on a reused pooled thread
- **Busy waiting** (`detectBusyWaiting`) — detects spin-loops that consume CPU without
  yielding (`Thread.sleep`, `LockSupport.park`, or `Thread.yield`), degrading throughput and
  starving other threads on the carrier pool
- **Atomicity violation** (`detectAtomicityViolations`) — detects check-then-act sequences
  on shared state (null-check then write, read-then-increment, conditional update) that are
  not protected by a single atomic operation or lock, silently losing concurrent updates
- **Interrupt mishandling** (`detectInterruptMishandling`) — detects `InterruptedException`
  catches that neither rethrow nor call `Thread.currentThread().interrupt()`, permanently
  suppressing the cooperative-cancellation signal

#### Test coverage

Added 24 test files covering Phase 1 & Phase 3 detector classes that previously had no
dedicated tests: `DeadlockDetectorTest`, `LivelockDetectorTest`, `VisibilityMonitorTest`,
`RaceConditionDetectorTest`, `ThreadLocalMonitorTest`, `BusyWaitDetectorTest`,
`AtomicityValidatorTest`, `InterruptMonitorTest`, `FalseSharingDetectorTest`,
`ABAProblemDetectorTest`, `LockOrderValidatorTest`, `ConstructorSafetyValidatorTest`,
`MemoryOrderingMonitorTest`, `SynchronizerMonitorTest`, `ThreadPoolMonitorTest`,
`ReadWriteLockMonitorTest`, `PipelineMonitorTest`, `WakeupDetectorTest`,
`NotifyAllValidatorTest`, `LazyInitValidatorTest`, `FutureBlockingDetectorTest`,
`ExecutorDeadlockDetectorTest`, `LatchMisuseDetectorTest`, and `ThreadLocalMonitorTest`.

#### Examples

Added 15 new example projects demonstrating Phase 3 and Phase 2 detectors in realistic
service classes:

- `21-busy-wait` — `SpinPollingWorker` polling a queue without yield or sleep
- `22-atomicity-violation` — `HitCounterService` with an unsynchronised read-then-increment
- `23-thread-local-leak` — `RequestContextService` setting a `ThreadLocal` without cleanup
- `24-interrupt-mishandling` — `BackgroundWorker` swallowing `InterruptedException`
- `25-executor-deadlock` — `ReportGenerationService` submitting tasks that wait on each other
- `26-future-blocking` — `BatchProcessingService` blocking the submitter thread on `get()`
- `27-latch-misuse` — `ServiceInitializer` with a `CountDownLatch` never counted down
- `28-lazy-init` — `ConfigurationSingleton` with an unsynchronised null-guard
- `29-aba-problem` — `LockFreeStack` with a `compareAndSet` susceptible to ABA
- `30-false-sharing` — `PerformanceCounters` with adjacent fields sharing a cache line
- `31-lock-order-violation` — `FundsTransferService` locking two accounts in caller-defined order
- `32-rwlock-starvation` — `ReadHeavyCache` where writers starve behind a read flood

### Fixed

- `examples/06-deadlock` — transfer tasks now run on separate threads to actually trigger
  the circular lock chain the test is designed to detect
- `examples/28-lazy-init` — `SafeSingleton` extracted to a static nested class so
  `AsyncTest` can instantiate the outer test class without triggering the lazy-init race
  under construction
- `examples/21-busy-wait` — removed stray `diagnostics` import from `SpinPollingWorker`
  production source

### Maintenance

- Default `license.mock.mode=true` in the root Gradle build so the test suite runs locally
  without a license key (CI behaviour unchanged)
- Bump `step-security/harden-runner` 2.19.1 → 2.19.3
- Bump `actions/dependency-review-action` 4.9.0 → 5.0.0
- Bump `sigstore/cosign-installer` 4.1.1 → 4.1.2

## [1.3.0] - 2026-05-08

### Added

- **VibeTags 0.8.0 integration** — AI guardrail annotations declared in `CLAUDE.md`
  cover locked files, contextual instructions, audit requirements, ignored elements,
  core elements, performance constraints, contract signatures, and per-detector
  test-driven coverage requirements.

#### Phase 12: Operational & Hygiene Concurrency Issues
- **Interrupt Swallowing** (`detectInterruptSwallowing`) — detects `catch (InterruptedException)`
  blocks that neither rethrow the exception nor call `Thread.currentThread().interrupt()`,
  permanently suppressing the cooperative-cancellation signal and preventing executors and
  blocking operations from observing shutdown requests.
- **MDC Context Leak** (`detectMdcContextLeak`) — detects SLF4J MDC entries that are not
  cleared at task end, causing key/value leakage to the next task run on a reused pooled
  thread (wrong request-ID, user, or trace-ID in logs).
- **System Property Mutation** (`detectSystemPropertyMutation`) — detects concurrent
  `System.setProperty()` or `clearProperty()` calls during the test run, which introduce
  non-deterministic configuration and test pollution that survives to subsequent test methods.
- **Future Ignored** (`detectFutureIgnored`) — detects `Future` / `CompletableFuture` instances
  returned from `submit()` that are never inspected via `get()`, `isDone()`, `isCancelled()`, or
  `cancel()`, causing exceptions from failed tasks to be silently discarded.
- **Explicit GC** (`detectExplicitGc`) — detects `System.gc()` or `Runtime.gc()` invocations
  during concurrent execution, which trigger unpredictable stop-the-world pauses that corrupt
  latency measurements and concurrency-timing tests.
- **Deprecated Thread API** (`detectDeprecatedThreadApi`) — detects calls to `Thread.stop()`,
  `Thread.suspend()`, `Thread.resume()`, `Thread.destroy()`, and `Thread.countStackFrames()`,
  which are unsafe (`stop()` releases all monitors, breaking invariants; `suspend/resume` are
  inherently deadlock-prone) and were removed or made no-ops in Java 20+.
- **Shared XML Parser** (`detectSharedXmlParser`) — detects `DocumentBuilder`, `SAXParser`,
  `Transformer`, and `XPath` instances accessed concurrently from multiple threads; all are
  not thread-safe and produce corrupted parse results or `ConcurrentModificationException`s
  under concurrent use.
- **Boxed Primitive Lock** (`detectBoxedPrimitiveLock`) — detects `synchronized` blocks that
  lock on cached boxed primitives (`Integer`/`Long` in range −128..127, `Boolean.TRUE/FALSE`,
  interned `String` literals), which are JVM-global shared instances causing unexpected
  contention with unrelated code using the same value as a lock.
- **Shared TimeZone** (`detectSharedTimeZone`) — detects `TimeZone` instances whose mutable
  state (`setRawOffset`, `setID`) is modified from multiple threads, silently producing wrong
  date/time arithmetic.
- **Uncaught Exception Handler** (`detectUncaughtExceptionHandler`) — detects threads started
  without a custom `UncaughtExceptionHandler` that subsequently throw, causing the exception
  to be silently discarded from the submitter's perspective (only printed to stderr via the
  default thread-group handler).

### Changed

- **Detector error messages** restructured to a consistent **what / why / fix** layout
  across all detector reports, making issues easier to triage without cross-referencing
  the docs.

### Fixed

- Downgrade `maven-source-plugin` from 3.4.0 to 3.3.1 to restore source-jar generation
  during `test-compile` in the fuzzing workflow.
- Align `pom.xml` and `build.gradle.kts` versions across all examples and the
  `load-tests` subproject (including `load-tests.yml`) so consumer projects resolve
  the matching published artifact.

### Performance

Despite shipping 10 additional Phase 12 detectors, 1.3.0 measurably outperforms
the 0.7.0 and 0.8.0 baselines on the two metrics that matter for users:
**detector-on CPU overhead** and **peak heap overhead**. The no-detector path
is unchanged within noise (see `load-tests/results/_plots/throughput-vs-threads.png`),
so these wins apply to anyone who runs `@AsyncTest` with `detectAll = true`
(the default).

Full sweep on JDK 21.0.9 / Windows 11 / 16 CPUs, JMH 1.37 (3 warmup + 5 measure
iterations); raw CSV/JSON in `load-tests/results/1.3.0/`.

#### Detector overhead — up to ~25% faster at 8 threads

![Framework & detector overhead by release](../load-tests/results/_plots/detector-overhead-by-release.png)

| benchmark | 0.7.0 ms/op | 0.8.0 ms/op | **1.3.0 ms/op** | Δ vs 0.8.0 |
|---|---:|---:|---:|---:|
| `detectorOverhead_t2_allDetectors` | 123.1 | 123.4 | **108.8** | −12% |
| `detectorOverhead_t4_allDetectors` | 137.8 | 140.9 | **116.4** | −17% |
| `detectorOverhead_t8_allDetectors` | 161.9 | 164.6 | **129.8** | −21% |

The all-detectors path got noticeably faster at higher thread counts even
though Phase 11 and Phase 12 added 15 new detectors since 0.8.0.

#### Memory — ~45% lower peak heap at 500 invocations

![Detector memory overhead vs invocations](../load-tests/results/_plots/memory-overhead-vs-invocations.png)

| invocations (threads=4) | 0.7.0 overhead MB | 0.8.0 overhead MB | **1.3.0 overhead MB** |
|---:|---:|---:|---:|
| 10  | 0.5  | 0.8  | **0.7** |
| 100 | 13.9 | 15.0 | **12.0** |
| 500 | 56.9 | 56.0 | **30.8** |

Peak-heap overhead vs the no-detector run grows much more slowly with invocation
count in 1.3.0 — about 45% lower at 500 invocations than either prior baseline.

## [0.9.0] - 2026-05-06

### Changed

- **BREAKING**: Java package renamed from `com.github.asynctest` to `se.deversity.async-test-lib`. Consumers must update all `import` statements. Maven coordinates (`se.deversity.async-test-lib:async-test-lib`) are unchanged.
  - Note: benchmark baselines stored under `load-tests/results/0.7.0/` and `load-tests/results/0.8.0/` reference the old package name in JMH output — this is expected and those files are left as historical data.

### Added

#### Phase 11: Thread-Safety of Additional Types & Patterns
- **Shared Matcher** (`detectSharedMatcher`) — detects `java.util.regex.Matcher` instances
  accessed concurrently from multiple threads. `Pattern` is thread-safe but `Matcher` holds
  mutable per-match state (position, group offsets, last-append position); concurrent use
  produces incorrect matches or `StringIndexOutOfBoundsException`. Fix: call
  `pattern.matcher(input)` inside each thread rather than sharing one `Matcher`.
- **Shared DecimalFormat** (`detectSharedDecimalFormat`) — detects `java.text.DecimalFormat`
  and `java.text.NumberFormat` instances accessed concurrently. Concurrent `format()` /
  `parse()` calls corrupt internal multiplier and grouping state, producing garbled output
  without any exception — the numeric-formatting analogue of `SimpleDateFormat` misuse.
  Fix: `ThreadLocal<DecimalFormat>` or create a new instance per call.
- **Weak Reference Race** (`detectWeakReferenceRace`) — detects two failure modes around
  `WeakReference` / `SoftReference`: (1) `get()` result used without a null check
  (`ERROR`) — the referent may be collected at any time, including between the
  `get()` call and the first dereference; (2) referent collected mid-test (`WARN`) — the
  same reference returned non-null from some threads and null from others, revealing code
  paths that do not handle null on every branch.
- **Stateful Lambda** (`detectStatefulLambda`) — detects `Runnable` / `Callable` / lambda
  instances that capture mutable containers (e.g. `int[]`, `Object[]`, wrapper objects) and
  are executed concurrently from multiple threads while mutating those captures. The JVM
  enforces *effectively final* for captured variables, but captured *containers* are mutable —
  a common, hard-to-spot data race. Fix: `AtomicInteger` / `LongAdder`, or create a new
  lambda instance per task.
- **Shared MessageDigest** (`detectSharedMessageDigest`) — detects `java.security.MessageDigest`
  instances accessed concurrently. `MessageDigest` is not thread-safe: every `update()` and
  `digest()` call mutates internal digest state (running hash buffer, byte count, padding).
  Concurrent access silently corrupts the hash without throwing any exception — one of the
  hardest concurrency bugs to diagnose in production. Fix: `MessageDigest.getInstance()` per
  thread or `ThreadLocal<MessageDigest>`.

## [0.8.0] - 2026-05-02

### Added

#### Phase 8: Lifecycle & Structural Correctness
- **Executor Shutdown** (`detectExecutorShutdown`) — detects `ExecutorService` instances
  that have tasks submitted but are never shut down (thread leak), or are shut down without
  a subsequent `awaitTermination()` call (in-flight tasks silently abandoned)
- **Mutable Map Key** (`detectMutableMapKeys`) — detects objects used as `HashMap` /
  `HashSet` keys that are mutated after insertion; mutation changes the hash bucket,
  silently breaking all future lookups and removes
- **Nested Monitor Lockout** (`detectNestedMonitorLockout`) — detects threads that attempt
  a blocking operation (`wait()`, `Future.get()`, `Lock.lock()`) while already holding a
  monitor on a *different* object, a reliable path to deadlock
- **Lock Downgrade** (`detectLockDowngrade`) — detects illegal read-to-write upgrade
  attempts on `ReentrantReadWriteLock`; the JDK does not support upgrades and the attempt
  deadlocks immediately
- **InheritableThreadLocal Misuse** (`detectInheritableThreadLocalMisuse`) — detects
  `InheritableThreadLocal` values accessed from thread-pool threads; the value is inherited
  at thread-creation time rather than task-submission time, causing stale or cross-task
  context contamination

#### Phase 9: Repository & Environment State
- **Uncommitted Changes** (`detectUncommittedChanges`) — detects untracked or uncommitted
  Git files that may affect test reproducibility; reports a low-severity issue if the
  repository is not in a clean state (requires `git` to be available in the PATH)

#### Phase 10: API Traps & Subtle Concurrency Bugs
- **ThreadLocal Contamination** (`detectThreadLocalContamination`) — detects `ThreadLocal`
  values set in one task that are read by the next task on the same pooled thread without
  an intervening `remove()` or `set()`; common source of stale MDC loggers and security
  contexts in servlet/Spring applications
- **Atomic Non-Atomic Update** (`detectAtomicNonAtomicUpdates`) — detects `get()` followed
  by `set()` on `AtomicInteger` / `AtomicLong` / `AtomicReference` without
  `compareAndSet()`; the data structure guarantees per-operation atomicity but a
  read-modify-write without CAS silently loses concurrent updates
- **Synchronized Collection Iteration** (`detectSynchronizedCollectionIteration`) —
  detects `Collections.synchronizedList` / `synchronizedMap` / `synchronizedSet` wrappers
  iterated without holding the wrapper's intrinsic lock; the Javadoc explicitly requires
  `synchronized(list) { iterator }` but the compiler never enforces it
- **Shared Formatter** (`detectSharedFormatter`) — detects `java.util.Formatter`,
  `PrintWriter`, and `PrintStream` (including `System.out` / `System.err`) accessed from
  multiple threads without external synchronization
- **ConcurrentMap Compute Recursion** (`detectConcurrentMapComputeRecursion`) — detects
  recursive `computeIfAbsent` / `compute` / `merge` calls on the same `ConcurrentHashMap`
  key from the same thread; causes an infinite loop on Java 8 and
  `IllegalStateException` on Java 9+
- **Synchronized on Literal** (`detectSynchronizedOnLiteral`) — detects `synchronized`
  blocks on interned `String` literals or JVM-cached `Integer` / `Long` values
  (range [-128, 127]); those monitors are shared JVM-wide, silently coupling unrelated
  classes through a single monitor
- **Public Lock Exposure** (`detectPublicLockExposure`) — detects `synchronized(this)` on
  objects that are publicly accessible; external callers can acquire the same lock,
  causing unexpected deadlock or starvation
- **ForkJoinTask Blocking** (`detectForkJoinTaskBlocking`) — detects blocking calls
  (`Thread.sleep`, `Object.wait`, `Future.get`, blocking I/O) inside a `ForkJoinTask`
  body; blocks a carrier thread and starves the bounded pool for all other tasks
- **Optimistic Read Validation** (`detectOptimisticReadValidation`) — detects
  `StampedLock.tryOptimisticRead()` data used without calling `validate(stamp)`, or data
  continued to be used after a failed validation, producing silent torn-snapshot corruption
- **CompletableFuture Common-Pool Blocking** (`detectCFCommonPoolBlocking`) — detects
  blocking operations inside `CompletableFuture` stages submitted to the common
  `ForkJoinPool` (i.e. created without a custom `Executor`); starves the pool for parallel
  streams and all other JVM callers

#### Documentation & examples
- CLAUDE.md updated with Phase 8, Phase 9, and Phase 10 detector descriptions

#### Phase 2: Additional Concurrency Detectors
- **Lock Contention** (`detectLockContention`) — detects monitors where more than 20% of
  acquire attempts are blocked (or ≥5 contention events), flagging hot-lock hotspots that
  degrade throughput and scalability under concurrent load
- **Synchronized on Non-Final Field** (`detectSynchronizedNonFinal`) — detects the
  anti-pattern of locking on a field that is not declared `final`; if the reference is
  reassigned between invocations, two threads may synchronize on *different* objects,
  silently breaking mutual exclusion
- **Missed Signal** (`detectMissedSignals`) — detects `notify()` / `notifyAll()` calls
  made when no thread is currently waiting on the condition; the signal is silently
  discarded, causing threads that later call `wait()` to block indefinitely
- **Lazy Initialization Race** (`detectLazyInitRace`) — detects fields that are initialized
  by multiple concurrent threads because the null-guard is unsynchronized or the field is
  not `volatile`; also flags non-volatile fields where several threads simultaneously
  observe `null`, a visibility risk even when only one initialization occurs

#### Documentation & examples
- New example project `05-lock-contention` demonstrating coarse-grained lock contention
  on `RequestCounterService` and the LockContentionDetector hotspot report

## [0.7.0] - 2026-04-17

### Added

#### Phase 6: Virtual Thread Concurrency (Java 21+)
- **Structured Concurrency Misuse** (`detectStructuredConcurrencyIssues`) — detects unclosed
  `StructuredTaskScope`, subtask results accessed before `join()`, scopes closed without
  `join()`, and empty scopes with no subtasks forked
- **Virtual Thread Context Leaks** (`detectVirtualThreadContextLeaks`) — detects `ThreadLocal`
  values set in virtual threads but never removed, `InheritableThreadLocal` misuse inside
  virtual threads, and excessive per-thread `ThreadLocal` counts (prefer `ScopedValue`)
- **ScopedValue Misuse** (`detectScopedValueMisuse`) — detects `ScopedValue.get()` calls
  outside an active binding, unintentional re-binding in nested scopes, and excessive
  simultaneous binding counts
- **Virtual Thread CPU-Bound Tasks** (`detectVirtualThreadCpuBoundTasks`) — detects
  CPU-intensive tasks running on virtual threads without yielding beyond a configurable
  threshold (default 50 ms); monopolising a carrier thread negates virtual-thread scalability
- **Virtual Thread Carrier Exhaustion** (`detectVirtualThreadCarrierExhaustion`) — detects
  scenarios where the count of concurrently blocked virtual threads approaches or exceeds
  the available carrier platform threads, causing scheduler starvation

#### Phase 7: High-Level Concurrency Patterns
- **HTTP Client Concurrency Issues** (`detectHttpClientIssues`) — detects unclosed HTTP
  responses, connection pool exhaustion, and requests initiated but never completed
- **Stream Closing** (`detectStreamClosing`) — detects `InputStream`/`OutputStream`/
  `Reader`/`Writer` instances opened but never closed in concurrent code
- **Cache Concurrency** (`detectCacheConcurrency`) — detects `HashMap`/`LinkedHashMap`
  used as a cache without synchronisation and concurrent read/write races
- **CompletableFuture Chain Issues** (`detectCompletableFutureChainIssues`) — detects
  missing exception handlers, unjoined futures, and improper chain construction

#### Documentation & examples
- New example project `04-virtual-thread-context-leak` demonstrating virtual thread
  context leak detection with a `RequestScopedService`
- Extended consumer-fixture with Phase 6 and Phase 7 usage examples
- README Phase 6 and Phase 7 deep-dive sections with usage patterns and fix guidance

### Maintenance
- Bump `step-security/harden-runner` 2.17.0 → 2.18.0
- Bump `github/codeql-action` 4.35.1 → 4.35.2
- Bump `gradle/actions` 4 → 6
- Bump `org.sonatype.central:central-publishing-maven-plugin` to 0.10.0

## [0.6.2] - 2026-04-13

### Fixed
- Jazzer fuzzing CI: added `repo.maven.apache.org:443` to the harden-runner egress allow-list so Maven can resolve plugins (e.g. `maven-source-plugin`) during `test-compile`.

## [0.5.1] - 2026-04-12

### Fixed
- Re-release of 0.5.0 after initial deployment to Maven Central failed due to a duplicate component conflict.

## [0.5.0] - 2026-04-12

First public release on Maven Central.

### Added

#### Core framework
- `@AsyncTest` annotation — drop-in replacement for `@Test` that runs the test body
  concurrently across a configurable number of threads and invocation rounds
- `@BeforeEachInvocation` / `@AfterEachInvocation` lifecycle hooks that fire once per
  invocation round (complementing JUnit's `@BeforeEach` / `@AfterEach`)
- `AsyncTestContext` — thread-local access to per-test runtime state and detector instances
- Barrier synchronisation via `CyclicBarrier` to maximise thread collision probability
- Virtual thread support (`useVirtualThreads = true`) with stress modes `LOW`, `MEDIUM`,
  `HIGH`, and `EXTREME` (up to 100 000 concurrent virtual threads)
- Configurable timeout per test (`timeoutMs`)
- Benchmarking mode with regression threshold and fail-on-regression flag

#### Phase 1 detectors (always-on)
- **Deadlock detection** — identifies circular lock chains and reports which threads are
  waiting for which locks
- **Memory visibility** — tracks field values across invocations to detect missing
  `volatile` / synchronisation
- **Race condition forcing** — barrier-synchronised thread collisions expose data races
  that standard sequential tests miss
- **Livelock detection** — recognises threads spinning without making progress
- **Starvation detection** — flags threads that are consistently scheduled last

#### Phase 2 detectors (opt-in)
- False sharing (`detectFalseSharing`)
- ABA problem in lock-free code (`detectABAProblem`)
- Lock order validation (`validateLockOrder`)
- Constructor safety / early publication (`validateConstructorSafety`)
- Memory ordering violations (`detectMemoryOrderingViolations`)
- Synchroniser monitoring — `CountDownLatch`, `CyclicBarrier`, `Semaphore`
  (`monitorSynchronizers`)
- Thread pool saturation and queue exhaustion (`monitorThreadPool`)
- Read/write lock fairness (`monitorReadWriteLockFairness`)
- Async pipeline monitoring (`monitorAsyncPipeline`)
- Spurious wakeup / lost notification detection (`detectWakeupIssues`)

#### Phase 3 detectors (opt-in)
- `CompletableFuture` completion leak detection (`detectCompletableFutureCompletionLeaks`)
- Thread pool deadlock detection (`detectThreadPoolDeadlocks`)
- Thread leak detection (`detectThreadLeaks`)
- Sleep-in-lock detection (`detectSleepInLock`)
- Unbounded queue detection (`detectUnboundedQueue`)
- Thread starvation (`detectThreadStarvation`)
- Phaser misuse (`monitorPhaser`)
- Wait-without-timeout detection (`monitorWaitTimeout`)

#### Convenience
- `detectAll = true` — enables all Phase 1, 2 and 3 detectors in one flag
- `excludes` — selectively disable individual detector types when using `detectAll`

#### Build & distribution
- Maven and Gradle (Kotlin DSL) build support
- Published to Maven Central
- Sources JAR, Javadoc JAR, and CycloneDX SBOM generated on every release
- Artifacts signed with GPG and cosign (keyless OIDC) on every release
- OpenSSF Scorecard integration
- Codecov coverage reporting

### Examples
- `01-completablefuture-exception-handling` — demonstrates unhandled exceptions in async
  chains that standard tests miss
- `02-visibility-volatile-flag` — demonstrates memory visibility bugs caused by a missing
  `volatile` keyword

[1.6.0]: https://github.com/PIsberg/async-test-lib/releases/tag/v1.6.0
[1.5.0]: https://github.com/PIsberg/async-test-lib/releases/tag/v1.5.0
[1.4.0]: https://github.com/PIsberg/async-test-lib/releases/tag/v1.4.0
[1.3.0]: https://github.com/PIsberg/async-test-lib/releases/tag/v1.3.0
[0.8.0]: https://github.com/PIsberg/async-test-lib/releases/tag/v0.8.0
[0.7.0]: https://github.com/PIsberg/async-test-lib/releases/tag/v0.7.0
[0.6.2]: https://github.com/PIsberg/async-test-lib/releases/tag/v0.6.2
[0.5.1]: https://github.com/PIsberg/async-test-lib/releases/tag/v0.5.1
[0.5.0]: https://github.com/PIsberg/async-test-lib/releases/tag/v0.5.0
