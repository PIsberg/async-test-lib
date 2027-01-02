# Detector Catalog

`async-test-lib` includes **179 detectors** organized across different phases. The phase files linked below hold a categorized catalog detailing the most critical concurrency bugs detected by the library, accompanied by "Buggy Code" vs. "Fixed Code" examples.

## Detectors by phase

The numbered detector entries live in [`detector-catalog/`](detector-catalog/), grouped by phase in the order the entries were added. Severity, trust tiers and feeds stay here because every entry refers to them.

| Document | What it covers |
|----------|----------------|
| [01-foundations.md](detector-catalog/01-foundations.md) | Entries 1 to 8. Phases 1 to 3: deadlock, visibility, carrier pinning, pool deadlock, lock and ThreadLocal leaks, non-atomic collection updates, livelock |
| [02-phase-2-core-and-monitors.md](detector-catalog/02-phase-2-core-and-monitors.md) | Entries 9 to 28. Phase 2 core and monitors: false sharing, ABA, lock order, memory ordering, semaphores, CompletableFuture, SimpleDateFormat, parallel streams |
| [03-phase-2-additional-and-utilities.md](detector-catalog/03-phase-2-additional-and-utilities.md) | Entries 29 to 44. Phase 2 additional concurrency and utilities: latches, barriers, locks, double-checked locking, Phaser, StampedLock, ForkJoinPool |
| [04-hygiene-and-resources.md](detector-catalog/04-hygiene-and-resources.md) | Entries 45 to 52. Phases 3 and 4: races, busy-waiting, atomicity, interrupts, thread leaks, sleep in a lock, unbounded queues, starvation |
| [05-common-types-and-virtual-threads.md](detector-catalog/05-common-types-and-virtual-threads.md) | Entries 53 to 62. Phases 5 and 6: Calendar, shared collections, Timer, copy-on-write, StringBuilder, structured concurrency, ScopedValue, virtual threads |
| [06-patterns-lifecycle-environment.md](detector-catalog/06-patterns-lifecycle-environment.md) | Entries 63 to 81. Phases 7 to 9: HTTP clients, stream closing, caches, executor shutdown, nested monitors, InheritableThreadLocal, ConcurrentMap recursion, ForkJoinTask blocking |
| [07-types-and-operations.md](detector-catalog/07-types-and-operations.md) | Entries 82 to 96. Phases 11 and 12: Matcher, DecimalFormat, WeakReference, MessageDigest, MDC, system properties, explicit GC, deprecated thread APIs, uncaught exceptions |
| [08-categories-primitives-async.md](detector-catalog/08-categories-primitives-async.md) | Entries 97 to 110. Phases 13 to 15: daemon threads, notify, SecureRandom, JDBC connections, stateful crypto, this-escape, ThreadLocalRandom, spurious wakeups, tryLock |
| [09-stateful-jdk-and-coordination.md](detector-catalog/09-stateful-jdk-and-coordination.md) | Entries 111 to 120. Phases 17 and 19: ByteBuffer, charset coders, checksums, FileChannel position, iterators, contended atomics, JSON mappers, latches, executors, futures |
| [10-jdk-25-26.md](detector-catalog/10-jdk-25-26.md) | Entries 121 to 126. Phases 16 and 18: StableValue, StructuredTaskScope, Gatherer, LazyConstant, final-field mutation and KDF, wired into `detectAll` |
| [11-flow-and-ffm.md](detector-catalog/11-flow-and-ffm.md) | Entries 127 to 135. Phases 19 and 20: Flow publishers, confined arenas, memory segments, VarHandle, records, static-init deadlock, virtual-thread pooling, thread-per-task, SplittableRandom |
| [12-futures-scale-structured.md](detector-catalog/12-futures-scale-structured.md) | Entries 136 to 149. Phases 22 to 24: CompletableFuture publication, lambda capture, virtual-thread scale, JDK 26 scopes and lazy constants |
| [13-lifecycle-and-io.md](detector-catalog/13-lifecycle-and-io.md) | Entries 150 to 163. Phase 27: resource lifecycle, I/O and context hand-off: a close racing its operations, a pooled object used after return, returned twice or lent twice, an alien callback run under its caller's lock, blocking I/O made under a lock, a timed-out attempt that still writes, context lost across an async hand-off, FileLocks taken by two threads of one JVM, selector key sets used off the loop, asynchronous channel overlaps and buffers in flight, mapped buffers used after unmap or past truncation, coroutines that catch their own cancellation and go on, coroutines still running after the run ends, overlapping emit on a FlowCollector and coroutines stuck on an open Channel, virtual threads holding their carrier inside blocking native calls |
| [14-synchronizers-and-executors.md](detector-catalog/14-synchronizers-and-executors.md) | Entries 164 to 179. Phase 28: misused synchronizers, executors and JDK services: a lock or condition used through its intrinsic monitor, a future whose task a full pool dropped in silence, one `ServiceLoader` used by several threads, a pool its unbounded queue keeps at its core size, a Cleaner action that blocks the Cleaner's thread, a file written after another thread had written it since the check, a blocking call inside the function of a `ConcurrentHashMap`, a `CompletableFuture` completed under a lock, a live view read while its collection changes, a context class loader left on a pool thread, a cleaning action that holds its own object, an SSLEngine two threads wrap with, a park with a lock held or an interrupt nobody clears, a compare-and-set that fails on an equal value, a class loader threads share that locks itself, shutdown hooks that pile up |

## Severity

