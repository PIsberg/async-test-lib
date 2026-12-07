# Quartz 2.5.2: `deleteJob` throws when a one-shot trigger fires during it; Vert.x 5.2.3 clean, with a SharedIteratorDetector false positive

## Quartz: confirmed defect

**Verdict:** confirmed defect (**[P2]**: `deleteJob` throws false `SchedulerException` when a one-shot trigger completes concurrently). `Scheduler.deleteJob(jobKey)` throws `SchedulerException: Unable to unschedule trigger [...] while deleting job [...]` when the job's trigger completes between `deleteJob` listing the triggers and removing them. A one-shot job that is firing just as the application deletes it is the ordinary case. Without the agent it threw 9, 10 and 5 times in 3 runs of 1200 scheduled jobs. A one-condition fix passed 3 of 3 runs with the agent and 3 of 3 without. Not submitted upstream. I did not search Quartz's issue tracker.

### How @AsyncTest was used

Probe: `async-findings/probes/quartz/`, class `QuartzRamJobStoreProbeTest`. The same test with no agent is in `quartz-noagent/`.

- A `StdScheduler` per test with `RAMJobStore` and 4 worker threads, started in `@BeforeEach`.
- Body: `scheduleJob(job "jN", trigger startNow())`, then for one job in three, `deleteJob(new JobKey("jN"))`. A job counts as deleted when that returns true.
- `@AfterEach` waits up to 20 s for every job not deleted to run, then checks: no call threw, no one-shot job ran twice, and every job not deleted ran.
- `@AsyncTest(threads = 6, invocations = 200, detectAll = true, timeoutMs = 300_000)`, agent `...;includes=com.example;org.quartz`, async-test-lib from main `5118acadf`.

### Output

```
QuartzRamJobStoreProbeTest.tearDown:69 scheduleJob/deleteJob calls that threw ==> expected: <0> but was: <21>
org.quartz.SchedulerException: Unable to unschedule trigger [DEFAULT.j78] while deleting job [DEFAULT.j78]
	at org.quartz.core.QuartzScheduler.deleteJob(QuartzScheduler.java:952)
	at org.quartz.impl.StdScheduler.deleteJob(StdScheduler.java:302)
```

Without the agent: `but was: <9>`, `<10>`, `<5>`. The other invariants held: no job ran twice, and none went missing.

### Analysis

`QuartzScheduler.deleteJob` (2.5.2 sources, around line 940):

```java
List<? extends Trigger> triggers = getTriggersOfJob(jobKey);
for (Trigger trigger : triggers) {
    if (!unscheduleJob(trigger.getKey())) {
        throw new SchedulerException("Unable to unschedule trigger [" + ... + "] while deleting job [" + ... + "]");
    }
    result = true;
}
result = resources.getJobStore().removeJob(jobKey) || result;
```

It reads the trigger list, then removes each trigger in a separate step. If the scheduler thread fires the one-shot trigger in between and the job store removes the completed trigger (`RAMJobStore.removeTrigger`, run under the store's lock once the trigger has no more fire times), then `unscheduleJob` returns false and `deleteJob` throws. The javadoc says `deleteJob` returns `true if the Job was found and deleted` and throws only `if there is an internal Scheduler error`. A trigger that completed normally is not one. The caller's request is already satisfied: the trigger is gone, and a non-durable job is removed with it. Yet the caller gets an exception, typically from a cancel button or a cleanup path that is racing a job that has just fired.

### Fix

**Candidate, verified:** treat a trigger that no longer exists as unscheduled:

```java
if (!unscheduleJob(trigger.getKey()) && checkExists(trigger.getKey())) {
    throw new SchedulerException(...);
}
```

- Verified with a shadowing `org.quartz.core.QuartzScheduler` in `probes/quartz-fix/` and `probes/quartz-fix-noagent/`: 3 of 3 passes each. The originals failed 3 of 3 each. The quartz jar is not signed, so the shadow in `target/test-classes` is the class that ran.
- Remaining window: the trigger could be removed and re-added under the same key between the two calls, in which case `checkExists` sees the new trigger and still throws. That is a narrower race than the original and was not tested. A fully atomic `deleteJob` would remove the job and its triggers in one job-store operation under the store lock.

## Vert.x 5.2.3: clean, one VERDICT false positive

Probe: `probes/vertx/VertxEventBusProbeTest`. One local consumer on address `probe`, `eventBus().send` from the six worker threads (non-Vert.x threads), an increment on a local async counter, and a `LocalMap.putIfAbsent` per body. `@AfterEach`: every message delivered exactly once, the consumer never ran on two threads at once, counter = increments, and map size = winners. All held over 1800 bodies.

SharedIteratorDetector reported a **VERDICT** (meaning "the code is wrong"):

```
[AsyncTest] SharedIteratorDetector trust=VERDICT
  - Iterator 'Iterator@1' accessed from 6 threads (async-test-worker-5, ... -3) via next - iterators carry mutable
    cursor state and are confined to a single thread; ...
```

Narrowing: of three variants of the probe that each keep one operation (`VxSendOnlyTest`, `VxCounterOnlyTest`, `VxMapOnlyTest`), only `send` draws the finding. `send` chooses a handler with `EventBusImpl.nextHandler`, which is `handlers.next()` on a `ConcurrentCyclicSequence<HandlerHolder>`. That class `implements Iterable<T>, Iterator<T>`, and its `next()` returns `elements[computeIndex(pos.getAndIncrement())]` on an immutable array. Its javadoc says: "The internal counter uses a volatile index, so it can be incremented concurrently by several threads without locking." It is a round-robin built to be shared, not a collection cursor.

Control `E23ConcurrentCyclicIteratorTest` is an `Iterator<String>` whose `next()` is `elements[floorMod(pos.getAndIncrement(), 3)]`, shared by 6 threads. Called through an `Iterator`-typed field, it draws the same **VERDICT**. Called through its concrete type, it is silent, because the weave matches the `Iterator.next` call site.

**Proposed fix (not implemented):** keep VERDICT for iterators returned by JDK collections, and report PROMPT for any other `Iterator` implementation. The detector cannot tell a cursor from a deliberately concurrent `next()`, and the library's own message says synchronization it cannot see may make the code correct. Pin it with E23 (expect PROMPT or silent).

## Mutiny 3.3.1: clean

`probes/mutiny/MutinyEmitterProbeTest`: one `Multi.createFrom().emitter(...)` subscriber, with `emit` from the six worker threads. Every item was delivered exactly once, and `onItem` never overlapped (Reactive Streams rule 1.3) over 1800 items. No detector output.

## Upstream

Reported upstream on 2026-12-07 as [quartz-scheduler/quartz#1564](https://github.com/quartz-scheduler/quartz/issues/1564), see [the upstream reports list](../upstream-reports.md).
