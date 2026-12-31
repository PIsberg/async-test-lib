# History-based (linearizability) checking: design note

Issue: #924. Status: experimental prototype in `OperationHistory` and `SequentialSpec`, 2026-10-06;
failures reported as their shortest impossible prefix since 2026-10-17.

## The gap

The 179 detectors recognise known race shapes: a shared `SimpleDateFormat`, a check-then-act on a
`ConcurrentMap`, a lock taken in two orders. A data structure that returns a wrong answer without
matching any of those shapes passes. A concurrent counter whose increment is a read followed by a
write can hand two threads the same value, and unless the test author asserts on that exact
outcome, nothing in the run notices.

History-based checking asks a question that does not depend on knowing the bug's shape: can the
results the workers saw be explained by *some* order of their operations, one at a time, that
respects real time? If an operation finished before another started, it must come first. If no
such order exists, the object is not linearizable, and the history is the counterexample.

On the JVM the established tool is Lincheck, which is Kotlin-first and runs its own scenarios. This
note is about offering the check inside a plain `@AsyncTest`, where the runner already produces
the contention.

## What a test writes

```java
private static final OperationHistory<AtomicInteger> HISTORY = OperationHistory.of(AtomicInteger::new);

@AsyncTest(threads = 3, invocations = 200)
void increments() {
    AtomicInteger counter = HISTORY.subject();      // one fresh counter per round
    for (int i = 0; i < 2; i++) {
        HISTORY.call("increment", null, counter::incrementAndGet);
    }
}

@AfterAll
static void everyRoundIsLinearizable() {
    HISTORY.assertLinearizable(SequentialSpec.of(
            () -> new int[1],                       // the model's initial state
            state -> state.clone(),                 // a copy, so the search can backtrack
            (state, op, arg) -> ++state[0]));       // the operation applied sequentially
}
```

- **Recording.** `call(operation, argument, action)` takes a ticket from one global sequence before
  the action runs (the invocation) and another after it returns (the response), and stores the
  operation, the argument, the result and the calling thread under the current round. A shared
  `AtomicLong` gives a total order that is consistent with real time: if A's response ticket is
  lower than B's invocation ticket, A returned before B was called.
- **Rounds.** Each round is checked on its own, against a fresh model. Histories that span rounds
  would be long, and a round's subject is the unit the runner makes collide. `subject()` returns
  one instance per round, created on first use from the supplier. The round is the one the runner
  opens before it starts the round's workers (`AsyncTestContext.Round`, internal), compared by
  identity, so round 1 of one run is never round 1 of another.
