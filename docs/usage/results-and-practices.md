# Analyzing results and best practices

Part of the [Usage guide](../USAGE.md).

## Analyzing Results

### First, know what kind of finding you are reading

Not every detector makes the same kind of claim. Some can tell broken code from the correctly
synchronized version of that same code and are safe to fail a build on. Others only observe that an
object was touched by two threads, which correct code does too — those are a prompt to check your
synchronization, not a verdict. Which is which is measured, not asserted:
[DETECTOR_CATALOG.md § Trust tiers](../DETECTOR_CATALOG.md#trust-tiers).

Start with `failOn = CRITICAL`, which gates on the trustworthy end of the scale.

The console follows the same ranking. Each report opens with a banner naming its detector and tier
(`trust=VERDICT`, or a span such as `trust=PROMPT..VERDICT` when a detector grades its findings one
by one, followed by one line per graded finding). On a passing run, VERDICT and FACT reports print
in full, and each PROMPT or ADVISORY report prints as a single line:

```
[AsyncTest] RecordMutableComponentLeakDetector trust=PROMPT findings=1: structural risk in a shared record: order
[AsyncTest] 1 PROMPT/ADVISORY report(s) shown as one line each; rerun with -Dasync-test.report.full=true to print them in full
```

The count and the headline are the report's findings, from its graded findings or else its
structured ones, never its "Why" or "Fix" bullets; only a third-party report that keeps neither is
counted by its bullets.

Pass `-Dasync-test.report.full=true` to print every report in full. A report that fails the build
always prints in full, and so does every report of a test that failed or timed out, because there
a prompt is a candidate cause. In both cases, lines that differ only in numbers, such as the same race
on ten objects, are shown once with `... and 9 more like it, different only in numbers` below; the same
option shows them all. A list of two or more names that differ only in numbers counts as one
part however long it is, so `(Thread-1, Thread-2)` and `(Thread-1, Thread-2, Thread-3)` are
alike; one name against two, or a list that mixes names, stays apart. Findings numbered `[1]`,
`[2]` are counted like those that start with a dash (#1794). Listeners, and the JSON, JUnit XML and SARIF output, receive the full
text either way.

### Adopting into an existing suite

An established codebase will produce findings the first time `detectAll` runs, and a gate that is
red from the first commit gets switched off. Record what you already have, gate on what is new:

```bash
mvn test -Dasync-test.baseline=async-test-baseline.txt -Dasync-test.baseline.update=true  # once
mvn test -Dasync-test.baseline=async-test-baseline.txt                                    # thereafter
```

Commit the file and review its diff. Full mechanics, including what a baseline does not suppress:
[CI_INTEGRATION.md](../CI_INTEGRATION.md#adopting-into-a-codebase-that-already-has-findings).

### Reproducing a failure

Every failing run prints the seed of the failing round:

```
[AsyncTest] Failure with replaySeed=8134729471193L — @AsyncTest(threads = 8, replaySeed = 8134729471193L) repeats the seed's random choices, not how the threads interleaved. With controlledSchedule = true a failing round names a seed that repeats both.
```

Put the attributes it names on the test's own annotation, beside the ones that are there; `threads` takes the place of `threadCounts`.
On its own the seed replays what the body draws from it (`AsyncTestContext.replaySeed()`, drawn
scenarios), not the thread schedule: the OS decides which worker runs when, so a pasted seed can
still pass, and adding `controlledSchedule = true` to it does not bring back the round the OS interleaved. Under `@AsyncTest(controlledSchedule = true)` the seed decides that too. Workers run one
at a time and change hands only at scheduling points (every field access the agent weaves with
`fields=true`, every collection and atomic call it substitutes, and every
`AsyncTestContext.schedulePoint()`), so the line reads

```
[AsyncTest] Failure with replaySeed=8134729471193L — @AsyncTest(threads = 8, replaySeed = 8134729471193L, controlledSchedule = true) replays this interleaving.
```

and running it again fails the same way every time, which is the difference between a flaky failure
and one you can debug. A woven monitor or `ReentrantLock` held by a paused worker no longer costs
anything: the schedule knows the holder and runs another worker. When a worker blocked without
reaching a point (on a lock the schedule does not track, a sleep, a `get`) it left the schedule
until its next point, and the line says how many times
that happened, since only a round without such an escape is guaranteed to replay. Where the JVM chose which
of several workers entered a `synchronized` method, the line says how often and names the agent option that
leaves that to the seed, `synchronizedMethods=true`
([#2113](https://github.com/PIsberg/async-test-lib/issues/2113)). The line also says how
many times work started on a thread the schedule does not control while the round was open: a task of a
scheduler, a timer, an `invokeAll`, a completion service or a fork/join pool, or a stage of a future that
ran on a pool thread. It interleaves as the machine has it, so such a round need not replay either
([#2297](https://github.com/PIsberg/async-test-lib/issues/2297)); a timeout that never fires costs nothing. A task or
a thread that an earlier round left running counts too, once it reaches a woven call in this one. A thread in woven
code that nothing connects to the run is not counted, since it usually belongs to another part of the program, but
the line names it: `The thread "event-loop" was in woven code meanwhile`. If the body gave it work, for instance
a `FutureTask` handed to a library's own event loop, the round need not replay
([#2321](https://github.com/PIsberg/async-test-lib/issues/2321)). Each round's
`runner.schedule.round` event at DEBUG carries the same counts as `escapes=` and `outside=`, and `fallbacks=`, the
times every ready worker waited on a lock the schedule saw held, so it ran one of them anyway.

#### Reading the interleaving

Below its seed, a failed controlled round says who ran when (1.17.0+, #2337), so you can often see the race before you replay it:

```
[AsyncTest] How the round ran, one thread at a time (2 switches, 1 in the middle of a thread's work):
  1. async-test-worker-2: 2 points, paused at Account.withdraw(Account.java:31)
  2. async-test-worker-1: 2 points, ran to its end
  3. async-test-worker-2: 0 points, ran to its end
```

Each line is a stretch in which one thread ran and nobody else did, with the scheduling points it came to. A thread stops at a point
before it does what is there: here worker 2 had read the balance and was stopped at line 31 with the write still to do. Worker 1
withdrew in between, and worker 2 then wrote what it had worked out from the old balance. The lines to look at are those that say
`paused`: there the thread could have gone on, and the schedule put another one in between. It does so at `scheduleDepth - 1` random
points at most, where a thread it ranks higher can go on again or has just started, and where one thread passes 1,000 points in a row. At the other stops the thread had to wait: `waited for a lock`, `waited for a thread or task it had started`, `waited at a rendezvous`.
`left the schedule` marks one that blocked where the schedule does not see it.

- A round that says `none in the middle of a thread's work` ran its bodies in turn, or changed hands only where they waited: then the order alone is enough to fail.
- Of a round with more than 40 stretches the first and the last 20 are printed.
- What a thread did after it left the schedule, and work on threads the schedule does not control, is not in the list. The replay line above counts both.
- A controlled run that timed out prints its last round the same way.

#### Repeating the whole run

A round's seed replays that round. It cannot bring back a failure that needs what earlier rounds left
behind, such as a pool damaged in round 3 that a borrow trips over in round 40: `replaySeed` puts
every round on one seed. So when a round after the first fails, a second line names the run's seed,
which every round's seed was drawn from:

```
[AsyncTest] 39 round(s) of 8 thread(s) completed before the failure, on seeds drawn from runSeed=5528190034417L. If the failure needs what they left behind, @AsyncTest(threads = 8, runSeed = 5528190034417L, controlledSchedule = true) replays the run from its first round.
```

A check the test makes after the run (a ready-made check's verdict, or your own assertion on what the
bodies left) has no failing round to name. A controlled run whose rounds all completed therefore
prints its run seed as well, so there is something to paste if such a check fails next:

```
[AsyncTest] Every round of 8 thread(s) completed under controlledSchedule, on seeds drawn from runSeed=5528190034417L. If a check after the run fails, @AsyncTest(threads = 8, runSeed = 5528190034417L, controlledSchedule = true) replays the run.
```

A run that timed out prints the same seed, since no round's seed is printed for a timeout. A run that
already sets `runSeed` does not print it again; when it fails, a line says to put `replaySeed` in its place
to replay the failed round alone.

A replay that passes is silent when every round ran as its seed has it: the interleaving that failed has run
and did not fail. When a worker left the schedule in it, a line says so (1.18.0+, #2370), because that pass
proves nothing yet:

```
[AsyncTest] No round failed on replaySeed=5528190034417L, but 1 time(s) a worker stopped without reaching a scheduling point (blocked, slept or waited) and left the schedule, so the interleaving that failed may not have run again. Run it once more before taking the failure for fixed.
```

Keep `invocations` as it was: the line names everything else the seed needs (a depth only when it is not 3). Either line says so when a worker
left the schedule, or work started beside it, at any time in the run, since the replay may then interleave differently. Without
`controlledSchedule` a run that completed prints nothing; `runner.config` at DEBUG logs `runSeed=` for
every run. `runSeed` and `replaySeed` cannot both be set.

#### Is it a race?

A run whose body fails also names the control run that helps answer it:

```
[AsyncTest] Is it a race? Rerun with -Dasynctest.serialBodies=true, which runs the same bodies one at a time: a failure that goes away each time points to an overlap. To rule out the agent's weaving, rerun without it: take its -javaagent: off the test JVM, or pass -Dasynctest.agent=off where the runner attached it.
```

With `-Dasynctest.serialBodies=true` (1.17.0+, #1708) every round starts with all its workers as usual, and
their bodies then take turns, so each check that counts bodies, per round or per run, still holds. A
failure that stays is an ordinary bug, a race inside one body between threads it starts itself, or a body
that waits for a peer and gives up. The agent sentence is printed only when the agent is attached. Rerun
a few times before trusting a pass: a rare failure can also stay away by chance.

- `controlledSchedule`, `perturb` and `injectInterrupts` are left out of such a run, so a failure an
  injected interrupt causes goes away too, and an enumerated linearizability check sees no interleavings.
- A body that waits for another worker cannot finish; the timeout says so.
- `threads` bodies share one round's budget in turn, so a slow body may need a larger `timeoutMs`.
- A pass prints that nothing overlapped, so a property left on by mistake does not read as a clean run.

Pass it to the test JVM: Maven forwards `-D` from the command line; Gradle needs
`systemProperty 'asynctest.serialBodies', 'true'` on the test task.

#### When the agent hides the race

The agent's code makes the classes slower, most of all with `fields=true`, and a race that needs two threads within a
few instructions of each other can stop happening. A test that checks results itself then passes, and nothing says
why. `uninstrumentedRounds` (1.17.0+, #2334) gives such a test rounds at full speed, in the same run:

```java
@AsyncTest(threads = 8, uninstrumentedRounds = 100)   // 100 rounds the detectors watch, then 100 without the agent's code
void oneOwnerPerName() { ... }
```

Measured on Eclipse RDF4J 6.1.0 with `fields=true;collections=true`, 8 threads and every detector on (JDK 25), the two
races of [limitations.md](../agent/limitations.md):

| Rounds | `MemoryStore` names with two owners (of 100) | `NativeStore` reads that saw two values |
|---|---|---|
| watched, agent on | 1, 3, 0, 0, 0 | 0 of 14,000 |
| uninstrumented, after them in the same run | 48, 38, 39, 47, 57 | 21 and 21 of 56,000 |
| no agent in the JVM | 80, 81, 86; 31, 40, 47 in a fresh JVM's first 100 rounds | 28 and 22 of 56,000 |

- Set it where the body, or an `@AfterEachInvocation` method, asserts something. A test that leaves the judging to the
  detectors gains nothing: they do not judge these rounds.
- For a whole build pass `-Dasync-test.uninstrumentedRounds=20`. A test that sets a number of its own keeps it. Every
  body then runs more often, so an exact count of bodies in `@AfterEach` no longer holds.
- A failure prints `[AsyncTest] claims failed in its 100 uninstrumented rounds, after its 100 other rounds passed.`
- These rounds run while no other `@AsyncTest` does, because the classes belong to the whole JVM. With JUnit's parallel
  execution the other classes wait. When a run in progress does not end within `timeoutMs`, the rounds are left out
  and `runner.uninstrumented.skipped` says so at WARN.
- Nobody sees a lock released during these rounds. A thread that outlives the run is therefore asked afterwards which of its
  locks it still holds, and one whose lock cannot be asked, such as a `StampedLock`, counts as holding it no longer (#2348).
- Taking the code out and putting it back took 0.2 s and 3.8 s for the 414 classes of the
  `MemoryStore` run, and 0.2 s and 0.3 s once each class had been put back before.

`controlledSchedule = true` is the other way: it decides the interleavings, so how fast the code runs does not matter.
It finds races between the points it can switch at; these rounds find the ones that are there at full speed.

When a test fails, the library provides detailed diagnostics:

```
[RACE CONDITION] Field 'counter' accessed without synchronization
  - Expected final value: 2000
  - Actual final value: 1847
  - Missing synchronization at: AtomicCounterTest.testRaceCondition:15

[DEADLOCK DETECTED]
  Thread-1 waiting for lock@0x7fa1234 held by Thread-2
  Thread-2 waiting for lock@0x7fa5678 held by Thread-1
  Thread dump saved to: target/deadlock-dump-2024-03-24.txt

[VISIBILITY ISSUE]
  Field 'flag' accessed without volatile modifier
  - Thread-1 wrote value at 14:23:45.123
  - Thread-2 never saw the update (timed out)
  - Suggestion: Add 'volatile' to field declaration
```

## Best Practices

### 1. Use detectAll = true
For most application code, `detectAll = true` is the best starting point. It provides maximum coverage with zero boilerplate.

### 2. Use excludes selectively
If a specific detector (like `FALSE_SHARING`) causes too much overhead in a large test suite, exclude it rather than turning off everything.

### 3. Start Simple
```java
@AsyncTest(detectAll = true)
void simpleTest() { }
```

### 4. Provide Sufficient Timeout
Stress tests with many threads or all detectors enabled may need more time.
```java
@AsyncTest(detectAll = true, timeoutMs = 10000)
void deepStressTest() { }
```
