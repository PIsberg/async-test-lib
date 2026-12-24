# Consuming agent events

Part of the [Agent Instrumentation Guide](../AGENT.md).

## 4. How to consume events

Weaving alone does nothing useful unless something consumes the drained events. There are
three levels of consumer, from highest to lowest.

### 4.1 `TelemetryBridge` — route agent events into a live detector

`TelemetryBridge` registers itself as the drain callback and forwards agent events — filtered
to your stress-test worker threads — into an `AtomicityValidator`, so agent-observed accesses
participate in the same cross-thread analysis as manually recorded ones.

```java
import se.deversity.asynctest.telemetry.TelemetryBridge;
import se.deversity.asynctest.diagnostics.AtomicityValidator;
import java.util.Set;

AtomicityValidator av = ...;          // a live per-test detector
Set<Long> workerIds = ...;            // ids of the stress-test worker threads
try (TelemetryBridge bridge = TelemetryBridge.activate(av, workerIds)) {
    // ... run the code under test on the worker threads;
    //     agent field-access events flow into av ...
}                                     // bridge.close() detaches here (idempotent)
```

Inside an `@AsyncTest` you can resolve the context's live validator with
`TelemetryBridge.forCurrentContext(workerIds)`, which calls
`AsyncTestContext.atomicityValidator()` for you (requires `includes = DetectorType.ATOMICITY_VIOLATIONS`
on the `@AsyncTest`, and an active context — call it from the worker/test body, not from a
`@BeforeEachInvocation` hook, where the context is not yet installed).

**What routes where.** The agent has method-name granularity only — it knows *that* a
getter/setter ran and on which thread, but has no field *value*. So the bridge routes to
exactly one detector:

