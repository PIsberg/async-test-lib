# High-Precision Contention Engine

> Part of the [architecture documentation](../ARCHITECTURE.md).

## High-Precision Contention Engine (1.6.0+)

Four architectural improvements that address the baseline's contention precision, observer
effect, manual instrumentation overhead, and late detection of Loom pinning sites.

---

### 1. SpinContentionBarrier — Lock-Free Busy-Spin Barrier

**Package:** `se.deversity.asynctest.runner`

#### Baseline limitation
`CyclicBarrier` parks threads via `LockSupport.park()`.  When the last thread arrives it
wakes sleeping threads through the OS scheduler.  Threads are released staggered over
20–100 µs, dispersing the execution window and reducing the probability of triggering
true microsecond-level memory-ordering races.

#### Design
`SpinContentionBarrier` replaces OS-level parking with a VarHandle acquire/release spin:

- A `volatile int currentPhase` field (protected with manual cache-line padding `long` fields
  on both sides) tracks the barrier generation.
- An `AtomicLong arrivals` holds the phase an arrival belongs to in its high 32 bits and the
  arrivals in it in the low 32; each arriving thread increments it, reading its phase in the
  same step.
- The **last** thread to arrive opens the next phase with no arrivals and publishes it via
  `VarHandle.setRelease`.  All spinners observe the change via `VarHandle.getAcquire` and
  return simultaneously within a sub-microsecond window.