Every detector states a severity, and the code is where it is stated. The severities a detector
puts in its structured findings (`Violation`) win; then a marker in its report text; then an entry
in `DetectorDefaultSeverity`. Since #801 every detector here keeps structured findings, at the
severity its text or its table entry gave before, so the table is empty. Three have moved since:
`LockLeakDetector`, `ThreadLeakDetector` and `BlockingQueueDetector` state `HIGH`, the value the
`failOn` gate has judged them at since 1.12.4 (#1583). Nothing is inferred any
more: until #291 a detector that wrote no marker had its severity guessed by
`IssueSeverity.fromReport`, which returned `HIGH`, and 86 of the 142 wrote none, so `failOn = HIGH`
failed on a resource left open exactly as it failed on a lost update.

The four levels mean what `IssueSeverity` defines them to mean, and that definition is what settles
an argument about a particular detector:

| Level | Definition |
|---|---|
| `CRITICAL` | Application will hang, deadlock, or crash |
| `HIGH` | Data corruption, incorrect results, or lost updates possible |
| `MEDIUM` | Performance degradation, resource leaks, or thread starvation |
| `LOW` | Minor inefficiencies or best practice violations |

Seven entries below were changed from `HIGH` to `MEDIUM` when the declarations were written,
because the catalog had drifted from that definition and from itself: it ranked one resource leak
`HIGH` and another `MEDIUM`. Leaks are `MEDIUM` by the definition above, so the leak detectors,
thread-pool health and ForkJoinTask blocking say so. A leaked thread is the exception: it is `HIGH`,
because a build at `failOn = HIGH` has failed on one since 1.12.4 (#1583). This is a real change to what a
`failOn = HIGH` gate fails on; the changelog carries the upgrade note ([CHANGELOG-ARCHIVE.md](CHANGELOG-ARCHIVE.md) for 1.13.2 and older).

`DetectorSeverityMarkerTest` enforces that every detector states a severity somewhere, that the
declaration table never shadows a detector that states its own, and that an `ADVISORY` tier
detector cannot claim `CRITICAL` or `HIGH`. `StructuredViolationCoverageTest` enforces that a
report with issues carries at least one structured finding, for every detector outside its
shrink-only list of reports that still state severity in text alone.

## Trust tiers

Before using any of these as a merge gate, know which kind of statement it makes. The tier is a
property of the detector, and it decides whether a finding means "your code is wrong" or "go and
check something".

| Tier | What a finding means | Use it to |
|---|---|---|
| **VERDICT** | The detector distinguishes broken code from the correctly synchronized version of that same code, deciding from the JVM's own state or from synchronization it can see. Silence is informative too. | Fail a build |
| **FACT** | The report states something observed or recorded, not inferred. The claim is true of what was seen; whether it is a bug in your design is your call. | Fail a build once you agree the pattern is wrong for you |
| **PROMPT** | The detector saw a pattern it cannot fully model, most often a shared object whose lock it has no way to see. Correct code that shares an object produces the same signal as a race. | Open a ticket, not fail a build |
| **ADVISORY** | A performance or hygiene note, not a correctness claim. | Read it, gate on nothing |

**The tier is in the code, not in this document.** `DetectorTrust` classifies all 179, the runner
prints the tier above every finding, every `Violation` carries it as a `trustTier` attribute (and,
for a report that grades its findings, each finding's tier in report order as `findingTiers`), and
`@AsyncTest(minTrust = TrustTier.VERDICT)` restricts the `failOn` gate to the tiers you name.
`DetectorTrustCoverageTest` fails the build if a detector is unclassified, if a row names a
detector class the factories do not construct, if anything reaches VERDICT without naming
both-directions evidence that resolves, or if a tier is above the cap of the detector's evidence
class. This section is the narrative; the table in the code is the
authority, and the two cannot drift silently.

This is measured rather than asserted. Two evals run each covered detector against a buggy variant
*and* against a synchronized twin that records the identical event stream while holding a real
lock, and the results are published in
[analysis/detector-accuracy-eval.md](analysis/detector-accuracy-eval.md).
`DetectorAccuracyEvalTest` covers at least one detector per mechanism class, with the per-detector
outcome in that document. `SharedTypeAccuracyEvalTest` covers the whole `SHARED_*` family, the 19 that watch a
non-thread-safe JDK type: 19 of 19 fire on unguarded sharing, and 17 of 19 stay silent both on the
`synchronized (instance)` twin and on a twin guarded by a declared `ReentrantLock`. The same 17
still fire when the two threads take *different* locks, which is a race no matter how many locks
are held. The twins that do fire on correct code share one cause - the guard is a lock nothing
told the library about.

**VERDICT in the code, each with both directions measured, from two sources.** Two are backed by
tests in this repository, which the gate resolves by reflection: `DEADLOCKS` and
`COMPLETABLE_FUTURE_COMPLETION_LEAKS`. Eight more had such tests and
are no longer VERDICT, six for the reason under "A pair is necessary, not sufficient" below, and
`ATOMIC_NON_ATOMIC_UPDATE` and `LOCK_ORDER` because each now grades its findings (#1157, #1972):
a lock-order inversion or cycle is still graded VERDICT one by one, and the row carries the PROMPT
of a lock held through a wait. Both of the two are in the `ESSENTIALS` preset, so a
`minTrust = VERDICT` gate on that preset fails on those two alone.

The rest are backed by the corpus eval's pair lanes, where the pair is two uses of an
unmodified third-party class rather than a twin written here. Eleven were registered in the first
wave; forty-four followed on 2026-09-07, when it turned out they had been measured all along. The
promotion channel and its bar were built when the recording lane held twelve pairs; the lane grew
to 129 and nothing went back, because registering a pair is a manual step and no gate noticed one
that skipped it. The library's own gate asks whether a VERDICT has evidence and never the reverse.
So those detectors reported at PROMPT for a fortnight while a measurement that met the bar ran
green every night, and a build gated on `minTrust = VERDICT` ignored every one of them.

`EveryEligiblePairIsPromotedOrExplainedTest` in the corpus module now derives eligibility from the
rows rather than from a list, and fails until a qualifying pair is either registered or explained,
so the backlog cannot rebuild. A pair qualifies when the detector is at PROMPT, its evidence class
can carry VERDICT, both halves name the same class, and - in the recording lane - both reach the
detector through the same
`record*`/`register*` methods, so what separates them is the state those calls carry and nothing
else. Agent-lane bodies make no such calls, the woven call sites being the input, and
`AgentRowPremise` holds them to the same property instead.
[`META-INF/async-test/verdict-evidence-corpus`](../async-test-lib/src/main/resources/META-INF/async-test/verdict-evidence-corpus)
names each pair and both modules check it, which is what keeps the tier from outliving the
measurement.

**A pair is necessary, not sufficient.** A detector whose finding is the test's own `record*`
call fires on the body that makes the call and stays silent on the one that does not, so it meets
the both-directions rule by construction; so does one that counts threads or compares a number
with a threshold, given a pair on the right side of it. `ExecutorDeadlockDetector` was a CRITICAL
VERDICT that way while its finding was a lifetime counter of recorded waits. Since 2026-09-26
every row in `DetectorTrust` also names what its detector decides from, read from its record path
and `analyze()`, and the class caps the tier. `DetectorTrustCoverageTest` refuses a row above its
cap, and the report path lowers a graded finding above its detector's cap, or above the cap of the
evidence the finding itself names, before the gate reads it.
The class is declared by hand, so `DetectorEvidenceMatchesCodeTest` checks it against the
detector's source: a `CONTEXTUAL` row whose detector reads no lockset, monitor probe or
happens-before edge fails, and so does a row other than `CONTEXTUAL` or `OBSERVED` whose detector
reads one, unless the test names the finding path that decides without it. It names these rows
that way today, each with that path: `CONCURRENT_MODIFICATIONS`, `ATOMICITY_VIOLATIONS` and
`CACHE_CONCURRENCY`. Five more checks separate the other classes as far as the source shows them.
An `OBSERVED` row needs a detector the agent or the JVM feeds, or one that asks a live object for
its state (`isLocked`, `Thread.isAlive`, `CyclicBarrier.isBroken`, a thread dump, reflection on the
instance). A detector the agent or the JVM feeds and that is classified below `OBSERVED` and
`CONTEXTUAL` must have the path that holds it there named: `ATOMICITY_VIOLATIONS` and
`BLOCKING_QUEUE` for a record method or a finding the feed does not decide, `LIVELOCKS` for
thresholds over thread dumps, `STATIC_INIT_DEADLOCK` for having no grade above FACT. A graded
detector's class must be one its grades name. And an ungraded detector above `HEURISTIC`'s cap that
names a threshold must say why the threshold decides no finding: `VIRTUAL_THREAD_CONTEXT_LEAKS`,
`SCOPED_VALUE`, `STABLE_VALUE_MISUSE` and `LAZY_CONSTANT_MISUSE` each print a warning section when a
count crosses one, and their `hasIssues()` does not read it. A `HEURISTIC` row's detector names
its threshold, an identifier containing `THRESHOLD`, since a number over what was recorded is what
that class says decides it (#756). Every list of named rows may only shrink. What stays undecided:
a JDK query in a lower class (asking whether the recording thread is virtual is not observing the
finding), and whether a finding is the record call itself (`ASSERTED`) or a thread count over
records (`CONTEXT_FREE`).

| Evidence | The detector decides from | Highest tier |
|---|---|---|
| `OBSERVED` | the real JVM object or thread (it asks the lock, barrier, queue or thread its state), or events the agent wove into the bytecode | VERDICT |
| `CONTEXTUAL` | recorded accesses, after consulting synchronization it can see: the per-round lockset, declared locks, the invocation round, a happens-before or hand-off edge | VERDICT |
| `ASSERTED` | the recorded call itself: a call named after the defect, a flag argument, or arithmetic over declared events | FACT |
| `CONTEXT_FREE` | recorded accesses judged by "more than one thread touched it" | PROMPT |
| `HEURISTIC` | a timing threshold, a ratio or a count | PROMPT |

A detector that decides differently on different paths takes the class of its weakest path,
because its tier applies to every finding it makes. An agent-fed detector is classified by its
woven feed, which delivers the same events its record methods take, unless a record method the feed
does not replace or a finding the feed does not decide holds it lower, which the check above makes
it name. The caps moved these rows:

- **VERDICT to FACT, `ASSERTED`:** `CONCURRENT_MODIFICATIONS`, `RESOURCE_LEAKS`,
  `DOUBLE_CHECKED_LOCKING`, `INTERRUPT_MISHANDLING`, `CALENDAR` (its recorded-error path),
  `MUTABLE_MAP_KEY`, `NESTED_MONITOR_LOCKOUT`, `THREAD_LOCAL_CONTAMINATION`,
  `SYNCHRONIZED_COLLECTION_ITERATION`, `CONCURRENT_MAP_COMPUTE_RECURSION`, `PUBLIC_LOCK_EXPOSURE`,
  `FORK_JOIN_TASK_BLOCKING`, `OPTIMISTIC_READ_VALIDATION`, `CF_COMMON_POOL_BLOCKING`,
  `INTERRUPT_SWALLOWING`, `MDC_CONTEXT_LEAK`, `UNCAUGHT_EXCEPTION_HANDLER`,
  `SPURIOUS_WAKEUP_HAZARD`, `LOCK_UPGRADE_DEADLOCK` (its recorded-hold fallback),
  `COMPLETABLE_FUTURE_BLOCKING_CALLBACK`, `EXECUTOR_DEADLOCK` and `FUTURE_BLOCKING`.
- **VERDICT to PROMPT, `HEURISTIC` or `CONTEXT_FREE`:** `COMPLETABLE_FUTURE_EXCEPTIONS` (a future
  older than 100 ms with no handler), `LOCK_LEAKS` (a hold over 5 s), `BLOCKING_QUEUE` (90% of
  capacity), `THREAD_LEAKS` (the opt-in auto mode's thread count), `BUSY_WAITING` (10,000
  iterations), `SIMPLE_DATE_FORMAT` and `STRING_BUILDER` (a recorded error while more than one
  thread touched the instance), `LAZY_INIT_RACE` (two threads saw null) and
  `GATHERER_CONCURRENCY_MISUSE` (two integrating threads).
- **FACT to PROMPT:** `VISIBILITY` (two threads recorded different values in one round),
  `THREAD_LOCAL_CACHE_DEGRADATION`, `SCOPE_JOINER_MISUSE`, `SCOPE_CONFIGURATION_MISUSE` and
  `LAZY_COLLECTION_MISUSE`, each on a count threshold or a thread count.

Six of those lost their tier to one secondary path beside a primary one: `LOCK_LEAKS`,
`BLOCKING_QUEUE`, `THREAD_LEAKS`, `CALENDAR`, `SIMPLE_DATE_FORMAT` and `STRING_BUILDER`. Since
#754 their reports grade each finding by its path, as the split-tier detectors below do, and the
primary finding carries what its own evidence allows. Three get VERDICT back: a tracked thread
`Thread.isAlive()` still answers for (`THREAD_LEAKS`, `OBSERVED`), and a shared calendar,
formatter or builder with no common lock in the per-round lockset (`CALENDAR`,
`SIMPLE_DATE_FORMAT`, `STRING_BUILDER`, `CONTEXTUAL`). Two get FACT, because their primary finding
is arithmetic over recorded calls: an acquire with no release or a lock left held (`LOCK_LEAKS`),
and an offer whose `false` was discarded (`BLOCKING_QUEUE`), which may also be a lossy queue by
design. Since #837 `LOCK_LEAKS` asks a `ReentrantLock` too: a counted leak the lock still holds,
for a holder that has ended or sits idle in its pool, is VERDICT on `OBSERVED` evidence, by the
same holder test `REENTRANT_LOCK` uses, and the detector is classified `OBSERVED`. A holder still
running, a lock that is free, and any other JDK `Lock` keep the FACT, and so does a holder the lock's
name does not pin to the thread recorded acquiring it (#843): an unnamed virtual thread, a name
another live thread shares, or a thread that never recorded. A lock class from outside the JDK that
the lock itself did not confirm is a PROMPT, since a library may release it without `unlock()`
(#1986). With the agent, a `close()` of the object such a lock's class is declared in ends the
closing thread's holds of it, which is how Chronicle Map's query context releases its write lock;
a `ReentrantLock` subclass is left to the lock's own answer at analysis. `BLOCKING_QUEUE` has no such
probe: a discarded `false` is an event in the past that the queue's state at analysis cannot
confirm, and a queue that drops on purpose would draw the same finding, so it stays FACT. The
secondary paths keep their grade: the 5 s hold, 90% of capacity and the auto mode's
thread count stay PROMPT, the error findings of `SIMPLE_DATE_FORMAT` and `STRING_BUILDER` stay
PROMPT, and `CALENDAR`'s recorded error stays FACT. The detector-wide tiers do not move, since each
still carries its weakest grade. Their pairs still run and still gate the corpus; the evidence file
keeps each removed line with the class of the path that still caps the detector's tier.

One detector the corpus measures in both directions stays `PROMPT`, and the reason is the
detector's model rather than the pair. `CACHE_CONCURRENCY` asks the map's own type whether it
synchronizes itself, so given one class both halves of a pair get the same answer by construction.
Only its read/write finding consults a lock: its stampede finding counts the threads that wrote one
key in a round, so a `HashMap` correctly guarded by the caller's own lock draws that finding as a
raced one does. `CONCURRENT_MAP_CHECK_THEN_ACT` used to be the second, held because
`recordCheckThenAct` is the body saying a check-then-act happened and the detector only counted
threads on the `(map, key)` site. Since 2026-09-25 it also asks whether one lock covered every
call and whether the happens-before model orders them, so the `synchronized` twin of the firing
body is silent and the finding is the detector's own; it was `VERDICT` on that model (#818). A
caller that passes the value it put, through the five-argument `recordCheckThenAct`, is silent
when every caller of a round put the same instance, which loses nothing (#827, judged per round
since #833). Since #1249 it also reports a `size` or `isEmpty` check then a `put`, which the agent
cannot tie to the check, and grades each finding: a keyed pair stays `VERDICT` on `CONTEXTUAL`
evidence and still trips a `minTrust = VERDICT` gate, the keyless pair is `PROMPT` on `HEURISTIC`,
and the row is `PROMPT`, its weaker path. Since #1604 a keyed round the agent saw only as fills
after a check that found the key absent, every caller putting an equal value, is `PROMPT` on
`HEURISTIC` too: a memoizing cache's race, which costs a second computation unless the check
decided other work. Since #1693 so is a round of new instances of a class with no `equals` of
its own, with no change after the put that the detector could see (a cache of built objects);
values that differ by their own `equals` or an array's content, a value used after the put (a
bare `Object` or a lock, an atomic, a future, a synchronizer, an `Appendable`), and a JDK
collection or map whose size changed after the put stay `VERDICT`.
`FILE_CHANNEL_POSITION_RACE` used to be the third. It judged single accesses, so threads that each
made one self-contained `read(buffer)` or `write(buffer)` drew the finding, and `FileChannel` runs
one operation involving the position at a time, so those lose nothing (#755). Since #819 the
finding is a thread's `position(n)` and the read or write relying on it, with another thread's
implicit-position call that no common lock and no happens-before edge keeps out of the two. Its
pair seeks and reads one shared channel on every thread and differs only in
`synchronized (channel)`, and it is `VERDICT`.

**Verdict on one path, weaker on another: graded per finding.** `VAR_HANDLE_NON_ATOMIC_UPDATE`,
`STATIC_INIT_DEADLOCK`, `CONFINED_ARENA_THREAD_ESCAPE`, `RECORD_MUTABLE_COMPONENT_LEAK`,
`SHARED_MEMORY_SEGMENT_RACE`, `VIRTUAL_THREAD_POOLING` and `PLATFORM_THREAD_PER_TASK`, and since
#754 the six above, each produce a higher-grade finding on one path and a prompt-grade or advisory
one on another. Their detector tier is still the weakest of those, because that is what a
detector-level rating has to mean, but their reports implement `GradedFindings` and carry a tier
on each finding, so `minTrust = VERDICT` acts on the lost update, the observed mutation or the
refused thread without being held back by the note beside it. Before that, a verdict-only gate stayed green on every one of them.

A finding becomes VERDICT only where its claim is something observed rather than inferred, such as
the JVM refusing a thread access to a segment, or a probe reporting the thread kind a task actually
ran on. Each grade follows the path that produced it and names that path's evidence, and the
report path caps it by that evidence as well as by the detector's class (#753). Four reports used
to grade by severity instead, and so graded a finding decided from the test's own record calls as
VERDICT too, which forced their evidence class down to `ASSERTED` and clamped their JVM-answered
findings to FACT with it. Now an access after a recorded close (`CONFINED_ARENA_THREAD_ESCAPE`,
`SHARED_MEMORY_SEGMENT_RACE`), a cycle of recorded init requests (`STATIC_INIT_DEADLOCK`) and two
recorded executions on one virtual thread (`VIRTUAL_THREAD_POOLING`) are FACT on `ASSERTED`
evidence, while the JVM refusing a thread, a segment whose scope the JVM says is dead and a pool
whose factory makes virtual threads are VERDICT on `OBSERVED` evidence. `STATIC_INIT_DEADLOCK`
and `SHARED_MEMORY_SEGMENT_RACE` have no VERDICT path, so they stay `ASSERTED`. For the segment
race none can be added by asking the scope (#837): a Java access to a closed arena's segment
throws `IllegalStateException` at the access, so the JVM has already answered it, while
`scope().isAlive()` read when the access is recorded, after the fact, is false for a correct
access that another thread's close followed, and a segment reinterpreted from a raw address has
a global scope that is always alive.
`VAR_HANDLE_NON_ATOMIC_UPDATE`, `RECORD_MUTABLE_COMPONENT_LEAK` and `PLATFORM_THREAD_PER_TASK`
keep their VERDICT grades, and since #837 name their evidence too: the lost update and the
plain-mode note `CONTEXTUAL`, since both are decided after the lockset; the observed mutation and
the probed executor `OBSERVED`; the structural note `CONTEXT_FREE` and the churn count `HEURISTIC`.
`DetectorEvidenceMatchesCodeTest` fails the build on a built-in grade that names none.
`VIRTUAL_THREAD_PINNING` grades the same way since #984: a pin the JVM reported through
`jdk.VirtualThreadPinned`, in at least two rounds, is FACT on `OBSERVED` evidence, and a pin
described through `recordPinningEvent` is PROMPT on `ASSERTED`; the row is PROMPT, its weaker path,
on `OBSERVED`. The observed pin stops at FACT because the JVM says the thread could not unmount,
not that the cost matters. Its corpus pair is in the agent lane.
`THREAD_POOL` grades the same way since #1061: a rejection the woven `submit` or `execute` saw the
executor throw is FACT on `OBSERVED` evidence, one reported through `recordTaskRejected` is FACT on
`ASSERTED`, and the saturated queue, the busy pool and the long task are PROMPT on `HEURISTIC`; the
row is PROMPT, its weakest path, on `OBSERVED`. The observed rejection stops at FACT because a
caller may handle a rejection on purpose, with a retry or a fallback, which the executor cannot tell.

**Advisory tier:** `SHARED_RANDOM` and `SHARED_SECURE_RANDOM`. `Random` and `SecureRandom` are
thread-safe, so their finding is about contention on one instance rather than corruption of it,
and it stands whether or not you hold a lock - which is why no amount of lock awareness moves
them up a tier. `SHARED_RANDOM` used to sit at VERDICT on a corpus pair that measured only that
it separates shared from confined use; a finding about correct code cannot be a verdict, so it is
a `LOW` advisory.

`RACE_CONDITIONS` and `ATOMICITY_VIOLATIONS` moved to the split tier below: both now carry a lock
model. `RACE_CONDITIONS` intersects the lock sets held at each access to a field in a round (#570),
so a field one thread holds `{A, B}` for and another holds `{A}` for is guarded by `A` and not
reported. `ATOMICITY_VIOLATIONS` intersects registered lock sets on both its owner-aware and
agent-fed paths (and across both when mixed in a round), and since 1.12.3 judges its lockset per
round, so one lock per round, a different one each round, is consistent locking. Both also excuse a round whose every
conflicting pair the shared `HappensBefore` model orders (1.12.3). Neither report grades its
findings, so both detectors are rated
PROMPT as a whole. For `RACE_CONDITIONS` that is a decision rather than a gap: no finding it makes
can tell an unguarded access from one under an undeclared lock, or a hand-off through a call that
neither the agent nor the test described to the shared happens-before model, so no finding of it
could honestly be graded VERDICT. Since 1.12.3 a round whose every conflicting pair that model
orders is not reported: a queue hand-off, a volatile publication, `Thread.start` and `join`, with
the edges coming from the agent or from `HappensBefore` declarations in the test. Its same-class
corpus pair was read for promotion on 2026-09-14 and stays PROMPT on that model, with the reason
recorded in corpus-eval's `PairEvidence`.

**Split tier — `RACE_CONDITIONS`, `ATOMICITY_VIOLATIONS`, and the rest of the `SHARED_*`
family:** verdict for a lock the library can see, prompt for one it cannot. 17 of the 19 in that
family keep an Eraser lockset per instance - the locks held at every recorded access,
intersected - and report only once that intersection is empty. A
lock becomes visible three ways: it is the tracked instance's own monitor, so
`synchronized (theInstance)` needs nothing; the test declares it with
`AsyncTestContext.holdingLock(theLock)`, which covers a `ReentrantLock` or a private lock object;
or the agent is attached with `fields=true`, which weaves `MONITORENTER`/`MONITOREXIT` and picks
up `synchronized` blocks in woven code. An undeclared lock in unwoven code stays invisible and
still produces a finding, and so does inconsistent locking - two threads holding different locks
have excluded nothing, which is a race however many locks were involved. Both the thread count and
the lockset are taken within one invocation round, the count a finding prints is that round's
rather than the run's, and inside the round the verdict is per owner: a take out of a
queue or a swap out of an atomic slot, woven by the agent with `collections=true` or declared with
`AsyncTestContext.ownershipTaken(instance)`, separates one owner's accesses from the next's, so a
pool that checks an instance out to one thread at a time is not reported. A pool that hands out a
wrapper around the instance is the exception: the take names the wrapper. With `collections=true`
a take from a plain collection under the lock the wrapper was put back under orders it anyway
(#1752); otherwise the taker declares the wrapped instance itself,
`AsyncTestContext.ownershipTaken(holder.digest)` (#747). Since 1.12.3 the round
verdict also follows the shared `HappensBefore` model: a thread whose use of the instance that
model orders after the previous thread's, through a latch, a queue or map hand-off, a
`Thread.start` or a `join` that the agent wove or the test declared, takes the instance over
instead of sharing it. Two threads using it at once still report, edge or no edge. Several threads
reading it at once do not, and an access ordered after every one of those reads takes it over the
same way, as a write after a barrier the readers passed (#1499). A read that comes after every
write, while the thread that wrote is still reading, is not sharing either: only reads overlap. So a
value built inside `computeIfAbsent` and then read by every thread is not reported (#1755). A take-over
also starts the lockset again, so unlocked set-up before the hand-off does not count against
locked use after it, as long as every later access is ordered after the hand-off; one that is
not brings back the accesses since the latest earlier hand-off it is ordered after, or every
access when there is none.

**Classified, and now mostly measured.** Every detector carries a tier, because a finding with no
tier is one a reader has to rank alone. The split is 37 VERDICT, 83 PROMPT, 51 FACT and 8
ADVISORY. PROMPT is the honest default: it says nobody has measured that detector's
silent-on-correct-code direction, or that what it decides from is a thread count or a threshold,
not that the detector is wrong. FACT and ADVISORY are statements about the kind of claim a finding
makes rather than about missing evidence - a FACT report says something was observed or recorded
and leaves the judgement to the reader - so neither is a weaker VERDICT and a pair does not promote
them.

**Practical consequence.** Gate on the tier, not on severity alone: `failOn = HIGH` with
`minTrust = TrustTier.VERDICT` fails only on measured findings, while everything else still prints
and still reaches the JSON and SARIF output. Severity is a poor proxy for trust: it says how bad a
finding would be if it is real, not whether it is, so `failOn = HIGH` on its own fails on every
prompt-grade finding that would be bad if true. Without a trust floor, plan to baseline first — see [CI_INTEGRATION.md](CI_INTEGRATION.md#adopting-into-a-codebase-that-already-has-findings).

## What feeds each detector

A detector only speaks when something feeds it, and the corpus eval made the three feeds visible:
42 unmodified third-party classes under `detectAll = true` produced findings from exactly two
detectors, because only two read the agent's woven streams. Before enabling everything and
wondering about the silence, know which kind each detector is. The classification lives in
`DetectorFeeds`, the listing below mirrors it, and `DetectorFeedCoverageTest` fails the build when
the two drift or when the agent-fed set stops matching the classes the woven streams are wired
into.

### Agent-fed (84)

Read the agent's woven streams (field accesses, collection call sites, lock acquisitions) and fire
on unmodified code, third-party code included, whenever the agent is attached:

The three lock detectors and the three shared-instance detectors joined on 2026-08-27. The
agent had substituted every lock, unlock and tryLock call site since collection weaving
shipped, and handed all of it to the lockset, which answers one question: was this access
guarded. The lock three ask different questions of the same events. The shared-instance three
cover JDK types that keep mutable state, are documented as unsafe to share, and are routinely
cached in a field because building one is expensive, which is how a confined object becomes a
shared one. All six were reachable only through hand-written recording calls, so attaching the
agent and writing a plain test produced silence from them.

The coordination primitives joined last. Sharing is the point of a semaphore or a latch, so 
what these report is protocol misuse rather than sharing: a permit that never came back, an 
offer whose false return was discarded, a timed await that expired with no code of the caller's for that case. They are plumbing, used 
three layers down in the class under test, which is why nobody instruments them by hand and 
why their detectors were unreachable in practice rather than merely inconvenient.

`MissedSignalDetector` joined with #694. `Object` exposes neither its waiters nor whether a
notify reached one, so the detector could only judge what a body recorded about itself. The
agent now substitutes `Object.wait`, `notify` and `notifyAll`, which run with the monitor held,
and marks the backward jump around a wait, which is what separates `while (!ready) wait()` from
`if (!ready) wait()`. The loop may be in the caller of the method that waits (#707). A shape that
enters `wait` before it has read the predicate, `do { wait(); } while (!ready)` among them, is not
a marked loop; the same `do`/`while` behind an entry guard on its predicate,
`if (ready) return;` or an `if (!ready)` around it, is (#1605). So is a guarded loop that reads its
predicate after each wait and is closed by another test, such as a deadline (#1725). A `SpuriousWakeupDetector` finding
names five of its threads and counts the rest.

The same detector reports a lost wakeup with no monitor in it (#1950): the work-in-progress
drain, where only the add that finds a counter at 0 schedules the drain and every other add trusts
the running drain to come back for its work. With `fields=true` the `AtomicInteger` add forms are
woven, also on a class that extends `AtomicInteger` (#2105), and so are an
`AtomicIntegerFieldUpdater`'s on a `volatile int` field, the `WIP` of hand-rolled drains (#2105), and the
same forms on an `AtomicLong`, a class that extends it, and a `volatile long` field an `AtomicLongFieldUpdater` moves (#2105); on a counter
they gate, its swaps, updates and stores count as the add they make, so a drain taking through a
`compareAndSet` loop, `updateAndGet`, `set` or a direct write to an updater's field is judged, but a swap opens no gate (#2105), and with `collections=true` `Executor.execute`,
a `Runnable` `submit` and an immediate `schedule` are (#2105), so an add from 0 followed on the same
thread by a schedule marks the counter as that task's gate, and a negative add on it is the drain
taking work off. A run whose threads added to the counter reports it when, at analysis, the counter
is above 0, nothing has taken from it and no add has found it at 0 for 2 s, and no thread is inside
the task: the drain returned with work counted and nothing scheduled it again before the analysis.
A delayed `schedule` that re-arms the drain (its task object, or a task of its class after the
thread took from it, with no add to a gated counter, gated or delayed schedule between) defers that judgement until the delay, at most 10 minutes, and the 2 s have
passed. A task of its class scheduled from inside a pass of the drain defers it too, taken or not,
up to 2 s past the last take or add from 0 (#2148). A drain whose passes kept doing that, twice or more since that progress, each re-arm made once the earliest one before it was half way due (several timers of one pass are one re-arm, and a delay under 1 ms never counts), the latest due past the 2 s and still recent at the analysis, is reported separately as "kept re-arming itself without taking", at `MEDIUM`: a back-off waiting on something other than its counter and a heartbeat beside an abandoned drain read the same. On an executor outside the JDK, such as a Netty
event loop, a pass cannot be told from other code, so any such schedule defers the drain (#2156) but never counts as a re-arm: a drain backing off there is reported as abandoned, at `CRITICAL`, once the deferral ends.
On the HiveMQ MQTT client 1.4.2 failover probe (`FailoverTest`), three runs named
`MqttOutgoingQosHandler` with 3 counted, 5 of 40 publishes completing; with the acknowledgement
rescheduling the drain while the counter is above 0, two runs completed 40 of 40 and reported
nothing. A counter nothing ever took from, one whose first take is made outside the task (a gauge),
and one that schedules the same task from above 0 (tasks in flight) are not reported. A task the
executor has not run for 2 s since an add found the counter at 0 is, because it reads the same as a
drain that ran and took nothing, and so is a correct sender paused on backpressure at the end of a
test.

With `fields=true` the same detector reports a lost stop (#2046): a `volatile boolean` one thread
set `true` that another thread then set `false` before any thread but the setter read it `true`,
with no happens-before from the set to the clear. The clear is confirmed when the clearing thread
reads the flag back `false` twice; or, for a field whose name says `true` stops something (it
contains stop, shutdown, close, die, dead, cancel, terminat, quit, exit, abort, kill or halt), when
it reads it back `false` once and is still inside the method that made that read when its round
ends (#2261), the shape of a loop that tests its flag once and blocks in `accept` or `take`. A
later set by any thread, or a read of `true` by the clearing thread, cancels it. That is a run
loop that clears its stop flag as it starts: Angus Mail's `IdleManager.select` sets `die = false`
and polls it (#2027), and Thrift's `TThreadPoolServer` clears `stopped_` in `preServe` and tests it
once in `execute` before blocking in `accept` (#2037), so a `stop()` that ran first is undone and
the loop never ends. It is reported at `HIGH`, when the round ends or at analysis, and names where
the flag was cleared and, for a single read, the method that made it. Not reported: a clear ordered
after the set, which is a restart (the clearing thread was started or joined after the setter, or
took its value through a latch, a queue or a volatile or atomic read of a later write; a monitor or
lock alone is no edge in this model); the setter clearing its own flag; a flag a thread other than
the setter read `true` before the clear, however often it was set again (a flusher's
`if (dirty)`); a single read back of a flag not named like a stop, which is also what a correct
wake-up loop does after clearing its `wakeup` flag and draining the work that set it; a single read
made in a method that has returned by the end of the round, such as a `stop()` checking
`isRunning()` after clearing a flag the loop had not read yet; a clear never read back; an `int`
field moved between 0 and 1; and a clear in a later round. Missed: a loop that tests a stop flag
not named like one once and blocks; and a flag read through a method the agent does not
weave. A thread outside the run that reads the flag `true` is not seen either, so its read does
not excuse a later clear. The single-read match is by class and method name, so another activation
of that method on the stack, or an overload, counts as still inside. The `LostStopServer` fixture in
the agent module holds the polling clearing loop, Thrift's clear-then-block shape, its twin that
leaves the flag alone, and the clearing loop started only after the stop.

The opposite polarity (#2262), `run() { running = true; while (running) ... }` over a `stop()` that
came between the launch and that store, is reported the same way, but a `false` left by a default, a
constructor or a restart looks the same, so more is asked of it: a field with a whole word such as
`running`, `run`, `alive`, `active` or `started` in its name; a `false` stored while the flag was not
set, by a method named like a stop; and a storing thread that knew of the loop's launch (it started
the thread or submitted the task, or synchronized with whoever did), with nothing ordering its store
before the loop's `true`. That `true` has to be the first the launch stores there, and the method that
stored it still running when the flag is first read, so `start() { started = true; }` is no loop. A
later `false`, a read of `false` by the loop, or a set by another thread cancels it. So a restart is
silent, and so is a stop on a thread the launch is not known to precede, as when start and stop only
share a lock. A setter counts as the method of its own class that called it, if that method then tests
the flag (#2264). Missed for the same care: a setter inherited or called from an inner class, and a loop
started again under one launch (a reconnect, a periodic task), since a stop between two starts looks
like one too late for the first. A loop handed to an already running thread under a lock alone, after a stop of its idle server by a thread that knew that thread's start, reads as lost.
The `RunningFlagServer` fixture holds the shape and its two twins.

`ABAProblemDetector` joined with #817. Recorded by hand, a toggle that ran wholly before a read
but was recorded after it has the records of a real A-B-A, and nothing in the records can tell
them apart. The agent already substituted every `AtomicReference` `get`, `set` and
`compareAndSet` for the ownership and happens-before models; on a thread whose test has this
detector each now runs through the detector, which takes its record inside the operation's lock,
so the records of one atomic are in the order its operations ran. That finding is graded apart from
a recorded one (#817): `VERDICT` on `OBSERVED` evidence, while a case recorded by hand, whose order
is the caller's, stays `FACT` on `ASSERTED`; the row is `FACT`, its weakest path, on `OBSERVED`. A field reached through an
`AtomicReferenceFieldUpdater` or a `VarHandle`, and an `AtomicReferenceArray` or handle-reached array
element, are fed the same way, each a slot of its own (#817), and so is an `AtomicStampedReference`, whose
value is the (reference, stamp) pair: a stamp bumped on every store makes a stale compare-and-set fail, and
one that succeeds after the pair left and came back reused a stamp. A compare-and-set expecting a
value that carries no state, an enum constant, a boxed number, or a value whose final fields reach
none (a record of numbers, not a record holding a `List`), is not reported: an A-B-A of such a
value leaves nothing stale. A value that can carry state is asked whether it did (#1325): its own
mutable fields are read when a thread reads the value and again when that thread's compare-and-set
finds it back, and a value that came back holding what it held is not reported. A stack that
allocates a node per push is therefore silent when a push and a pop above the head bring the head
back, and one that pushes a popped node back over a different `next` is reported. So is a
swap to a node the read found two links behind the value when that path no longer leads to it
(#1326): a pop of two nodes that installs `head.next.next` after the second node was pushed back
over another. A push, whose new node leads to the expected one, is not judged on where that node's
links lead. An array, a JDK collection and a value whose final fields reach mutable state cannot be compared and are reported
as before, and so is a reused stamp of an `AtomicStampedReference`.

`SynchronizedNonFinalDetector` joined with #793. Recorded without the instance that declares the
field, one instance whose lock was reassigned and several instances each with a lock of its own
record the same monitors, and the second is correct code, so a non-final instance field was never
reported. javac compiles `synchronized (owner.lock)` to a load of the owner, a read of the field and
the monitor entry; the agent reloads the owner from its local before the `MONITORENTER` and hands
it to the detector with the monitor, so one owner on two monitors is reported and one monitor per
owner is not. Since #1976 the default agent mode weaves that entry too, so no option is needed. A monitor taken from a local, a method's return or a static field is not fed, and the
feed tracks up to 4,096 owners per run, naming any it dropped in a note.

`NonAtomicConcurrentMapUpdateDetector` joined the agent feed after the 2026-10-11 gap review named
check-then-act on a `ConcurrentHashMap` as the most common misuse it missed. The agent had
substituted every `Map.get`, `containsKey`, `put` and `remove` call site since collection weaving
shipped, and the hooks dropped a `ConcurrentMap`, `Hashtable` or `Collections.synchronized*`
receiver, because each of those calls is atomic on its own. The pair is what is not. The hooks now
hand a `containsKey` that found the key absent, or any `get`, to the detector as a pending check
on the calling thread, and a `put` or `remove` on the same map and key in the same round completes
it. A `containsKey` that found the key decides an overwrite and starts no pair, and a plain
`HashMap` is left to `SharedCollectionDetector`, which already reports every call on it. The put
value goes along, so a round whose callers all put one instance is excused, as a hand-recorded
absent check is: callers that install one shared object after a `get` are correct. A boxed
primitive or an enum constant is not excused that way (#996): it is one instance because the JVM
caches small boxes and an enum has one constant per value, so racers that read 0 and put 1, or saw
`IDLE` and put `STARTED`, lost an increment or both believe they started the job. A
`replace(k, v)` that stored completes a pair as a `put` does, `replace(k, old, new)` never does (it is
the fix), and `Properties.getProperty` and `setProperty` are a `get` and a `put` (#2095).

A `get` or `containsKey` that found the key absent and then a refused `putIfAbsent` of that key on
the same thread is counted too (#2008): the thread built its own value on the miss and another
thread's won, so the loser's value was built for nothing. Micronaut 5.3.0's
`RefreshScope.getOrCreate` built 16 beans and ran 16 `@PostConstruct` for 16 threads this way. A
cache of a cheap, pure value only builds it twice, and the agent cannot see whether the build had
side effects, so the finding is a `MEDIUM` prompt, one per map, naming the keys, the losing
threads and how many builds lost. This path has no round-wide same-instance excuse; each refusal is
judged alone, and one of the instance the map already holds, of the key itself (an interner) or of
a box or an enum constant (a claim) built nothing and is not counted. `computeIfAbsent` builds
once and stays silent.

A value put back over an invalidation is reported as a stale write-back (#1945). A thread finds a key
absent, another thread removes that key and finds nothing, or clears the map, and the first thread
then puts what it loaded. If the load read the data before it changed, the cache serves the old value
until something invalidates it again. Measured on five stale-cache findings with every detector on, it
names MyBatis's second-level cache (#1888) and Ebean's bean cache (#1903) at the put, and is silent on
Cayenne (#1905), OpenJPA (#1897) and DataNucleus (#1906), which go stale another way. A removal of a key
counts only when it found nothing, because an eviction or an expiry removes an entry there is, and a
`clear` counts unless its thread called `size()` on the map and no keyed method since, which is how a memo
bounds itself. A miss is a `get`, a `containsKey` or a `getProperty` that found nothing; a
`getOrDefault` starts none, and a `WeakHashMap` is left out, since a remembered miss would keep its key.
The hooks see the order of the calls and not when the value was read, so the finding is a `MEDIUM`
prompt, one per map, naming the keys and both threads. The false positives to expect are a value that
does not come from the changed data and a `clear` that frees room or resets the map between uses. It
covers any `java.util.Map`, including a `HashMap` behind the cache's own lock, but not a cache whose
entries sit behind calls that are not `Map` calls. Keys are matched by `equals` in a `HashMap`,
`LinkedHashMap`, `Hashtable` or `ConcurrentHashMap` and for strings, `Integer`, `Long` and `UUID`
in others; any other key is matched by identity, so its own `equals` is never called for a map that
would not call it. `computeIfAbsent`, which a removal of the key waits for, and a thread that reads the
key again after the invalidation stay silent. A removal that did find an entry, the older value of a
refresh under way, is not told from an eviction and is missed.

An entry that a `clear` may throw away unseen is reported as well (#2013). A thread walks a map through
`values()`, `entrySet()`, `keySet()` or `forEach`, another thread puts a new entry in, and the first
thread clears the map. If the walk was there to close, flush or count each entry, the late one is gone
without it. Quarkus ArC 4.0.1 destroys its shared contexts in this order, and a bean created meanwhile
loses its `@PreDestroy`. A new entry is a `put` that found nothing, a `putIfAbsent` that stored, a
`computeIfAbsent`, `compute` or `merge` that added one, or one of the first 256 keys of a `putAll` on a
`ConcurrentHashMap` or `ConcurrentSkipListMap` that the map lacked, called after the walk began and returned before the clear, and not
removed since. A walk begins when the view is taken and again when woven code iterates it. It is over
once its thread stores in the map with `put`, `putIfAbsent` or a compute form, looks up a key that is not
there, asks for `size()` or calls `contains` on the view. A lookup that finds its key does not end it, so
`for (k : map.keySet()) map.get(k).close()` is a walk, and a late entry the walking thread looked up counts
as seen; `remove`, `isEmpty` and `replace` do not end it either. The hooks cannot see what the walk was
for, so the finding is a `MEDIUM` prompt, one per place that clears, naming the maps, the keys and both
threads. The false positives to expect are a walk that only listed the map before an unrelated `clear`, a
copy made under a lock of a view taken before it, and a `ConcurrentHashMap` iterator that still reached
the late entry, since the hooks do not see what an iterator hands out. An entry taken out where no hook
names its key (an iterator's or a view's `remove`, `pollFirstEntry`) is told from a lost one in a
`ConcurrentHashMap`, `HashMap`, `LinkedHashMap` and `ConcurrentSkipListMap`, not in other maps. Missed are an entry the walking thread itself
puts in, from a callback in the loop, which also ends the walk; one added with `putAll` to any other map;
and a `WeakHashMap`.

A conditional removal that answers success more often than there were entries to remove is
reported too (#2033). Apache Geode 2.0.4's `Region.remove(key, value)` answered `true` to every
thread racing on one present entry, 6,370 times for 1,000 removals, and nothing reported it. The
hooks count, per self-synchronized map and key, the creations (a `putIfAbsent` that stored, a
`put` that found nothing) and the removals that answered success (`remove(key, value)` true,
`remove(key)` with a value); in a correct map the removals of one round outnumber the creations by
at most the one entry there when the round began. The round is read before the map is called. A map
a `compute`, `computeIfAbsent`, `merge` or `putAll` touched is judged no more, since those can
create entries the count does not see, and so is a sorted map with its own comparator, which can hold
one entry for keys `equals` tells apart. A key is judged only after a counted call created it in the
run: a Guava cache that loads through `get(key, loader)` and drops through `invalidate` creates
every entry through a method that is not a `Map` call, and would otherwise read as removing what
nothing created. Maps are held weakly, at most 256, with 4,096 keys each. A `HIGH` `PROMPT` graded
`HEURISTIC`: an entry created by a call the count does not see (unwoven code, a thread outside the
run, a map method other than `put` or `putIfAbsent`) on a key that a counted call also creates
still reads as a missing creation, and so does a map that compares keys by identity behind a
`Collections.synchronizedMap` wrapper.

A member lost when another thread unlinks the live collection holding it is reported too (#1955).
netty-socketio 2.0.14 keeps each room as a set in a `ConcurrentMap`: `join` adds to the set it
read and reads the room back to confirm the set is still mapped, and `leave` drops an empty room
with `remove(room, Collections.emptySet())`. An add that lands after the map compared the set
with the empty one, and whose read-back runs before the unlink, leaves the member in a set the map
no longer holds. With `collections=true` the hooks note each collection a thread reads out of a JDK
`ConcurrentMap`, a `Hashtable` or a `synchronizedMap` over a JDK map whose `get` has no effect
(#2103; there a read-back waits for a removal that compares with an empty collection, so only a
join with no recheck loses to one) by `get`, `putIfAbsent` or `computeIfAbsent`, number each add to it before
it stores (a set's or list's `add`, `List.add(int, E)`, a queue's or deque's offers, puts and adds,
and `addAll`, #2102; a JDK queue compares by identity, so it is reached through a compared value
that equals it by content, or through the emptiness check below, #2115), and number a conditional
`remove(key, value)` of a collection before reading the live entry. When the removal succeeds, a member still in the unlinked collection is counted when its
adder added it after the removal began and read the collection back afterwards under the same map
and key, and the value the removal compared against does not hold it, so `remove(key, liveSet)`
discards on purpose and stays silent, unless the removing thread found that collection empty
through a woven `Queue.isEmpty()` after its last read of the entry, in the same round and with no
`poll`, `peek` or add of its own since (#2115): a JDK queue other than `LinkedList` compares by
identity, so `if (q.isEmpty()) map.remove(key, q)` is how an empty queue is dropped, and an offer
landing after the check is counted as lost when it is still in the queue at analysis, so a drainer
that runs what is left in the queue it dropped stays silent. `LostQueuedJobWeavingTest` pins both
directions. On the async-findings probe (`RoomsSilentTest` with a
membership check before each leave, 4 threads, 200 rounds) three runs reported the same counts of
lost members the probe measured itself; with `join` in `compute` and `leave` in
`computeIfPresent`, runs lost nothing and reported nothing. What is not followed is listed in
[attaching the agent](agent/attaching.md). Graded `PROMPT` at `HIGH` severity, one finding per map
and key, naming the first 8 lost members. A member whose adder had not read the collection back
when it was unlinked is judged at analysis instead (#2101): reported as lost unless rechecked,
`PROMPT` at `MEDIUM`, when that thread never added under the key again after its add; a join
that finds its collection gone and retries adds again and stays silent.

`ExecutorShutdownDetector` and `FutureIgnoredDetector` joined in the same change.
`ExecutorShutdownDetector` reports only an executor it was told the code created, which is what
keeps a shared or injected pool silent, and the agent could not tell it: the `Executors` factories
are static calls (#387). The static path weaves them now, and an executor a run thread creates is
declared as the run's own, while one built in a static initializer is not, because a static pool
is shared by design and the run that happened to load its class is not the one to close it. The
woven `submit` and `execute` count its tasks, and the detector asks the executor itself whether it
shut down. `FutureIgnoredDetector` compared a recorded submit with a recorded inspection. A
`submit` whose future the caller pops can never be inspected, and the weaver sees that `POP`, so
the agent path hands the detector the discarded future and the detector reports it only when the
future's own state at analysis says its task failed: fire-and-forget of a task that succeeded, or
that is still running when the run ends, draws nothing.

The `CompletableFuture` detectors for the three misuses that lose work or a thread joined the
same day. The agent has substituted `supplyAsync`, `runAsync`, every dependent stage, `join` and
`get` since #741, for the happens-before model, and fed none of them to these. A root future whose
caller pops it can never be handled, joined or read, so `CompletableFutureExceptionDetector`
reports one whose own state at analysis says its task failed, through the same `POP` lookahead as
a discarded `submit`. A woven stage marks its callback's entry and exit, and a woven blocking call
inside it, a `join` or `get` of a future that is not yet done, a `Thread.sleep`, a latch await, an
`Object.wait` or a take from an empty queue, reaches `CompletableFutureBlockingCallbackDetector`.
`allOf(a, b).thenApply(v -> a.join() + b.join())` joins finished futures and blocks nothing, so
it stays silent. The same blocking calls inside a task handed to the common `ForkJoinPool` reach
`CompletableFutureCommonPoolBlockingDetector`, except a `join` or `get` of a `CompletableFuture`,
which the pool compensates for through `managedBlock`.

`InterruptSwallowingDetector` and `InterruptMonitor` are the agent's one reading of a shape rather
than a call. A `catch (InterruptedException e)` that neither rethrows nor restores the flag loses
the one cancellation signal a thread gets, and its handler runs only when an interrupt arrives,
which a test seldom delivers. So `InterruptHandlerWeaver` buffers a method that declares such a
handler, follows the handler through the method's control flow, ordinary code included, and calls
it swallowing when some path from the handler reaches a return without passing a call that
restores the flag; a path ending in an `ATHROW` hands the exception on. Until #996 one restoring
call anywhere on any path answered for the whole handler, and so did a call that merely named an
interrupt (`acquireUninterruptibly`); now a restore covers only its own path and an
`*Interruptibly` name restores nothing. The walk goes past the handler because a handler may only
note the interrupt: Guava's `Uninterruptibles` sets a flag, goes on waiting, and restores the
interrupt in a `finally`, which an earlier version of the rule named on three Guava subjects of
the corpus. The walk carries which `int` locals a constant made non-zero, so the `finally`'s
`if (interrupted)` takes only its restoring branch on the paths from the handler. It carries the
local the handler stored the caught exception in, and copies of it, as known non-null too (#1606):
tomcat-jdbc's `FairBlockingQueue.poll` keeps the exception, cleans up under its lock, and then
restores the flag or throws it inside `if (null != interruptedException)`, and the walk now
follows only that branch. A handler that keeps the exception and only logs it is still named. A call
that leads straight to a throw or a restore is not followed into an outer `catch`, so wrapping and
rethrowing inside one stays silent unless that `catch` takes the wrapper's own type (#1761). A call
that takes the exception and is named to throw it, such as `throwException(e)`, `sneakyThrow(e)` or
`rethrow(e)`, counts as a throw, so a handler that hands the interrupt to such a helper is not named
(#1821). A name with `If` in it, like Guava's `throwIfUnchecked`, does not count, since it returns for
an `InterruptedException`, and neither does `Throwable` in a name, so `logThrowable(e)` still is.
A handler's walk starts with what every path into it has already set. A retry inside a handler has
its own handler, which runs only after the outer one set the flag, so RDF4J's `SailSourceBranch`,
which sets `interrupted = true`, retries, and restores in an outer `finally`, is not named
(#1843). A handler entered only on a thread that is not one of the run's
workers, such as Netty's `HashedWheelTimer` worker or OkHttp's task coordinator, is graded a prompt
rather than a fact: on a thread a library started for itself an interrupt is often that thread's
stop command (#1612). A location a worker entered stays a fact. A `run()` that returns on interrupt is a thread's own
policy and is not named. When a method holding a swallowing handler runs on a run's thread, its
entry names the handler's location to both detectors, once per run; `INTERRUPT_MISHANDLING` is the
one the default preset runs.

A handler that restores the flag and then goes round its loop, back into the call it caught from
with no `break`, `return` or `throw`, loses the rest of the loop instead (#2009): with the flag
set that call throws at once, every remaining iteration takes the handler, and the method returns
what it gathered as if it had finished. ShardingSphere 5.5.3's `ExecutorEngine.getGroupResults`
returned 20 of a 40-row `SELECT` this way. A second walk from each handler finds this shape: a
`Thread.currentThread().interrupt()` and then the protected range again, with no throw, return or
read of the flag (`isInterrupted`, `interrupted`) on the way, so the worker-loop idiom
`while (!Thread.currentThread().isInterrupted())` stays silent, and so does a local stop flag the
handler sets (`done = true` under `while (!done)`). When such a method runs,
`INTERRUPT_MISHANDLING` names the handler as a prompt, since a cleanup loop that should stop waiting
does the same on purpose; when the handler restores the flag twice in one call of its method, the
retried call threw at once, and the finding is a fact. A catch shared with other exceptions counts
only the runs that restored.

A loop that takes an interrupt as its stop signal stops for good when code it runs sets the flag
itself (#1964): MBassador 1.3.2's dispatcher returns on any `InterruptedException` from `take()`,
so a handler that restores the flag makes the next `take()` throw at once, and once both
dispatchers had ended, 0 of 100 later messages were delivered. A third walk from each handler finds
a catch that leaves the loop around its protected range: a backward jump spans the whole range, and
every path from the catch returns or throws without coming back into it or reading the flag. The
agent follows where each thread's flag came from: `Thread.currentThread().interrupt()` on a clear
flag sets it there, and a catch that takes an interrupt, or a `Thread.interrupted()` that returned
true, takes it. A restore puts the taken interrupt back with its origin while the frame that called
the method taking it is still on the stack; a restore of a flag already set changes nothing, and
one exception caught twice keeps its origin. When such a catch takes an interrupt the same thread
set in this run, `INTERRUPT_MISHANDLING` names the catch, the thread and where the flag was set, as
a prompt: a clear or a swallow in code the agent does not weave is not seen as it happens, but a
probe before each call the loop's catch protects finds the flag gone and drops the record, so a
stop from outside after such a clear before the next protected call stays silent (#2117). A clear
inside the blocking call itself, one below a woven callee that loops with no loop-leaving catch of
its own, and a stop that lands between the unwoven clear and the next probe are still taken for
the thread's own. A thread that interrupts itself through a stored `Thread` reference,
`self.interrupt()` on a call owned by `Thread` or by a `Thread` subclass, which is how a
subclass's own `interrupt()` compiles, sets the flag as its own too (#2098, #2118), and the
finding then says such a call may be the loop's own shutdown. A subclass's statics that hide
`Thread.currentThread()` or `Thread.interrupted()` are not taken for them, and of the JDK's own
subclasses only `ForkJoinWorkerThread` is matched. A `self::interrupt` method reference bound to
the thread, of any subclass, counts too (#2118), wherever it runs, as do an unbound
`Thread::interrupt` applied to the thread, a reference to a subclass's own `interrupt()` override,
and `super.interrupt()` or `super::interrupt` in a `Thread` subclass (#2146), a reference cast to
a marker interface included; a serializable reference is not seen, since retargeting it would stop
it deserializing. The retry walk of #2009 counts `Thread.currentThread().interrupt()` as a restore, and
`self.interrupt()` on a local slot every store to which is `Thread.currentThread()` (#2118), not a
parameter or a field; a slot javac reused for another variable, or a store through a cast, is not
counted. A loop stopped from outside, a stop in a `run()` included, stays silent.

With `collections=true`, `LOCK_ORDER` also sees the locks nested by a thread the body starts and by a
pool thread while it runs a task the body submitted (#2276). Such an inversion is a PROMPT at HIGH
severity, where one between two workers is a CRITICAL verdict, and it is reported only when both
nestings happened in one round and nothing the agent saw orders them: a start, a join, a result, a
latch, a queue hand-off, a pool that terminated, or a `notify` or `Condition.signal` under a lock the
other thread held later, whether it had waited or came late (#2278). A lock held where the thread was started or the task submitted counts as held
by that work too, while its holder has it; a holder that gave it back and took it again is not told
apart, and a timer task carries none. Not every ordering is seen: a flag polled under a
lock nobody signals under, or a volatile flag without `fields=true`
is not, so code that relies on one of them can still be reported. A signal is credited to this detector
alone, and a round with more than 512 such hand-offs, or one that comes after 16,384 in the run, is not judged for
such threads. What runs before and after a `sorted` in one parallel stream is ordered. A function a `CompletableFuture` stage
or a parallel stream runs is recorded as a task is (#2279), and one a thread runs only because it waits in a `get` or `join`
is not guarded by the locks its task came with (#2289); a coroutine records nothing. Two workers are judged without that rule: an order this run took is no
proof that every run does (#1257).

With `collections=true`, `LOCK_ORDER` also takes a key of a `ConcurrentHashMap` for a lock (#2344). The map
keeps the key's bin locked while the function of `compute`, `computeIfAbsent`, `computeIfPresent` or
`merge` runs, and a `put`, `putAll`, `putIfAbsent`, `remove` or `replace` of the key waits for it. So one thread that
takes a lock inside the function and another that updates the key with that lock held can deadlock. The
bin is not public and changes as the table grows, so a key stands for its hash code: two keys with
different ones may still share a bin, and are not reported. A `computeIfAbsent` or `putIfAbsent` that
finds the key does not count, since the map looks at the first entry of the bin without the lock.
Two functions on one key never run at once, so locks they take in opposite orders are not reported.

With `collections=true`, `LOCK_ORDER` also reports a lock held through a wait that another thread
blocked on (#1972). A thread that waits on a condition or a monitor while it still holds another
lock keeps that lock for the whole wait, so a thread that must take it before it can signal the
waiter never gets there, and a timed wait ends in a timeout instead of a signal: sshj's SFTP reader
held a stream lock through a 30 s key-exchange wait that only the thread blocked on that lock could
finish. The finding names the lock, the waiter, what it waited on, the blocked thread and how long
it blocked. It is reported only when the lock still has the blocked thread queued at the moment
the wait ends, which the lock itself answers; a wait still going on when the run is analysed, an
untimed one that hangs among them, is judged then. It is graded PROMPT at HIGH severity: whether the
blocked thread was the one that would have signalled is not observed. The waiter is any thread the run owns,
a worker or one its code started; the blocked thread may belong to no run at all, as sshj's
transport reader, started by `connect()` before the first round, does not. The kept locks are
the `ReentrantLock` and `ReentrantReadWriteLock` holds the lock confirms, and the monitors
`Thread.holdsLock` confirms other than the one an `Object.wait` lets go; the blocked side is
`Lock.lock` and `lockInterruptibly`, and with `fields=true` also a `synchronized` block entered
behind a waiter that holds its monitor (#2099), confirmed when the wait ends by the thread's state
and the lock its `ThreadInfo` names. A virtual thread has no `ThreadInfo`, so its `BLOCKED` state
confirms it: it registered right before entering the monitor the waiter still holds. Entering a
`synchronized` method has no hook before it and is not seen, nor is a custom `Lock`. Under a
controlled schedule a worker waiting for its turn on a held lock parks in the schedule, not in the
lock's queue; with two workers the waiter's wait hands it the round and it queues on the lock, so
the finding is reported (`WaitHoldingLockControlledScheduleTest`), but a third worker that stays
runnable can keep it parked past the wait, and then nothing is reported (#2099). These limits are
accepted (#2099): a `synchronized` method could be seen only by a scan of every live thread for
one `BLOCKED` on each kept monitor at the end of every wait that keeps one, a JVM-wide probe paid by
correct code too, and even then a virtual worker, the runner's default, has no `ThreadInfo` to name
its monitor, so an unregistered `BLOCKED` one could be blocked on any monitor; a custom `Lock` or a `Semaphore` cannot be asked who is queued on it; a
waiter of no run has no run to report to; and none of these was met on a real subject.

`SynchronizedCollectionIterationDetector` hears the woven `iterator()`, the call a for-each loop
compiles to, `stream()`, and a copy that walks its source, such as `new HashMap<>(syncMap)` or
`new HashSet<>(syncList)` (#2378); `new ArrayList<>(syncList)` calls `toArray`, which the wrapper locks.
A `Collections.synchronized*` wrapper takes its monitor inside each
call and releases it before the next, and its javadoc requires the caller to hold it across an
iteration. The hook asks `Thread.holdsLock` of the monitor the wrapper really uses: a synchronized
list's own, and for a `keySet`, `values` or `entrySet` view the map's, which the woven call that
returned the view records; for a view of a `subMap`, `headMap` or `tailMap` that is the whole map's (#2380). Any other wrapper, a set or a view the run did not see being made
included, is judged against its private `mutex`, the monitor its methods really lock: the agent
opens `java.util` to the library under collection weaving so it can be read (#996), and
`JdkSynchronizedWrapperShapeCanaryTest` fails the build on a JDK that moves the field. Without that
opening a synchronized list is judged against itself and a synchronized set or collection is not
judged, because it may be a map's view and judging it against its own monitor would report the
documented `synchronized (map)` idiom. An iteration the agent saw without the lock is reported only
when some other thread was seen using the wrapper, or the map its view locks: iterating, checking,
adding or any other woven call on it (#1608). A private copy one thread fills and walks, as
Typesafe Config does with every `System.getProperties()` snapshot, has no one to race with. A
thread that used the wrapper or its map before the detector tracked it is remembered too, for the
first two such threads of up to 4,096 objects (#1632); a wrapper a test declares with
`recordWrapperCreated` is reported as before. The views of a `Properties` are of the wrappers' classes too and
are not judged: since JDK 9 its iterators are weakly consistent, as its javadoc says (#2379).

`SystemPropertyMutationDetector` hears the woven `System.setProperty` and `clearProperty`, and the
two JVM defaults no detector covered before: `Locale.setDefault`, recorded under the key
`default Locale` (or `default Locale (DISPLAY)` and `(FORMAT)` for a category), and
`TimeZone.setDefault`, under `default TimeZone`. Each is process-global state every thread reads,
and a key written from two threads with no lock held across the writes is reported; writes under
`synchronized (System.getProperties())` take turns and are not.

`ProcessStreamStarvationDetector` hears the woven `ProcessBuilder.start` and `startPipeline`, the
woven `Process.waitFor` and the calls that take a child's output pipe (`getInputStream`,
`getErrorStream`, `inputReader`, `errorReader`). A wait for
a child whose stdout or stderr is still a pipe that no other thread took is reported: once the
child writes a pipe's worth it blocks, and the wait never returns. A taken pipe is assumed
drained, and so is one a drain task takes after the wait began; an output the `ProcessBuilder`
redirected has no pipe and is not reported. The start tells it which builders merged stderr into
stdout: on Linux that stderr is still a pipe object, at end of stream, and the stream alone does
not say so. Since #998 the woven `getInputStream`/`getErrorStream` hand out a stream whose reads
are seen, so a pipe the waiter took counts as drained only if it read it to the end before the
wait. A second rule covers the same family in memory (#994): the woven `PipedOutputStream.write`
and `PipedInputStream.read` calls, paired through the writer's private `sink` (the agent opens
`java.io` to the library to read it), report a thread that both writes to and reads from one pair,
which the `PipedInputStream` javadoc warns may deadlock.

`BlockingIoUnderLockDetector` hears the woven blocking I/O calls in `AgentIoHooks` (#2185):
`Files.readString`, `readAllBytes`, `readAllLines`, `write` and `writeString`; `InetAddress.getByName`,
`getAllByName` and `getLocalHost` for a host name (a numeric address is parsed, not looked up);
`HttpClient.send`; `Socket.connect`; `FileChannel.read`, `write` and `force`; `DataSource.getConnection`
and the `execute*` calls of `Statement` and `PreparedStatement`; and `InputStream.read`,
`readAllBytes`, `readNBytes`, `OutputStream.write` and `flush` on a stream that is itself a file or
socket stream. The lock half was already the agent's: each call is charged to the innermost lock on
the thread's woven lockset that the lock confirms is held, so the same read made before taking the
monitor is silent. Not seen: a stream behind a wrapper (`BufferedInputStream`, `InputStreamReader`),
whose source the call site does not show; `Reader` and `Writer`; and `DriverManager.getConnection`,
which is caller-sensitive and would look for drivers through the library's class loader if woven.

`NioFileLockConcurrencyDetector` hears the woven `FileChannel` and `AsynchronousFileChannel` `lock`
and `tryLock` calls (#2188): each attempt with its range, and the lock the call returned. A
`FileChannel` does not say which file it is on, so the hook reads the JDK implementation's private
`path` field, which the agent opens `sun.nio.ch` to the library for; an `AsynchronousFileChannel`
keeps no path, so the woven `AsynchronousFileChannel.open` remembers it. A channel the agent could
not place records nothing, and an asynchronous `lock` records the attempt only, since its lock
arrives later through a `Future` or a handler.

`DeadlineOutlivedMutationDetector` hears the woven `orTimeout`, `completeOnTimeout` and timed-out
`get` that put a deadline on a task a woven `supplyAsync` or `runAsync` handed over, and the woven
field writes and collection mutations that task makes afterwards to state it was handed (#2186).

`AsyncContextPropagationLossDetector` hears the woven executor hand-off, which carries the
submitter's MDC, the `InheritableThreadLocal`s it set and the `ScopedValue`s it bound on the task,
and the woven `MDC.get`, `InheritableThreadLocal.get` and `ScopedValue` reads inside that task
(#2187).

`UnstructuredCoroutineLeakDetector` hears every woven `launch` and `async`, with the `Job` it
returned and its call site (#2193).

`KotlinFlowAndChannelConcurrencyDetector` hears, with `fields=true`, every woven
`FlowCollector.emit`, `send` and `receive`, open until the coroutine step that resumes a
suspended one, and every `close` and `cancel` (#2194).

`VirtualThreadNativeCarrierHoldDetector` hears every woven call to a `native` method, turned into
an `invokedynamic` the library times, and every call through a downcall handle a woven
`Linker.downcallHandle` made, which the agent hands back wrapped (#2195).

`CoroutineCancellationSwallowingDetector` hears, with `fields=true`, every handler of a suspend
function that can catch a `CancellationException`, and the woven coroutine step that settles the
catch as a rethrow or as going on (#2192).

`AlienCallUnderLockDetector` opens a callback frame for each woven `Runnable`, `Callable`,
`Supplier`, `Consumer`, `Function` or `Predicate` call made under a lock whose target's class lies in
another package than the dispatching class, and hears the woven lock acquisitions and blocking waits inside it
(#2184). A callback through an interface of the code's own still needs the recorded bracket.

`MappedByteBufferLifecycleRaceDetector` hears the woven `FileChannel.map` and `truncate`, the
`ByteBuffer` and `MappedByteBuffer` views, accessors and `force`, and `Unsafe.invokeCleaner`
(#2191). An accessor records only for a buffer the detector already tracks. Only woven unmaps are
judged for order (`unorderedUnmap`); an unmap through a `MethodHandle` has no call site to weave.

`NioAsyncChannelConcurrencyDetector` hears the woven `AsynchronousByteChannel`,
`AsynchronousSocketChannel` and `AsynchronousFileChannel` reads and writes, the
`AsynchronousChannelGroup` factories and the woven `ByteBuffer` calls (#2190). A completion handler
is wrapped inside the hook, never at the call site, so its completion is recorded before the
user's handler runs; a returned `Future` is swept as completed once it is done. Only these woven
submissions are judged for order (`unorderedSubmission`).

`NioSelectorConcurrencyDetector` hears the woven `Selector` calls (`open`, `select`, `selectNow`,
`selectedKeys`, `keys`, `wakeup`), `SelectableChannel.register` and the `SelectionKey` interest
setters (#2189). A selection and a key-set read are recorded before the call; an open, a
registration, an interest change and a wakeup after it, since each is only true once the call
returned. The `interestOps()` getter changes nothing and is not woven.

`SynchronizedCollectionIterationDetector` also hears the woven `contains` and `add` on a synchronized
list (#1159). Two threads of a round that each saw one element absent and then added it, with no lock
held across the check and the add, have left it in the list twice. Hearing it takes a real overlap: a
second thread that arrives after the add sees the element and does nothing. A `Set` is left out, since
adding twice loses nothing.

`ExecutorDeadlockDetector` hears the woven `Future.get`, `CompletableFuture.join` and
`ExecutorService.invokeAll` and `invokeAny` (#1160, #1175). A task blocking on a task of its own
pool is reported when every thread the pool can run is waiting that way with work queued. The bound
and the queue are read from the pool: a `ThreadPoolExecutor`'s, counting its core size while its queue
has room, and one thread behind `newSingleThreadExecutor`. A `ForkJoinPool` is left out, since a worker
that waits runs other tasks, and so is any executor whose bound it cannot read.

`AtomicNonAtomicUpdateDetector` hears the woven `get`, `set` and compare-and-set calls on
`AtomicInteger`, `AtomicLong` and `AtomicReference` (#1157, #1174), and the arithmetic updates on the first two
(`incrementAndGet`, `getAndIncrement`, the decrements, `addAndGet`, `getAndAdd`, #1249), and since #1275 the same reads,
updates and swaps on a field reached through an `AtomicIntegerFieldUpdater`, an `AtomicLongFieldUpdater` or an `int` or `long`
instance-field `VarHandle` (`getVolatile` or `getAcquire`, then `getAndAdd`), tracked per object and field and named
`DeclaringClass.field`. A get then an
arithmetic update by the same thread is a check-then-act, `if (n.get() < LIMIT) n.incrementAndGet()`: it
is reported, as a `PROMPT`, when another thread's update landed between the two and no lock was held
across them, and an update no read preceded is one atomic step and stays silent. On `AtomicInteger`
and `AtomicLong` an update in a method where no conditional jump or switch tests an atomic read, such
as HttpCore's `releaseSeqNum` change counter that a release bumps on every path, is woven as a swap and
stays silent as well (#1611), and so is the same update of a field through an updater or a `VarHandle`
(#1654); a branch on the read in a helper of the same class that no subclass can
replace still counts, but a check made in a caller's frame does not. A woven get then set is reported once a
second thread of the same round has done the same with no lock in common. Each read-then-store pair
is judged by the locks it held throughout, so a lock-free read elsewhere does not taint an update
made under a lock. A pair that was over before the other's read is no lost update either (#2300):
two tasks of which the second is submitted after a `get()` of the first, or a thread started after a
`join()` of another. The order must come from something other than the atomic itself, because a
thread that reads the atomic is ordered after whoever stored the value, so two workers that race
would look ordered whenever they happen not to overlap. Any other synchronization the agent sees
counts, so a race can go unreported in a round in which one thread, after its own update, happened to
release a lock that the other took before its read. One writer among readers loses nothing, and a
compare-and-set spends the read. Nor does the owner of a hand-written reentrant lock, which swaps an `int`
from 0 to 1 and counts in it how often it entered (#2292): from that swap until it reads a 0 there, or another
thread stores one, the number is its own. A lock that counts in a `long` is still reported. On
`AtomicInteger` and `AtomicLong` the agent tells `set(get() + 1)` from a thread that reads a gauge and
then stores an unrelated value by a taint pass over the class's own bytes, which follows calls into
helpers of the same class that no subclass can replace (#1187, #1190); a value that passes through any
other call counts as built from the read, which is why a woven pair is still graded `PROMPT`. A recorded pair stays `VERDICT`: the test's own call says the
update was compound, and one thread is enough. On an `AtomicReference`, storing an enum, a `Boolean` or
`null` ends the read instead: those are statuses, like Jackson's `drainStatus`, which is read in one
method and set to a constant in another, and they were the rule's false positive.

With `fields=true` it also reports a state published too early (#1961). A thread swaps an
`AtomicReference` with `compareAndSet` and only then writes a volatile field of an object that holds
that reference, and another thread that read the new state reads the field before the write, so it sees
the new state with the field's old value. Sentinel 1.8.10's circuit breaker swaps to `OPEN` and then
stamps `nextRetryTimestamp`, and a caller in between half-opens a breaker that should stay open. On the
async-findings probe (`EarlyTest`, 8 threads, 200 rounds) three runs reported 9, 7 and 9 such reads,
with 13, 14 and 13 early half-opens; with the timestamp written before the swap, two runs had no early
half-open and no finding. The order is exact: the read is numbered after it returned and the write before it stored.
A publication is a successful `compareAndSet`, `weakCompareAndSetVolatile` or `compareAndExchange`, or
a release flavour of the last two; an acquire flavour publishes nothing, the update and accumulate
forms store what a function computed, and they, `set` and `getAndSet` end
the last publication instead, so a reader of their value saw none. A thread's window lasts from its
swap, or from its read of another thread's swap, to its next operation on the same reference, and never
past the round. The publisher's first 8 writes in it count, and a store or swap that ends it withdraws
them, because writes made before a thread's next swap belong to that swap: `next = t;
state.compareAndSet(..)` run twice is silent. Only volatile fields of an object with an
`AtomicReference` field (its own or inherited) holding the swapped reference count, and a field in a
package its module does not open to the library cannot be read, so an object none of whose readable
`AtomicReference` fields holds the swapped reference is not judged; when such an object also has a
field that could not be read, the run names the class that declares that field once per test in `runner.telemetry.atomic-holder-unreadable` at INFO,
with the `opens` it needs (#2100). Not seen, and accepted (#2100): an `AtomicInteger`, `AtomicLong` or
`AtomicBoolean` state, since a counter publishes on every increment and correct code reads it
constantly; a field updater, a `VarHandle` or a static `AtomicReference` slot, or one held in a field
typed as a supertype; a plain companion field, a data race the race detectors judge; `getAndSet`
then the write, since `getAndSet(null)` and buffer swaps are takes; and a publisher whose next
step is another store or swap, the withdrawal that keeps the double-run idiom above silent. None
was met on a real subject. A
round keeps 4,096 field reads and 4,096 writes after publications. Graded `PROMPT`: whether the reader
acts on the field is not observed.

`LockUpgradeDeadlockDetector` joined in 1.14.3 (#1255). The agent had woven every
`ReentrantReadWriteLock` write acquire for the lockset since collection weaving shipped, and the
lock answers `getReadHoldCount()` for the calling thread, so the hook asks it before each write
acquire and needs no state of its own. A blocking acquire under the caller's own read hold is
reported as the deadlock it is, recorded before it hangs; a `tryLock`, timed or not, as an upgrade
that always fails, because the lock never grants the write lock to a reader.

`SpuriousWakeupDetector` joined in the same release. It reads the woven `Object.wait` and the
back-edge the weaver already marks for `MissedSignalDetector`, with its own record of each
thread's latest wakeup, so it works with `MISSED_SIGNAL` off: a wait that returned and whose
thread left it with no back-edge was an `if`'s.

`ConditionVariableDetector` joined in the same release. `Condition.await` in all five forms,
`signal` and `signalAll` moved into the agent's monitor table, so an await carries the same
back-edge as `Object.wait`, and the woven awaits and signals are judged by `MissedSignalDetector`'s
rule: an await that began after a signal nobody was waiting for, got none of its own, and reached
no back-edge is a lost signal. That finding is graded PROMPT, as `MISSED_SIGNAL` is, so the
detector's tier fell from VERDICT to PROMPT; a stuck waiter read from the lock is still graded
VERDICT, so a `minTrust = VERDICT` gate keeps failing on it.

`AtomicityValidator`, `SharedCollectionDetector`, `LockOrderValidator`, `LockLeakDetector`,
`TryLockMisuseDetector`, `LockUpgradeDeadlockDetector`, `SimpleDateFormatDetector`, `SharedMatcherDetector`,
`SharedMessageDigestDetector`, `SharedStatefulCryptoDetector`, `CalendarDetector`, `StringBuilderDetector`,
`SharedDecimalFormatDetector`, `SharedFormatterDetector`, `SharedDeflaterDetector`,
`SharedByteBufferDetector`, `SharedCharsetCoderDetector`, `SharedChecksumDetector`,
`SharedSplittableRandomDetector`, `SharedIteratorDetector`, `SemaphoreMisuseDetector`,
`CountDownLatchDetector`, `LatchMisuseDetector`, `BlockingQueueDetector`, `SleepInLockDetector`,
`MissedSignalDetector`, `SpuriousWakeupDetector`, `ConditionVariableDetector`, `ExplicitGcDetector`, `CompletableFutureObtrudeDetector`,
`DaemonThreadHygieneDetector`, `ABAProblemDetector`,
`SynchronizedNonFinalDetector`, `NonAtomicConcurrentMapUpdateDetector`, `ExecutorShutdownDetector`,
`FutureIgnoredDetector`, `CompletableFutureExceptionDetector`,
`CompletableFutureBlockingCallbackDetector`, `CompletableFutureCommonPoolBlockingDetector`,
`InterruptSwallowingDetector`, `InterruptMonitor`, `SynchronizedCollectionIterationDetector`,
`SystemPropertyMutationDetector`, `ProcessStreamStarvationDetector`, `JdbcConnectionSharedDetector`,
`ThreadLocalMonitor`, `MdcContextLeakDetector`, `BlockingOnNonBlockingThreadDetector`,
`ThreadLeakDetector`, `ThreadPoolMonitor`, `CompletableFutureCompletionLeakDetector`,
`AtomicNonAtomicUpdateDetector`, `ExecutorDeadlockDetector`, `KotlinMutexReentrancyDetector`,
`BlockingIoUnderLockDetector`, `NioFileLockConcurrencyDetector`, `NioSelectorConcurrencyDetector`, `NioAsyncChannelConcurrencyDetector`, `MappedByteBufferLifecycleRaceDetector`, `AlienCallUnderLockDetector`, `DeadlineOutlivedMutationDetector`, `AsyncContextPropagationLossDetector`, `CoroutineCancellationSwallowingDetector`, `UnstructuredCoroutineLeakDetector`, `KotlinFlowAndChannelConcurrencyDetector`, `VirtualThreadNativeCarrierHoldDetector`, `ConcurrentCloseRaceDetector`, `PooledObjectUseAfterReturnDetector`, `IntrinsicMonitorOnSynchronizerDetector`, `DiscardedTaskFutureDetector`, `SharedServiceLoaderDetector`, `UnreachableMaxPoolSizeDetector`, `BlockingCleanerActionDetector`, `FileCheckThenActDetector`, `ConcurrentMapBlockingComputeDetector`, `CompletableFutureCompleteUnderLockDetector`, `UnmodifiableViewBackingMutationDetector`, `ThreadContextClassLoaderLeakDetector`, `CleanerSelfReferenceLeakDetector`, `SharedSslEngineDetector`, `LockSupportMisuseDetector`, `AtomicReferenceValueIdentityCasDetector`, `NonParallelCapableClassLoaderDetector`, `ShutdownHookMisuseDetector`

### Zero-config (5)

Watch the JVM and the harness themselves (`ThreadMXBean` deadlock scans, the state of the workers
still in their bodies when a round times out, live `<clinit>` stacks, the JVM's `jdk.VirtualThreadPinned` JFR event, the JVM's dispatch of an
uncaught exception) and can fire with no agent and no recording call.

The uncaught-exception detector takes the deaths the runner's default handler sees for the duration
of a run (#1253): a thread the body started, constructed on a worker or by a thread that was, or with
the agent started by a worker through a woven `Thread.start`, or a pool thread killed by a task a
worker handed over through a woven `execute`, that dies of an uncaught exception other than an
`AssertionError`. An `AssertionError` there is not a finding: it fails the test, whatever the
selection. A thread with a handler of its own, or one a JVM-wide default handler set by the suite
covers (#758), is not reported. The runner's handler passes every death on to the default it found,
or prints it as the JVM would.

The pinning detector takes the JFR feed for a run on virtual workers (`useVirtualThreads`, the
default), and for pins on those workers or on threads they started. JFR reports every virtual
thread in the JVM and names no parent, so a thread the body started is attributed only with the
agent attached (`collections=true`), which records every thread a worker starts through a woven
`Thread.start` or `Thread.Builder.start`; with the agent the feed also opens on platform workers,
for the virtual threads their body starts (#983). A pin on a thread started in code the agent does
not weave, or in a test running in parallel, is counted in `runner.pinning.unattributed` and not
reported. A call site is reported only when it pinned in at
least two rounds at the same top frame: workers contending on `ClassLoader.loadClass` or a library's
first use pin for a few milliseconds once per JVM, which is warm-up and not the code, so a run of
one round gets no observed finding, and two JDK classes first initialized under one call site in two
rounds (`StampedLock`'s `WriterNode` and `ReaderNode` under one `readLock()`) are two one-time pins,
not one pin seen twice. A wait for another thread's initializer recurs only for the same class: through
`Class.forName` every class's wait pins at one native frame, so one line initializing a different class
in each round is one-time warm-up each round (#1038). A pin whose first frame outside the JDK is the agent's own code (its class-file
transformer), or library code other than a woven hook (the lockset bookkeeping of a woven monitor
enter), is the instrumentation's, so it is counted at DEBUG in
`runner.pinning.instrumentation` and not reported; and the site skips the library hooks a woven
call goes through, so two call sites do not merge into one under the agent (#984). A monitor enter
the JVM could not preempt inside its own critical section (`Freeze or preempt failed (2)`, while it
loads or initializes a class) with a JDK frame on top is the JDK's lock, not the code's, so it is
counted at DEBUG in `runner.pinning.critical-section` and not reported (#1028). So is a contended
enter on a JDK lock under the JVM's own call into Java (`Native or VM frame on stack (Contended
monitor enter)` with a JDK frame on top and no native method outside the JDK on the stack), such as
the `ConcurrentHashMap` the JDK interns a `MethodType` in while it links a lambda or method
reference on first use: counted in `runner.pinning.vm-upcall` (#1248). A native method the code
declared on that stack, a JNI call back into Java, keeps the pin the code's. The event is
the running JDK's own verdict, so it
fires for a blocking `synchronized` block up to JDK 23 and not from 24 (JEP 491), and for blocking
inside a class initializer or under a native frame on every JDK. Without a usable JFR (a runtime
image without `jdk.jfr`) the detector keeps its recording feed. The five:

`DeadlockDetector`, `LivelockDetector`, `StaticInitDeadlockDetector`,
`VirtualThreadPinningDetector`, `UncaughtExceptionHandlerDetector`

### Why the rest are recording-only

Agent-feeding a detector works when one JDK method call carries everything the detector needs. That
is what the agent-fed detectors above have in common: a lock acquired, a formatter used, a permit taken. Two
things stop the others, and each was checked against the code rather than assumed. A third, a
detector that needs a fact the substitution cannot supply, held `ExecutorShutdownDetector` back
until the `Executors` factories were woven to supply its ownership (#387).

**The call site is static.** This used to stop `SleepInLockDetector` and `ExplicitGcDetector`, and
stops neither now: the substitution has an `invokestatic` path, `Thread.sleep` was its first user
and `System.gc` its second. The second cost one table entry and one hook rather than another
visitor, which is the argument for having built the path as a mechanism. What remains is that each
static entry has to be worth its instruction, the same bar the virtual ones meet.

**The input is not a call.** `VisibilityMonitor` needs field reads and writes, which is the field
weaver's stream rather than a call site. Most of the `CompletableFuture` family needs a task's start
and completion as events of their own, and a substituted `submit` sees neither: the task runs later,
somewhere else. The same holds for `ThreadPoolMonitor`'s queue, busy-pool and long-task rules,
which is why only its rejection rule is agent-fed: the refusal happens inside the `submit` call
itself (#1055). `LazyInitRaceDetector` and `ThisEscapeDetector`
describe a shape in the code rather
than any particular method, and no substitution can see a shape; the one shape the agent reads,
an `InterruptedException` handler's, is read by a weaver of its own, above.

### Recording-only (90)

Fire only when the test body records what it did, through the detector's `record*`/`register*`
API, usually reached via `AsyncTestContext`. Attaching the agent changes nothing for these; the
recording is the feed:

`VisibilityMonitor`, `FalseSharingDetector`, `WakeupDetector`, `ConstructorSafetyValidator`,
`SynchronizerMonitor`,
`MemoryOrderingMonitor`, `PipelineMonitor`, `ReadWriteLockMonitor`,
`ThreadPoolDeadlockDetector`, `ConcurrentModificationDetector`,
`SharedRandomDetector`,
`ParallelStreamDetector`, `ResourceLeakDetector`,
`CyclicBarrierDetector`, `ReentrantLockDetector`,
`VolatileArrayDetector`, `DoubleCheckedLockingDetector`, `WaitTimeoutDetector`,
`LockContentionDetector`,
`LazyInitRaceDetector`, `PhaserDetector`, `StampedLockDetector`, `ExchangerDetector`,
`ScheduledExecutorDetector`, `ForkJoinPoolDetector`, `ThreadFactoryDetector`,
`RaceConditionDetector`, `BusyWaitDetector`,
`UnboundedQueueDetector`, `ThreadStarvationDetector`,
`TimerDetector`, `CopyOnWriteCollectionDetector`,
`StructuredConcurrencyMisuseDetector`, `VirtualThreadContextLeakDetector`,
`ScopedValueMisuseDetector`, `VirtualThreadCpuBoundTaskDetector`,
`VirtualThreadCarrierExhaustionDetector`, `HttpClientConcurrencyDetector`, `StreamClosingDetector`,
`CacheConcurrencyDetector`, `CompletableFutureChainDetector`,
`MutableMapKeyDetector`, `NestedMonitorLockoutDetector`, `LockDowngradeDetector`,
`InheritableThreadLocalMisuseDetector`, `ThreadLocalContaminationDetector`,
`ConcurrentMapComputeRecursionDetector`,
`SynchronizedOnLiteralDetector`, `PublicLockExposureDetector`, `ForkJoinTaskBlockingDetector`,
`OptimisticReadValidationDetector`,
`WeakReferenceRaceDetector`,
`StatefulLambdaDetector`,
`DeprecatedThreadApiDetector`, `SharedXmlParserDetector`,
`BoxedPrimitiveLockDetector`, `SharedTimeZoneDetector`,
`NotifyWithoutMonitorDetector`, `SharedSecureRandomDetector`,
`WeakHashMapSharedDetector`,
`ThisEscapeDetector`,
`ThreadLocalRandomMisuseDetector`,
`StableValueMisuseDetector`,
`StructuredTaskScopeMisuseDetector`, `GathererConcurrencyMisuseDetector`,
`FileChannelPositionRaceDetector`, `HighContentionAtomicDetector`,
`SharedJsonMapperReconfigDetector`, `LazyConstantMisuseDetector`, `FinalFieldMutationDetector`,
`SharedKdfDetector`, `FutureBlockingDetector`,
`FlowPublisherConcurrencyDetector`, `ConfinedArenaThreadEscapeDetector`,
`SharedMemorySegmentRaceDetector`, `VarHandleNonAtomicUpdateDetector`,
`RecordMutableComponentLeakDetector`, `VirtualThreadPoolingDetector`,
`PlatformThreadPerTaskDetector`,
`CompletableFutureCompletionRaceDetector`, `CompletableFutureCancellationPropagationDetector`,
`CompletableFutureCombinatorMisuseDetector`, `LambdaLostUpdateDetector`,
`VirtualThreadResourceSaturationDetector`, `VirtualThreadMonitorSerializationDetector`,
`ThreadLocalCacheDegradationDetector`, `ScopeJoinerMisuseDetector`,
`ScopeConfigurationMisuseDetector`, `ScopeResultEscapeDetector`, `LazyCollectionMisuseDetector`