A consumer of its own sees the same events, and not every read: a thread's read that repeats its
previous one, with nothing changed in between, is not sent again
([#1729](https://github.com/PIsberg/async-test-lib/issues/1729)). Do not count reads.

- **`AtomicityValidator` — routed.** Its cross-thread mixed read/write analysis
  (`analyzeAtomicity()`) depends only on the thread id and the read/write flag, both of which
  the agent supplies, and it tolerates a `null` value. Events are forwarded through
  `recordFieldAccessUnderLocks(String, Object, boolean, long, long)` so the access is attributed
  to the originating **worker** thread, not to the drain thread that replays it, and so it
  carries the locks that worker held.

  Those locks come from the weaver, not from the field: with `fields=true` it instruments
  `MONITORENTER` and `MONITOREXIT` as well, so a `synchronized (lock) { count++ }` tells the
  library which monitor was held and a field's accesses can be compared by what covered them. The
  comparison travels as a fingerprint captured on the worker at access time, because the ring
  buffer between the two threads is deliberately allocation-free and the drain thread holds none
  of what the worker held. A field always accessed under the same locks is not reported; one
  accessed under differing locks, or none, is.

  Two boundaries, both pinned by `FieldWeavingEndToEndTest`:

  - **Not under the accessor-only default.** Monitor weaving lives in `FieldAccessWeaver`, which
    the default attach never installs, so with neither `fields=true` nor `collections=true` the
    agent has no lock model. Either option installs it: `collections=true` weaves monitors without
    field instructions, because recording an access without knowing what lock covered it is how a
    correctly guarded `HashMap` gets reported as racing.
  - **`synchronized` methods are woven at entry and return.** A `synchronized` *method* carries
    the `ACC_SYNCHRONIZED` flag and contains no `MONITORENTER` instruction, so the weaver declares
    its monitor at the method's entry and releases it before each return (#822); an exception
    leaving the method releases nothing woven, and the lockset re-confirms such an entry with
    `Thread.holdsLock` whenever it is read. Each woven field access also passes its receiver, whose
    monitor is probed with `Thread.holdsLock`, and the monitor of the enclosing synchronized method
    outright. A field guarded by its owner's synchronized methods is not reported, and neither is
    one guarded by *another* object's synchronized method that every access runs under, in a
    helper, a static method or a lambda body it calls.
  - **A lock the JDK takes around a call into your code counts too**, though no woven instruction takes
    it (#1982, #2269). A call on a `Collections.synchronized*` wrapper, a `Hashtable` or a `Vector` names
    the monitor it will lock before it is made, and while `Thread.holdsLock` confirms it, what the call runs
    is guarded: the function given to `compute`, the action given to `forEach`, the comparator given to `sort`, the
    `removeEldestEntry` of an LRU map. A walk of a `ConcurrentHashMap` holds nothing and guards nothing.
  - **A stream of your own behind a JDK wrapper counts the wrapper's lock.** `new PrintStream(capture)`
    takes a lock for each `println` and calls `capture.write` under it. The methods of a woven
    `OutputStream`, `Writer`, `InputStream` or `Reader` that a wrapper calls ask the call stack whether a
    `PrintStream`, `PrintWriter`, `BufferedWriter`, `BufferedOutputStream`, `OutputStreamWriter`,
    `BufferedInputStream` or `InputStreamReader` called them, and then everything they touch, a counter, a
    list, a `StringBuilder`, counts as guarded. A thread that writes the stream directly, or resets it in a
    `synchronized` method of the stream, shares no lock with them and is reported. The stack does not say
    which wrapper it was: a wrapper per thread around one stream guards nothing, and is reported once two
    threads were inside the stream at the same time in that run.
  - **A flag that lends an object to one thread counts as a lock** (#2270). A hand-written pool sets
    `item.inUse = true` under its monitor after finding it `false`, and clears it when the item comes back;
    a busy flag with `wait` and `notifyAll`, a `Condition`, or a `start()` that returns `false` while running
    do the same. Between the two stores the thread that set the flag holds a lock of its own on it, whichever
    of `true` and `false` means taken. The store has to be reached only where the method has just found the
    other value in that object's field: `if (busy) return false;` or `while (busy) wait();`, not a test that
    goes on either way, and with no lock taken, wait, callback or call outside `java.*` in between. An object the method
    has just made counts too, for a pool that grows. For the rest of the run the flag counts no more on an object where a store took it while it
    was taken (a `Thread owner` that stores itself again aside) or without looking, where another thread cleared it, or where its stores share no lock; nor
    does a field that 32 stores took and nobody ever cleared, which marks something done.
    A `Thread owner` field is such a flag too (#2273): `owner = Thread.currentThread()` takes it where the
    method has just found `null` or the current thread there, so a hand-written lock that can be entered twice
    counts, and `owner = null` gives it back.
    A flag checked in one method and set in another, one a constructor sets, an `int` used as one, and a
    volatile flag are not recognised: declare those with `AsyncTestContext.holdingLock`.
  - **A mutex written on `AbstractQueuedSynchronizer` counts without implementing `Lock`** (#2271, #2272),
    and on the `long` twin too, from a `tryAcquire` that answers `true` to a `tryRelease` that does: so for
    `acquire` and its variants, for a `tryLock` that calls `tryAcquire` itself, and around a wait on its own
    condition. The class that has these two methods must be woven. Once two threads were in it at the same
    time, or one freed what another had taken, it counts no more in that run; one that lets two in counts in a
    run where they never meet. What the two methods themselves store in a plain field, a count of holds, still
    reads as unguarded. The synchronizer's own monitor is another lock. Only the lockset counts it: a sleep
    under such a mutex is not reported.
- **`VisibilityMonitor` — not routed.** Its analysis is value-equality based, so an access
  stream with no values carries no signal for it; worse, it rejects `null` values. Should a
  future agent version capture values, a value-aware overload can be added without breaking
  the current one.

`TelemetryBridge` is `AutoCloseable`; `close()` (equivalently `deactivate()`) restores the
registry's no-op callback and is idempotent. The registry holds a single callback, so keep at
most one bridge active at a time.

### 4.2 Raw callback — `TelemetryRegistry.start(callback)`

For a custom consumer, register any `DrainCallback` lambda directly:

```java
import se.deversity.asynctest.telemetry.TelemetryRegistry;

TelemetryRegistry.start((threadId, identifier, isWrite) -> {
    System.out.printf("%s %s by thread %d%n",
            isWrite ? "WRITE" : "READ", identifier, threadId);
});
// ... later ...
TelemetryRegistry.setCallback(null);   // detach (restore no-op)
TelemetryRegistry.stop();              // flush + stop the drain thread
```

`start(callback)` starts the drain thread if it is not already running, or swaps the callback
if it is. `setCallback(callback)` swaps the callback without touching the running/stopped
state. The registry holds a single callback — the last writer wins. The drain looks the callback
up for every event, so an event recorded after a swap reaches the new callback even when a drain
was already under way; before this a preempted drain could hand it to the callback it replaced.

`stop()` ends event delivery only. The happens-before edges the woven hooks report (queue
hand-offs, volatile and `AtomicReference` publication) go to the library's own in-memory model,
which needs no drain, so they keep ordering later runs in the same JVM. Until #891 a `stop()`
switched those off too, for the rest of the JVM, and every later woven hand-off read as a race.

> The agent's `premain`/`agentmain`/`selfAttach` install path calls `TelemetryRegistry.start()`
> with a **no-op** callback, so out of the box drained events are simply discarded. You must
> register a `TelemetryBridge` or a custom callback to see anything.

### 4.3 Advanced — `TelemetryRegistry.buffer()`

`TelemetryRegistry.buffer()` exposes the shared `TelemetryEventBuffer` for advanced consumers
that want to drive `drain(callback)` themselves or inspect `publishedCount()`. Most users
should not need this.

### The event identifier format
Agent-produced identifiers are **dot-separated**: `declaringClass.methodName`, e.g.
`com.example.OrderService.setCount`. This comes from the `@Advice.Origin("#t.#m")` pattern.
(Byte Buddy's origin parser **rejects** a doubled `##` escape, which is why the separator is a
literal `.` rather than a `#`.) The convenience overload
`TelemetryRegistry.recordAccess(threadId, className, methodName)` — used by tests and
examples, not the agent hot path — instead composes a `className#methodName` identifier and is
*not* allocation-free.
