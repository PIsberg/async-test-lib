# What the agent is and why it exists

Part of the [Agent Instrumentation Guide](../AGENT.md).

## 1. What it is

`AsyncTestAgent` weaves a tiny inlined prologue into every **getter** and **setter** of your
application classes at class-load time. Each intercepted access publishes a
`(threadId, identifier, isWrite)` event into a lock-free ring buffer
(`TelemetryEventBuffer`), which a background daemon thread drains every millisecond. The
instrumented classes require **no modification** — you never write a
`recordFieldAccess("count", count)` call by hand.

**When you want it.** Reach for the agent when you want a detector like `AtomicityValidator`
to observe accessor traffic across your stress-test worker threads but do not want to (or
cannot) pepper production code with manual detector hooks. If you are happy calling the
`AsyncTestContext.*Detector()` recording methods explicitly, you do not need the agent at
all — it is strictly opt-in.

## 2. Why (motivation)

Manual `recordFieldAccess()` instrumentation has three problems the agent is designed to
solve.

### (a) It pollutes production code
Every field you want observed needs a detector hook next to it. That couples your production
service classes to the test framework, adds cognitive overhead, and has to be maintained as
the code evolves.

### (b) It perturbs the very races you are hunting (the Heisenbug)
Recording an event synchronously — capturing a stack trace, acquiring a lock, allocating a
list node — slows the recording thread. That timing change alone is often enough to make a
real data race stop reproducing, or to fabricate an ordering that never happens in
production. It also disturbs JIT profiling and scheduling. This observer effect is a classic
*Heisenbug*: the act of measuring changes the outcome.

### (c) It is omission-prone
A hook you forget to add is a bug you will never see. Coverage depends on discipline.

### How the design answers each

- **Load-time weaving → no source changes (answers a).** Byte Buddy rewrites bytecode as
  classes load; your source stays clean and framework-free.
- **Inlined `@Advice` → JIT-friendly, no stack-trace pollution (answers b).** The prologue is
  inlined at the call site, not invoked reflectively, so it does not appear in stack traces
  and costs little per access after JIT compilation.
- **Compile-time origin identifiers → allocation-free producer (answers b).** Getters are
  woven with `ReadAccessAdvice` and setters with `WriteAccessAdvice`. The read/write decision
  is bound at instrumentation time (a hardcoded `isWrite` flag), and the identifier is a
  single `@Advice.Origin("#t.#m")` constant baked into the woven class's constant pool. The
  prologue therefore does **no string concatenation and allocates nothing per call**.
- **MPSC lock-free pre-allocated ring buffer → minimal observer effect (answers b).**
  `TelemetryEventBuffer` claims a slot with one compare-and-set, writes the
  pre-allocated slot's fields, and publishes via a `VarHandle` release fence. No locks, no
  allocation on the producer path.
- **1 ms asynchronous drain → analysis off the hot path (answers b).** All the expensive
  work (routing events into detectors) happens on a background thread, not on the thread
  running your code.
- **Every accessor is woven → nothing to forget (answers c).** Scope is bounded by matchers,
  not by hand-placed hooks.

### Backpressure: producers spin-wait, they do not overwrite
The buffer has **16 384 pre-allocated slots** (a power of two). If producers ever outrun the
drain thread and the buffer fills, `publish()` **spin-waits** (`Thread.onSpinWait()`) until
the consumer advances — it does **not** overwrite undrained slots, so no event is silently
lost to overflow. For typical `@AsyncTest` invocation sizes the buffer is never full and the
spin path is never taken.

### Honest overhead notes
- The cost per access is low, not zero. With `fields=true` or `collections=true` on a library's own
  classes it was enough to hide a race the test's own checks catch without the agent
  ([limitations](limitations.md)).
- Every getter/setter of an instrumented class gains an inlined call. After JIT compilation
  this is very cheap, but it is not literally free.
- Startup cost scales with the number of classes woven. Weaving the entire classpath (the
  default `any()` match) is the worst case. Use `includes=` to bound instrumentation to your
  own packages and keep startup fast — see [Scope & filtering](scope-and-filtering.md#5-scope--filtering).
- Each woven access inside a `synchronized` method pays one `Thread.holdsLock` for every
  enclosing synchronized method on the stack, because an exception can release such a monitor
  without passing a woven return (#822). Measured on JDK 26 (#844): a lock-set read costs 1.5 ns
  with plain locks held and 17, 52 and 90 ns with 1, 3 and 6 synchronized methods enclosing it.
  No cheaper check is sound: a held monitor does not prove its method is still running when the
  same monitor is also held by an outer activation or an unwoven block, and nothing marks an
  exception unwinding past a method, so the verdict cannot be cached between events.
- Each call a JDK wrapper such as a `PrintStream` makes into a woven stream, reader or writer walks the
  stack to find the wrapper (#1982): 4 microseconds on JDK 21 and 1.3 on JDK 27, so a `println` of 70
  characters into a stream that overrides only `write(int)` takes 0.1 to 0.3 ms. A call that records more
  than eight accesses walks it a few times more: 25 and 16 microseconds for one that records 30. Calls
  your own code makes on the stream stop asking after 64 in a round and then cost 30 to 50 ns.
- Each volatile field the model has seen keeps up to four releases while its owner lives:
  measured at 340 bytes per field with one writer and 444 to 492 bytes with four to eight
  (#813, #844). Fields are held weakly, so the state goes with the owner. A reference slot
  that has been swapped with a `compareAndSet` keeps sixteen (#1328), since a swap is released
  after its store and a busy slot completes several between a read and the lookup that follows
  it: a slot written 16 times or more measured 1,289 to 1,743 bytes with one to eight writers,
  where the same writes to a slot nobody swaps measured 426 to 576. Its first swap also
  allocates an eight-entry table that lists the threads swapping it, and each time more threads
  swap it at once than its tables hold another, kept after, up to 32 tables (#1330); a table is
  about 72 bytes by layout arithmetic, not measured. The first release to leave a swapped slot's
  window of sixteen allocates a ring of references to the releases that last left it (#1331),
  about 300 bytes with room for 32 by the same arithmetic. The ring gets room for 32 more each time it is full,
  up to 1,024, and keeps those releases and their clocks alive: 70 to 100 KB for a slot swapped more than a thousand times,
  if a release costs there what it costs in the window. A number gets such a ring only once a reader came too late for
  the write it read.
- A field or container used for a guarded hand-off also keeps each object's put-back once it
  leaves those four (#1753): one small record per object and container, held weakly, at most
  4,096 objects per field or container. A pool of a few objects pays for a few records.