- **The model.** `SequentialSpec<M>` gives an initial state, a copy of a state and the sequential
  effect of one operation (which may mutate the copy and returns the expected result). Results are
  compared with `Objects.equals`, unless the spec overrides `accepts`, which may take more than one
  result (#1737). A call that threw has no result, so it goes through `apply`.

## The checker

Wing and Gong's search, with the usual memoisation:

1. Among the operations not yet placed, a candidate is one whose invocation comes before every
   unplaced operation's response: nothing that had already returned when it was called is still
   waiting to be placed.
2. Apply the candidate to a copy of the model state. If the model's result equals the recorded one,
   place it and recurse; otherwise try the next candidate.
3. Success when every completed operation is placed. An operation whose action threw has no
   response; it may be placed anywhere after its invocation, or left out, which is the standard
   treatment of a pending call.
4. A (placed set, model state) pair already proven to fail is not explored again. This needs the
   model state to implement `equals` and `hashCode`; arrays are compared by content.

The general problem is NP-complete, so two bounds keep it honest rather than slow:

- **History size.** One search takes at most 64 operations, and a whole-history check of a round
  that recorded more fails with a message saying to partition it. Three threads with ten operations
  each is 30. The search's speed on such histories has not been measured separately;
  `LinearizabilityE2eTest`'s 30 rounds of six operations each, engine included, run in about a
  second. A round may record up to 1,024 operations (`call` refuses the next) for a partitioned
  check, below.
- **Search budget.** At most one million states per round. A round whose search exhausts the budget
  is reported as undecided and fails the assertion: a check that could not decide never passes.

## Partitions: one search per independent object (#933)

Linearizability is local (Herlihy and Wing, 1990): a history of independent objects is
linearizable exactly when each object's own sub-history is. So
`assertLinearizable(spec, partition)` groups a round's operations by `partition.keyOf(operation,
argument)`, typically the key of a map, and searches each group on its own against a fresh model of
one partition. The 64-operation bound then applies per partition, not per round:
`LinearizabilityPartitionTest` checks four threads making 30 increments each across four keys of a
`ConcurrentHashMap`, 120 operations a round, which a whole-history check refuses. Independence is the
caller's claim; an operation that touches several partitions, such as a map's `size()`, cannot be
checked this way. A failure names the partition (`Round 1, partition 7, is not linearizable`) and
lists only its operations.

## Drawn scenarios: name the operations, not the order (#935)

`operation(name, argument, action)` declares what a worker may do, and `generate(n)` in the body
draws `n` of them for this worker and records each as `call` would. Each worker of each round draws
from its own `SplittableRandom`, seeded by the round's replay seed, the round number and the
worker's slot, so the scenario differs between workers and rounds but a pasted
`@AsyncTest(replaySeed = ...)` replays it. `LinearizabilityScenarioTest` checks both: the same seed
draws the same 12 per-worker sequences, another seed draws others, and dropping the worker slot from
the seed (workers sharing one stream) turns that test red. In both directions, a drawn mix of
`increment` and `get` on an `AtomicInteger` stays linearizable over 10 rounds, and the same mix on a
counter that reads, sleeps 1 ms and writes fails, with no interleaving scripted by the test. Unlike
Lincheck, the runner does not enumerate scenarios; it draws per round. A failing drawn round is
shrunk by re-running it, below.

## Reporting through the run (#934)

`verifiedAgainst(spec)`, or `verifiedAgainst(spec, partition)`, installs the check on the history
instead of leaving it to an `@AfterAll` assertion. The first call in a run registers the history
with that run's `AsyncTestContext`, and at analysis, with the detectors, each round of the run is
checked; a round with no linearization becomes a finding named `Linearizability`, severity HIGH.
It reaches the console report, every listener and `AsyncFindings`, and the `failOn` gate.
`DetectorTrust` grades the name FACT, since a history no order explains is a proof over what the
workers observed, so `minTrust = FACT` still gates on it. `LinearizabilityReportingTest` runs both
directions: the read-then-write counter is reported and fails `failOn = HIGH` with `minTrust =
FACT`, an `AtomicInteger` stays silent under the same gate, and an unverified history reports
nothing; skipping the run checks at analysis turns two of its five tests red.

## The report

On failure, `assertLinearizable` throws an `AssertionError` for the first round with no
linearization, listing that round's operations in invocation order:

```
Round 17 is not linearizable: no order of its 6 operations that respects real time gives the
results the workers saw.
  [async-test-worker-0] increment() -> 1   (invoked #1031, returned #1036)
  [async-test-worker-1] increment() -> 1   (invoked #1032, returned #1035)
  ...
```

The tickets show which operations overlapped, so the reader can see why the two results of 1
cannot both be right: the two increments overlapped, and any order of them returns 1 then 2.

### The shortest prefix (2026-10-17)

A round of 30 operations whose third response is already impossible used to be reported as all 30.
Linearizability is prefix-closed: every prefix of a linearizable history is linearizable. So the
history cut at a response ticket, keeping every operation invoked before the cut and turning those
that had not returned by then pending, is a history the workers really observed, and if it has no
linearization it is a counterexample on its own. Only a response can make a history impossible (a
call still running may be left out), so `LinearizabilityChecker.shortestViolatingCut` binary-searches
the response tickets for the earliest cut whose prefix the search proves impossible: at most
log2(64) + 1 = 7 more searches, each under the same budget. A prefix whose search runs out of budget
counts as not proven, so the cut reported is always one the search proved. The report then lists
only that prefix and names the response that ended it:

```
Round 1 is not linearizable: no order of its 6 operations that respects real time gives the
results the workers saw. The shortest prefix with no such order holds 3 of its 6 operations and
ends at #6, when [async-test-worker-0] increment() returned 2; the operations after it are left out:
  [async-test-worker-0] increment() -> 1   (invoked #1, returned #2)
  [async-test-worker-0] increment() -> 2   (invoked #3, returned #4)
  [async-test-worker-0] increment() -> 2   (invoked #5, returned #6)
```

An operation invoked before the cut that returned after it is listed with `after the cut, so still
running at it`. Cutting is the one reduction that is sound without re-running anything: dropping an
operation from the middle can make a linearizable history look impossible (a `get() -> 1` without
the increment before it), so the report never does that. `LinearizabilityShrinkTest` covers both
directions: the cut is the first response no order explains, a call still running at the cut is
pending, a linearizable history has no cut, and the report lists 3 of a 6-operation round. Making
the search keep the longest violating prefix instead turns three of its five tests red.

## Both directions (invariant 10)

`LinearizabilityCheckerTest` checks the search on hand-built histories (a sequential history
passes, a stale read after a completed write fails, a pending call can be placed or dropped, an
exhausted budget answers undecided rather than linearizable, more than 64 operations are refused),
and `LinearizabilityE2eTest` runs real `@AsyncTest` rounds:
`AtomicInteger.incrementAndGet` and `ConcurrentLinkedQueue` stay linearizable, and a counter whose
increment is a read, a `rendezvous()`, then a write fails on the first round, deterministically,
because the rendezvous makes every worker read the same value. Verified the gates can fail: letting
the search ignore real-time order turns three checker tests red, and handing every round the same
subject turns the atomic-counter case red ("Round 2 is not linearizable").

## Corpus pairs (#932)

`corpus-eval`'s `LinearizabilityLibraryPairsTest` runs the check on the corpus's own library
dependencies, both directions, whole history and key by key. The correct twins are Guava's
`AtomicLongMap` under drawn scenarios, reported through the run, and stay silent. The broken twins
are the read-modify-write users write over commons-lang3's `MutableInt` (`getValue()` then
`setValue(read + 1)`), alone and inside a `ConcurrentHashMap`, and are reported as not linearizable,
not merely as over the size bound. Each was run 3 times pinned to 2 CPUs and 3 times on 16.

## Two library defects no detector sees (#1718)

In both, every single access is legal and only the order of whole operations is wrong. Both were
first found by a hand-written check.

- **MyBatis 3.6.0:** a session reads a row, another session writes it and commits, and then the first
  session commits. Its commit puts the old row into the second-level cache, and later sessions read it.
- **nimbus-jose-jwt 10.11:** a lookup waits behind a fetch that began before a key was published, and
  takes that fetch's answer as its own. This may be by design.

Measured 2026-12-03, JDK 27, no agent, 20 runs per cell. "Forced" makes the bad timing happen;
"free" leaves it to chance. Each number is how many runs were reported as not linearizable.

| Case | Forced, 16 cores | Forced, 2 cores | Free, 16 cores | Free, 2 cores |
|---|---|---|---|---|
| MyBatis, cache on | 20 | 20 | 20 | 20 |
| MyBatis, cache off | 0 | 0 | 0 | 0 |
| nimbus, cache on | 20 | 20 | 3 | 0 |
| nimbus, cache off | 0 | 0 | 0 | 0 |

So both fit `OperationHistory` as it is. The free MyBatis rounds hold 30 operations, under the 64 one
search takes, and a fresh database per round costs a few milliseconds. The nimbus row shows the limit
named below: the check cannot make a narrow race happen. `corpus-eval`'s
`LinearizabilityLibraryDefectTest` pins the four forced cases.

## Ready-made specs (#1719)

`SequentialSpec.latestWrite` covers caches and shared loaders, and `SequentialSpec.loans` covers
pools; [ASYNC_ASSERT.md](../ASYNC_ASSERT.md#ready-made-specs-1151) says how to use them. The loader
rule is the cache rule: a waiter that takes an older fetch is a read that misses a finished write.
`loans` needed `accepts`, since any idle item is a right answer to a `borrow`.

There is no spec for the size of a cache. A cache may be over its limit for a moment, so the rule
holds only once the workers are done, where one assertion checks it.

`LinearizabilityReadyMadeSpecTest` runs each spec both ways on a small cache, loader and pool. On
real libraries, MyBatis and nimbus above use `latestWrite`. JsonPath 3.0.0's `LRUCache(8)` went
over its limit in 20 of 20 runs within 1 round on 16 cores, and in 20 of 20 within 10 rounds on 2
(2026-12-03, JDK 27, no agent, 6 threads, 50 lookups each); `CacheLimitLibraryDefectTest` pins it. For
pools, `ConnectionPoolLoansTest` runs the rules on two real ones (#1744), fed the database session
behind the wrapper, since both hand out a new wrapper per borrow. Six threads close one handle at once, then
borrow. HikariCP 7.1.0 passes `loans(6)`, and the same history fails `loans(5)`, so the rule did look.
Agroal 3.3 then lends connections that are already closed: 28 to 131 in each of 16 runs of 150 rounds that hit
the race (2026-12-19, JDK 21, 16 cores). `loans` has nothing to say about those, and no run lent one session
twice, so there `cleanLoans` catches it, with "clean" meaning that the connection works. No pool that lends one
item twice has turned up in a real library, so that half of `loans` still has only the small broken pool. Which rule
catches which hunt finding is counted in [async-findings-attribution.md](async-findings-attribution.md).

`SequentialSpec.cleanLoans(limit)` (#1941) adds to `loans` that every item lent is clean. The
model cannot look at an item, and by check time the item has moved on, so the test probes it inside
the recorded `borrow` and returns `new Lent(item, clean)`. For connection pools one probe covered
both hunt defects: whether the balances add up as seen through the borrowed connection. Vibur DBCP
lends the debit of an abandoned transfer still open, Agroal has committed it, and HikariCP has
rolled it back. `ConnectionPoolLibraryDefectTest` reports the first two and passes the third;
`LinearizabilityReadyMadeSpecTest` runs a pool that lends what the last borrower left beside one that
wipes it, and with the clean flag ignored 2 of its cases fail.

`SequentialSpec.winners(limit)` (#1940) covers a claim: at most `limit` callers hold one key at
once. Six hunt defects (Commons JCS, JGit, SOFAJRaft RheaKV, Artemis, RDF4J, Spring Security) each
kept a per-key win count by hand. A loss is always accepted, so the rule is the safety half only,
and a spuriously failing `tryLock` fits it. `CommonsJcsLibraryDefectTest` and
`JGitLibraryDefectTest` now record each `putSafe` and each reftable compare-and-swap as a claim
and check `winners(1)` after the run, in place of their hand-kept counts; both fail on the library
and pass on their locked twins (4 lanes, 2026-12-08). `LinearizabilityReadyMadeSpecTest` runs a
check-then-put map both ways; with the limit removed, 4 of its cases fail.

## The object as its own model (#2043)

`OperationHistory.sequentialRuns()` takes the model from the object: its state is the list of
operations applied so far, and `apply` builds a fresh object from the history's supplier, replays
that list with the declared actions, runs the new operation and returns its result. It is exact for
an object that is correct sequentially and deterministic, and that is all it assumes. The cost is a
replay per search step, quadratic in a key's operations; the 64-operation cap per search bounds it.
Memoization still works, since the state is a list of (name, argument) pairs compared by value, but
two orders that reach the same object state are not merged, so the search prunes less than a
hand-written model would. `LinearizabilitySequentialRunsTest` covers a racing counter in a run, its
locked twin, and Geode's double-successful `remove(key, value)` history (#2030) against a
`ConcurrentHashMap`. On Geode 2.0.4 itself (2026-12-08, JDK 27, agent off, a LOCAL region as its own
model, 8 workers drawing 2 of `putIfAbsent`/`remove(k, v)` per round, 50 rounds) round 1 was
reported, with 2 creates and 3 successful removes; the run built 5,820 throwaway regions and took 61 s
with the shrink attempt. The same test over a `ConcurrentHashMap` passed all 50 rounds in 6.6 s. The
probe test lived in a scratch copy of `async-findings/probes/geode`, which pins the published 1.15.0.

### The smallest failing scenario (#1025)

The prefix shrinks what was observed. For a round whose operations were drawn with `generate`,
`assertLinearizable` also shrinks what was run: it replays the round's drawn scenario with
operations left out and reports the smallest one that still fails, under a line such as
`Shrunk by re-running the drawn scenario under the round's seed and a controlled schedule: 2 of the
18 drawn operations still fail, under replaySeed = ...L`, then one line per worker.

Below it stands who ran when in the smallest scenario (#2337), with the place each worker was paused at. Every re-run has a
controlled schedule, so it is there even when the run that found the failure had none.

The thread switches are shrunk too (#1720). The seed that lost an update often switched once more than that took, and the reader
had to work out which switch it was. So the smallest scenario is run again under 64 seeds at each `scheduleDepth` from 2 to the
round's, and of the runs that fail the one with the fewest switches is shown, with its seed and, when it is not the default, its
depth. The search ends at one switch more than the workers need to run one after the other. In 12 failing runs of a counter it had
nothing to do in 10 and took 2 and 31 runs in the others, where the operations took between about 120 and 1,250. It tries seeds and removes no
switch from a schedule, so a failure that needs a rare one keeps the switches it was found with. A scenario that
`assertLinearizableForAllScenarios` finds gets the same treatment. A body that records with `call` is not run again, so its round
is shown as it ran.

Each attempt is one `AsyncTestRunner.run` of a probe history holding the same declared operations,
with `controlledSchedule = true`, one round, and only the workers the candidate uses, so the user's
history records nothing and a subset under a seed replays one interleaving. The search is delta
debugging (Zeller's ddmin) over the drawn operations, each worker's kept in its order. A candidate
counts as failing when it fails under any of 64 seeds, the round's own first: leaving an operation
out moves every later scheduling step, so the interleaving that broke the full scenario is not the
one a smaller scenario replays under the same seed. The search stops after 2,000 runs and says so.

Two things it does not do. It shrinks only drawn rounds: operations recorded with `call` were not
drawn, so there is no scenario to replay. Both `assertLinearizable` and `verifiedAgainst` shrink the
first failing drawn round (analysis runs on the runner thread after the round's workers have finished). And
a failure that depends on timing outside the schedule, such as a `Thread.sleep` between a read and
a write, may not replay; the report then says the scenario did not fail when re-run.

`LinearizabilityScenarioShrinkTest` covers it: a counter whose increment reads, reaches a
scheduling point and writes, drawn with `get`s as noise over three workers, shrinks from 18
operations to two increments on two workers. A round recorded with `call` is not shrunk, and a
linearizable round re-runs nothing. Two defects the test found on the way: steps were compared by
value, so removing one of a worker's two `increment()`s removed both and the pair was never tried;
and an idle third worker in every attempt changed which interleavings a seed reached.

### Every small scenario (#1082)

`assertLinearizableForAllScenarios(spec, workers, operationsPerWorker)` (and its four-argument
overload with `argumentDrawsPerScenario`) enumerates instead of
drawing: every sequence of up to `operationsPerWorker` declared operations on each of `workers`
workers, smallest total first, each run as one round on a probe history with a controlled schedule
under seeds 1 to 32. It throws for the first scenario that fails, listed per worker with its seed:
one with no linearization ("is not linearizable"), one whose run threw ("failed to run": the object
crashed or hung, or the licence gate refused the run) and one the search could not decide ("could
not be checked"). Before #1493 the last two passed, read the way shrinking reads them, as "not the
failure being looked for", and a scenario only one worker runs was skipped as sequential, so
`workers = 1` checked nothing. One worker alone has one interleaving, so such a scenario now runs
once, and its results must still be the spec's. It returns a line saying what it covered when every
scenario passed. An
operation's argument is drawn once per worker and position from a fixed seed, so the space is the
order of the operations, not their arguments. A space that takes more than 20,000 runs is refused
with `IllegalArgumentException` rather than searched part way, because a search that stopped early
would read as a pass it is not. Two operations on two workers of up to two each is 49 scenarios.

`LinearizabilityEnumerationTest` covers it: for the read, point, write counter with a `get` declared
before `increment`, the scenario found is one increment on each worker, the smallest that can
fail; an `AtomicInteger` passes all 49; four workers of up to six operations each is refused; an operation that throws, a lone worker whose
result the spec disagrees with, and a 65-operation round each fail (#1493).
Skipping every scenario turns the first test red.

## Limits

- **Observation cannot force a race.** The check proves a history impossible; it cannot make a
  narrow race happen. A bare `MutableInt.incrementAndGet()` under drawn scenarios was caught in 10 of
  10 runs on 16 cores and 0 of 6 pinned to 2, so the corpus's broken twins place a `rendezvous()`
  between the read and the write. A suite relying on chance overlap should expect the same.
  `controlledSchedule = true` is the other way: with a `schedulePoint()` (or a woven field access)
  between the read and the write, the replay seed decides whether the round switches workers there,
  and a seed that broke the object breaks it on every replay.
- **Enumeration is bounded and orders only operations.** `generate` draws a scenario per round;
  `assertLinearizableForAllScenarios` covers every small one (#1082) up to 20,000 runs, with one or
  `argumentDrawsPerScenario` deterministic argument draws per scenario, and only from a plain test or `@AfterAll`. A failing

  drawn round is shrunk by re-running it (#1025).