- `Thread.onSpinWait()` emits the `x86 PAUSE` / `ARM YIELD` hint to reduce pipeline stalls
  during the spin, and the interrupt flag is checked every 64 iterations for clean teardown.
  An interrupted thread takes back its arrival with a compare-and-set that succeeds only while
  its phase is still open, then throws `InterruptedException`, so its peers are never released
  short and its own next await counts once (#1504). If the phase was released as the interrupt
  landed, the thread goes through as released with its interrupt status set again.

#### Integration
`ConcurrencyRunner.createBarrier(threads, timeoutMs, useVirtualThreads)` returns a
`ContentionBarrier` functional interface. Enable the spin variant at runtime with:

```
-Dasync-test.spin-barrier.enabled=true
```

The default remains `CyclicBarrier`. When `@AsyncTest(useVirtualThreads = true)` is set, the
property is ignored and the `CyclicBarrier` path is always used: neither `Thread.onSpinWait()`
nor `Thread.interrupted()` is a virtual-thread scheduling point, so with more participants
than carrier threads the spinners occupy every carrier while the remaining participants can
never mount to arrive — a livelock that burns the whole round budget and reports a spurious
timeout with zero detector activity.

---

### 2. TelemetryEventBuffer + TelemetryRegistry — Lock-Free Ring Buffer

**Package:** `se.deversity.asynctest.telemetry`

#### Baseline limitation
Synchronous writes to thread-local lists during detector `recordAccess()` calls change the
scheduling pattern of the recording thread — the overhead of a lock acquisition or stack
trace capture slows the thread enough to prevent the race from manifesting
(**Heisenbug / observer effect**).

#### Design — TelemetryEventBuffer
An MPSC (multi-producer single-consumer) ring buffer modelled after the
[LMAX Disruptor](https://lmax-exchange.github.io/disruptor/) pattern:

| Concern | Solution |
|---------|----------|
| Slot claim (producer) | `AtomicLong.compareAndSet` pre-claim — no lock; the claim only happens once the slot is known free, so a full buffer can be abandoned without wedging the consumer on an unpublished sequence |
| Publication signal | `VarHandle.setRelease` on the per-slot `sequence` field |
| Consumer ordering | `VarHandle.getAcquire` check before processing each slot |
| Allocation on hot path | Zero — all `AccessEvent` slots are pre-allocated at construction |
| Capacity | Power-of-two (default 16 384); on overflow producers **spin-wait** (`Thread.onSpinWait()`) until the consumer drains — slots are never overwritten. If the buffer stays full with **no consumer progress for ~1s** (drain thread stopped or dead), `publish` drops the event and counts it in `droppedCount()` instead of spinning forever — an unbounded spin turned every woven thread into a busy-spinning hostage once the shutdown hook had stopped the drain |

**Key API:**

```java
buffer.publish(threadId, "com.example.OrderService.setCount", isWrite); // producer hot path
buffer.drain(callback);                                                 // single consumer thread
```

#### Design — TelemetryRegistry
The public entry points, all static, that woven code and the runner call. The shared buffer and its daemon drain
thread (scheduled at 1 ms intervals) are in `TelemetryDrain`, a field or array access is recorded by `FieldEvents`, a
hand-off, thread start or task by `HandOffEvents`, and what the agent said when it attached is in `AgentAttachment`;
the four are package-private (#2333).  The advice hot path is `recordAccess(threadId, qualifiedName, isWrite)`
(1.7.0+): it receives an already-combined constant-pool identifier and a pre-decided
`isWrite` flag from the split getter/setter advice, so it does no string work and stays
allocation-free and lock-free.  A convenience `recordAccess(threadId, className, methodName)`
overload (which composes the identifier and derives `isWrite` from the method prefix) is
retained for tests and documented examples but is not used on the hot path.

---

### 3. AsyncTestAgent — Java Agent Bytecode Instrumentation

**Package:** `se.deversity.asynctest.agent`  
**Dependency:** `net.bytebuddy:byte-buddy`, `net.bytebuddy:byte-buddy-agent` (self-attach)

> **User-facing guide:** [AGENT.md](../AGENT.md) — attachment (at startup, as a runtime fallback, or three explicit ways), event
> consumption, scope/filtering, diagnostics, limitations, and troubleshooting.

#### Baseline limitation
Detectors that rely on manual `recordFieldAccess("count", count)` calls require production
code to carry testing hooks, coupling production and test concerns and polluting JIT profiling.

#### Design
`AsyncTestAgent` is a [Byte Buddy](https://bytebuddy.net) Java agent that instruments
getter/setter methods at class-load time:

```
attach → premain()/agentmain()/selfAttach() → install() (shared, at-most-once via AtomicBoolean CAS)
       → AgentBuilder with DiagnosticListener
       → ignore(): java.*, jdk.*, sun.*, com.sun.*, net.bytebuddy.*, se.deversity.asynctest.*,
                   synthetic types, bootstrap-loaded types (+ any excludes= prefixes)
       → type(): any()  OR  the OR of includes= prefixes
       → ReadAccessAdvice.enter()  injected before each getter (isWrite=false)
       → WriteAccessAdvice.enter()  injected before each setter (isWrite=true)
       → TelemetryRegistry.recordAccess(threadId, qualifiedName, isWrite) called transparently
```

The advice `enter` methods are inlined at the call site by Byte Buddy (not called via
reflection), so they do not appear in stack traces and incur minimal overhead after JIT
compilation.  Splitting the advice by read/write moves the access-kind decision to
instrumentation time, and each advice passes a single `@Advice.Origin("#t.#m")` identifier
— a constant-pool string (`declaringClass.methodName`, e.g. `com.example.OrderService.setCount`)
— so the prologue performs no string concatenation and allocates nothing per call. (The `#t.#m`
pattern uses a literal `.` separator because Byte Buddy's origin parser rejects a doubled `##`
escape.) The deprecated 1.6.0 `FieldAccessAdvice` is retained for binary compatibility but is
no longer bound.

**Scope guards** re-establish Byte Buddy's default ignores (a bare `ignore(...)` would replace
them), preventing recursive instrumentation of `java.*`, `jdk.*`, `sun.*`, `com.sun.*`,
`net.bytebuddy.*`, and `se.deversity.asynctest.*` itself, plus synthetic (bar Kotlin multifile
facade parts, #1107) and bootstrap-loaded types. `agentArgs` (parsed by `AgentOptions`) tunes scope: `includes=` narrows the positive
match to the named prefixes; `excludes=` appends extra ignore prefixes; `debug=true` turns on
the `DiagnosticListener`'s verbose logging (per-type `Instrumented` lines + full error stack
traces). Absent/blank args preserve the default `any()` behavior. A `DiagnosticListener`
(installed always) logs a one-line `[ASYNC-TEST-AGENT] Failed to instrument <type>: <throwable>`
for weaving errors that Byte Buddy would otherwise swallow.

#### Attachment
The agent JAR (`async-test-agent`; the manifest moved there in the module split) is the agent-capable artifact — its MANIFEST contains:
```
Premain-Class: se.deversity.asynctest.agent.AsyncTestAgent
Agent-Class:   se.deversity.asynctest.agent.AsyncTestAgent
Can-Retransform-Classes: true
Can-Redefine-Classes: true
```

Three attachment paths, all routed through the shared `install(...)`:

- **Static attach** — `-javaagent:async-test-agent-<version>.jar[=<agentArgs>]` → `premain`.
  Classes are woven as they load; no retransformation.
- **Dynamic attach** — the Attach API or `selfAttach` → `agentmain`. Installs with
  `RedefinitionStrategy.RETRANSFORMATION` + `disableClassFormatChanges()`, so accessors of
  classes loaded **before** attach are re-woven in place (the `@Advice` adds no members, so the
  schema is unchanged and retransformation is schema-safe — verified by `SelfAttachTest`).
- **`AsyncTestAgent.selfAttach()` / `selfAttach(String)`** — obtains an `Instrumentation` via
  `ByteBuddyAgent.install()` and routes through the dynamic path; idempotent via the shared CAS
  gate; throws `IllegalStateException` (with `-javaagent` fallback advice) when the JVM forbids
  self-attach (needs `-Djdk.attach.allowAttachSelf=true`).

#### Consuming events — `TelemetryBridge`
The install path starts `TelemetryRegistry` with a **no-op** callback, so drained events are
discarded unless a consumer is registered. `TelemetryBridge` (in
`se.deversity.asynctest.telemetry`) is the built-in consumer: `activate(AtomicityValidator,
Set<Long> workerThreadIds)` registers it as the drain callback and forwards worker-thread
events into the validator via the explicit-thread-id overload
`AtomicityValidator.recordFieldAccess(String, Object, boolean, long)` (attributing the access
to the originating worker thread, not the drain thread). It routes to `AtomicityValidator`
**only** — `VisibilityMonitor` needs field values, which the agent does not capture. The bridge
is `AutoCloseable` (try-with-resources), idempotent on `close()`, and filters out non-worker
thread ids. `forCurrentContext(Set<Long>)` resolves the validator via
`AsyncTestContext.atomicityValidator()`.

#### What the filter cannot see

`workerThreadIds` holds the ids of the runner's own workers, and each worker adds its id as it
starts. The bridge also forwards the threads the workers hand work to (#745). A woven
`Thread.start`, `Thread.Builder` start or `Thread.startVirtualThread` (#834) publishes which
thread started which, and a thread started by a forwarded thread
is forwarded from its first access. A task submitted to a JDK executor, or to
`CompletableFuture.supplyAsync`/`runAsync`, runs wrapped, and the wrapper publishes a token when
it is submitted and again around the task, so the pool thread is forwarded while it runs a task a
forwarded thread submitted, and not before or after. A `java.util.Timer` task cannot be wrapped,
since the caller keeps `cancel()` and `scheduledExecutionTime()` on the object it holds, so a woven
`schedule` records the task and its token instead, and the woven `run()` of a `TimerTask` subclass
publishes the token around itself on the timer thread; a periodic task, a timer's or a
`ScheduledThreadPoolExecutor`'s, takes a fresh token for each run (#1351, #2290). Those events travel through the same ring
as the accesses, ahead of anything the new thread or task publishes, and the bridge judges them
when they drain. A bridge is one run, so a thread that outlives its run, or a pool shared by
several tests, contributes to a later run only what that run's own workers hand it. Each task
start and end also carries how many wrapped tasks the thread is running, so an end the ring lost
does not leave the pool thread forwarded after the task: the thread's next start or end ends the
frames it missed (#834).

Work handed over any other way is still dropped: a thread started in code the agent does not
weave, a task given to `execute` on a `ThreadPoolExecutor` subclass or on an executor outside
the JDK, and a pool thread's work outside a wrapped task. A dependent `CompletableFuture` stage's
function runs wrapped like a submitted task, so a pool thread running one the body registered is
forwarded while it runs (#741, #834). A
clean atomicity report means *the workers and their woven hand-offs were clean* rather than *the
code was clean*. Since 1.11.2 the gap is announced rather than silent. The bridge counts what it
dropped (`droppedNonWorkerEvents()`), and `ConcurrencyRunner` logs one line per test at INFO when
the count is non-zero:

```
runner.telemetry.unattributed test=… events=42 reason="…" hint="…"
```

To get evidence from that work, start it with `Thread.start` or submit it to a JDK executor from
the `@AsyncTest` workers, or run it on the workers themselves. Where the hand-off is inside code
you cannot change, such as the JDK's `HttpClient` handing a body publisher to its executor,
`-Dasynctest.attributeUnownedThreads=true` counts an agent event on a thread no run owns as the
run's while no other `@AsyncTest` run has overlapped it (`RunOverlap.overlappedNow()`, sticky, so
events drained after an overlap or after the run exited are never attributed), never counting the
thread running the run, and the runner logs `runner.telemetry.unowned-attributed test=… events=…`
(#2096). The same predicate backs `AsyncTestContext.agentContext()` and
`SelfGuard.Scope.current()` once a thread's bound, lent and spawned lookups all miss, so the agent's
collection, shared-instance and executor hooks, and the threads and tasks such a thread starts,
work for the run too (#2253); the runner registers it with `attributeUnownedThreads` and clears it
in its `finally`. It is off by default: such a thread may be one an earlier test left running. Under
JUnit parallel execution it is refused: an ordinary `@Test` running beside the run is something
`RunOverlap` does not count, so `AsyncTestInvocationInterceptor` reads
`junit.jupiter.execution.parallel.enabled` and hands it to the runner (`ConcurrencyRunner.junitParallel`),
which then attributes nothing and logs `runner.telemetry.unowned-refused` (#2252).

---

### 4. StaticPinningScanner — Compile-Time Pinning Pre-Scanner

**Package:** `se.deversity.asynctest.analysis`  
**Dependency:** `org.ow2.asm:asm`

#### Baseline limitation
`VirtualThreadPinningDetector` finds pinning at runtime, but only if the pinning code path
is exercised during the stress-test window.  Rarely-executed synchronized blocks that call
blocking operations go undetected until production load triggers them.

#### Design
`StaticPinningScanner` walks compiled `.class` files using the ASM bytecode library and flags
any method that calls a **blocking JDK method** while inside a `MONITORENTER` block:

```
MONITORENTER detected → monitorDepth++
Method call detected  → if monitorDepth > 0 && isBlockingMethod(owner, name) → PinningSite
MONITOREXIT detected  → monitorDepth--
```

The `BLOCKING_METHODS` set covers `Thread.sleep`, `Object.wait`, socket I/O,
`FileInputStream/OutputStream`, `Selector.select`, `Process.waitFor`,
`Condition.await*`, and `BlockingQueue.take/put`.

**Key API:**

```java
// Scan a single class from its bytes
List<PinningSite> sites = StaticPinningScanner.scanClass(classBytes);

// Scan all .class files under a build output directory
List<PinningSite> sites = StaticPinningScanner.scanDirectory(Path.of("target/classes"));

// Use as a JUnit @BeforeAll guard
@BeforeAll
static void noPinningSites() throws IOException {
    var sites = StaticPinningScanner.scanDirectory(Path.of("target/classes"));
    assertTrue(sites.isEmpty(), "Pinning sites detected:\n" + sites);
}
```

**Known limitation:** nesting depth is tracked per method body only.  Cross-method
synchronization (e.g. a `synchronized` method calling a blocking helper) is not detected
without inter-procedural analysis.

---

### Component Map (1.6.0)

```
runner/
  SpinContentionBarrier      ← lock-free barrier; enabled via system property
  ConcurrencyRunner          ← createBarrier() selects spin vs. cyclic at runtime

telemetry/
  TelemetryEventBuffer       ← MPSC ring buffer, zero allocation on publish(); spin-wait backpressure
  TelemetryRegistry          ← global singleton; daemon drain thread; setCallback() hook
  TelemetryBridge            ← DrainCallback → AtomicityValidator; AutoCloseable, worker-id filtered

agent/
  AsyncTestAgent             ← premain / agentmain / selfAttach; shared install(); DiagnosticListener
  AgentOptions               ← parses includes=/excludes=/debug= from agentArgs
  ReadAccessAdvice           ← inlined getter Advice (isWrite=false); calls TelemetryRegistry.recordAccess
  WriteAccessAdvice          ← inlined setter Advice (isWrite=true);  calls TelemetryRegistry.recordAccess

analysis/
  StaticPinningScanner       ← ASM ClassVisitor; produces List<PinningSite>
```

---

**Last Updated**: May 2026
**Version**: 1.6.0-SNAPSHOT
