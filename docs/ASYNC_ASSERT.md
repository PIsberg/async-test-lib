# AsyncAssert — Side-Effect Polling

> Extracted from the former `docs/README.md`. See [INDEX.md](INDEX.md) for the full documentation map.

Wait for async operations cleanly without blocking:

```java
@Test
void testAsync() {
    triggerAsyncProcess();
    
    // Poll until condition is true
    AsyncAssert.awaitUntil(() -> database.hasRecord("id-123"), Duration.ofSeconds(5));
}
```

Capture CompletableFuture results seamlessly:

```java
CompletableFuture<String> future = myService.runAsync();
AsyncAssert.FutureCapture<String> capture = AsyncAssert.capture(future);

capture.awaitDone(Duration.ofSeconds(2));
assertEquals("SUCCESS", capture.getResult());
```

## Naming what you are waiting for (1.9.0)

`Condition not met within 5000 ms` says nothing about which condition. Pass a description, and
the failure names the wait, counts the evaluations, and carries the last exception the condition
threw (attached as the `AssertionError`'s cause):

```java
AsyncAssert.awaitUntil(() -> queue.isEmpty(), Duration.ofSeconds(5), "queue drained");

// Condition not met within 5000 ms (queue drained) after 498 evaluation(s);
// last evaluation threw java.lang.IllegalStateException: queue closed
```

Exceptions thrown while polling still mean "not yet true", they are just no longer discarded.
An `Error` from the condition, including a nested `AssertionError`, propagates immediately
rather than being retried until the deadline. An `InterruptedException` from the condition, as
`latch.await` throws when the round is cancelled, ends polling at once: the interrupt status is
restored and an `AssertionError` is thrown, so a cancelled worker stops instead of polling on to
the timeout (#1502).

Two timing behaviours changed in 1.9.0, both of which used to report a timeout for a condition
that was true inside the window:

- The condition is evaluated after the last sleep, not only before it.
- A poll interval longer than the remaining budget is clamped to it instead of slept through.

The condition is therefore always evaluated at least once, including at `Duration.ZERO`.

## Reading a captured outcome (1.9.0)

`getResult()` returns `null` for "still running", "failed" and "completed with null" alike.
`requireResult()` separates the three, and `capture(...)` now also accepts a `CompletionStage`:

```java
AsyncAssert.FutureCapture<String> capture = AsyncAssert.capture(service.runAsync());
capture.awaitDone(Duration.ofSeconds(2));

assertTrue(capture.isSuccess());          // completed, no exception (a null value counts)
assertFalse(capture.isFailed());
assertEquals("SUCCESS", capture.requireResult());
```

`requireResult()` throws an `AssertionError` when the future has not completed, and when it
completed exceptionally attaches that exception as the cause.

A cancelled future has completed too: `awaitDone` returns, `isFailed()` is true and `getError()`
is the `CancellationException`, also for a dependent stage whose source was cancelled. Before
#1251 `awaitDone` threw that `CancellationException` instead. `awaitAsync` still rethrows it, as
it rethrows any unchecked failure of the stage.

`getError()` is the exception the code threw. A stage that recorded its failure wrapped in a
`CompletionException`, as `supplyAsync` does, is unwrapped, whether or not `awaitDone` ran;
before #1502 the result was the wrapper or the cause depending on when the capture was read.
`isFailed()` is true only once the future has completed.

## Delivering after a dropped connection: `assertDeliveryRecovers` and `LoopbackLink` (1.15.2, experimental)

Some defects need no interleaving at all: work queued on behalf of a connection outlives it, and
the next delivery waits behind it. Nothing races, so no detector sees it; the symptom is time.
`AsyncAssert.assertDeliveryRecovers` measures it. It times one delivery, runs a disruption, times
one more, and fails when either takes longer than the bound:

```java
try (LoopbackLink link = LoopbackLink.to(server.port())) {
    Client client = Client.connect("localhost", link.port());   // through the link
    AsyncAssert.assertDeliveryRecovers("the event", Duration.ofSeconds(5),
            () -> { link.cut(Duration.ofMillis(300)); client.awaitReconnected(); },
            phase -> {
                server.fire("event-" + phase);                   // 0 before the cut, 1 after it
                return () -> client.received("event-" + phase);
            });
}
```

`LoopbackLink` forwards every connection made to its loopback port to the target, and `cut()`
closes all of them, including one the client has made but the link has not yet taken up. The
client sees its connection closed or reset. `cutClientSide()` (1.17.0) closes only the client's side:
the server keeps a connection that says nothing more, as after a dropped NAT entry, until it closes it
itself or the next `cut()` does. A server that makes a returning client wait for the old connection to
end stalls under it and passes a plain `cut()`; RSocket-Java 1.1.5 does that on resume (#1953). A link that
goes silent for the client is not simulated.
`cut(Duration)` also refuses new connections for that long: a connect succeeds and the connection
is closed at once. Overlapping windows end with the last. A delivery is timed from the start of its
send until its check returns `true`, polled every 5 ms for up to ten times the bound, so the
failure gives the real delay. A send or check that blocks is not cut short, so keep both quick:

```
the event sent after the disruption arrived after 10135 ms, over the bound of 5000 ms;
sent before the disruption it arrived after 119 ms
```

That is Eclipse Milo 1.1.8 (#1948): the server keeps the Publish requests of the dropped connection
queued when the client reactivates its session, so the first event after the reconnect answers a
request nobody is listening on. When the delivery before the disruption is already over the bound,
the check fails without disrupting anything, since the bound would then measure nothing. The bound
is whole milliseconds, from 1 ms to a day. Each forwarded connection costs two platform daemon
threads, and a half-closed connection is closed in full.

### Coming to rest after a disruption: `assertSettles` (1.17.0, experimental)

A cut should cost a client one reconnect, or a few. A client that disconnects itself on every
redelivery reconnects for as long as you look, and each reconnect alone looks fine. `assertSettles`
reads a count until it has stayed the same for a while, and fails when that does not happen in time:

```java
link.cut();
AsyncAssert.assertSettles("reconnects", link::connections,
        Duration.ofSeconds(5),     // the same for this long: settled
        Duration.ofSeconds(60));   // or fail
```

`connections()` is how many connections the link has accepted for forwarding. Any count works: redeliveries of one
message, restarts, retries. Take the quiet time longer than one turn of the loop you look for, since a
shorter one takes the pause between two turns for the end. This is the HiveMQ MQTT client 1.4.2
redelivery loop (#1951): one cut led to 227 disconnects in 230 s.

## Asserting on detector findings: `AsyncFindings` (1.9.0)

`AsyncAssert` waits for the code under test. `AsyncFindings` asserts on what the detectors saw.
It records the structured `Violation` behind every finding, so a test no longer has to
substring-match a report written for humans:

```java
class CounterTest {
    static AsyncFindings findings;

    @BeforeAll static void collect() { findings = AsyncFindings.collect(); }
    @AfterAll  static void release() { findings.close(); }

    @AsyncTest(threads = 4, invocations = 50, failOn = FailOn.NONE)
    void increments() {
        counter.increment();
    }

    @AfterAll
    static void theRaceIsReported() {
        findings.assertReported("RaceConditionDetector");
        findings.assertNotReported("DeadlockDetector");
    }
}
```

`failOn = FailOn.NONE` is what makes the findings assertable rather than fatal: at the default
threshold the run fails before the assertion is reached.

| Call | Asserts |
|---|---|
| `assertReported(name)` | that detector reported at least one finding |
| `assertReported(name, severity)` | that it reported one at that severity |
| `assertNotReported(name)` | that it reported nothing |
| `assertNone()` | that no detector reported anything |
| `violations()` / `violationsFrom(name)` | returns the `Violation` records for custom assertions |

Detector names are simple class names, as the runner keys its reports (`RaceConditionDetector`,
`BusyWaitDetector`). Matching is case-insensitive and accepts any substring, so `"RaceCondition"`
matches. A null or blank name is rejected with `IllegalArgumentException` rather than matching
nothing: silently matching nothing would make `assertNotReported` pass forever on a typo. A failed
assertion lists what was reported instead.

Because the registry is JVM-wide, close the collector (try-with-resources or `@AfterAll`) or it
keeps recording findings from every later test in the same JVM. `clear()` resets one collector
between tests.

In a class that declares `@AfterAll`, or a `@Nested` class inside one that does, `ThreadLeakDetector`, `DaemonThreadHygieneDetector` and
`ExecutorShutdownDetector` report a thread or pool still alive after `@AfterEach` as a `PROMPT`
before `@AfterAll` runs, since `@AfterAll` may still stop it, and judge it again once the class
has finished (#2080). It is judged after each class around the test that declares `@AfterAll`, and gated only
after the outermost, so an `@AfterAll` sees the prompt and every judgement made after a nested class's
`@AfterAll`. A judgement made while an enclosing class's `@AfterAll` is still to run is at the detector's
tier, its report ending in a note that an enclosing class also declares `@AfterAll`, and fails nothing,
because that class may still stop the thread or pool (#2086).

The same data is available to any listener through
[`AsyncTestListener.onViolation(Violation)`](OBSERVABILITY.md).

## Meeting mid-body: `AsyncTestContext.rendezvous()` (1.13.0)

The runner releases a round's workers together at the start of the body. When they also need to
meet later, for example after each has prepared its own state and before any of them acts on a
peer's, call `AsyncTestContext.rendezvous()`:

```java
@AsyncTest(threads = 4, invocations = 100)
void transfer() {
    Account mine = bank.open(100);       // each worker prepares its own state
    AsyncTestContext.rendezvous();       // nobody moves money until every account exists
    bank.transfer(mine, bank.randomOtherAccount(), 10);
}
```

Every worker of the round must call it the same number of times; each call is one meeting point.
It waits for as long as the round has left, or for `rendezvous(Duration)` when the meeting should
take far less than that. A round that cannot meet fails at once and says why, instead of waiting
out the timeout:

| What happened | What the waiting workers report |
|---|---|
| a peer threw before reaching it | "The rendezvous was broken", reported next to the peer's own exception; a worker the rendezvous had already released is not failed when a peer throws right after it |
| a peer returned, or is blocked, before calling it | "The rendezvous timed out after N ms with K of M workers arrived" |
| the round was cancelled | "Interrupted while waiting at the rendezvous"; a worker a peer interrupts just as the meeting completes is not failed, and returns with its interrupt flag set ([#2204](https://github.com/PIsberg/async-test-lib/issues/2204)) |

Called outside an `@AsyncTest` worker it throws `IllegalStateException`. A round of more than
65,535 workers opens no rendezvous, and calling it there throws the same.

Under `controlledSchedule = true` a worker waiting at a rendezvous steps out of the round instead of
blocking in it: the turn goes on to the workers that have not arrived yet, the wait costs no
escape, and once the rendezvous releases everyone the schedule waits until all are back before it
picks who runs next, so a read, `rendezvous()`, write body replays exactly
([#1021](https://github.com/PIsberg/async-test-lib/issues/1021)).

## Letting the schedule switch mid-body: `AsyncTestContext.schedulePoint()` (1.13.2, experimental)

Under `@AsyncTest(controlledSchedule = true)` a round's workers run one at a time and change hands
only at scheduling points, in an order the replay seed decides. Every field access the agent weaves
with `fields=true` is a point, and so is every collection, concurrency-utility and atomic call it
substitutes; `AsyncTestContext.schedulePoint()` adds one where nothing is woven:

```java
@AsyncTest(threads = 2, controlledSchedule = true)
void increment() {
    int read = counter.value;
    AsyncTestContext.schedulePoint();   // the round may switch workers here, and the seed decides
    counter.value = read + 1;
}
```

Outside a controlled round it does nothing, so it can stay in a body that also runs uncontrolled.
A thread the body starts through a woven `Thread.start` joins the round at its first point and is
interleaved like a worker, and an untimed `join` on it waits inside the schedule
([#1024](https://github.com/PIsberg/async-test-lib/issues/1024)); on a thread the agent did not
see started, such as an executor's, it does nothing. A controlled run whose workers reach no point at all interleaves
nothing, and says so once at INFO (`runner.schedule.unpointed`).

Two costs come with the schedule, both measured on the async-findings corpus
([#2107](https://github.com/PIsberg/async-test-lib/issues/2107)):

- **A body that spends its time in woven code runs slower.** Every point is a hand-off through the
  schedule's lock. Liquibase 5.0.4 updating six H2 databases a round took 103 s for 20 rounds under
  the schedule, against 28 s free-running (JDK 27, 16 cores). Two thread dumps 10 s apart showed
  every worker moving through scheduling points at H2's and Liquibase's field accesses: slow, not
  stuck. Give such a test a larger `timeoutMs`. A longer budget does not make the schedule find
  this defect: both runs that finished missed it
  ([#2112](https://github.com/PIsberg/async-test-lib/issues/2112)).
- **The schedule makes few switches of its own.** It is PCT at depth 3 by default: two random priority drops
  per round, plus a drop to the lowest priority for a worker chosen 1,000 steps in a row
  (`SPIN_LIMIT`, which keeps a spinning worker from starving the one it waits for). It also
  switches when a lock a passed-over worker needs is released, when a worker starts a thread, and
  at a rendezvous. A window that needs one worker switched out twice, the two switches a few points
  apart, in code with no tracked lock, started thread or rendezvous, is reached only through
  switches the schedule did not choose (escapes). Dropwizard Metrics 4.2.40's `counter(name)`
  racing `remove(name)` is one: the loser of `putIfAbsent` must be switched out before that
  call, while another worker registers, and again before its second `get`, while another removes.
  The 6 catches whose escapes were read all came in rounds with 1 to 5 escapes, while free-running
  threads caught it in all 10 runs of the usefulness comparison
  ([async-findings usefulness](analysis/async-findings-usefulness.md)).
  `@AsyncTest(controlledSchedule = true, scheduleDepth = 4)` makes a third drop, which brings such a
  window within reach (`ScheduleDepthTest`, 1.17.0). It is not a better default: each extra drop has
  to fall where the bug needs it too, so a bug that needs only two is found less often. A seed
  replays only at the depth it was drawn at.

## Checking that results are linearizable: `OperationHistory` (1.13.0, experimental)

`RunOutcomes` asserts a property you name. `OperationHistory` asserts one you do not have to: that
every round's results can be explained by some order of the workers' operations, one at a time,
that respects real time. A counter whose increment is a read followed by a write fails it the first
time two overlapping increments return the same value, whether or not a detector knows the shape.

```java
private static final OperationHistory<AtomicInteger> HISTORY = OperationHistory.of(AtomicInteger::new);

@AsyncTest(threads = 3, invocations = 100)
void increments() {
    AtomicInteger counter = HISTORY.subject();          // one fresh object per round
    HISTORY.call("increment", null, counter::incrementAndGet);
    HISTORY.call("increment", null, counter::incrementAndGet);
}

@AfterAll
static void linearizable() {
    HISTORY.assertLinearizable(SequentialSpec.of(
            () -> new int[1], int[]::clone, (state, op, arg) -> ++state[0]));
}
```

`call(operation, argument, action)` records one operation with a ticket before and after it;
`run(...)` records one that returns nothing. The `SequentialSpec` says what each operation does
when it runs alone: an initial state, a copy of a state, and the step, which returns the result the
operation should give. A failure names the round and lists its operations with their tickets, so the
overlap that made the results impossible is visible. It lists only the shortest prefix of the round
that already has no such order, and names the response that ended it: every prefix of a
linearizable history is linearizable, so that prefix is a counterexample on its own, and the
operations after it are left out. One search takes at most 64 operations; a
round the search cannot decide within its budget fails rather than passes, and so does a check over
no operations at all.

For an object made of independent parts, such as a map whose keys never interact, check each part
on its own: `HISTORY.assertLinearizable(spec, (operation, argument) -> argument)` searches each
key's operations separately against a `spec` that models one key, so a round may record up to
1,024 operations as long as no key gets more than 64. A failure names the key.

To leave the order to the runner, declare the operations once and draw them in the body:

```java
private static final OperationHistory<AtomicInteger> HISTORY = OperationHistory.of(AtomicInteger::new)
        .operation("increment", random -> null, (counter, unused) -> counter.incrementAndGet())
        .operation("get", random -> null, (counter, unused) -> counter.get());

@AsyncTest(threads = 4, invocations = 50)
void counter() {
    HISTORY.generate(8);   // this worker's 8 operations, drawn from the replay seed
}
```

Each worker draws its own sequence from the round's replay seed, so the seed the runner prints on a
failure reproduces the scenario. With `controlledSchedule = true` it reproduces the interleaving of
that scenario too, as long as the round's operations reach scheduling points. When a drawn round
fails, `assertLinearizable` also re-runs its scenario with operations left out and adds the smallest
one that still fails, per worker, with the seed that reproduces it: often two operations out of
dozens. It re-runs them under a controlled schedule, so it can say who ran when in the smallest one
(1.17.0+), whether or not the test sets `controlledSchedule`, and it looks for the schedule that
fails with the fewest switches between threads. To try every small scenario instead
of the ones a seed draws, call
`HISTORY.assertLinearizableForAllScenarios(spec, workers, operationsPerWorker)` from a plain test
or `@AfterAll`: it runs each, smallest first, under a controlled schedule and several seeds, and
fails on the first that has no linearization, whose run throws (a crash, a timeout, a licence
denial) or that the search cannot decide. A scenario one worker runs alone is checked once. The design and its limits are in
[analysis/linearizability-checking.md](analysis/linearizability-checking.md#the-smallest-failing-scenario-1025).

### A failure you can run again: with `controlledSchedule = true` (1.17.0)

A check that fails after the rounds is only useful if the round can be run again. Under
`controlledSchedule = true` the library decides which worker runs next, from the round's seed, so the
failure names a seed that repeats the interleaving:

```java
private static final OperationHistory<Counter> HISTORY = OperationHistory.of(Counter::new);

@AsyncTest(threads = 2, invocations = 200, controlledSchedule = true)
void increments() {
    HISTORY.call("increment", null, HISTORY.subject()::increment);
}

@AfterAll
static void linearizable() {
    HISTORY.assertLinearizable(SequentialSpec.of(
            () -> new int[1], int[]::clone, (state, op, arg) -> ++state[0]));
}
```

```text
Round 3 is not linearizable: no order of its 2 operations that respects real time gives the results the workers saw.
  [async-test-worker-0] increment() -> 1   (invoked #9, returned #12)
  [async-test-worker-1] increment() -> 1   (invoked #10, returned #11)

@AsyncTest(threads = 2, replaySeed = 7396410061047902346L, controlledSchedule = true) replays this round.

How the round ran, one thread at a time (2 switches, 1 in the middle of a thread's work):
  1. async-test-worker-0: 1 point, paused at Counter.increment(Counter.java:7)
  2. async-test-worker-1: 1 point, ran to its end
  3. async-test-worker-0: 0 points, ran to its end
```

The list at the end shows the bug: worker 0 had read the count and was paused before it wrote it, and
worker 1 counted in between. What each line says is in
[usage/results-and-practices.md](usage/results-and-practices.md#reading-the-interleaving). Paste the
`@AsyncTest` line over the annotation, and every round fails the same way until `increment()` is fixed.
The schedule can switch workers only at a scheduling point. With the agent (`fields=true` or
`collections=true`) the woven accesses, locks and collection calls are such points. Without it, call
`AsyncTestContext.schedulePoint()` where the object may be interrupted, here between the read and the
write. A worker that blocks where the schedule cannot see it leaves the schedule; the failure then says
that the round may interleave differently, instead of promising a replay. How it decides is in
[architecture/controlled-schedule.md](architecture/controlled-schedule.md).

### The object as its own model: `sequentialRuns()` (1.15.2)

When the object is right as long as nothing runs at the same time, it can be its own model:
`HISTORY.sequentialRuns()` is a spec that, to learn what an operation may return, builds a fresh
object, replays the operations before it one at a time with the actions declared through
`operation(...)`, then runs it. No state, copy or step to write.

```java
private static final OperationHistory<ConcurrentMap<String, String>> HISTORY =
        OperationHistory.<ConcurrentMap<String, String>>of(MyRegion::new)
                .operation("putIfAbsent", random -> "a", (map, v) -> map.putIfAbsent("k", (String) v))
                .operation("remove", random -> "a", (map, v) -> map.remove("k", v));

static {
    HISTORY.verifiedAgainst(HISTORY.sequentialRuns());
}

@AsyncTest(threads = 8, invocations = 100)
void conditionalRemove() {
    HISTORY.generate(2);
}
```

A `remove(k, v)` that returns `true` to two racers after one create, Geode's defect (#2030), has no
sequential explanation and is reported. Limits: the actions run again on the checking thread outside
the run, so they must not call `rendezvous()` or depend on their thread; results are compared with
`equals`, so return values, not fresh objects; the object must behave the same on every sequential
run (no clock, no randomness, no state shared between instances); and each step replays all the
operations before it, so keep rounds small. An operation that throws when run alone in some order
makes that order explain nothing. Recorded operations must be declared, or the check names the
missing one.

### Ready-made specs (1.15.1)

| You test | Rule | Spec | Record |
|---|---|---|---|
| A cache | a read that starts after a write has finished sees it, or a newer one | `SequentialSpec.latestWrite(key -> initialValue)` | `write` with `Map.entry(key, value)` around the change of the source; `read` with the key |
| A loader callers share | a waiter does not accept a fetch that began before the waiter's own request | the same | the same: `write` is the change of the source, `read` the load |
| A pool | nothing is lent to two callers at once, and at most `limit` items are out | `SequentialSpec.loans(limit)` | `borrow`, returning the item or `null`; `giveBack` with the item |
| A pool that must lend clean items: a connection, a lock, a buffer (1.15.2) | the `loans` rules, and every item lent is clean | `SequentialSpec.cleanLoans(limit)` | `borrow` returning `new SequentialSpec.Lent(item, clean)`, with `clean` from the test's own probe at the lend, or `null`; `giveBack` with the item |
| A claim: insert-if-absent, a compare-and-swap, a dedup id, a per-user limit (1.15.2) | at most `limit` callers hold one key at once | `SequentialSpec.winners(limit)` | `claim` with the key, returning `true` or a new id for a win and `false` or `null` for a loss; `release` with the key, if a win can be given back |

```java
private static final OperationHistory<Accounts> HISTORY = OperationHistory.of(Accounts::new)
        .verifiedAgainst(SequentialSpec.latestWrite(id -> 0), OperationHistory.Partition.byKey());

@AsyncTest(threads = 2, invocations = 50)
void readsSeeWrites() {
    Accounts accounts = HISTORY.subject();
    HISTORY.run("write", Map.entry(1, 10), () -> accounts.save(1, 10));
    HISTORY.call("read", 1, () -> accounts.balance(1));
}
```

- **A loader, once per key:** count the fetches with `RunOutcomes.assertExactlyOnce`.
- **A cache's size:** call `AsyncTestContext.rendezvous()` when the workers are done, then assert
  `cache.size() <= limit`. Before that a cache may be over its limit for a moment.
- **A counter:** it needs no ready-made spec; see the first example in this section.
- **Claims:** a call that refuses by throwing, such as `putSafe`, is wrapped to return `false`;
  a claim that threw won nothing. A loss is always accepted, so `winners` checks only that no key
  has too many winners, not that a caller lost only when the key was taken.
- **Pools:** items are told apart by identity. A pool that hands out a new wrapper each time
  needs the wrapped object recorded instead. A pool that takes items back by itself does not fit.

**A cache that returns old values on purpose** (a time to live, refresh-ahead) breaks the
`latestWrite` rule and is reported. Write a spec for it that overrides
`accepts(state, operation, argument, result)`, which says whether a result is one the object may
give. Passing time is an operation like any other: record the step of the test's clock.

To make a failed check a finding instead of an assertion, verify the history when you build it:
`OperationHistory.of(AtomicInteger::new).verifiedAgainst(spec)`. Each run then checks its own rounds
at analysis and reports a round with no linearization as `Linearizability` (severity HIGH, trust
FACT), so `failOn`, the reports and `AsyncFindings.assertReported("Linearizability")` see it. The design and its limits are in
[analysis/linearizability-checking.md](analysis/linearizability-checking.md).

## Asserting on what the workers did: `RunOutcomes` (1.13.0)

`AsyncFindings` asserts on what the detectors saw. `RunOutcomes` asserts on what the workers did:
that a gate ran exactly once across every worker of every round, that a lock was won at most once,
that every id handed out was different. Record from the body, assert after the run:

```java
private static final RunOutcomes OUTCOMES = new RunOutcomes();

@AsyncTest(threads = 8, invocations = 100)
void initialise() {
    if (service.initialiseIfNeeded()) OUTCOMES.record("initialised");
    OUTCOMES.recordValue(idGenerator.next());
}

@AfterAll
static void check() {
    OUTCOMES.assertExactlyOnce("initialised");
    OUTCOMES.assertDistinct();
}
```

| Call | Asserts |
|---|---|
| `record(event)` / `count(event)` | records one occurrence on this thread / reads the total |
| `assertExactlyOnce(event)` | the event happened once in the whole run |
| `assertAtMostOnce(event)` | it happened zero or one times |
| `assertCount(event, n)` | it happened exactly `n` times |
| `recordValue(value)` / `assertDistinct()` | no value was recorded twice (compared with `equals`) |
| `expectCallback(call)` / `recordCallback(call, outcome)` / `assertCalledBackOnce()` (1.15.2) | every call's callback ran exactly once: not twice (a response and a timeout), and not never |
| `recordCancelled(call)` / `recordCallback(call, outcome)` / `assertNotCalledBackAfterCancel(grace)` (1.17.0) | no callback of a cancelled call ran more than `grace` after the cancel returned |
| `recordState(subject, state)` / `assertStateOrder(initial, legal)` / `assertLastState(subject, actual)` (1.17.0) | an observer was told state changes in an order they can happen in, and ended on the real state |
| `recordSubmission(id, accepted)` / `recordRun(id)` / `assertRunAtMostOnce()` (1.15.2) | a job, listener or event ran at most once per id, once when a submission of it was accepted, and not when every submission was refused |
| `recordAck(effect, Ack.ACKED / FAILED / UNKNOWN)` / `assertAcknowledgedApplied(found)` (1.15.2) | what each caller was told matches a final read: an acknowledged effect is there exactly once, a failed one is not, an unknown one at most once |

A failure names the count and the first threads that recorded the event, or lists the duplicated
values. A callback failure lists each call answered twice with what it was told, in order
(`req-7 (response, timeout)`), and each announced call nobody answered. Announce a call with
`expectCallback` when it is sent, record from the listener, and a timer racing the receiver
(#1970) or a cancelled request whose handler is never told (#1967) shows up after the run.
For a call that can be cancelled (#1971), call `recordCancelled` right after `cancel()`, `close()` or
`removeListener` returned and keep the body waiting past the retry or timer that must no longer fire.
`grace` covers a callback already on its way at the cancel: pick it well under that retry's delay.
The check fails when no cancel was recorded, since it then checked nothing. Give both calls an equal
key: a future on one side and its request id on the other never meet, and the check passes.
For an observer of state changes (#2023), call `recordState` as its first statement and pass
`assertStateOrder` the state before the first change and what may follow each state, such as
`Map.of(CLOSED, Set.of(OPEN), OPEN, Set.of(HALF_OPEN), HALF_OPEN, Set.of(OPEN, CLOSED))`. A library
that tells the observer after its compare-and-set, on whichever thread won, can tell it `OPEN` twice.
Read first whether the library promises an order at all. A subject made anew each round needs a key of
its own, the instance or its name and the round, or its first change is judged as following the last
round's last. `assertLastState` also fails for a subject whose observer was told nothing, so ask it
only of one that changed state.
For at most once (#1939), record each competing submission with what the caller was told and
each run from wherever the work runs, the job's step or the listener, on any thread. Two callers
both told "accepted" for one run pass, since an idempotent submit may answer that way; a check
that the second caller must be refused stays the test's own. Call `assertRunAtMostOnce()` after
the run, or from the body after a rendezvous that waits for the round's work.
For acknowledged means applied (#1938), record what each caller was told about an operation whose
effect a final read can find (a row, a message), then pass that read to
`assertAcknowledgedApplied`, one element per occurrence. A failed commit that kept its rows, a
returned commit whose write is gone, and a rolled back message that was delivered all show up as
named effects. Data the test seeded and never recorded is not judged. When each round has a store
of its own, keep one `RunOutcomes` per round. Totals are per run, not per round. The collector is lock-free, so it adds no contention of
its own and no detector sees it. An instance field works as well as a static one, because the
runner drives every round against one test instance; assert in `@AfterEach` then.
