# Corpus Eval: What the Detectors Say About Code Nobody Here Wrote

_Produced by the standalone [`corpus-eval/`](../../corpus-eval) module, whose gates run on every
execution. Last extended 2026-08-24 for [#302](https://github.com/PIsberg/async-test-lib/issues/302):
four more libraries, eight more subjects, an exposure denominator on every rate, a control lane
with the agent detached, and a platform key on the numbers. The platform key immediately earned
itself by exposing [#316](https://github.com/PIsberg/async-test-lib/issues/316). Revised the same
day after closing the three model gaps it had left open
([#311](https://github.com/PIsberg/async-test-lib/issues/311),
[#312](https://github.com/PIsberg/async-test-lib/issues/312),
[#313](https://github.com/PIsberg/async-test-lib/issues/313)): the noise column those gaps fed is
now zero on every platform, and the numbers below are the ones that hold after all of it._

_Extended again 2026-08-29. Three changes, in the order they matter: the true-positive side is now
gated rather than only reported, the documented-safe denominator went from 23 subjects to 60, and
eight detectors this lane measures in both directions are now classified `VERDICT` on the strength
of it. The subject counts, the exposure table and the gate description below are updated to the
run that produced them, and the four-platform comparison is refilled from the `Corpus Eval` jobs on
JDK 21, 25 and 26 that ran against the change._

_Revised 2026-09-26 for the evidence caps. A pair still has to separate the bug from its twin, and
the detector now also has to decide from something the test did not tell it: the JVM's own state,
events the agent wove, or synchronization it can see. A detector whose finding is the body's own
record call caps at FACT, one decided by a thread count or a threshold at PROMPT, and the
corpus-backed VERDICT lines went from 59 to 33. The other 26 pairs still run and still gate the
corpus, and `verdict-evidence-corpus` keeps each with the class that capped it. The per-subject
tables below are copies of the runs that produced them, so the tiers they print are the tiers of
that day._

The [detector-accuracy eval](detector-accuracy-eval.md) measures 20 of the 146 detectors against
twins written for the test. It answers "does the analyzer's model hold", and it cannot answer the
question an evaluating team asks first: on code neither the library nor the test author wrote, does
a finding mean something is wrong, and how much noise comes with it. This document answers that on
139 subjects drawn from eight third-party libraries and the JDK.

## What was measured

139 subjects from `commons-lang3:3.20.0`, `commons-collections4:4.5.0`, `guava:33.4.8-jre`,
`jackson-databind:2.22.3`, `caffeine:3.2.4`, `netty-buffer:4.2.17.Final`, `spring-core:7.0.9`,
`HikariCP:7.0.2` and the JDK the run is on, each exercised by one shared instance under `@AsyncTest(threads = 6, invocations = 40)` with
`detectAll = true`. No detector is configured, nothing is recorded by hand, and no line of the
subject library is modified. The only thing the test body does is call the class from six threads
at once.

Every subject runs twice, in two lanes:

- **`agent-on`**, with the agent attached as `fields=true,collections=true` and Surefire's own
  classes excluded from weaving (#561). The exclusion takes the harness's own woven events out of
  every subject's event count; runs keyed below that predate it carry a few more events per
  subject, and no finding. Every number below
  comes from this lane.
- **`agent-off`**, with nothing attached. This is a control, not a second measurement, and what it
  controls for is stated under "Exposure" below.

Ground truth is each class's own javadoc, quoted with its file and line in that library's sources
jar in [`Corpus.java`](../../corpus-eval/src/test/java/com/example/corpus/Corpus.java):

- **Thirty-nine subjects document themselves as not thread-safe.** Sharing one instance across
  threads is the defect a user would have written, so a finding is a true positive.
- **A hundred document themselves as safe for concurrent use.** Sharing one instance is the usage
  the class exists for, so a finding is noise.

The safe side is the larger half on purpose, and it was not always. A zero over 22 documented-safe
classes bounds the false-positive rate near 13% at 95% confidence, because the rule of three sets
that bound from the size of the denominator and not from the length of the run of zeroes. Sixty
subjects put it at 5.0%, and the 100 documented-safe subjects now in the corpus put it at 3.0%.
Every one added since the first 22 was picked for shared mutable state behind a real mechanism -
striped locks, copy-on-write, a synchronized decorator, a CAS spinlock, a monitor the caller is
told to hold - and never for being trivially safe, because a stateless utility class enlarges the
denominator without ever having been able to draw a finding. That buys a smaller number and not a
stronger claim.

A test method with no corpus row fails the run, so a subject cannot be exercised without a
documented contract behind it. A class that states nothing is not a subject however obvious its
behaviour looks, which is why the corpus carries Netty's `PooledByteBufAllocator` and none of its
buffers: `ByteBufAllocator` documents its implementations as thread-safe, and no `ByteBuf`
implementation documents anything. Putting both in one "Netty" bucket would have diluted the
documented-safe denominator with classes whose ground truth was inferred.

## Exposure: the denominator, before any rate

The first version of this document reported a per-class rate over 15 classes and no per-detector
rate at all, because there was nothing to divide by. A finding count on its own cannot tell "no
false positive from detector X" apart from "X never ran", and in this corpus the second is true of
almost every detector.

A detector is fed by one of three things, classified per type in
[`DetectorFeeds`](../../async-test-lib/src/main/java/se/deversity/asynctest/diagnostics/DetectorFeeds.java)
and listed in [DETECTOR_CATALOG.md](../DETECTOR_CATALOG.md#what-feeds-each-detector):

| Feed | Detectors | Fed in `agent-on` | Fed in `agent-off` |
|---|---:|---|---|
| `AGENT` | 19 | yes, by the woven field and collection streams | no, there are no woven streams |
| `ZERO_CONFIG` | 3 | yes, by `ThreadMXBean`, thread dumps and the runner | yes, the same |
| `RECORDING` | 124 | no, nothing here calls a `record*` API | no, the same |

So the attached lane exposes 22 detectors of 146 and the control lane 3. Seven of the nineteen
agent-fed produce every finding this eval has recorded. Two of them, `AtomicityValidator` and
`SharedCollectionDetector`, did so alone until the sixth wave added JDK subjects whose documented
defect is the one a shared-instance detector models: a `StringBuilder`, a `SimpleDateFormat`, a
`Matcher`, a `DecimalFormat` and a `Formatter`. The other twelve model locks, latches, queues,
calendars, digests, GC calls and, since #694, a wait behind an `if`, and a corpus whose entire test body is "share one instance and call it" never writes
those idioms down for them to see. Their silence is correct, which is why the detection gate names
the two and not the nineteen. That is the denominator for everything below, and it is checked
rather than asserted: `CorpusGates` fails the run if a detector the feed table says cannot be fed
reports anyway, and fails the control lane if any agent-fed detector is heard from at all. The
control lane's measured result is zero findings from zero exposed agent-fed detectors, which is
what makes the attached lane's findings attributable to the agent rather than to the harness.

Per exposed detector, over the 100 documented-safe and 39 documented-unsafe subjects, from run
**L** below:

| Detector | Feed | Safe exposed | ...with a finding | Unsafe exposed | ...with a finding |
|---|---|---:|---:|---:|---:|
| `AtomicityValidator` | AGENT | 100 | 0 | 39 | 22 |
| `SharedCollectionDetector` | AGENT | 100 | 0 | 39 | 21 |
| `SimpleDateFormatDetector` | AGENT | 100 | 0 | 39 | 2 |
| `StringBuilderDetector` | AGENT | 100 | 0 | 39 | 1 |
| `SharedFormatterDetector` | AGENT | 100 | 0 | 39 | 1 |
| `SharedMatcherDetector` | AGENT | 100 | 0 | 39 | 1 |
| `SharedDecimalFormatDetector` | AGENT | 100 | 0 | 39 | 1 |
| `LockOrderValidator` | AGENT | 100 | 0 | 39 | 0 |
| `SemaphoreMisuseDetector` | AGENT | 100 | 0 | 39 | 0 |
| `LockLeakDetector` | AGENT | 100 | 0 | 39 | 0 |
| `BlockingQueueDetector` | AGENT | 100 | 0 | 39 | 0 |
| `CountDownLatchDetector` | AGENT | 100 | 0 | 39 | 0 |
| `SleepInLockDetector` | AGENT | 100 | 0 | 39 | 0 |
| `CalendarDetector` | AGENT | 100 | 0 | 39 | 0 |
| `SharedMessageDigestDetector` | AGENT | 100 | 0 | 39 | 0 |
| `ExplicitGcDetector` | AGENT | 100 | 0 | 39 | 0 |
| `TryLockMisuseDetector` | AGENT | 100 | 0 | 39 | 0 |
| `LatchMisuseDetector` | AGENT | 100 | 0 | 39 | 0 |
| `MissedSignalDetector` | AGENT | 100 | 0 | 39 | 0 |
| `DeadlockDetector` | ZERO_CONFIG | 100 | 0 | 39 | 0 |
| `LivelockDetector` | ZERO_CONFIG | 100 | 0 | 39 | 0 |
| `StaticInitDeadlockDetector` | ZERO_CONFIG | 100 | 0 | 39 | 0 |

The twelve agent-fed zeroes are not twelve failures. They model locks, latches, queues, calendars,
digests and GC calls, and no subject here writes those idioms down. The five shared-instance detectors that now
fire are also the clearest case of a correct zero: `StringBuilderDetector` is exposed on all 139
subjects, one of which is a `StringBuffer` shared across six threads, and it says nothing there,
because the class it models is the other one; it fires on the one `StringBuilder`. The detection
gate still names only the two detectors that also fire on library subjects, for the reason
given in the sixth-wave section below.

The three zero-config rows are the ones worth reading twice. They are exposed on all 139 subjects
and reported nothing, which is a measured zero: none of these subjects deadlocks, livelocks or
parks in a class initializer, and the detectors that would have said so were running. The 125
recording-fed detectors have no row, because a rate over an exposure of zero is not a rate.

## Results

Every number in this section is keyed to the run it came from. The agent, the memory model and the
scheduler all differ across JDK releases, so a table that quotes one number and names no platform
is not reproducible.

| Key | JDK | OS | Agent | Source |
|---|---|---|---|---|
| **L** | 26 (Oracle HotSpot) | Windows 11 26200 (amd64) | `fields=true,collections=true` | local run, 2026-09-14 |
| **C21** | 21 (Temurin) | ubuntu-latest | `fields=true,collections=true` | corpus workflow, `Corpus Eval (Java 21)` |
| **C25** | 25 (Temurin) | ubuntu-latest | `fields=true,collections=true` | corpus workflow, `Corpus Eval (Java 25)` |
| **C26** | 26 (Temurin) | ubuntu-latest | `fields=true,collections=true` | corpus workflow, `Corpus Eval (Java 26)` |
| **L-off** / **C-off** | as above | as above | not attached | the control lane of the same run |

Each CI job uploads both lanes' reports as `corpus-eval-report-java-<version>`, so any row here
can be checked against the run that produced it.

### The platforms used to disagree; what that turned out to be

The first run of this table did what a platform key is for. The three CI legs agreed with each
other and disagreed with a local run in both directions: 20 of 20 documented-unsafe subjects
detected locally against 7, 7 and 6 on CI, and 3 of 22 documented-safe subjects with a finding
locally against 6 on all three CI legs. The single-run version of this document would have
published the local numbers as properties of the library.

The cause was not the operating system, the JDK, the core count, the telemetry pipeline or the
lock model, all of which were tested and ruled out
([#316](https://github.com/PIsberg/async-test-lib/issues/316) records the eleven experiments). It
was **which test class Surefire ran first.** The library self-attaches its agent from the first
`@AsyncTest`. Retransformation covers the classes loaded at that instant and load-time weaving
covers everything after, but the retransformation pass itself loads classes while it runs:
describing a class through reflection resolves the types its signatures name, and those types
were woven by neither, with nothing logged. This module builds its subjects in the test class's
field initializers, so whether a subject's type was among them depended on execution order, and
the order differs between a developer machine and a CI runner. One flag reproduces a CI result on
a developer machine:

```bash
mvn -f corpus-eval/pom.xml test -Dsurefire.runOrder=reversealphabetical
```

| Subject | default order | reversed | CI, before the fix |
|---|---:|---:|---:|
| `mutableInt_incrementAndGet` | 1,744 ev / 1 | 671 ev / 0 | 671 ev / 0 |
| `arrayListMultimap_put` | 2,061 ev / 2 | 911 ev / 0 | 921 ev / 0 |
| `rateLimiter_tryAcquire` | 6,471 ev / 0 | 4,815 ev / 1 | 4,815 ev / 1 |
| documented-unsafe detected | 20 of 20 | 6 of 20 | 7 of 20 |

The attached lane now attaches with `-javaagent:` at JVM startup, so `premain` weaves before any
subject class exists and nothing depends on file order. `CorpusGates` fails the run if that
changes. The agent-side defect behind it,
[#321](https://github.com/PIsberg/async-test-lib/issues/321), is fixed in
[#335](https://github.com/PIsberg/async-test-lib/pull/335): self-attach now re-queries the loaded
classes until the set stops growing, and after a dynamic attach the agent names any loaded class
the transformer was never handed ([attaching the agent](../agent/attaching.md), section 3.3). The
lane keeps the launch flag, which has no attach window at all.

### What the platforms agree on now

| Measure | **L** | **C21** | **C25** | **C26** |
|---|---:|---:|---:|---:|
| Documented-thread-safe with a VERDICT-tier HIGH or CRITICAL finding | **0 of 100** | **0 of 100** | **0 of 100** | **0 of 100** |
| Documented-not-thread-safe with at least one finding | **39 of 39** | **39 of 39** | **39 of 39** | **39 of 39** |
| Documented-thread-safe with any finding at all | **0 of 100** | **0 of 100** | **0 of 100** | **0 of 100** |
| `AtomicityValidator`, documented-unsafe subjects with a finding | 22 of 39 | 22 of 39 | 22 of 39 | 22 of 39 |
| `SharedCollectionDetector`, documented-unsafe subjects with a finding | 21 of 39 | 21 of 39 | 21 of 39 | 21 of 39 |
| The five shared-instance detectors, documented-unsafe subjects with a finding | 6 of 39 | 6 of 39 | 6 of 39 | 6 of 39 |
| `mutableInt_incrementAndGet`, events / findings | 1,439 / 1 | 1,445 / 1 | 1,455 / 1 | 1,455 / 1 |
| `rateLimiter_tryAcquire`, events / findings | 6,431 / 0 | 6,421 / 0 | 6,431 / 0 | 6,431 / 0 |
| Telemetry events dropped | 0 | 0 | 0 | 0 |

The C columns are corpus workflow run 34811225390, on the commit that taught the model the two
idioms the sixth wave found (#554, #555; see that section). Every row is identical on all four
platforms: the same 39 subjects detected, the same zero at the gated tier and the same zero below
it over a safe side that is now 100 wide, the same per-detector split, and per-subject event counts
that agree to within 1.2%. Before that commit the noise column was the one row that moved, 2 or 3
of 100 depending on the run, because one Caffeine subject reached its spinlock on a schedule rather
than on every run; the model change removed the idiom rather than the schedule, which is why the
row is now zero on every platform instead of zero on the lucky ones. The thirty-seven documented-safe
subjects added in 2026-08-29 hold at zero on Linux and on JDK 21 and 25, not only on the machine
they were written on - which is the question a single-machine zero cannot answer, and the reason
this table has a platform key at all. The rows that used to differ were
the corpus doing its job. `objectMapper_configuredThenShared` drew findings on the CI legs only,
and the reason was physical: on two cores a lost cache fill surfaces as the next round's re-miss
and re-write, so jackson's serializer caches warm over two rounds there and one round on six
local cores, and its `PrivateMaxEntriesMap.entrySet` view is raced on CI's schedule and not on
the local one. Both are settled-cache forms the
[#313](https://github.com/PIsberg/async-test-lib/issues/313) rules now recognise, and closing
them needed the CI evidence: three local runs in a row had shown a zero this document could not
yet claim for any other machine.

### Divergences to expect, and how to read one

A cell that differs between platforms is not automatically noise. Two differences are predicted by
the library rather than observed by it, and are declared here so a reader does not have to guess:

- **Virtual-thread pinning is version-dependent.** `VirtualThreadPinningDetector` treats JDK 24 and
  later differently, because JEP 491 stopped `synchronized` pinning a carrier, and JDK 26 again
  differently for class-initialization pinning. A pinning row that reads differently on 21 than on
  25 or 26 is the detector being correct on both, not variance. It cannot appear in this table
  today: that detector is recording-fed and its exposure here is zero, so it becomes live only if a
  recording lane is added ([#310](https://github.com/PIsberg/async-test-lib/issues/310)).
- **Crash counts move, findings do not.** Corruption in a documented-unsafe subject can surface as
  a thrown exception instead of as a finding, and which subjects do that, and how often, changes
  with the scheduler. `stopWatch_splitAndGet`, `guavaStopwatch_startStop` and
  `minMaxPriorityQueue_addAndPoll` throw on most runs; the commons maps throw occasionally. That
  column is a symptom, not a measurement, and the gate does not read it per subject.
- **One unsafe cell moved with the rules, and stays moved.** `hashMultimap_put` drew two
  findings before (`AtomicityValidator` and `SharedCollectionDetector`) and draws one now:
  guava's lazy array allocation is a miss-checked one-shot write the run then outlives, which is
  the shape the settled single-check rule excuses, so the atomicity half stays home while
  `SharedCollectionDetector` keeps the subject detected in every run, on every platform. While
  the rules were being built the cell was briefly probabilistic — one local run of six read 1
  finding while the construction excuse alone caught the allocation only when the allocating
  thread won outright — and the run-clock settle is what made the outcome deterministic. The
  row never goes to zero and the group gate never depended on it.

Anything else that differs between two cells is worth an issue. That is not a figure of speech:
the first cross-platform run of this table produced a difference nobody predicted, and it was a
real defect rather than variance ([#316](https://github.com/PIsberg/async-test-lib/issues/316)).

### Per subject, run **L** (local, JDK 26 on Windows 11)

| Subject | Library | Contract | Events | Findings | Detectors (tier/severity) | Crashes |
|---|---|---|---:|---:|---|---:|
| `mutableInt_incrementAndGet` | commons-lang3:3.20.0 | NOT_THREAD_SAFE | 1439 | 1 | AtomicityValidator (PROMPT/HIGH) | 0 |
| `mutableLong_incrementAndGet` | commons-lang3:3.20.0 | NOT_THREAD_SAFE | 1439 | 1 | AtomicityValidator (PROMPT/HIGH) | 0 |
| `stopWatch_splitAndGet` | commons-lang3:3.20.0 | NOT_THREAD_SAFE | 5607 | 2 | AtomicityValidator (PROMPT/HIGH), SharedCollectionDetector (PROMPT/HIGH) | 77 |
| `lruMap_putAndGet` | commons-collections4:4.5.0 | NOT_THREAD_SAFE | 5375 | 2 | AtomicityValidator (PROMPT/HIGH), SharedCollectionDetector (PROMPT/HIGH) | 0 |
| `flat3Map_putAndGet` | commons-collections4:4.5.0 | NOT_THREAD_SAFE | 4559 | 1 | AtomicityValidator (PROMPT/HIGH) | 0 |
| `listOrderedMap_putAndGet` | commons-collections4:4.5.0 | NOT_THREAD_SAFE | 1680 | 1 | SharedCollectionDetector (PROMPT/HIGH) | 0 |
| `passiveExpiringMap_putAndGet` | commons-collections4:4.5.0 | NOT_THREAD_SAFE | 3119 | 1 | SharedCollectionDetector (PROMPT/HIGH) | 0 |
| `arrayListMultimap_put` | guava:33.4.8-jre | NOT_THREAD_SAFE | 1979 | 2 | AtomicityValidator (PROMPT/HIGH), SharedCollectionDetector (PROMPT/HIGH) | 0 |
| `evictingQueue_addAndPoll` | guava:33.4.8-jre | NOT_THREAD_SAFE | 2635 | 1 | SharedCollectionDetector (PROMPT/HIGH) | 0 |
| `guavaStopwatch_startStop` | guava:33.4.8-jre | NOT_THREAD_SAFE | 2397 | 1 | AtomicityValidator (PROMPT/HIGH) | 9 |
| `statsAccumulator_add` | guava:33.4.8-jre | NOT_THREAD_SAFE | 4279 | 1 | AtomicityValidator (PROMPT/HIGH) | 0 |
| `hashMultimap_put` | guava:33.4.8-jre | NOT_THREAD_SAFE | 1459 | 1 | SharedCollectionDetector (PROMPT/HIGH) | 0 |
| `linkedListMultimap_put` | guava:33.4.8-jre | NOT_THREAD_SAFE | 4577 | 2 | AtomicityValidator (PROMPT/HIGH), SharedCollectionDetector (PROMPT/HIGH) | 0 |
| `minMaxPriorityQueue_addAndPoll` | guava:33.4.8-jre | NOT_THREAD_SAFE | 15422 | 1 | AtomicityValidator (PROMPT/HIGH) | 76 |
| `hashedMap_putAndGet` | commons-collections4:4.5.0 | NOT_THREAD_SAFE | 3890 | 2 | AtomicityValidator (PROMPT/HIGH), SharedCollectionDetector (PROMPT/HIGH) | 0 |
| `linkedMap_putAndGet` | commons-collections4:4.5.0 | NOT_THREAD_SAFE | 4180 | 2 | AtomicityValidator (PROMPT/HIGH), SharedCollectionDetector (PROMPT/HIGH) | 0 |
| `multiKeyMap_putAndGet` | commons-collections4:4.5.0 | NOT_THREAD_SAFE | 7913 | 1 | AtomicityValidator (PROMPT/HIGH) | 0 |
| `caseInsensitiveMap_putAndGet` | commons-collections4:4.5.0 | NOT_THREAD_SAFE | 3896 | 2 | AtomicityValidator (PROMPT/HIGH), SharedCollectionDetector (PROMPT/HIGH) | 0 |
| `lazyMap_get` | commons-collections4:4.5.0 | NOT_THREAD_SAFE | 1201 | 1 | SharedCollectionDetector (PROMPT/HIGH) | 0 |
| `fastDateFormat_format` | commons-lang3:3.20.0 | THREAD_SAFE | 4507 | 0 | - | 0 |
| `atomicSafeInitializer_get` | commons-lang3:3.20.0 | THREAD_SAFE | 1224 | 0 | - | 0 |
| `lazyInitializer_get` | commons-lang3:3.20.0 | THREAD_SAFE | 1162 | 0 | - | 0 |
| `synchronizedBag_addAndCount` | commons-collections4:4.5.0 | THREAD_SAFE | 4030 | 0 | - | 0 |
| `rateLimiter_tryAcquire` | guava:33.4.8-jre | THREAD_SAFE | 6431 | 0 | - | 0 |
| `eventBus_post` | guava:33.4.8-jre | THREAD_SAFE | 31595 | 0 | - | 0 |
| `bloomFilter_putAndMightContain` | guava:33.4.8-jre | THREAD_SAFE | 28422 | 0 | - | 0 |
| `atomicLongMap_incrementAndGet` | guava:33.4.8-jre | THREAD_SAFE | 911 | 0 | - | 0 |
| `sequenceWriter_write` | jackson-databind:2.22.3 | NOT_THREAD_SAFE | 24765 | 2 | AtomicityValidator (PROMPT/HIGH), SharedCollectionDetector (PROMPT/HIGH) | 239 |
| `hashBasedTable_put` | guava:33.4.8-jre | NOT_THREAD_SAFE | 3863 | 1 | SharedCollectionDetector (PROMPT/HIGH) | 0 |
| `guavaLoadingCache_get` | guava:33.4.8-jre | THREAD_SAFE | 10784 | 0 | - | 0 |
| `concurrentHashMultiset_add` | guava:33.4.8-jre | THREAD_SAFE | 1394 | 0 | - | 0 |
| `memoizedSupplier_get` | guava:33.4.8-jre | THREAD_SAFE | 1653 | 0 | - | 0 |
| `joiner_join` | guava:33.4.8-jre | THREAD_SAFE | 4031 | 0 | - | 0 |
| `splitter_splitToList` | guava:33.4.8-jre | THREAD_SAFE | 33315 | 0 | - | 0 |
| `patternFilenameFilter_accept` | guava:33.4.8-jre | THREAD_SAFE | 911 | 0 | - | 0 |
| `fixedOrderComparator_compare` | commons-collections4:4.5.0 | THREAD_SAFE | 1391 | 0 | - | 0 |
| `fileBackedOutputStream_writeAndReset` | guava:33.4.8-jre | THREAD_SAFE | 3541 | 0 | - | 0 |
| `objectMapper_reconfigureWhileWriting` | jackson-databind:2.22.3 | NOT_THREAD_SAFE | 120373 | 1 | AtomicityValidator (PROMPT/HIGH) | 0 |
| `objectMapper_configuredThenShared` | jackson-databind:2.22.3 | THREAD_SAFE | 114529 | 0 | - | 0 |
| `objectReader_readValue` | jackson-databind:2.22.3 | THREAD_SAFE | 75498 | 0 | - | 0 |
| `objectWriter_writeValueAsString` | jackson-databind:2.22.3 | THREAD_SAFE | 83692 | 0 | - | 0 |
| `caffeineCache_getAndPut` | caffeine:3.2.4 | THREAD_SAFE | 8726 | 0 | - | 0 |
| `caffeineAsMap_computeIfAbsent` | caffeine:3.2.4 | THREAD_SAFE | 3470 | 0 | - | 0 |
| `pooledByteBufAllocator_bufferAndRelease` | netty-buffer:4.2.17.Final | THREAD_SAFE | 61083 | 0 | - | 0 |
| `concurrentReferenceHashMap_putAndGet` | spring-core:7.0.9 | THREAD_SAFE | 10398 | 0 | - | 0 |
| `concurrentHashMap_putAndGet` | jdk:26 | THREAD_SAFE | 1839 | 0 | - | 0 |
| `copyOnWriteArrayList_addAndIterate` | jdk:26 | THREAD_SAFE | 911 | 0 | - | 0 |
| `stringBuffer_appendAndLength` | jdk:26 | THREAD_SAFE | 911 | 0 | - | 0 |
| `concurrentLinkedQueue_addAndPoll` | jdk:26 | THREAD_SAFE | 1151 | 0 | - | 0 |
| `linkedBlockingQueue_offerAndPoll` | jdk:26 | THREAD_SAFE | 1151 | 0 | - | 0 |
| `hashtable_putAndGet` | jdk:26 | THREAD_SAFE | 901 | 0 | - | 0 |
| `concurrentSkipListMap_putAndGet` | jdk:26 | THREAD_SAFE | 901 | 0 | - | 0 |
| `synchronizedList_addUnderItsMonitor` | jdk:26 | THREAD_SAFE | 1151 | 0 | - | 0 |
| `threadLocalRandom_nextInt` | jdk:26 | THREAD_SAFE | 431 | 0 | - | 0 |
| `atomicInteger_incrementAndGet` | jdk:26 | THREAD_SAFE | 671 | 0 | - | 0 |
| `thresholdCircuitBreaker_incrementAndCheckState` | commons-lang3:3.20.0 | THREAD_SAFE | 1861 | 0 | - | 0 |
| `eventCountCircuitBreaker_incrementAndCheckState` | commons-lang3:3.20.0 | THREAD_SAFE | 4219 | 0 | - | 0 |
| `memoizer_compute` | commons-lang3:3.20.0 | THREAD_SAFE | 1151 | 0 | - | 0 |
| `constantInitializer_get` | commons-lang3:3.20.0 | THREAD_SAFE | 911 | 0 | - | 0 |
| `atomicInitializer_get` | commons-lang3:3.20.0 | THREAD_SAFE | 1168 | 0 | - | 0 |
| `range_contains` | commons-lang3:3.20.0 | THREAD_SAFE | 1621 | 0 | - | 0 |
| `staticBucketMap_putAndGet` | commons-collections4:4.5.0 | THREAD_SAFE | 3544 | 0 | - | 0 |
| `commonsReferenceHashMap_putAndGet` | commons-collections4:4.5.0 | THREAD_SAFE | 7877 | 0 | - | 0 |
| `synchronizedCollection_addAndSize` | commons-collections4:4.5.0 | THREAD_SAFE | 1871 | 0 | - | 0 |
| `synchronizedSortedBag_addAndCount` | commons-collections4:4.5.0 | THREAD_SAFE | 4270 | 0 | - | 0 |
| `synchronizedMultiSet_addAndCount` | commons-collections4:4.5.0 | THREAD_SAFE | 4269 | 0 | - | 0 |
| `synchronizedQueue_addAndPoll` | commons-collections4:4.5.0 | THREAD_SAFE | 2515 | 0 | - | 0 |
| `strongInterner_intern` | guava:33.4.8-jre | THREAD_SAFE | 3668 | 0 | - | 0 |
| `weakInterner_intern` | guava:33.4.8-jre | THREAD_SAFE | 3149 | 0 | - | 0 |
| `guavaSynchronizedQueue_addAndPoll` | guava:33.4.8-jre | THREAD_SAFE | 2351 | 0 | - | 0 |
| `guavaSynchronizedDeque_addAndPoll` | guava:33.4.8-jre | THREAD_SAFE | 1871 | 0 | - | 0 |
| `synchronizedTable_putAndGet` | guava:33.4.8-jre | THREAD_SAFE | 4755 | 0 | - | 0 |
| `concurrentHashSet_addAndContains` | guava:33.4.8-jre | THREAD_SAFE | 911 | 0 | - | 0 |
| `hashFunction_hashString` | guava:33.4.8-jre | THREAD_SAFE | 3071 | 0 | - | 0 |
| `mapMakerMap_putAndGet` | guava:33.4.8-jre | THREAD_SAFE | 911 | 0 | - | 0 |
| `synchronizedSupplier_get` | guava:33.4.8-jre | THREAD_SAFE | 1151 | 0 | - | 0 |
| `guavaCache_getAndPut` | guava:33.4.8-jre | THREAD_SAFE | 29914 | 0 | - | 0 |
| `asyncCache_getAndJoin` | caffeine:3.2.4 | THREAD_SAFE | 4174 | 0 | - | 0 |
| `asyncLoadingCache_getAndJoin` | caffeine:3.2.4 | THREAD_SAFE | 4325 | 0 | - | 0 |
| `caffeineLoadingCache_get` | caffeine:3.2.4 | THREAD_SAFE | 3793 | 0 | - | 0 |
| `unpooledByteBufAllocator_bufferAndRelease` | netty-buffer:4.2.17.Final | THREAD_SAFE | 9081 | 0 | - | 0 |
| `conversionService_convert` | spring-core:7.0.9 | THREAD_SAFE | 7888 | 0 | - | 0 |
| `synchronizedBiMap_forcePutAndInverse` | guava:33.4.8-jre | THREAD_SAFE | 5486 | 0 | - | 0 |
| `guavaSynchronizedNavigableMap_putAndPollFirst` | guava:33.4.8-jre | THREAD_SAFE | 3071 | 0 | - | 0 |
| `guavaSynchronizedNavigableSet_addAndPollFirst` | guava:33.4.8-jre | THREAD_SAFE | 2591 | 0 | - | 0 |
| `synchronizedSetMultimap_putAndRemove` | guava:33.4.8-jre | THREAD_SAFE | 7772 | 0 | - | 0 |
| `synchronizedListMultimap_putAndRemove` | guava:33.4.8-jre | THREAD_SAFE | 8053 | 0 | - | 0 |
| `expiringMemoizedSupplier_get` | guava:33.4.8-jre | THREAD_SAFE | 1770 | 0 | - | 0 |
| `atomicDouble_addAndCompareAndSet` | guava:33.4.8-jre | THREAD_SAFE | 2233 | 0 | - | 0 |
| `atomicDoubleArray_addAndCompareAndSet` | guava:33.4.8-jre | THREAD_SAFE | 2127 | 0 | - | 0 |
| `simpleStatsCounter_recordAndSnapshot` | guava:33.4.8-jre | THREAD_SAFE | 3791 | 0 | - | 0 |
| `guavaCacheAsMap_merge` | guava:33.4.8-jre | THREAD_SAFE | 65661 | 0 | - | 0 |
| `eventBus_registerAndUnregister` | guava:33.4.8-jre | THREAD_SAFE | 40851 | 0 | - | 0 |
| `timedSemaphore_tryAcquire` | commons-lang3:3.20.0 | THREAD_SAFE | 3196 | 0 | - | 0 |
| `backgroundInitializer_startAndGet` | commons-lang3:3.20.0 | THREAD_SAFE | 1641 | 0 | - | 0 |
| `basicThreadFactory_newThread` | commons-lang3:3.20.0 | THREAD_SAFE | 3071 | 0 | - | 0 |
| `readWriteLockVisitor_writeAndRead` | commons-lang3:3.20.0 | THREAD_SAFE | 1861 | 0 | - | 0 |
| `stampedLockVisitor_writeAndRead` | commons-lang3:3.20.0 | THREAD_SAFE | 1871 | 0 | - | 0 |
| `synchronizedCircularFifoQueue_addAndPoll` | commons-collections4:4.5.0 | THREAD_SAFE | 10322 | 0 | - | 0 |
| `concurrentLinkedDeque_offerFirstAndPollLast` | jdk:26 | THREAD_SAFE | 911 | 0 | - | 0 |
| `linkedBlockingDeque_offerAndPollLast` | jdk:26 | THREAD_SAFE | 1631 | 0 | - | 0 |
| `arrayBlockingQueue_offerAndPoll` | jdk:26 | THREAD_SAFE | 1151 | 0 | - | 0 |
| `priorityBlockingQueue_offerAndPoll` | jdk:26 | THREAD_SAFE | 1151 | 0 | - | 0 |
| `linkedTransferQueue_offerAndPoll` | jdk:26 | THREAD_SAFE | 1151 | 0 | - | 0 |
| `concurrentSkipListSet_addAndContains` | jdk:26 | THREAD_SAFE | 911 | 0 | - | 0 |
| `copyOnWriteArraySet_addAndIterate` | jdk:26 | THREAD_SAFE | 911 | 0 | - | 0 |
| `vector_addAndGet` | jdk:26 | THREAD_SAFE | 901 | 0 | - | 0 |
| `synchronizedMap_putAndGet` | jdk:26 | THREAD_SAFE | 911 | 0 | - | 0 |
| `synchronizedNavigableMap_putAndCeilingKey` | jdk:26 | THREAD_SAFE | 921 | 0 | - | 0 |
| `synchronizedSet_addAndContains` | jdk:26 | THREAD_SAFE | 911 | 0 | - | 0 |
| `random_nextInt` | jdk:26 | THREAD_SAFE | 671 | 0 | - | 0 |
| `secureRandom_nextBytes` | jdk:26 | THREAD_SAFE | 671 | 0 | - | 0 |
| `properties_setPropertyAndGetProperty` | jdk:26 | THREAD_SAFE | 911 | 0 | - | 0 |
| `atomicLong_incrementAndGet` | jdk:26 | THREAD_SAFE | 661 | 0 | - | 0 |
| `atomicReference_updateAndGet` | jdk:26 | THREAD_SAFE | 667 | 0 | - | 0 |
| `jacksonLruMap_putAndEvict` | jackson-databind:2.22.3 | THREAD_SAFE | 15529 | 0 | - | 0 |
| `caffeineStrongInterner_intern` | caffeine:3.2.4 | THREAD_SAFE | 928 | 0 | - | 0 |
| `caffeineWeakInterner_intern` | caffeine:3.2.4 | THREAD_SAFE | 6316 | 0 | - | 0 |
| `caffeineBoundedCache_evictUnderPressure` | caffeine:3.2.4 | THREAD_SAFE | 51490 | 0 | - | 0 |
| `asyncCacheSynchronous_asMapMerge` | caffeine:3.2.4 | THREAD_SAFE | 21589 | 0 | - | 0 |
| `concurrentStatsCounter_recordAndSnapshot` | caffeine:3.2.4 | THREAD_SAFE | 3311 | 0 | - | 0 |
| `adaptiveByteBufAllocator_bufferAndRelease` | netty-buffer:4.2.17.Final | THREAD_SAFE | 94448 | 0 | - | 0 |
| `stringBuilder_appendAndLength` | jdk:26 | NOT_THREAD_SAFE | 959 | 1 | StringBuilderDetector (VERDICT/HIGH) | 0 |
| `simpleDateFormat_format` | jdk:26 | NOT_THREAD_SAFE | 709 | 1 | SimpleDateFormatDetector (VERDICT/HIGH) | 0 |
| `dateFormat_formatThroughSupertype` | jdk:26 | NOT_THREAD_SAFE | 719 | 1 | SimpleDateFormatDetector (VERDICT/HIGH) | 0 |
| `matcher_resetFindAndGroup` | jdk:26 | NOT_THREAD_SAFE | 1222 | 1 | SharedMatcherDetector (VERDICT/HIGH) | 14 |
| `decimalFormat_format` | jdk:26 | NOT_THREAD_SAFE | 719 | 1 | SharedDecimalFormatDetector (VERDICT/HIGH) | 0 |
| `formatter_format` | jdk:26 | NOT_THREAD_SAFE | 709 | 1 | SharedFormatterDetector (VERDICT/HIGH) | 0 |
| `arrayDeque_offerAndPoll` | jdk:26 | NOT_THREAD_SAFE | 2115 | 1 | SharedCollectionDetector (PROMPT/HIGH) | 0 |
| `priorityQueue_offerAndPoll` | jdk:26 | NOT_THREAD_SAFE | 1200 | 1 | SharedCollectionDetector (PROMPT/HIGH) | 239 |
| `treeMultimap_putAndRemove` | guava:33.4.8-jre | NOT_THREAD_SAFE | 6300 | 2 | AtomicityValidator (PROMPT/HIGH), SharedCollectionDetector (PROMPT/HIGH) | 0 |
| `linkedHashMultimap_putAndRemove` | guava:33.4.8-jre | NOT_THREAD_SAFE | 13542 | 2 | AtomicityValidator (PROMPT/HIGH), SharedCollectionDetector (PROMPT/HIGH) | 0 |
| `treeBasedTable_putAndRemove` | guava:33.4.8-jre | NOT_THREAD_SAFE | 9672 | 1 | SharedCollectionDetector (PROMPT/HIGH) | 0 |
| `pairedStatsAccumulator_add` | guava:33.4.8-jre | NOT_THREAD_SAFE | 6945 | 1 | AtomicityValidator (PROMPT/HIGH) | 240 |
| `hashSetValuedHashMap_put` | commons-collections4:4.5.0 | NOT_THREAD_SAFE | 1451 | 1 | SharedCollectionDetector (PROMPT/HIGH) | 0 |
| `hashCodeBuilder_appendAndHash` | commons-lang3:3.20.0 | NOT_THREAD_SAFE | 1669 | 1 | AtomicityValidator (PROMPT/HIGH) | 0 |
| `springStopWatch_startStop` | spring-core:7.0.9 | NOT_THREAD_SAFE | 3585 | 1 | AtomicityValidator (PROMPT/HIGH) | 44 |
| `linkedMultiValueMap_addAndRemove` | spring-core:7.0.9 | NOT_THREAD_SAFE | 1429 | 1 | SharedCollectionDetector (PROMPT/HIGH) | 7 |
| `tokenBuffer_writeNumber` | jackson-databind:2.22.3 | NOT_THREAD_SAFE | 4363 | 1 | AtomicityValidator (PROMPT/HIGH) | 0 |

| Measure | **L** | **L-off** |
|---|---|---|
| Detectors exposed at all | 21 of 146 | 3 of 146 |
| Documented-thread-safe subjects with a VERDICT-tier HIGH or CRITICAL finding | 0 of 100 | 0 of 100 |
| Documented-thread-safe subjects with any finding at all | **0 of 100** | 0 of 100 |
| Documented-not-thread-safe subjects with at least one finding | 39 of 39 | 0 of 39 |
| Documented-not-thread-safe subjects that threw out of their own code | 9 of 39 | 10 of 39 |
| Distinct detectors that produced any finding | 7 of 21 exposed | 0 of 3 exposed |

The control column is the same on every platform: with nothing attached, all four runs observed
nothing at all from any agent-fed detector, over all 139 subjects. Whatever moves between machines moves
inside the woven pipeline, not in the harness.

## What this means for a user

**The strongest claim held, on every platform.** `VERDICT` is the tier the library reserves for
findings backed by a measured case that fires on a bug and stays silent on its correctly
synchronized twin, and it is the tier `@AsyncTest(failOn = FailOn.HIGH, minTrust =
TrustTier.VERDICT)` gates a merge on. Across 100 subjects whose javadoc says they are safe for
concurrent use, no finding reached it on any of the four runs: a build gated at that tier would not
have failed on any of them, anywhere. That zero over 100 bounds the rate at 3.0% at 95%. This is
the one result the cross-platform comparison leaves standing, and it is the result the tier system
was built to produce.

**Below the gate, the noise column is empty again.** Over the first 60 documented-safe subjects it
was empty, after four findings were traced to three model gaps and closed by the rules recorded
below. The sixth wave's forty found two more idioms the model had not been taught, Caffeine's
compare-and-swap spinlock ([#554](https://github.com/PIsberg/async-test-lib/issues/554)) and
netty's hand-off of chunks and pooled buffers between threads
([#555](https://github.com/PIsberg/async-test-lib/issues/555)), and put 2 or 3 of 100 in the
column depending on the run. Both were closed the same way as the earlier ones, by a rule with a
twin pair in both directions, and the column now reads 0 of 100 on all four platforms. That zero
bounds the rate of any finding at all at 3.0% at 95%, the same bound as the gated tier.

**What attaching the agent buys, in one number.** Twenty-one detectors of 146 could see anything in
this corpus, and seven of them produced every finding in it. That is not a defect in the other
139: 125 of them are told what happened by the test body, and this corpus tells them nothing on
purpose, while eleven of the agent-fed eighteen model idioms no subject here writes.
A user attaching the agent to an existing suite and changing no test code is buying the
`AGENT` set; a user willing to record is buying the rest. The control lane is what makes that
concrete: with the agent detached the same 139 subjects produced zero findings, so nothing in the
attached lane's column came from the harness.

## The three findings on documented-thread-safe code, and the rules that closed them

Each was traced to what the model could not see, published here as an open issue, and then closed
by giving the analyzer the missing rule. None was tuned away: every rule names an idiom, ships a
twin pair in both directions in `DetectorAccuracyEvalTest`, and was verified to silence its
subject while the full unsafe group stayed detected.

**`ConcurrentReferenceHashMap$Segment.resizeThreshold` (spring-core), closed by
[#311](https://github.com/PIsberg/async-test-lib/issues/311).** The field is written under the
segment's own lock and read once without it, at `ConcurrentReferenceHashMap.java:724`, as a hint
for whether a restructure is likely; the authoritative check is re-made under the lock at line
747 before anything acts on it. The rule: when every write to a field holds a consistent lock
and the same thread, in the same round, demonstrably re-reads the field under that lock after an
unlocked read, the unlocked reads are hints. The demonstration is asked for once per instance
rather than after every hint, because the paths that decide "do nothing" leave no trace. The
finding stands when the unlocked read is never re-established under the write lock, and when the
later read is under a lock the writes do not hold.

**`LongLongHashMap.mask` and `.maxProbe` (netty-buffer), closed by
[#312](https://github.com/PIsberg/async-test-lib/issues/312).** Netty builds a pool chunk's
metadata while holding the arena's lock and then serves that chunk under the chunk's own
`runsAvailLock`, so the lockset covering the construction-time writes and the lockset covering
every later read do not intersect. The rule is the Eraser initialization state, kept per
receiver: an access made while the receiver is still exclusive to the thread that built it is
construction, not contention, and leaves the contention stats. The excuse must first be
corroborated: the receiver's post-publication accesses have to span more than one
harness-ordered round, so a builder and a reader inside a single round keep reporting exactly
as they always did. The state flips permanently at the first access from any other thread, so a
write to an object that has already escaped is never excused, which is the boundary
`ThisEscapeDetector` owns.

**`MapSerializer._dynamicValueSerializers`, `StdKeySerializers$Dynamic._dynamicSerializers` and
`PrivateMaxEntriesMap.entrySet` (jackson-databind), closed by
[#313](https://github.com/PIsberg/async-test-lib/issues/313).** Jackson's serializer lookup is a
racy single-check cache: read a non-volatile reference, and on a miss compute a fresh immutable
map and store it. Threads can lose each other's writes, and that is fine, because recomputation
is idempotent and the stored value is immutable. Immutability and idempotence are not observable
from an access stream, so the rule keys on what a cache does that a genuine lost update cannot:
it settles. Writes confined to a warming prefix of rounds — a lost fill surfaces as the next
round's re-miss and re-write, so a slow scheduler warms in more than one round, though never in
more rounds than there are writers — every store preceded by that thread's miss-check read, and
then a settled suffix of multi-thread reads at least as long as the warming and never shorter
than two rounds, with no write. A counter or a lossy copy-on-write structure keeps writing and
can never out-settle its own warming, and a run too short to show convergence keeps its finding.
One shape needed the run to answer instead of the field: jackson's
`PrivateMaxEntriesMap.entrySet` is a lazily created view raced once during warmup and never
touched again — the serializer cache rebuilds a read-only snapshot and the backing map sleeps —
so it has no settled reads to show. The run does: rounds are harness-ordered, so a run that kept
executing for the required rounds after the field's last write, with the field demonstrably
never raced again, is the same convergence on the only clock left, while a race in the closing
rounds earns nothing and keeps its finding. What the rule deliberately does not judge is whether
the stored value was safe to publish unsafely: a torn or stale value is visibility, not
atomicity, and stays `ConstructorSafetyValidator` and `VisibilityMonitor` business.

**The blind spot that rule left, and what closed it
([#326](https://github.com/PIsberg/async-test-lib/issues/326)).** The settle rule reads
convergence off the field, and convergence is a property of the field. A double-submit shaped
like a view cache - `if (job == null) job = submit()` - produces the same access stream as
Jackson's serializer cache: the same miss checks, the same racing stores, the same settled
suffix of reads. It is excused, and the work was done twice. Idempotence and immutability are
invisible in a stream that carries no values, so the shapes could not be separated at all.

The weaver now captures one more thing for a reference store: the identity of the value it put
in the field. A reference store is the one shape where the value is already on the operand stack
in argument order, so `DUP2` reaches it in two instructions with nothing to undo and no scratch
local, which keeps the frames the weaver deliberately does not recompute valid. With that, the
excuse asks a second question - did the published object then go quiet - and answers it from the
stream it already has, because every write already carries the identity of the object it belongs
to. An effectively immutable value is written once and read from then on, which is what the JMM's
final-field guarantee promises statically; a live job keeps writing.

**Absence of evidence keeps the previous answer.** A stored identity of 0 - a primitive write, a
shape the weaver could not reach, an older agent, or a payload of a type the agent does not weave,
which includes every JDK class - means nothing is known, and nothing known must not become a
finding. The rule only ever narrows, and only where there is something to narrow with. The corpus
is the proof that it did not overreach: all twenty-two documented-safe subjects stayed silent and
all twenty documented-unsafe ones stayed detected with the rule in place.

Note which Jackson subjects stayed silent all along: `ObjectMapper` configured once and then
shared, and `ObjectReader`. The mutant-factory contract that Jackson documents most strongly is
the one the model reads correctly.

## What the corpus taught the model, in five rounds

Every rule below was added because a documented contract disagreed with a finding, was traced to
something the model did not know, and generalises beyond the subject that exposed it. Detection
stayed at the full unsafe group through all of them, which is the number that matters while
chasing the noise column: a rule that quietens a false positive by weakening detection has not
fixed anything.

**Round one: reach.** Field weaving alone saw 15 of the 19 documented-unsafe classes of the time,
because a class that keeps its state in a JDK collection writes no field of its own and the agent
cannot weave `java.util`. The agent's `collections=true` mode rewrote the collection call sites and
closed that gap.

**Round two: precision.** With reach in place the noise column was measured at 2 of 15, and each
finding was traced to a model gap rather than tuned away: `synchronized` methods compile to
`ACC_SYNCHRONIZED` and no monitor instruction, so every woven access now carries its receiver and
the monitor of an enclosing `synchronized` method; locksets are intersected rather than compared
for equality; the accessor `Advice` stands down when field instructions are woven; a receiver is
recorded only when it inherits instance fields from a bootstrap-loaded class; and threads are
counted per round rather than across all rounds.

**Round three: `MemberSubstitution`.** Replacing Byte Buddy's `MemberSubstitution` with the
library's own call-site visitor did more than let records weave. Its relaxed mode silently skips a
call site whose method graph fails to resolve, and four documented-unsafe commons maps turned out
to have been skipped that way all along.

**Round four: retransformation was all-or-nothing.** Adding four libraries to the corpus classpath
dropped detection from the full unsafe group to zero, and the cause was neither the subjects nor
the detectors. Byte Buddy's default hands every already-loaded class to
`Instrumentation.retransformClasses` in one call, and that call is all-or-nothing; the default
`RedefinitionStrategy.Listener` then swallows the failure. Netty ships optional logger adapters
(`io.netty.util.internal.logging.Log4JLogger`, `Slf4JLoggerFactory$NopInstanceHolder`) that the JVM
refuses to re-weave with `java.lang.InternalError: class redefinition failed: invalid class`, and
those two classes cost every other class its weaving:

| Corpus classpath | Classes instrumented | Documented-unsafe classes detected |
|---|---:|---|
| three libraries | 1074 | 19 of 19 |
| seven libraries, before the fix | 200 | 0 of 20 |
| seven libraries, after the fix | 1803 | **20 of 20** |

The agent now retransforms in fixed batches, halves a failing batch until the offending type stands
alone, and names that type on stderr. This was never a corpus problem: any user attaching the agent
to a suite with a class the JVM will not re-weave was silently getting "weave only what loads from
here on", with detection quietly reduced and nothing said.

**Round five: the last three, closed as rules.** The three findings the previous revision of this
document traced and left open are now rules the analyzer applies: the locked re-read
([#311](https://github.com/PIsberg/async-test-lib/issues/311)), the corroborated construction
write ([#312](https://github.com/PIsberg/async-test-lib/issues/312)) and the settled single-check
cache ([#313](https://github.com/PIsberg/async-test-lib/issues/313)), each shipped with twins in
both directions in `DetectorAccuracyEvalTest`. The noise column went from 3 of 22 locally and 4
of 22 on CI to 0 of 22 on all four platforms, with the unsafe group still detected in full. The
round also demonstrated why the platform key exists twice over: the settle rule's first form
passed three consecutive local runs and failed on every CI leg, because a two-core schedule
spreads a cache's warm-up over two rounds and surfaces races a six-core machine never hits. One
unsafe cell moved with the rules and is declared under "Divergences to expect":
`hashMultimap_put` keeps its `SharedCollectionDetector` finding and loses the
`AtomicityValidator` one, guava's lazy array allocation being the same miss-checked one-shot
shape the settled single-check rule excuses.

## The sixth wave: a hundred documented-safe subjects, and what the widening found

Sixty documented-safe subjects bounded the rate at the gated tier at 5.0%. This wave added forty
more, and seventeen documented-unsafe ones, to take that bound to 3.0% and to find out whether the
zero in the noise column survived code it had not been tuned on. It did at the gated tier and did
not below it, and both halves are the result.

**How the rows were chosen, and why that order matters.** Four read-only passes surveyed the
unpacked sources jars of all eight corpus libraries and the `java.base` sources of JDK 21 and 26
for classes whose own javadoc states a contract, and for each candidate named the shared mutable
state and its guard. The list was then fixed before the first run, and nothing was added or dropped
after seeing what a subject drew. That is the only order in which a zero means anything: a safe
subject kept for staying quiet shrinks the printed bound and says nothing about the next library.
Every quoted sentence was checked mechanically against its source, the library rows at the cited
file and line and the JDK rows in both JDKs' sources, since those rows carry no line number.
Candidates were refused for the reasons the corpus always refuses them: a contract that lives on a
private field or reads as history, a class that is stateless or immutable, a body that needs a
subclass of our own, and classes from `jackson-core` and `netty-common`, which are on the classpath
only transitively and would need dependency rows of their own.

| Side | Library | Added | Examples |
|---|---|---:|---|
| Safe | guava | 11 | synchronized bimap, navigable map and set, set and list multimaps; `AtomicDouble`, `AtomicDoubleArray`; expiring memoizer; cache stats counter; cache `asMap().merge`; `EventBus` registry |
| Safe | commons | 6 | `TimedSemaphore`, `BackgroundInitializer`, `BasicThreadFactory`; `ReadWriteLock` and `StampedLock` visitors; a synchronized ring-buffer queue |
| Safe | JDK | 16 | `ConcurrentLinkedDeque`, four blocking queues and deques, `ConcurrentSkipListSet`, `CopyOnWriteArraySet`, `Vector`, three `Collections.synchronized*`, `Random`, `SecureRandom` (DRBG), `Properties`, `AtomicLong`, `AtomicReference` |
| Safe | jackson, caffeine, netty | 7 | Jackson `LRUMap` under eviction; Caffeine strong and weak interners, a bounded cache under eviction, `AsyncCache.synchronous().asMap()`, `ConcurrentStatsCounter`; Netty `AdaptiveByteBufAllocator` |
| Unsafe | JDK | 8 | `StringBuilder`, `SimpleDateFormat` held directly and as a `DateFormat`, `Matcher`, `DecimalFormat`, `Formatter`, `ArrayDeque`, `PriorityQueue` |
| Unsafe | libraries | 9 | Guava `TreeMultimap`, `LinkedHashMultimap`, `TreeBasedTable`, `PairedStatsAccumulator`; commons `HashSetValuedHashMap`, `HashCodeBuilder`; Spring `StopWatch`, `LinkedMultiValueMap`; Jackson `TokenBuffer` |

**At the gated tier, the zero held.** No documented-safe subject drew a `VERDICT`-tier HIGH or
CRITICAL finding, so the bound a `VERDICT`-gated build can rely on is now 3.0%.

**Below it, the widening found two idioms, and both are now rules.** On first measurement three
subjects drew `PROMPT`/HIGH findings from `AtomicityValidator`, two on every one of the 10 lane runs
whose reports were kept and one on 2 of them, and none was a bug in the library:

- `caffeineWeakInterner_intern`, and on some runs `caffeineBoundedCache_evictUnderPressure`, on
  `StripedBuffer.table`. Caffeine writes that volatile table only after winning
  `compareAndSet(this, 0, 1)` on `tableBusy`, and releases it with `tableBusy = 0`. The lockset
  never saw that lock, so the single write looked unguarded and the volatile safe-publication rule
  did not apply ([#554](https://github.com/PIsberg/async-test-lib/issues/554)).
- `adaptiveByteBufAllocator_bufferAndRelease`, on `SizeClassedChunk.allocatedBytes` and on the
  pooled `AdaptiveByteBuf` fields. A probe that printed each receiver's accesses in drain order
  showed ownership moving between threads rather than a race: a chunk under one magazine's lock,
  then taken from the shared cache or with `AtomicReferenceFieldUpdater.getAndSet(this, null)` and
  used under another magazine's lock or none; a pooled buffer built without a lock and then handed
  to each next user through JCTools' `MessagePassingQueue.relaxedPoll()`
  ([#555](https://github.com/PIsberg/async-test-lib/issues/555)).

[#557](https://github.com/PIsberg/async-test-lib/pull/557) teaches both. A won int
`VarHandle.compareAndSet` from 0 to 1 is now a lock on that receiver's flag, released by the swap
back, a set through the handle or the holder's write. A take, the object a `getAndSet` or a queue
`poll` hands back, starts a new ownership generation exclusive to the taker, and locks only have to
agree within a generation; a take also corroborates the builder's construction accesses. Each
shape has a pair in `DetectorAccuracyEvalTest` or in the agent's end-to-end tests, including the
ones that must keep firing: a lock change with no take, a thread that uses an object it did not
take, two locks inside one generation, and a table replaced with no spinlock. With them the noise
column is 0 of 100 on L and on all three CI legs, and the unsafe side kept all 39 subjects and its
per-detector split exactly.

What the rules did not cover was filed rather than assumed: spinlocks taken through an
`AtomicIntegerFieldUpdater`, an atomic object or a handle bound before the agent attached
([#558](https://github.com/PIsberg/async-test-lib/issues/558), since modelled, with every spinlock
re-confirmed against its flag so a release the agent does not see cannot leave it held), and the
false-negative boundary where an alias holder races a taker after its last access
([#559](https://github.com/PIsberg/async-test-lib/issues/559)).
The alias boundary has since been narrowed: another thread's access inside the generation the
receiver is still in withdraws the taker's exclusivity. Since
[#630](https://github.com/PIsberg/async-test-lib/issues/630) so does an alias inside a generation a
later take closed; the previous owner's late access stays excused, and so does any access in a
generation whose predecessor's owner the stream never saw. On lane one, measured before #630's
change, the rule fired inside netty's `adaptiveByteBufAllocator_bufferAndRelease` and left it silent; the
noise column stayed at 0 of 100.

**The unsafe side stayed complete, and five detectors spoke in this lane for the first time.** All
39 documented-unsafe subjects drew a finding. `SimpleDateFormatDetector` fired on both date-format
subjects, including the one held as a `DateFormat`, which is the supertype call #542 taught the
weaver; `StringBuilderDetector`, `SharedFormatterDetector`, `SharedMatcherDetector` and
`SharedDecimalFormatDetector` each fired on their one subject. They are measured here and not
gated. `CorpusGates.EXERCISED_AGENT_DETECTORS` feeds `LibraryReach` and `DetectorCoverage` as well
as the detection gate, and a lane-one finding there is counted as reached through library bytecode.
These five were reached through a JDK call written in `CorpusEvalTest` itself, so adding them would
turn a true count into a false one. Four of the five already have library reach measured in the
agent-pair lane; `SHARED_MATCHER` has none, for the reason
[#545](https://github.com/PIsberg/async-test-lib/issues/545) records.

**One subject corrupted every event count after it, and a gate now catches that.** The first
`timedSemaphore_tryAcquire` body left `TimedSemaphore`'s fixed-rate period timer running after its
own test ended. Its woven field writes then landed in the event window of every later subject:
against the pre-wave run, the 30 older subjects that run before it moved by a median of 60 events
and the 52 that run after it by a median of 1,094, and no gate noticed, because events are printed
rather than gated. An `@AfterEach` now shuts the semaphore down, and
`CorpusGates.nothingPublishesAfterTheLastSubject` fails lane one if the telemetry counter moves by
more than 20 events in the 250 ms after the last subject. Verified failing-first: with the gate in
and the fix out, the lane went red at 430 events; with the fix, green, and the post-timer median
fell to 0. The allowance was 100 at first, because Surefire's forked-JVM command reader was woven
like any other class on the classpath and moved the counter by 20 to 30 events per window, and by
261 and 271 on two CI runs. Lane one now excludes Surefire from weaving (#561), the window reads 0
locally and on all three CI legs, and the allowance is 20.

**What it cost on CI.** Nothing measurable. The three corpus legs took 3 min 25 s to 4 min 34 s on
the run keyed above, against 3 min 38 s to 4 min 33 s on the last run on `main` before the wave.
Local timings on the machine behind run **L** moved between 18 s and 105 s for lane one across
runs of the same code, with the unchanged agent-pair lane moving as much, so they are not quoted as
a cost.

**One stale rationale went with it.** The agent-pair row for `CALENDAR` said Calendar is documented
as not thread-safe. The survey found no such sentence in `Calendar.java` on either JDK, so the row
now says its ground truth is the cached field set rather than a quote.

## What this does not measure

- **139 subjects from eight libraries and the JDK is not an ecosystem study.** It bounds the
  false-positive rate at the tier that gates builds, over a stated denominator, and it does not
  support a claim about the JVM ecosystem. A hundred documented-safe subjects put that bound at
  3.0%, which is a useful number and not a vanishing one.
- **125 detectors of 146 are not measured in the unmodified lanes at all.** Their exposure there
  is zero, so those lanes say nothing about them in either direction. Twelve are measured in the
  recording lane below, which is a different eval over a different denominator and is reported
  separately for that reason.
- **A noise column is a measurement, not a guarantee.** All 100 documented-safe subjects produce
  nothing, and each of the last five went quiet because a specific idiom became a rule the analyzer
  can check, never because a threshold moved. The sixth wave found two such idioms on code the model
  had not been tuned on, which is what this paragraph predicted before it: a correct class guarded
  by a mechanism the weaver cannot see, a lock acquired inside unwoven code, a hand-rolled protocol
  on plain fields, will still draw a `PROMPT`-tier finding, and the tier system exists to price
  exactly that. The next library someone points the agent at may hold a third.
- **Detection is probabilistic, and the gate is built around that rather than excused by it.**
  `CorpusGates` fails the run when a documented-thread-safe class draws a VERDICT-tier HIGH or
  CRITICAL finding (a graded detector's finding at its own grade, since #843), when fewer than 85% of the documented-unsafe subjects draw a finding, when
  either `AtomicityValidator` or `SharedCollectionDetector` says nothing about any of them, when a
  detector reports that the feed table says cannot be fed, when the control lane hears from an
  agent-fed detector, and when something keeps publishing events after the last subject. It still
  does not assert that a particular subject fires on a particular run, because that would be a
  flaky gate rather than a measurement.

  The detection half of that list is new, and what it replaced is worth recording. The gate used to
  pass on one finding *or one crash* anywhere in the unsafe group, and four of those subjects
  throw on most runs, so the crash half satisfied it alone: both detectors could have gone silent
  on all twenty-two subjects of the time and the table above would still have been published
  green. Filtering `SharedCollectionDetector` out of the findings before the gate dropped detection
  to 16 of 22 and failed the floor of 18; the old gate stayed green on the same input. Crashes no longer count
  towards detection at all.
- **The corpus classes are subjects, not endorsements.** They are on the test classpath of a
  standalone module and reach neither the reactor nor any published artifact.

## The recording lane: a denominator for detectors the corpus cannot reach

The bullet above used to end this document's account of the 125: exposure zero, nothing said in
either direction. That is now measured for a hundred and eight of them, in its own lane, and the separation
matters more than the number.

**What it is.** The same unmodified third-party classes, with test bodies that call the recording
API the way a user following `AsyncTestContext` would. It attaches no agent, on purpose: with both
feeds live a finding could have come from either, and every assertion here depends on each finding
being attributable to a `record*` call the body made. It writes its own report,
`corpus-eval-recording.md`, and its numbers are never merged into the two above.

**Why its ground truth is different.** In the unmodified lanes the class's own javadoc decides
whether a finding is noise, because the body does nothing but share the instance. Here the body
cooperates, and the contract is no longer the question:
`recorded_concurrentReferenceHashMap_checkThenAct` uses a class Spring documents as thread-safe
and uses it with a get-then-put, which is a genuine lost update. Counting that as "a safe subject
with a finding" would read as a false positive when it is the opposite. So each row states what
the body records and what must therefore happen, and the class contract rides along as context.

**Why its assertions are stronger.** `CorpusEvalTest` gates only at the group level, because
whether one particular race is observed in one particular run is probabilistic. A recording-fed
detector's verdict is not: it is a function of the calls the body made. So each subject declares
`MUST_FIRE` or `MUST_STAY_SILENT` and `CorpusGates` holds it to that, per subject, in both
directions. Every detector gets a pair, because one direction alone proves nothing — a detector
that fires on everything passes the MUST_FIRE half, and one that was never wired up passes the
other.

**What those pairs now buy.** A pair of exactly this shape is what the library requires before a
detector may carry `TrustTier.VERDICT`, the one tier safe to fail a merge on. Until 2026-08-29 the
requirement could only be met by tests inside `async-test-lib` itself, because the gate that
enforces it resolves evidence by reflection and this module is downstream of that one: eleven of
the twelve detectors measured here in both directions sat at `PROMPT` for want of a channel, not
for want of evidence.
[`META-INF/async-test/verdict-evidence-corpus`](../../async-test-lib/src/main/resources/META-INF/async-test/verdict-evidence-corpus)
is that channel. It names a detector and its two subjects per line, and both modules check it: the
library refuses a `VERDICT` row that no line and no in-repo pair backs, and `CorpusGates` resolves
every id against the rows here and fails if one is missing, cites the wrong detector or has drifted
to the wrong expectation.

Nine detectors were promoted on that basis, taking `VERDICT` from 10 of 146 to 19:
`SHARED_JSON_MAPPER_RECONFIG`, `SHARED_MESSAGE_DIGEST`, `SHARED_STATEFUL_CRYPTO`,
`CONCURRENT_MAP_COMPUTE_RECURSION`, `SYNCHRONIZED_COLLECTION_ITERATION`, `SHARED_ITERATOR`,
`MUTABLE_MAP_KEY`, `JDBC_CONNECTION_SHARED` and `CONCURRENT_MODIFICATIONS`. Each of those pairs
varies the defect and nothing else on the same class, which is the bar the in-repo twins meet.

### Two that stayed PROMPT, and why the pair was not the problem

Three pairs were held back at first because each joined two different classes, so what separated
fire from silence was the class as much as the defect. Revisiting them for
[#406](https://github.com/PIsberg/async-test-lib/issues/406) settled all three, and only one of the
answers was the one the question expected.

**`CONCURRENT_MODIFICATIONS` was the tractable one.** The detector is lock-aware: it intersects the
locks held across every recorded mutation and reports only when that intersection is empty. So a
same-class pair does exist - one `CursorableLinkedList` mutated by six threads with no visible
lock, and a second mutated by six threads under the collection's own monitor. The row was written,
the pair now separates on the synchronization alone, and the detector is promoted.

**`CACHE_CONCURRENCY` cannot have a same-class pair at all.** Its rule asks
`synchronizesItself(cache)`, which tests the map against `ConcurrentMap`, `Hashtable` and the
`Collections$Synchronized` wrappers. That is a question about the type, so given one class both
halves of a pair get the same answer before the run starts. It also consults no lock: a `HashMap`
correctly guarded by the caller's own lock draws the same finding as a raced one, which is the
definition of `PROMPT` rather than a gap to close.

**`CONCURRENT_MAP_CHECK_THEN_ACT` was classified by its caller.** `recordCheckThenAct` is the
body saying a check-then-act happened, and in 2026-08 the detector's only decision was whether more
than one thread reached the same `(map, key)` site. Its silent row was worse than cross-class - it
called no detector API at all, so a detector that fired on every single record call would have
passed it - and a same-class row was written to fix that: the same map class, the same recorded
check-then-act, on a key private to each thread. The silence became a decision rather than an
absence of calls, and the detector stayed `PROMPT` because the body had declared everything the
finding said.

That stopped being true on 2026-09-25, when the detector took the per-round lockset and the
happens-before model: a check-then-act every caller makes under one lock, or one ordered after
another's, is silent, so the recorded call names an operation that is correct on one thread and
the finding is the detector's own. It was registered as `VERDICT` evidence on 2026-09-07 by the
shape rule, before that change, while the evidence file's header still argued it out; #818 re-read
it against the lockset, kept the registration, and made the file's held detectors a list its gate
checks. The idiom lane's `idiom_synchronizedCheckThenAct_*` pair separates on the lock itself,
and since #828 it is the pair the registration names: the evidence file may cite idiom rows, and
`CorpusGates` resolves them as it resolves the others, refusing as a silent half a known gap or a
correct row that expects a note, which that lane does not hold to silence. Both halves of a line
must be rows of one lane (#842), so neither half of this pair can be swapped for a recording-lane
row, whose body and feed differ in more than the lock.

| Detector | Must fire | ...did | Must stay silent | ...did |
|---|---:|---:|---:|---:|
| `CacheConcurrencyDetector` | 1 | 1 | 1 | 1 |
| `JdbcConnectionSharedDetector` | 1 | 1 | 1 | 1 |
| `NonAtomicConcurrentMapUpdateDetector` | 1 | 1 | 1 | 1 |
| `ResourceLeakDetector` | 1 | 1 | 1 | 1 |
| `SharedJsonMapperReconfigDetector` | 1 | 1 | 1 | 1 |
| `SharedMessageDigestDetector` | 1 | 1 | 1 | 1 |
| `SharedStatefulCryptoDetector` | 1 | 1 | 1 | 1 |
| `ConcurrentMapComputeRecursionDetector` | 2 | 2 | 2 | 2 |

**It found something on its first run.** `CacheConcurrencyDetector` decided thread safety with
`instanceof ConcurrentHashMap` — one implementation rather than the contract — so Caffeine's
`asMap()` view, whose javadoc says in as many words that it is a thread-safe map, was reported as
a "non-thread-safe cache", and so were Guava's cache, a `ConcurrentSkipListMap` and any user's own
`ConcurrentMap`. The agent path had already learned to ask the interface; the recording path had
not, and nothing compared the two. It now asks `ConcurrentMap`, plus the legacy synchronized
collections that keep the same promise by taking their own monitor. The twin still fires: a plain
`HashMap` read and written from a cache position is what the detector is for.

**And it settled a question the corpus had been deferring.** `JdbcConnectionSharedDetector`
reports a `Connection` reached from more than one thread, and a connection pool hands the same
physical connection to different threads over its lifetime by design - so the pool, which is the
fix the detector's own message recommends, drew a HIGH finding for working exactly as intended.
That is why HikariCP was left out of the fourth wave of subjects: there was no way to tell the two
apart, and a subject producing a finding that is neither a true positive nor noise belongs in
neither column.

The distinction the detector was missing is the one JDBC actually states: at most one thread *at a
time*, not one thread ever. It now takes a release marker, `recordRelease(resource, thread)`, and
when ownership is modelled it reports only threads that held the resource simultaneously. A caller
that never records a release keeps the old behaviour exactly, because a test that never said when
a thread let go has told the detector nothing about overlap, and the safe reading of that silence
is the stricter one.

The pair is sized so the silent half cannot pass for the wrong reason. The pool holds exactly one
connection, so every thread in the run gets the same physical handle - and the lane asserts that
premise rather than assuming it: one connection identity, more than one thread. Without that
check, a pool that quietly opened six connections would produce the same green result while
measuring nothing.

**The second wave: three more pairs, and what each is for**
([#338](https://github.com/PIsberg/async-test-lib/issues/338)). The first four rows came from one
shape: a documented-unsafe receiver against a documented-safe one, recorded identically. The three
added next vary the axis instead, so the lane says something about the fixes as well as the
defects.

`SharedMessageDigestDetector` gets a pair that differs by a **lock**: one SHA-256 instance, the
same six threads on both rows, and one of them holds the digest's own monitor across every access.
`SelfGuard` sees that through `Thread.holdsLock` with no agent attached, so the candidate lock set
never empties and the silence is the guard-on-self probe doing its job. `SharedStatefulCryptoDetector`
gets one that differs by **confinement**: an `HmacSHA256` shared by six threads against a `Mac` per
thread, built identically and recorded the same number of times. That is the direction that catches
a detector keyed on the class rather than on the instance, which would report six correct threads
as a race. `ResourceLeakDetector` gets one that differs by the **release call itself**: a Netty
`ByteBuf` acquired and released inside one body execution, against the identical lifecycle with the
release left out. Both subjects are the JDK's own or Netty's, unmodified, and no new dependency was
needed for any of them.

Each silent row was driven red before being trusted: removing the `synchronized`, replacing the
per-thread `Mac` with the shared one, and dropping the release each flipped exactly its own row to
FIRED and left the others alone. A MUST_STAY_SILENT row that stays silent when the thing it is
about is removed is measuring nothing.

**The eighth row, and the measurement that made it possible**
([#341](https://github.com/PIsberg/async-test-lib/issues/341)).
`ConcurrentMapComputeRecursionDetector` was the fourth candidate of the wave above and was left
out, because the obvious body does not work: a nested `computeIfAbsent` on an absent key never
reaches the inner mapping function, so the second `recordComputeStart` the detector needs could
only be written by hand at the call site. A constructed row, not an observed one.

Probing the rest of the matrix found the shape that does work. Same-key re-entry, JDK 26:

| Implementation | Method | Inner function ran | Outcome |
|---|---|---|---|
| `ConcurrentHashMap` | `computeIfAbsent`, `compute` (absent key) | no | `IllegalStateException: Recursive update` |
| `ConcurrentHashMap` | `merge` (present key) | **yes** | returned normally |
| Caffeine `asMap()` | `computeIfAbsent`, `compute` (absent key) | no | `IllegalStateException: Recursive update` |
| Caffeine `asMap()` | `merge` (present key) | **yes** | returned normally |
| `ConcurrentSkipListMap` | all three | **yes** | returned normally |
| `ConcurrentReferenceHashMap` | all three | **yes** | returned normally |
| Guava `Cache.asMap()` | all three | no | deadlocked, never returned |

The split is a bin-level fact. On an absent key the bin holds a `ReservationNode` and the re-entry
is refused; on a present key it holds a real node whose monitor the re-entry re-acquires, and a
monitor is reentrant, so the nested call completes and the outer return value then overwrites what
it stored. That is a lost update with nothing thrown and nothing logged.

Which reframes what the detector is for. It can only ever observe the middle rows, because its
evidence is a `recordComputeStart` raised from inside a nested mapping function that ran. The
exception rows arrive as a stack trace naming their own cause and the Guava row arrives as a hung
build; both report themselves. The silent one does not, and it is exactly what is left. The
detector's own text used to claim the opposite outcome, an infinite loop or a self-deadlock on the
bin lock, and neither happens on a supported JDK; it now states the measured split.

The pair uses Caffeine's `asMap().merge` on a seeded key, and at this lane's own six threads and
forty invocations, 240 of 240 nested mapping functions ran with nothing thrown.

**And then the rule turned out to be too narrow**
([#343](https://github.com/PIsberg/async-test-lib/issues/343)). The detector keyed its evidence on
map, key and thread together, so it reported a re-entry only when the nested call used the *same*
key. `ConcurrentHashMap`'s contract is not key-scoped: "the mapping function must not modify this
map". The cost was visible in the repository itself. `examples/40-concurrent-map-recursion` is this
detector's own example, its bug is a different-key re-entry (`getNeighbors("A")` calls
`getNeighbors("B")`), and its detection test is `@Disabled`, so nothing had ever noticed that
removing `@Disabled` would not produce the finding the README promised.

Measured over 200 fresh maps, single thread, nested `computeIfAbsent` on a different key: it ran
and returned **198 times** and threw twice, on the runs where both keys landed in the same bin. So
the wider shape is not only real, it is the quieter of the two, and quieter is what this detector
is for.

The rule now asks whether the thread was already inside a compute on *this map*, whichever key.
Two rows guard the boundary rather than one: a nested merge on a different key of the same map
must fire, and the identical nesting one map apart must stay silent. That second row is what makes
the change safe to have on by default, because a mapping function that fills some other cache is
ordinary layered-cache code and a rule keyed on the thread alone would report every one of them.
Both were measured at the lane's own shape first: 240 of 240 nested functions ran, nothing thrown.

The example was fixed in the same change, and it is worth saying how, because the failure was not
in the detector alone. Its test recorded around `getNeighbors("A")` rather than inside the mapping
function, which is one balanced start and end per body execution and no nesting at all: it would
have reported nothing under either rule. `GraphService` now exposes two no-op `Consumer<String>`
hooks, the test wires them to the detector, and with `@Disabled` removed the run fails with the
report naming both keys.

That is the argument for the lane in one line. Twelve detectors of 146 is not coverage; it is the
first twelve rows of a table that had none, and they have already been enough to find a defect that
had been shipping, to settle a modelling question that had been open since the fourth wave, to
correct a detector that was describing a failure mode the platform stopped having, to catch an
example demonstrating a bug its own detector could not see, and - with the ninth row - to find
three registrations that erased their own evidence.

**The ninth row: `SynchronizedCollectionIterationDetector`**

`org.apache.commons.collections4.collection.SynchronizedCollection` states the contract in its
class javadoc rather than leaving it to folklore, which is what makes it a corpus subject:

> Iterators must be manually synchronized:
> `synchronized (coll) { Iterator it = coll.iterator(); ... }`
> - `org/apache/commons/collections4/collection/SynchronizedCollection.java:29`

Both rows traverse an identical decorator and differ in one bit, the `holdingLock` flag, so the
detector is handed the same evidence apart from the thing its model turns on. The class is
documented thread-safe and the unlocked caller is still wrong, which puts this with the
check-then-act pair rather than with the unsafe-type pairs.

Writing it found the defect above. `recordIterationStarted` returns early for a wrapper it does
not know, so registration is load-bearing - and `recordWrapperCreated` installed a fresh
`WrapperInfo` on every call, discarding the iterations counted so far. An `@AsyncTest` body runs
once per worker, and the detector's own usage example calls it from inside one. Two sibling
methods, `recordFutureCreated` and `recordExecutorCreated`, had the same shape. The row could not
have been written without hitting it, which is the argument for the lane restated: a denominator
is a place where a detector has to actually work.

**The tenth row: `SharedIteratorDetector`**

Guava documents `ConcurrentHashMultiset` as *"a multiset that supports concurrent modifications
and that provides atomic versions of most `Multiset` operations"* -
`com/google/common/collect/ConcurrentHashMultiset.java:50`. The detector's own message claims the
hazard stands *"even when that collection is itself a concurrent collection"*, and this is the row
that holds it to that claim: a concurrent collection buys its iterator nothing, because the cursor
is unsynchronized state of its own.

Both rows call `hasNext()` on an iterator of the same collection and differ in one thing, whether
the iterator object is shared. `hasNext()` rather than `next()` because it does not consume: a
shared iterator drained by 240 body executions would end the run on `NoSuchElementException`
instead of measuring anything. The shared row fired; the per-thread row, where every instance is
touched only by the thread that created it, stayed silent.

This one is the counterpart to the check-then-act pair in a different way. There the class was
thread-safe and the *sequence* was wrong; here the class is thread-safe and the *sharing* is.

**The twelfth row: `MutableMapKeyDetector`, the tightest pair in the lane**

Both rows are the same commons-lang3 `MutableInt`, filed as a key in the same map the same way.
The only difference is whether the body then mutates it. Nothing about the subject separates them
- not the type, not the contract, not the call sequence up to that point - so the detector's model
is the only thing that can, which is what a both-directions pair is supposed to test.

It is also the lane's first row whose hazard is not a race at all. A key mutated after insertion
moves its hash away from the bucket the map filed it under, and no amount of synchronization
repairs that. The corpus is mostly about what concurrency does to correct code; this row is about
a contract the caller broke, which concurrency then makes harder to see.

**The eleventh row: `ConcurrentModificationDetector`, and what it could not be**

commons-collections4's `CursorableLinkedList` says in bold that the implementation is not
synchronized, so the MUST_FIRE row is straightforward: six threads mutating it, and the detector
gets it right.

The silent twin is a JDK `CopyOnWriteArrayList`, and that is worth explaining rather than passing
over. It is not a convenience. The detector recognises safety by package prefix, so guava's
`ConcurrentHashMultiset` and commons-collections4's `SynchronizedCollection` both report despite
documenting thread safety - the false positive filed as #395. Until that is settled **no
third-party collection can hold this row at all**, because every one of them fires. The pair
measures the model that exists, and the reason it looks JDK-shaped is itself the finding.

**The third wave: three JDK pairs, and the lockset the map detector lacked (2026-08-31)**

The ceiling section below classifies detectors by what their record path will accept, and its
premise - a recording row needs a *third-party* subject - had already been quietly outgrown by
the second wave: the `MessageDigest` and `Mac` pairs use the platform itself as the subject
library, with the version read from `Runtime.version()` and contracts cited from the JDK's own
javadoc. The third wave leans on that deliberately. Three detectors the third-party route could
not reach now have pairs, taking the lane from twelve detectors to fifteen:

- **`SHARED_BYTE_BUFFER`.** The netty `ByteBuf` candidate was rejected below for having no
  documented contract; `java.nio.Buffer` states one - *"Buffers are not safe for use by multiple
  concurrent threads"* - and the mutable state behind that sentence is the cursor that only
  relative operations touch. Both rows share one `ByteBuffer` across six threads and differ only
  in which half of the API the body records: relative `rewind()`/`get()` fires, absolute
  `get(int)` stays silent. The pair separates on the detector's operation-kind model with the
  sharing held constant.
- **`FILE_CHANNEL_POSITION_RACE`.** The inverse contract shape: `FileChannel` is documented
  thread-safe, and the hazard is the one stateful thing the guarantee does not cover, the
  implicit position. Both rows read the same temp file through a shared channel; the
  cursor-advancing `read(ByteBuffer)` fires and the self-contained `read(ByteBuffer, long)` -
  the overload the detector's own message recommends - stays silent. This joins the
  check-then-act and iterator pairs in the thread-safe-class, wrong-caller family. (#819 later
  found the firing row was correct code: `FileChannel` runs one position operation at a time, so
  one self-contained read per body loses nothing. That row is silent now, and the firing row is a
  `position(n)` then `read(ByteBuffer)` beside the same sequence under `synchronized (channel)`.)
- **`WEAK_HASH_MAP_SHARED`.** The `instanceof`-gated detector the ceiling names as its example
  takes the JDK map itself as the subject, and writing the pair found a defect that had been
  shipping. The guarded twin - every access inside `synchronized (map)`, the external
  synchronization `WeakHashMap`'s own javadoc asks for - fired as loudly as the unguarded row:
  the detector had never joined the `SelfGuard.TrackedInstance` lockset rollout, so it could not
  see any guard at all. It carries the lockset now, `SharedTypeAccuracyEvalTest` pins both
  directions (the family table in
  [detector-accuracy-eval.md](detector-accuracy-eval.md) moved from 17 of 19 to 18 of 20), and
  the corpus row is what holds the fix.

The `WeakHashMapShared` finding is the lane's argument repeated a third time: the defect was not
reachable by any unit test that already existed, because every existing test recorded unguarded
sharing and asserted the firing direction. The row that had to stay silent is what forced the
model to distinguish the fix from the bug.

**The fourth wave: two pairs, two refusals (2026-08-31)**

`SHARED_CHARSET_CODER` and `EXECUTOR_SHUTDOWN` take the lane to seventeen detectors, both on the
JDK route. The coder pair is the Mac pair's confinement shape on `CharsetEncoder`, whose class
javadoc states the contract outright ("Instances of this class are not safe for use by multiple
concurrent threads"); the executor pair is a protocol pair like the ResourceLeak rows, on the
lifecycle `ExecutorService`'s javadoc prescribes ("An unused ExecutorService should be shut down
to allow reclamation of its resources") - one declared-owned pool that never records a shutdown
must fire, a fresh pool per body run through the full shutdown-and-await protocol must stay
silent.

The refusals matter as much as the rows. `SHARED_CHECKSUM` and `SHARED_DEFLATER` were the
obvious next two - JDK subjects exist, both detectors carry the lockset, both pairs would have
passed - and neither `CRC32`, `Checksum` nor `Deflater` states one word about thread safety in
its javadoc (checked against the JDK 26 sources). A row would have carried a
`Contract.NOT_THREAD_SAFE` label the platform's own documentation does not support, which is the
folklore this document already flags on the netty rows, and both detectors' fire and silent
directions are pinned per-detector by `SharedTypeAccuracyEvalTest` anyway. A corpus whose
premise is documented contracts adds nothing by restating that eval under an undocumented label,
so those two stay refused until the JDK documents the contract.

**The fifth wave: two lifecycle pairs, three refusals (2026-08-31)**

`TIMER` and `FUTURE_IGNORED` take the lane to nineteen. Both are protocol models on classes the
JDK documents as thread-safe, so both pairs live in the thread-safe-class, wrong-caller family:
a real `TimerTask` that records its uncaught exception and then throws it - really terminating
the timer's single task-execution thread - must fire, and the same schedule-and-complete
lifecycle with nothing thrown must stay silent; a submitted `Future` nobody ever inspects must
fire, and the same submission followed by a recorded inspection and a real `get()` must stay
silent. The timer's silent row deliberately records schedule and complete but not
`recordTaskRun`: the run-to-complete path is judged against a 100 ms wall-clock threshold, and a
MUST_STAY_SILENT row must not be breakable by a GC pause - the same species of choice as the
iterator pair's `hasNext()`. (Since #575 the threshold is gone: starvation is a task falling due, by its
own `scheduledExecutionTime()`, while another task holds the timer thread. The silent row now records
the run as well, and stays silent structurally, because one task cannot starve itself of a thread.
#616 added the starvation half the pair never exercised: `recorded_timer_taskStarvedBehindAnother`
schedules a waiter from inside a holder that keeps the thread past the waiter's due time, and
`recorded_timer_slowTaskWithNothingDueBehindIt` runs the same two tasks with the same records but
schedules the waiter only after the holder finished.)

Three refusals, each for a different reason, all worth keeping:

- **`SHARED_XML_PARSER`.** The famous "an implementation is NOT guaranteed to be thread safe"
  line is nowhere in the JDK 26 sources: neither `DocumentBuilderFactory` nor `DocumentBuilder`
  states anything about thread safety any more. Same rule as the checksum and deflater refusals
  above - no statement, no row.
- **`SHARED_TIMEZONE`.** `TimeZone` has never stated a thread-safety contract. Same rule.
- **`SHARED_KDF`.** The opposite problem: `javax.crypto.KDF` has a model contract - a dedicated
  "Concurrent Access" section saying the methods "are not thread-safe" and callers "should
  synchronize amongst themselves" - and the class exists only since JDK 24, while this module
  keeps a JDK 21 leg because the library targets 21. A row that cannot execute on every leg
  cannot state a MUST outcome the gates hold on every leg, so this pair waits for the corpus to
  drop JDK 21, not for the JDK to document anything.

**The sixth wave: three pairs, and a premise the JVM answers (2026-08-31)**

`NOTIFY_WITHOUT_MONITOR`, `INTERRUPT_SWALLOWING` and `STREAM_CLOSING` take the lane to
twenty-two of the 146.

`NOTIFY_WITHOUT_MONITOR` is the tightest pair the lane holds. Both rows record the identical
call on the identical monitor object, and the only difference is whether the body sits inside
`synchronized (monitor)` - the detector samples `Thread.holdsLock` as the attempt is recorded,
so its own probe is the discriminator and nothing else varies at all. `java.lang.Object` states
the contract in the `@throws` clause of `notify`/`notifyAll`: `IllegalMonitorStateException` "if
the current thread is not the owner of this object's monitor".

That row also carries the lane's second measured premise, after the pooled connection's. Its 240
findings all rest on the claim that the recording thread genuinely does not hold the monitor,
and the JVM is the only authority on that - so the row really calls `notifyAll()` outside the
monitor once, and `theIllegalNotifyReallyThrew()` fails the run unless the JVM threw. The gate
was verified by breaking it: wrapping that one call in `synchronized` makes it report "The JVM
said: returned normally" and go red, which is the difference between a gate and a comment.

`INTERRUPT_SWALLOWING` is a caller-declares model and the rows say so, which is also why the
detector sits at `PROMPT`: the finding is only as good as the declaration behind it. Both bodies
suffer a real `InterruptedException` - self-interrupt, then `sleep`, so the throw is
deterministic rather than timed - and differ in the one boolean. The silent row restores the
flag as the fix prescribes and then clears it before returning, because the fix under test is
not something to hand to the runner's barrier.

`STREAM_CLOSING` is the ResourceLeak shape on file descriptors: one real file-backed stream
recorded open and never closed must fire, a fresh stream per body opened and closed by the same
thread must stay silent. The loud row leaks exactly one descriptor rather than 240, because the
leak is the point and 240 of them would exhaust the runner instead of demonstrating anything.

**The seventh wave: eight pairs, written from a triage rather than one at a time (2026-08-31)**

The first six waves each discovered their detectors' models by reading them one by one. This one
started from a classification of every remaining recording-fed detector against the four rules a
pair has to satisfy - the silent side must actually call the detector, both outcomes must follow
from the calls rather than from timing, the parameter types must admit a subject we can build,
and the finding must not be a contention note whose correct twin is supposed to fire anyway.
That triage put 84 of the remaining detectors in reach and refused 13, and it is what the
remaining waves are being written from. The refusals are in the two lists below.

The eight rows here fall into three families, which is the point of writing them together -
each family is one model seen through different types:

- **A blocking call is fine alone and a hazard while something is held.** `NESTED_MONITOR_LOCKOUT`,
  `FORK_JOIN_TASK_BLOCKING` and `COMPLETABLE_FUTURE_BLOCKING_CALLBACK` record the identical three
  calls and differ only in whether the block sits inside the monitor, the task, or the callback.
  Moving one line past the release is the entire difference between fire and silence.
- **What you lock on, rather than what you do inside.** `SYNCHRONIZED_ON_LITERAL` and
  `BOXED_PRIMITIVE_LOCK` each swap a JVM-wide shared instance - an interned literal, a cached
  `Integer.valueOf` - for a private final `Object`, with the same recorded acquisition either way.
  Both hazards are invisible at the call site, which is what makes them worth a detector.
- **Each operation is atomic and the sequence is not.** `ATOMIC_NON_ATOMIC_UPDATE` is the
  `AtomicInteger` form of the check-then-act pair, get-then-set against get-then-compareAndSet.

`SPURIOUS_WAKEUP_HAZARD` and `MDC_CONTEXT_LEAK` complete the wave: a wait declared outside its
condition loop against one inside it, and a task ending with a diagnostic key it did not start
with against one ending exactly as it began.

**A measurement bug this wave caught, in the eval rather than in a detector.** Wave 7's first run
failed on wave 3's guarded `WeakHashMap` row, which had been green for four waves. The cause was
not the new rows: `~/.m2` held a library jar that predated the `WeakHashMapSharedDetector` lock
fix, so the lane had been resolving a build whose `State` class did not extend
`SelfGuard.TrackedInstance` while the working tree's did. Same version number, different bytes -
the failure mode this repository has already hit with a locally installed vibetags processor. It
is worth stating plainly because the lane's whole output is a measurement: nothing in the report
identifies *which build* of the library produced it, so a stale install changes every number
silently and the only symptom is a row that used to pass. Filed as an issue rather than fixed
here.

**The eighth wave: nine pairs, and two silent rows that fired for different reasons**

`WAIT_TIMEOUT`, `MISSED_SIGNAL`, `OPTIMISTIC_READ_VALIDATION`, `LOCK_UPGRADE_DEADLOCK`,
`SCOPED_VALUE`, `STATEFUL_LAMBDA`, `SYSTEM_PROPERTY_MUTATION`, `WEAK_REFERENCE_RACE` and
`VOLATILE_ARRAY` take the lane to thirty-nine. Seven behaved on the first run. The two that did
not are the interesting part, because they failed the same way - a MUST_STAY_SILENT row fired -
for opposite reasons.

**The lambda row was wrong, and the detector was right.** Its silent twin was
`ThreadLocal.withInitial(() -> () -> { })`, which reads as a lambda per thread and is not one: a
non-capturing lambda is a JVM-wide singleton, so every worker received the same object and
`StatefulLambdaDetector`, which keys on identity, correctly reported it as shared. Measured on
JDK 26 before changing anything: the non-capturing form yields **1** distinct instance across
four threads, the capturing form yields **4**. The row now captures per-thread state, and the
comment records the measurement so the next person writing a confinement twin does not repeat it.

**The array row was right, and the detector was wrong.** `VolatileArrayDetector.findArrayInfo`
resolved an access by `info.array == array || info.name.equals(arrayName)`, so distinct arrays
sharing a label collapsed onto whichever registered first: the second worker's registration
found the first worker's entry and returned early, and every worker's writes then landed in that
one entry. Six private arrays read as one array written by six threads. That is a false positive
on the standard per-thread-buffer pattern - a `ThreadLocal<int[]>` registered under one stable
name in every worker is confined, correct code - and it is the same shape as the `WeakHashMap`
defect in wave 3: the detector reported the fix as loudly as the bug. Registration now asks for
identity alone, and access resolution prefers identity and keeps the label only as a fallback for
an array that was never registered. `VolatileArrayDetectorTest` pins both directions, and the
failing direction was confirmed by reverting the one line and watching it go red.

Two waves, two detector defects, both found by a row that had to stay silent rather than by a row
that had to fire. That asymmetry is the argument for pairs restated: the firing direction is what
a detector's own unit tests already cover, and the silent direction is where the false positives
live.

**The ninth wave: ten pairs, and the first wave where nothing broke**

`COMPLETABLE_FUTURE_EXCEPTIONS`, `COMPLETABLE_FUTURE_COMPLETION_LEAKS`, `UNBOUNDED_QUEUE`,
`COPY_ON_WRITE_COLLECTIONS`, `PARALLEL_STREAMS`, `THREAD_LOCAL_LEAKS`, `DOUBLE_CHECKED_LOCKING`,
`SYNCHRONIZED_NON_FINAL`, `FINAL_FIELD_MUTATION` and `PUBLIC_LOCK_EXPOSURE` take the lane to
**49 of 146**, in 101 rows. All twenty behaved on the first run, which is worth stating only
because the previous two waves did not: the triage's job was to predict which models would
separate structurally, and on this batch it was right ten times out of ten.

Three of them are worth a sentence each for the shape they add:

- **`COPY_ON_WRITE_COLLECTIONS` is the first pair where both halves are the same class under
  different workloads.** The subject is correct by construction - a `CopyOnWriteArrayList` is
  thread-safe whatever you do to it - so the only thing that can separate fire from silence is
  the read/write mix, write-heavy against read-heavy. It is the model for every advisory
  detector whose finding is "right answer, wrong data structure".
- **`DOUBLE_CHECKED_LOCKING` separates on a single boolean** among four declared flags: both
  checks, inside synchronized, and the field volatile or not. That is the whole difference
  between the broken singleton and the version that has been correct since Java 5.
- **`FINAL_FIELD_MUTATION`'s silent row records reads and nothing else.** Every recorded mutation
  fires unconditionally, so the correct twin is a field that is only read - which still hands the
  detector traffic and still makes it decide, rather than being the empty row #410 removed.

**The tenth wave: the synchronizers, and keys that cannot be borrowed**

`CYCLIC_BARRIER`, `REENTRANT_LOCK`, `PHASER`, `EXCHANGER` and `CONDITION_VARIABLES` take the
`java.util.concurrent` coordinators in one batch, because their detectors all ask one question:
did the protocol complete, or did it end in the state the class documents as terminal? Each pair
records a finished cycle against an abandoned one - a barrier awaited while it is really broken
(since #584; the row used to record the break alone) against one that
arrives, awaits and completes; a lock left taken by a hold nobody released (since #589; the row
used to record a `tryLock` timeout alone) against a lock taken and released; a
phaser terminated against one that advanced a phase; an exchange whose partner never arrived
against one that met and completed; an await nobody signalled against the whole handshake.

Four rows joined the two families on 2026-09-17, each a twin the promotion re-read said was
missing. `recorded_cyclicBarrier_resetAfterABreak` breaks its barrier with a timed-out await, then
awaits it, catches `BrokenBarrierException` and resets it, which is the reuse report's own advice
and stopped drawing the reuse finding once a recorded `reset()` recovered the reuse before it
(#662). `recorded_cyclicBarrier_partyLeftShortUntimed` and `recorded_cyclicBarrier_partyLeftShortTimed`
give the stranded-party finding (#631) a pair: one party of a two-party barrier still parked at
analysis, in `await()` against `await(timeout, unit)`. `recorded_condition_consumerIdleOnAnEmptyQueue`
is the idle consumer #643 exists for, registered through `registerCondition(lock, condition, ready,
name)` with its queue empty, and the firing row now registers the same way with work on its queue,
so the pair separates on whether the thing the waiter waits for arrived (#661). All four came out
as stated on the first run. Both detectors stay PROMPT all the same; `PairEvidence.HELD_ON_MODEL`
says why, and in both cases it is a finding the pairs cannot reach rather than one they get wrong.

On 2026-09-19 `recorded_cyclicBarrier_cancelledAndDropped` joined as the silent twin for
cancellation without a reset: a barrier broken to cancel its parties, awaited once by a late party
that catches `BrokenBarrierException` and drops it. Since #665 reuse is a party coming back to a
barrier it already saw broken, so `recorded_cyclicBarrier_awaitedWhileBroken` now catches the break
and awaits again in the same body, and `CYCLIC_BARRIER` is promoted on that pair. The same day
#666 made every `CONDITION_VARIABLES` finding outside the predicate registration a note, and the
detector is promoted on the pair #661 completed, with no row changed.

Three `MISSED_SIGNAL` rows joined the same day for #669's loop marks. On a monitor whose real
loop is marked with `recordLoopStart`/`recordLoopEnd`, `recorded_missedSignal_markedIfThenSatisfiedCheck`
and `recorded_missedSignal_markedConsecutiveIfs` are the two `if (!ready) wait()` shapes #656 left
reading as a loop, and both must fire; `recorded_missedSignal_markedWhileLoop` is the marked loop
and must stay silent. All three make the same calls through shared helpers. The detector stays
PROMPT: `PairEvidence.HELD_ON_MODEL` says why.

`ABA_PROBLEM`, `STABLE_VALUE_MISUSE` and `VAR_HANDLE_NON_ATOMIC_UPDATE` complete the wave at
**57 of 146**, in 117 rows.

Those last three needed something the earlier waves did not. Their detectors accumulate over the
whole run, keyed on a caller-supplied name, so a silent row using a fixed name would let one body
execution's calls satisfy another's - a `recordSet` from invocation 7 answering for the
`recordRead` in invocation 8, and the row passing for a reason that has nothing to do with the
model. Per-thread keys are not enough either, because each thread runs the body forty times. The
lane now has a `perInvocation(...)` helper that appends a monotonic counter, and the three rows
use it. This is the run-wide accumulation hazard the triage flagged, met for the first time.

`VAR_HANDLE_NON_ATOMIC_UPDATE` is worth one more line: it is the `AtomicInteger` pair one level
down. A plain get and a plain set are neither atomic nor ordered, and the twin expresses the same
read-modify-write as a volatile read plus an atomic update - so the pair separates purely on the
access mode the caller asked for, which is the whole of what a `VarHandle` lets you choose.

**The eleventh wave: threads as the subject, and a three-band classifier**

`THREAD_LEAKS`, `UNCAUGHT_EXCEPTION_HANDLER`, `DAEMON_THREAD_HYGIENE`, `THREAD_FACTORY`,
`INHERITABLE_THREAD_LOCAL`, `THREAD_LOCAL_CONTAMINATION`, `LAMBDA_LOST_UPDATE`,
`RECORD_MUTABLE_COMPONENT_LEAK` and `SHARED_SPLITTABLE_RANDOM` take the lane to **66 of 146**, in
135 rows. These are the first detectors whose subject is a thread rather than something threads
share: was it joined, did anyone hear it die, will it hold the JVM open, was it built with the
name and handler a pool needs.

**Two rows here need a thread that is genuinely alive at analysis**, which no earlier row did.
`ThreadLeakDetector` only reports a tracked thread still `isAlive()`, and the whole point of the
daemon-hygiene row is a non-daemon thread - the one kind that keeps the JVM from exiting. Both
use a thread parked on a latch for the run rather than starting 240 of their own, and the latch
is released as the **first statement** of `reportAndGate`, before any assertion: a gate that
fails must not be able to leave the JVM unable to exit. That ordering is the row's real safety
property and is worth stating, because getting it wrong turns a red test into a hung build.

**The record row was wrong before it was right, for the third time in this series.**
`RECORD_MUTABLE_COMPONENT_LEAK`'s loud row first held a `CopyOnWriteArrayList` and stayed silent.
Reading the detector rather than guessing showed why: it sorts a component into three bands, not
two. Immutable is silent; a `java.util.concurrent` collection is *also* silent, with the source
comment "mutable on purpose, and safely"; and only an unsynchronized mutable component fires.
That exemption is correct - sharing a record that holds a concurrent collection is not the
hazard - so the row moved to a plain `ArrayList`. As with the non-capturing lambda in wave 8, the
pair caught the row rather than the detector, and the reason is now in a comment beside the field
so the next person does not rediscover it.

**The twelfth wave: two families that are really one question each**

Ten pairs take the lane to **76 of 146**, in 155 rows, and they divide cleanly in two.

The five `CompletableFuture` detectors all watch the same class and ask different questions about
what the caller did with the pipeline: was the chain ever terminated
(`COMPLETABLEFUTURE_CHAIN`), is the pool it blocks on the pool that has to run it
(`CF_COMMON_POOL_BLOCKING`), did two threads race to complete it
(`COMPLETABLE_FUTURE_COMPLETION_RACE`), did a cancel reach the work
(`COMPLETABLE_FUTURE_CANCELLATION_PROPAGATION`), was the combinator awaited
(`COMPLETABLE_FUTURE_COMBINATOR_MISUSE`). Every one of them is a thread-safe class with a wrong
caller, which is now the largest family in the lane.

The four structured-concurrency detectors ask one question in four places: did the lifecycle
complete, or did it skip a step? A scope closed without forking, a scope closed without joining,
a joiner bound to two scopes, a result handle read after its scope closed - against the same
lifecycle run to completion.

One row in the *first* family is worth a line for its citation.
`COMPLETABLE_FUTURE_CANCELLATION_PROPAGATION`'s loud half records a cancel with
`mayInterruptIfRunning` set, and `CompletableFuture`'s own javadoc says that parameter has no
effect on it - so a caller who passes `true` and believes the work stopped is relying on
something the class documents as not happening.

All twenty rows behaved on the first run. Six of the ten needed `perInvocation(...)` keys, which
is now routine rather than a discovery.

**The thirteenth wave: the detectors whose subject is a description**

`VISIBILITY`, `WAKEUP_ISSUES`, `CONSTRUCTOR_SAFETY`, `SYNCHRONIZERS`, `THREAD_POOL`,
`ASYNC_PIPELINE`, `READ_WRITE_LOCK_FAIRNESS`, `LAZY_INIT_RACE`, `LOCK_CONTENTION` and
`RACE_CONDITIONS` take the lane to **86 of 146**, in 175 rows. All twenty behaved on the first
run.

What these have in common is that the body does not hand the detector an object to watch; it
hands it a *description* - a field identifier and the value this thread saw, a pool's sizing, a
stage's published and processed counts, a lock's read/write ratio, how many times an
initialisation ran. The pairs therefore vary a number or a flag rather than an instance:

- `VISIBILITY` records one field identifier with a per-thread value against one every thread
  agrees on, which is what a visibility failure and a properly published value each look like
  from the outside. It is also what a correct `AtomicInteger` counter looks like, so since
  1.12.3 the pair backs the detector's FACT tier (the divergence was observed) rather than
  VERDICT (the code is wrong), and it is no longer registered as verdict evidence.
- `SYNCHRONIZERS` sizes a barrier to a thousand parties and gives it six. The party count is a
  construction-time constant, so the stall is structural and not a schedule.
- `THREAD_POOL` records a rejection from a pool of one against a completed task on a pool sized
  for the work, and `ASYNC_PIPELINE` records events published and never processed against events
  published and processed. Both are counting arguments with no clock in them.
- `RACE_CONDITIONS` is the oldest shape in the library reached last: six threads writing one
  field with nothing held, against the identical writes inside `synchronized` on the object -
  which `Thread.holdsLock` sees with no agent attached, the same probe the `WeakHashMap` fix in
  wave 3 turned on.

That is the model-varying family exhausted. What remains is mostly virtual-thread and
foreign-memory detectors, plus the two whose silent rows need a pool larger than the run.

**The fourteenth wave: virtual threads, foreign memory, and a detector that could not report**

Ten pairs take the lane to **96 of 146**, in 195 rows: the four virtual-thread detectors
(`VIRTUAL_THREAD_CONTEXT_LEAKS`, `VIRTUAL_THREAD_RESOURCE_SATURATION`,
`VIRTUAL_THREAD_MONITOR_SERIALIZATION`, `THREAD_LOCAL_CACHE_DEGRADATION`) plus
`VIRTUAL_THREAD_POOLING`, the two foreign-memory ones (`SHARED_MEMORY_SEGMENT_RACE`,
`CONFINED_ARENA_THREAD_ESCAPE`), and three value-lifecycle stragglers. The lane's own workers are
platform threads, so the virtual-thread rows supply their subjects with
`Thread.ofVirtual().unstarted(...)`: those detectors read `isVirtual()`, `threadId()` and
`getName()`, all of which an unstarted instance answers, and starting them would put scheduling
into rows whose outcomes must be structural.

Three of the twenty rows failed first, and the three causes were different - which is the useful
part.

**One was the detector, and it could not report at all under real concurrency.**
`GathererConcurrencyMisuseDetector` emitted its finding only when
`integratingThreadIds.size() == 2` - an equality test on a set the other workers are adding to at
that same instant. The thread whose add takes the set to two can read it back as five, no other
thread sees two either, and the report is then never emitted. In the lane that was not marginal:
240 body executions across six workers produced **zero** findings, twice over. The condition is
now "at least two distinct threads, and claim the report once", which cannot be missed however
the adds interleave.

The honest part of that fix is what the new unit test does *not* do. Measured against the old
code, sixteen and sixty-four threads on a barrier missed 0 times in 30, and 240 threads missed 1
in 30 - so a unit test at that rate would be a flaky gate, and the one added here is an invariant
guard rather than a reproduction. The regression test for this bug is the corpus row, which is
what actually failed.

**One was the row, and the modulo was the bug.** The disjoint-writes twin sliced the segment by
`threadId() % THREADS`, which can map two distinct workers onto one slot - so the row overlapped
for a reason that had nothing to do with the model. It now uses `threadId()` itself, which is
unique for the life of the JVM.

**One was an ordering hazard between the two.** `ConfinedArenaThreadEscapeDetector` fixes a
segment's arena link when it first sees the segment: `recordAccess` creates the state with no
arena, and a `recordAllocation` arriving later does not backfill it. With a one-shot arena
declaration, any worker that reached its access first created an arena-less state and the escape
became invisible for the whole run. Declaring the arena in every body removes the race - both
calls keep the first arena and the first owner, so repeating them is free.

**The fifteenth wave, which closes the set**

Twelve pairs take the lane to **108 of 146 detectors, in 219 rows**, and that is the end of the
work rather than a place to stop: **every one of the 125 recording-fed detectors now has either a
both-directions pair or a refusal with its reason written down.** 107 are paired here, 18 are
refused, and the two lists add up with nothing left over - which is checkable rather than
asserted, by diffing the detector column of the generated report against `DetectorFeeds`.

The wave covers `SHARED_RANDOM`, `SCHEDULED_EXECUTOR`, `FORK_JOIN_POOL`, `BUSY_WAITING`,
`HTTP_CLIENT`, `HIGH_CONTENTION_ATOMIC`, `EXECUTOR_DEADLOCK`, `FUTURE_BLOCKING`,
`FLOW_PUBLISHER_CONCURRENCY`, and then the three the triage had missed: `STAMPED_LOCK`,
`INTERRUPT_MISHANDLING` - which the classification silently dropped rather than bucketing - and
`SHARED_SECURE_RANDOM`, which belongs with `SHARED_RANDOM` as a contention note whose *confined*
twin is silent even though its *guarded* twin fires by design.

Four rows needed correcting, and all four were the row rather than the detector. Each had missed
a threshold or a precondition the detector documents:

- `HIGH_CONTENTION_ATOMIC` needs 1000 attempts before it will speak; the row was making 240.
  Both halves now make the same larger number, so the failure ratio is the only difference - a
  silent twin that fell short of the threshold would have been silent for want of traffic.
- `EXECUTOR_DEADLOCK` and `FUTURE_BLOCKING` both require *queued work* as well as blocked
  workers. A body that submits and starts exactly one task leaves nothing queued and reports
  nothing however many waits it records. Both used to compare a lifetime count of waits with the
  pool size, so their silent twins had to declare a pool ten times larger than the whole run; they
  now count the workers waiting at the same moment, and the twins use a pool of two per call.
- `SCHEDULED_EXECUTOR` also reports a scheduler that was registered and never shut down, so the
  silent twin was firing for a reason unrelated to task duration. Both halves now record the
  shutdown and the pair separates on the duration alone.
- `STAMPED_LOCK` used not to infer a leak from an unmatched stamp, so the loud row had to call
  `recordStampNotReleased`. Since #588 it matches recorded acquisitions against recorded unlocks
  and asks the lock whether it is still held at analysis, so the loud row takes a real write lock
  and never releases it, with nothing declared, and the silent row releases it in a `finally`.

### How far this lane can go, and where it stops

This section used to state a ceiling nobody had reached, so that nobody would spend a week
rediscovering it one detector at a time. The ceiling has now been reached: every recording-fed
detector has a pair or a refusal, and what follows is the record of *why* the remaining thirteen
cannot have one. (A later pass reopened five that this section had refused; the correction is at
the end of the document rather than spliced in here, because how the mistake was made is worth as
much as the rows it produced.)

A recording row needs a third-party subject the detector can actually accept. Classifying every
detector's `record*`/`register*` parameter types, and any `instanceof` gate on the record path:

| | Detectors | What it means for this lane |
|---|---:|---|
| Broad-typed (`Object`, `Map`, `Collection`), no JDK gate | 93 | a third-party subject is possible |
| Typed to a JDK *interface* (`ExecutorService`, `Future`, `Checksum`) | 10 | a third-party *implementation* is possible |
| Typed to a JDK concrete class, or `instanceof`-gated to one | 34 | **no third-party subject exists to write** |
| No `record*` API at all | 12 | agent-fed or zero-config; not this lane's business |

So the third-party reachable set is around 103, not 146. The 34 are not a backlog for a
third-party corpus. `WeakHashMapSharedDetector` ends its record path with
`else return; // not our concern` after testing for `WeakHashMap` and `IdentityHashMap`;
`SimpleDateFormatDetector`'s API is typed to `SimpleDateFormat`. For those, a third-party row
would be silent because of the type system rather than because of the model, and a negative that
the compiler guarantees measures nothing. What the 34 *can* take is the JDK type itself, which is
how the third wave wrote the `WEAK_HASH_MAP_SHARED` pair above; the constraint that survives the
type system is the same one as everywhere else in the corpus, a javadoc that actually states a
contract.

That distinction rejected three candidates while the ninth and tenth rows were being written, and
each rejection is worth more than the row would have been:

- **netty `ByteBuf`** for `SharedByteBufferDetector`. 2508 lines of javadoc and not one mention of
  thread safety, so there is no documented contract to cite. It is also why the existing netty row
  cites `ByteBufAllocator` instead. The third wave's `java.nio.ByteBuffer` pair is the same
  detector reached from the other side: the JDK buffer's javadoc does state the contract.

  Worth recording while it is in hand: the two `recorded_nettyByteBuf_*` rows carry
  `Contract.NOT_THREAD_SAFE`, and that label is the one part of them the javadoc does not support.
  Nothing rests on it - they are `RESOURCE_LEAKS` rows, `RecordingSubject` carries no citation
  field, and their rationale is reference counting, which *is* documented: `ByteBuf implements
  ReferenceCounted`, "a reference-counted object that requires explicit deallocation". So the rows
  are sound and the label is folklore. Left as it is rather than changed, because relabelling a
  subject moves numbers in a published table, but a corpus whose premise is documented contracts
  should not have an undocumented one sitting in it unremarked.
- **commons-lang3 `FastDateFormat`** for `SimpleDateFormatDetector`. The citation is perfect -
  *"a fast and thread-safe version of `SimpleDateFormat`"*, and *"`SimpleDateFormat` is not
  thread-safe in any JDK version"* - and the row cannot be written, because the detector's
  parameter type will not accept it.
- **commons-collections4 `ReferenceMap`** for `WeakHashMapSharedDetector`, for the `instanceof`
  gate above.
- **`NonAtomicConcurrentMapUpdateDetector`**, which looked like an uncovered detector and is
  `DetectorType.CONCURRENT_MAP_CHECK_THEN_ACT` under a different class name. Already covered. The
  class name and the type name differ across the roster often enough that the shortlist has to be
  built from `DetectorTrust` rows rather than from file names.
- **guava `ListenableFuture` and `ListeningExecutorService`** for the future and executor family.
  These were the last third-party-capable group - everything else in the uncovered set takes a JDK
  primitive - and neither documents a thread-safety contract to cite.
- **guava `AtomicLongMap`** for `HighContentionAtomicDetector`. It has a good contract and is
  already a subject, but the detector's model turns on how much contention was observed, not on
  what the class promises. A pair there would be separated by the size of the numbers rather than
  by the documented contract, which is not what this lane measures.

**The thirteen the triage refused, all paired since (see "The last thirteen refusals").** Six because the correct twin cannot be recorded at all - the
detector's only recording method produces a finding for every event it receives, so a silent row
would be a row that made no call, which is the shape #410 removed from this lane rather than the
shape to add back:

| Detector | Why no correct twin exists |
|---|---|
| `VIRTUAL_THREAD_PINNING` | every recorded pinning event is a finding; the platform-thread variant records nothing. Since the JVM feeds it (`jdk.VirtualThreadPinned`, #988) it is paired in the agent lane (#984) |
| `THREAD_POOL_DEADLOCK` | any `nestedSubmissionCount > 0` fires, whatever the pool size |
| `THIS_ESCAPE` | reports every instance with a non-empty escape set; the correct twin's calls are no-ops |
| `THREAD_LOCAL_RANDOM_MISUSE` | `ThreadLocalRandom.current()` is a JVM-wide singleton, and the detector keyed on the instance, so every thread's correct `current()` fired. It now asks which threads recorded an obtain, and is paired further down (#761) |
| `COMPLETABLE_FUTURE_OBTRUDE_ABUSE` | `recordObtrude` is the only method and every entry is a violation |
| `DEPRECATED_THREAD_API` | `recordApiUse` is the only method and every entry is a violation |

Seven more because the outcome is not a function of the recorded calls. A row whose expectation
a GC pause or a core count can flip is a flaky gate, and this lane's whole claim is that its
expectations are structural:

| Detector | What the outcome actually depends on |
|---|---|
| `FALSE_SHARING` | an experimental flag, a 100-access threshold, and two fields' accessing-thread sets differing |
| `MEMORY_ORDERING` | a write and a read landing adjacent in a concurrently appended log, from different threads |
| `THREAD_STARVATION` | elapsed `nanoTime` against a 1000 ms threshold |
| `LOCK_DOWNGRADE` | the structural branch is deferred to `LockUpgradeDeadlockDetector` by the registry; what is left needs a cross-thread gap |
| `PLATFORM_THREAD_PER_TASK` | a probe task against a 200 ms deadline |
| `VIRTUAL_THREAD_CPU_BOUND` | a measured segment against a 50 ms threshold |
| `VIRTUAL_THREAD_CARRIER_EXHAUSTION` | concurrently blocked threads against `availableProcessors`, so it fires on small runners |

**Where that leaves it, and where a later pass proved it wrong.** This paragraph used to read
"18 RECORDING-fed detectors still have no row", derived from the feed table - 146 detectors, 18
agent-fed, 3 zero-config, leaving 125 recording-fed - and split into five refused for want of any
documented contract plus the thirteen the triage rejected.

Eleven of the thirteen still stand and are tabulated above; `THREAD_LOCAL_RANDOM_MISUSE` (#761)
and `VIRTUAL_THREAD_PINNING` (#984) were paired later. The five did not. They were refused because no
*corpus library* class documents a contract that reaches them, which is true and is the wrong
question: `SHARED_CHECKSUM`, `SHARED_DEFLATER`, `SHARED_KDF`, `SHARED_TIMEZONE` and
`SHARED_XML_PARSER` all key their state on instance identity, and the subject they want is the JDK
type itself. All five are paired further down, along with two more that had been refused for being
unreachable in a different lane. The corrected figure is thirteen, and it is no longer a figure
this document maintains - see "Reopening the refusals" below.

So the two lists are exhaustive, and that is the property worth keeping rather than the count.
It was then checked rather than asserted, and since the last refusals were lifted
`EveryDetectorIsPairedTest` fails on any detector with no pair.

Extending the lane further now means a new corpus dependency, and `docs/DEPENDENCIES.md` makes
that a proposal with a reason
rather than an install.

The binding constraint is not the detector count. It is finding a library class whose own javadoc
states a contract that exercises the detector's model, and the eight corpus libraries only contain
so many. Rows should keep being added while that holds and stop when it stops, rather than being
padded out to a number.


## The agent-pair lane: pairing the detectors no recording call can reach

The section above is right that the recording lane has reached its ceiling, and easy to misread
about what that ceiling covers. It closes the 125 RECORDING-fed detectors. It says nothing about
the other 21, and those were unpaired for a reason no amount of further recording could fix: 18
are AGENT-fed and 3 are ZERO_CONFIG-fed. An agent-fed detector's input is a JDK call site the
weaver substitutes. No `record*` method stands in for it, so the recording lane could not reach
them even in principle, and they sat in the roster with "no false positive from detector X" and "X
never ran" indistinguishable, which is the exact defect the recording lane was built to end.

**What the weaver actually does, which is what made a pair possible.** `CollectionAccessWeaver`
rewrites named JDK call sites: `SimpleDateFormat.format`, `Matcher.find`, `MessageDigest.update`,
`StringBuilder.append`, `Semaphore.acquire`, `Thread.sleep` and the rest. It sees the receiver and
the calling thread together, which is the pair of facts nothing else in the run has. So a pair
here needs no instrumentation at all. It needs one instance in a static field that every thread
calls, against one instance per thread, with the same calls in between. The difference between the
two rows is a field declaration.

That is lane four, `corpus-eval-agent-pairs.md`, run by the `agent-pairs` Surefire execution with
the agent attached and nothing recorded. It is the mirror image of lane three, and for the same
reason: exactly one feed is live, so every finding has exactly one possible source.

**The first seven pairs, all as stated on the first complete run:**

| Detector | Fires on | Stays silent on |
|---|---|---|
| `SIMPLE_DATE_FORMAT` | one static `SimpleDateFormat` | `ThreadLocal.withInitial(...)` |
| `SHARED_MATCHER` | one static `Matcher` | `PATTERN.matcher(...)` per call |
| `SHARED_MESSAGE_DIGEST` | one static `MessageDigest` | `getInstance()` per thread |
| `CALENDAR` | one static `Calendar` | `Calendar.getInstance()` per call |
| `STRING_BUILDER` | one static `StringBuilder` | a builder local to the body |
| `SHARED_DECIMAL_FORMAT` | one static `DecimalFormat` | `ThreadLocal.withInitial(...)` |
| `SHARED_FORMATTER` | one static `Formatter` | a `Formatter` over a local builder |

**Two of the eighteen needed no row here, and checking that first was worth the minute it took.**
`ATOMICITY_VIOLATIONS` and `SHARED_COLLECTIONS` are the two agent-fed detectors lane one already
exercises, and lane one pairs them at a scale no hand-written row reaches. From
`corpus-eval.md`:

| Detector | Safe subjects exposed | ...with a finding | Unsafe subjects exposed | ...with a finding |
|---|---|---|---|---|
| `AtomicityValidator` | 60 | 0 | 22 | 16 |
| `SharedCollectionDetector` | 60 | 0 | 22 | 14 |

Both directions, over 82 unmodified third-party subjects: fires on documented-not-thread-safe
code, silent on all 60 documented-thread-safe ones, which is what
`noFalsePositiveOnDocumentedThreadSafeCode` has been asserting all along. Writing a two-row pair
for either would add a weaker measurement next to a stronger one and let the roster count go up
by two for nothing.

**Two gates, because this lane's premise is not lane three's.** There, a silent row is evidence
only if it called its detector, which `SilentRowPremise` checks by accessor name. Here there is no
call to look for, and two different failures replace it.

`AgentRowPremise.linesThatRecord()` refuses the recording API anywhere in the lane. A MUST_FIRE row
with one `AsyncTestContext` call in it would still pass, still read as evidence, and no longer say
anything about the agent. Verified by adding the import: the lane goes red naming the line.

`AgentRowPremise.pairsWhoseSilentRowDropsACall()` refuses a pair whose silent half stopped making a
call its firing half makes. That is the failure that turns a confined row from a measurement into
decoration - silent because it went quiet, not because confining the instance worked. Verified by
deleting `mine.reset()` from the confined matcher row: the lane goes red naming the dropped call.

**What the first run caught, which is the argument for the lane.** Two MUST_FIRE rows came out
silent, `STRING_BUILDER` and `SHARED_FORMATTER`, and neither was a detector defect. The weaver
substitutes `append(String)` and `append(int)` but not `append(char)`, and
`format(String, Object...)` but not `format(Locale, String, Object...)`; the first draft of both
rows used the overload that is not substituted. The rows were fixed to call the substituted
signatures.

The gap itself is real and fixing the rows does not fix it: a shared `StringBuilder` that appends
characters is exactly as broken and exactly as invisible. Filed rather than papered over, because
the same-calls gate cannot catch it - `append(char)` and `append(String)` both read as `append`
there - so a pair can satisfy every structural check while measuring nothing. The MUST_FIRE half
is what caught it, by having to actually fire, which is the second time in this document that a
row's obligation to produce a finding found something no silent row could.

### The coordination and lock families: six more pairs

Six detectors whose subject is a protocol rather than an object. Sharing a `Semaphore` is the
point of one, so nothing here turns on which instance is the receiver; what the detector reports
is a permit that never came back, an `await` whose `false` return was discarded, two locks nested
both ways round. All twelve rows came out as stated on the first run.

| Detector | Fires on | Stays silent on |
|---|---|---|
| `SEMAPHORE` | `acquire()` with no `release()` | acquire-try-finally-release |
| `COUNTDOWN_LATCH` | `await(1, MILLISECONDS)` on a latch nothing counts down | the same await after `countDown()` |
| `SLEEP_IN_LOCK` | `Thread.sleep(1)` inside a `synchronized` method | the same sleep with nothing held |
| `LOCK_ORDER` | B nested in A, then A nested in B | always A before B |
| `LOCK_LEAKS` | `lock()` with no `unlock()` | lock-try-finally-unlock |
| `TRY_LOCK_MISUSE` | `unlock()` after a `tryLock()` that returned `false` | `unlock()` inside the branch `tryLock()` guards |

Three of these needed a decision about how to write a bug without suffering it, and each decision
is in the test's own javadoc rather than only here. The leaking semaphore and the leaking lock get
a fresh instance per body execution, so the leak cannot starve the other five workers and hang the
round. The lock-order inversion is done twice by *one* body rather than once by each of two
threads: the edges are pooled by lock identity across the whole run, so one body closes the cycle,
and writing the inversion across threads would be writing a genuine deadlock for the corpus to
hang on. A monitor serialises that region, and adds no edge of its own, because monitor
acquisitions are not delivered to this detector - only `Lock` acquisitions are.

`TRY_LOCK_MISUSE` was the one that looked untestable. Making `tryLock()` return false is normally
a contention race, which is exactly the kind of outcome this lane refuses to depend on. The way
out is a type whose refusal is structural: `StampedLock` is not reentrant, so a write lock the
calling thread already holds refuses its own `tryLock` on every attempt, whoever else is running.

### Three refusals, two of which were a defect rather than a limit

`EXPLICIT_GC` was refused here, and is paired now (see "The last thirteen refusals"). `AgentGcHooks` records every `System.gc()` and `analyze()` turns
every event into a violation, deliberately and with no lock guard - an explicit collection
distorts every latency the run measures whether or not a lock was held. Its own javadoc says
`System.gc()` "has no such innocent twin", so there is no silent row to write and a MUST_FIRE row
on its own would prove only that a detector with no predicate fires.

`LATCH_MISUSE` and `BLOCKING_QUEUE` were a different matter. Both are classified `AGENT` in
`DetectorFeeds`, which is the claim that the woven streams can feed them with nothing
instrumented. Reading their record paths said otherwise: every one went through a registry lookup
that returns null when absent, and only the public `registerLatch` / `registerQueue` populated it -
which no hook called.

That reading was checked rather than believed. Both were written as MUST_FIRE rows in their most
incriminating shape - a latch of one counted down twice, an `ArrayBlockingQueue` of capacity one
filled and then offered to twice - with the agent attached and every substituted call site
(`countDown`, `await(long, TimeUnit)`, `put`, `offer`, `poll`) exercised. Both came out silent,
and the lane reported them as `SILENT but must fire`. The rows were removed at the time, because a
detector that cannot report is not a pair, and #436 carried the defect.

**#436 is now fixed, and the rows are back.** The hooks register the subject on first observation
instead of waiting for a `register*` call that never comes, inferring what the call would have
declared: the latch's starting count from `getCount()` read before the operation, the queue's
bound from `remainingCapacity() + size()`. Both inferences take the widest reading, because
under-reading either one is the direction that invents a finding. The four rows -
`agent_latchMisuse_countedDownPastItsCount` and its exactly-counted twin,
`agent_blockingQueue_filledToCapacity` and its drained twin - were all as stated on the first run
after the fix. Before it the two MUST_FIRE rows read `SILENT but must fire`, while the two silent
rows passed on a detector that could not have spoken either way, which is exactly what a pair is
for: only the firing half separates a working model from an absent one.

So of the 18 AGENT-fed detectors: 15 are paired here, 2 were already paired by lane one at a
larger scale, and 1 is refused by design.

### The three ZERO_CONFIG detectors, which turn out to want three different homes

Fed by the JVM and the harness with no recording call, and unpaired in every lane until now. They
have almost nothing else in common.

**`DEADLOCKS` is paired here.** `DeadlockDetector.analyze()` samples
`ThreadMXBean.findDeadlockedThreads()`, which reports *any* deadlocked thread in the JVM and not
only a worker. That is the whole opening: the row starts two daemon threads that take two monitors
in opposite order and stay there, while the workers carry on and finish their rounds. A deadlock
among the workers would end the run in a round timeout rather than a finding, which is why this
detector had no MUST_FIRE row before.

It comes with a cost that no other row in the corpus has: a real deadlock does not end, so the JVM
is permanently changed from the moment that row runs. Both deadlock rows are therefore ordered
last, and the silent row does not assume it went first - it records what it saw and
`theDeadlockRowsRanInOrder()` fails the lane if it ran on a JVM that was already deadlocked.
Verified by moving the firing row first: the premise reports
`It observed DEADLOCK_STARTED=true when it ran`. Without it, a reordering would leave the silent
row passing for the exact opposite reason and nothing would say so.

**`STATIC_INIT_DEADLOCK` is paired in the recording lane instead**, which is where it belongs. It
has two paths: a live sampler that walks the JVM's stacks for threads parked in `<clinit>` frames,
and a recorded path that is pure bookkeeping over `recordInitStart` / `recordInitRequest` /
`recordInitEnd`. The sampler needs two threads genuinely wedged inside a class initializer, and a
class whose initializer never returns can never be initialized again for the life of the
classloader - the corpus would be poisoning itself to observe one finding, and it would be
observing a 150 ms persistence window rather than a structural fact. The recorded path is
deterministic and carries the CRITICAL, VERDICT-tier finding, so that is the one now pinned: half
the threads hold Alpha and ask for Beta, the other half the reverse, against a twin that ends the
initializer it started.

**`LIVELOCKS` was refused, on two grounds that a later reading overturned (see "The last thirteen refusals").** Its three findings are all thresholds over
sampled thread state: starvation needs at least three snapshots, the last five all `BLOCKED` or
`WAITING`, and the thread's CPU time *bit-identical* between its first and last sample; the
rapid-state-changer rule needs ten snapshots with five state flips among them. Nothing about that
is a function of what the code does. And a busy retry loop is explicitly not a finding -
`madeProgress` returns true for any `RUNNABLE` thread by design, pinned by
`LivelockDetectorTest.aBusyRunnableThreadIsNotReported` - so the obvious MUST_FIRE row is
guaranteed silent. Worse, the detector is inert altogether under the default
`useVirtualThreads = true`, because virtual threads do not appear in `dumpAllThreads`; the runner
announces this once per JVM as `runner.detector.inert`. Any row that did fire it would be an
artifact of the harness rather than a property of a subject.

**`VIRTUAL_THREAD_PINNING` became a fourth, and is paired here (#984).** Since #988 the runner
feeds it the JVM's own `jdk.VirtualThreadPinned` events for the workers, and reports a call site
only when it pinned in two rounds, so a class initializer, which runs once, can only fire it from a
fresh copy of the class in every round. The firing row initializes a fresh copy of a class whose
initializer sleeps 20 ms; the twin initializes a fresh copy of a class with no initializer and
sleeps the same 20 ms afterwards, where a virtual thread unmounts. The first run fired both, and
the twin's 235 pins were the instrumentation, not the code: the agent's per-loader bookkeeping
(`UpdaterAccess.openTo`) takes a contended monitor inside the class-file transformer, under the
native `defineClass` frame, and Byte Buddy's default self-injection gave every class woven at load
a `<clinit>` that loads `net.bytebuddy.dynamic.Nexus` through the system class loader. The agent
now installs with `InitializationStrategy.NoOp`, which its dynamic-attach path always had, and
the feed drops a pin whose first frame outside the JDK is the agent's own code
(`runner.pinning.instrumentation`, DEBUG). The rest was the fixture's: six fresh loaders
delegating to one parent at once contend on its per-name locks, so the lane's loader serves what
it delegated from a map after the first round. A pin in the hook a woven call goes through
(`AgentSleepHooks.sleep`) also used to be every such pin's site, which merged call sites under the
two-round rule; the site now skips the hooks.

A third row, `agent_virtualThreadPinning_waitsForADifferentInitializerEachRound`, is the warm-up
the rule exists to drop, written so that it recurs at one site and one frame (#1038): one
`Class.forName` line initializes a different class in each of four rounds, whose initializer
computes for 20 ms without blocking, while the other five workers wait for it. On JDK 24 and 25 each
wait pins at the native `Class.forName0` frame, beside a contended enter on the class's init lock
that the JVM cannot preempt (`Freeze or preempt failed (2)`, its own critical section). Against the
library before the fix the row fired on JDK 24 with 21 FACT pins; the feed now keys a wait by the
class it waited for and leaves out a JDK lock contended inside the JVM's critical section (#1028),
and the row is silent on JDK 24 while the firing row still fires.

### Reopening the refusals, and what seven of them were hiding

The accounting above was arithmetically right and wrong underneath, in two places. Both were
found by turning this document's exhaustiveness claim into a gate rather than by re-reading it,
which is the argument for the gate.

`EveryDetectorIsPairedOrRefusedTest` asserted that every `DetectorType` was either paired by a
corpus row or carried a written refusal in `DetectorCoverage`, and that no detector was on the
refusal list *and* paired, since a refusal gets written once and nothing revisits it. That was the
right gate for a list, and what the list held turned out to be out of date anyway: see "The last
thirteen refusals". It is `EveryDetectorIsPairedTest` now, with no list.

**Five were refused for answering the wrong question.** `SHARED_CHECKSUM`, `SHARED_DEFLATER`,
`SHARED_KDF`, `SHARED_TIMEZONE` and `SHARED_XML_PARSER` were refused because no corpus *library*
class documents a contract that reaches them. That is true and it is not the question: all five
key their state on instance identity, exactly like the seven the agent-pair lane had just paired,
and the subject they want is the JDK type itself. One instance every thread records against,
against one instance per thread.

**Two were refused for being unreachable in a different lane.** `LATCH_MISUSE` and
`BLOCKING_QUEUE` could not report in an agent-only run, which is what #436 recorded and why they
were refused. That made them unreachable *there*, not unreachable: a recording body may call
`registerLatch` and `registerQueue` itself, which is the entire point of this lane. Both verdicts
turn out to be counter arithmetic with no clock and no blocking in them - `extraCountDowns` is
`countDownCalls > initialCount`, saturation is `maxObservedSize >= capacity * 0.9`. The refusal
had been inherited from the other lane's constraint without being re-asked here.

Both are now paired in the agent lane as well, since #436 is fixed and the hooks register what
they observe. The two lanes measure different things and both are worth keeping: here the model is
checked against a count the body declares, there against one the detector had to infer.

Seven detectors, fourteen rows, all as stated on the first run. One trap was worth the reading
first: `ConcurrencyRunner` builds one `AsyncTestContext` before the invocation loop, so a latch or
queue held in a field accumulates 240 executions' worth of counts against a single registration
and reports on arithmetic that has nothing to do with the row. Both subjects are created inside
the body for that reason.

**What these rows made visible, filed rather than smoothed over.** Three of the five
shared-instance detectors state a JDK thread-safety contract in the library's own words with no
source behind it: `SharedChecksumDetector`'s "None of the JDK implementations are thread-safe",
`SharedDeflaterDetector`'s "They are *not* thread-safe", and `SharedTimeZoneDetector`'s claim that
"read operations are effectively safe in practice". The JDK javadoc for `Checksum`, `CRC32`,
`Deflater` and `TimeZone` carries no thread-safety sentence at all. `SHARED_KDF` is the exception
and quotes `javax.crypto.KDF` verbatim.

The pairs are sound regardless: they measure whether the detector separates a shared instance from
a confined one, which does not depend on the JDK's wording. But three of them carry a
`Contract.NOT_THREAD_SAFE` label that is this corpus's reading rather than the JDK's word, which
is the same defect the netty `ByteBuf` note above refuses to leave unremarked. It is recorded in
`Corpus`'s own comment and filed as #437.

### Lock twins for two lockset detectors, and the `ThreadLocalRandom` refusal lifted (#771, #761)

`VAR_HANDLE_NON_ATOMIC_UPDATE` and `SYSTEM_PROPERTY_MUTATION` stay silent when one lock covers
every access, and until #771 only their unit tests said so. Each had a silent row, but it separated
on something other than the lock: an atomic update in place of the plain set, and a key private to
each thread. Each now has a third row that is its firing row inside a `synchronized` block and
nothing else. `recorded_varHandle_plainGetThenPlainSetUnderTheReceiversMonitor` holds the
receiver's monitor across the same plain get and plain set, on the same handle and receiver, and
`recorded_systemProperty_mutatedByEveryThreadUnderThePropertiesMonitor` holds
`System.getProperties()` around the same shared-key write. Both stayed silent on their first run,
and both fired with the `synchronized` removed, so the lock is what separates them.
Neither moves a tier: `SYSTEM_PROPERTY_MUTATION` was already registered, on its key-separated
pair, and its line now names the lock twin, the silent half that differs from the firing row in
the defect alone (#836); `VAR_HANDLE_NON_ATOMIC_UPDATE` grades each finding, which `PairEvidence`
holds back as `GRADED`.

`THREAD_LOCAL_RANDOM_MISUSE` kept its refusal after its per-thread model landed and the idiom lane
paired it, because `DetectorCoverage` counts the two pair lanes and lane one, not the idiom lane.
The recording lane now pairs it on one class and the same two calls.
`recorded_threadLocalRandom_capturedOnAnotherThread` uses the reference `current()` returned while
the test class initialised, with the obtain recorded for the thread that made it;
`recorded_threadLocalRandom_currentOnTheUsingThread` has each worker call `current()` first.
`current()` returns one JVM-wide object, so both halves hand the detector the same instance and
differ only in which thread obtained it, which is the defect. The refusal is deleted. The pair is
measured but is not a promotion candidate: the detector decides from the body's own obtain and use
records, so its evidence class caps it below `VERDICT`. Since #836 `DetectorCoverage` counts the
idiom lane as well, for a detector with a firing row there and a correct row the lane holds to
silence, so a refusal cannot outlive a pair in that lane either.

### Where the roster stands, derived rather than counted

| | Detectors |
|---|---|
| Paired in the recording lane | 157 |
| Paired in the agent-pair lane | 85 |
| ...less those paired in both | -64 |
| Paired by neither of those lanes | +1 |
| **Total paired** | **179** |

`CorpusClaimsInDocsTest` derives every paired row from the corpus and fails when one stops being
true. The one detector neither pair lane names is `SHARED_COLLECTIONS`, which lane one and the idiom
lane pair. The two lane figures can also be read from the generated reports:

```bash
grep -E "MUST_" corpus-eval/target/corpus-eval/corpus-eval-recording.md | cut -d"|" -f4 | sort -u | wc -l
```

and `EveryDetectorIsPairedTest` holds the total to the roster, so a detector that appears in no
report fails the build. There used to be a second column here, refusals with a written reason; the
next section is what became of them.

### The last thirteen refusals, read against their detectors

As of 2026-11-02 this table ended at 135 paired and 13 refused, with a paragraph explaining what the
thirteen cost. Each refusal was then read against the detector it described, and each gave way. The list
and the test that pinned its thresholds are gone. The earlier sections that give the reasons are left
as the record of what was believed then.

| Detector | The refusal said | What the reading found | The pair |
|---|---|---|---|
| `THREAD_POOL_DEADLOCK` | any nested submission fires, whatever the pool size | false since the registry bound `hasIssues()`: it needs active tasks to reach the pool size | one-thread pool against one wider than all six workers |
| `THIS_ESCAPE` | a correct constructor makes no recordable call | `recordConstructionComplete` and `recordExternalAccess` are those calls | a constructor adding `this` to a list against a factory adding it afterwards |
| `FALSE_SHARING` | a flag, a 100-access threshold, differing thread sets | the flag can be set for one lane, the threshold belongs to the other rule, and a ticket decides the thread sets | adjacent fields against seven longs of padding |
| `LOCK_DOWNGRADE` | what is left needs a cross-thread gap | latches put the other writer in the gap on every round | write released before the read against the documented order |
| `MEMORY_ORDERING` | adjacency in a concurrently appended log | latches decide the order, and a real stale read can be forced | a read before the store against a read after it |
| `VIRTUAL_THREAD_CPU_BOUND` | a measured segment against 50 ms | computing longer cannot be undone by a slow machine, and the twin's outcome depends on the thread kind, not a clock | a virtual worker against a platform worker |
| `VIRTUAL_THREAD_CARRIER_EXHAUSTION` | fires on small runners and not on large ones | true of a row with a fixed count, so the row is sized from `availableProcessors` | as many blocked as carriers against a semaphore of one fewer |
| `PLATFORM_THREAD_PER_TASK` | a probe against a 200 ms deadline | the churn branch reads no clock, and since #1182 the probe has a pair as well: one answer in twenty is enough, and single probes missed 0 of 400 on an idle 16-core machine and 1 of 400 with 64 busy threads (390 of 400 with 256) | twenty joined platform threads against twenty virtual ones; an executor with a platform factory against a virtual one |
| `THREAD_STARVATION` | elapsed time against 3000 ms | a wait behind a 3100 ms blocker is over the threshold on any machine, with the submission time taken before the blocker | a one-thread pool against a two-thread pool |
| `COMPLETABLE_FUTURE_OBTRUDE_ABUSE` | every recorded event is a violation | true, and the agent wove the call and told the detector nothing, so it is agent-fed now and the woven `complete` is the twin | `obtrudeValue` over a published value against a second `complete` |
| `DEPRECATED_THREAD_API` | every recorded event is a violation | a defect: the published `DEPRECATED_APIS` list was never consulted, so any name was reported | `Thread.stop` against `Thread.interrupt` |
| `EXPLICIT_GC` | a silent row would make no call | the twin's calls are what a weave matching a name or a neighbouring `Runtime` method would report | `System.gc` against a `gc` method of the code's own and `Runtime.freeMemory` |
| `LIVELOCKS` | thresholds over samples, and inert on virtual threads | a defect, below | a retry loop whose permit is never released against one whose holder gives it back |

Two of the thirteen were defects worth more than the rows. **`LIVELOCKS` reported
`CRITICAL` on healthy code.** A probe on platform workers drew it from a body that only increments a
counter: the runner sampled from each worker's own `finally`, where the worker saw itself `RUNNABLE`
and its finished peers `WAITING` in the pool's queue, so a run that finished every round read as rapid
state cycling. The refusal had described every rule of the detector and missed that. It now classifies
the workers still in their bodies when a round times out, which also works on the default virtual
threads. **`VIRTUAL_THREAD_CPU_BOUND` measured only the segment after the last yield**, so one yield
just before the end excused all the computing before it.

**What a pair here does and does not show.** Three detectors' silent half tests something narrower than
a detector's judgement. `EXPLICIT_GC` and `COMPLETABLE_FUTURE_OBTRUDE_ABUSE` report every event they
receive, so their twins hold the weave to selecting the right call. `DEPRECATED_THREAD_API` is told
what happened, because `Thread.stop`, `suspend` and `resume` throw from JDK 20 and are gone in JDK 26,
so its firing row cannot make the call on every JDK this module builds on. `recorded_threadStarvation_taskWithAThreadOfItsOwn`
is the one row that a stall can still flip, at three seconds between submitting a task and starting
it. And the bar for recording-fed detectors is still that the detector separates what it was told:
`PairEvidence` holds them below `VERDICT` for that reason, and a pair does not change it.

**That the rows can fail was measured, once, by breaking the library.** With 20 detectors made to report
nothing, every one of the 20 new firing rows went red, and 7 older recorded rows for the same detectors
with them. With the deciding condition removed from twelve detectors (the pool size, the padding
distance, the value compared, the thread kind and so on), the twelve matching silent rows went red.
Not measured that way: the `EXPLICIT_GC` twin, which needs a weave matching the wrong call, and the seven
woven per-thread twins below. This was a one-off run on JDK 26 on Windows and is not a standing gate.

**Woven pairs for the rest of the agent-fed set (#1161, #1162, #1163).** Seven agent-fed detectors had
only a hand-recorded pair, so nothing showed the woven path telling the mistake from its fix. Each now
has one: `SHARED_BYTE_BUFFER`, `SHARED_CHARSET_CODER`, `SHARED_CHECKSUM`, `SHARED_DEFLATER` and
`SHARED_SPLITTABLE_RANDOM` as one instance against one per thread, `JDBC_CONNECTION_SHARED` through an
`EntityManager` stub under the name the agent matches, and `MDC_CONTEXT_LEAK` through a provider in test
sources that keeps the MDC with `slf4j-api`'s own `BasicMDCAdapter`, which replaced `slf4j-nop`.

### Which build produced a number

Every generated report now carries the artifact it measured, digest and all:

```
- Library under test: async-test-lib-1.11.0.jar (sha256:fb5183978109)
```

This module resolves the library from the local repository rather than from the reactor, on
purpose - it measures the library a user would get, not the one the build happens to be holding.
The cost is a failure mode with no symptom. Change a detector, forget `mvn install`, and every
number in every report comes from the previous build while the source says otherwise.

That is not hypothetical. Wave 7 opened with a row that had been green for four waves failing for
no visible reason, and the cause was a jar in `~/.m2` built before a detector fix: same version
string, different bytes. It was caught only because a pinned pair happened to cover the detector
that had changed. A detector with no pair would have moved the headline rates with nothing going
red at all.

`ResolvedLibraryIsCurrentTest` closes that: it compares the resolved jar against the working
tree's compiled classes and fails the run when the tree is newer, naming the command to fix it.
Verified by reproducing the incident - touching one class file under `async-test-lib/target/classes`
turns the lane red with `is older than the working tree's compiled classes`. Where there is no
working tree to compare against, which is what running the corpus against a released artifact
looks like, it reports as unchecked rather than as passed.

The check covers the agent jar too, and that was not the original plan. The library half went in
first and immediately missed a case it should have caught: a run with a new agent against an old
library produced an empty findings list from a lane that had been detecting. The two are separate
artifacts that call each other by name - the weaver substitutes a call site with a hook method the
library declares - so a mismatched pair fails by *substituting nothing*, with no error anywhere.
Same defect as a stale library, arriving from the other side. Verified the same way, by touching a
class under `async-test-agent/target/classes`.

## The idiom lane: correct user code, with every detector on

Every lane above measures either a library class or a pair written around one detector. None of
them measures a body shaped like a user's own test, and that is where the false positives fixed for
1.12.3 were found: a throwaway probe wrote the common correct idioms with `detectAll = true` and the
agent attached, and detectors reported on an object handed through a `BlockingQueue`, on data
published by a volatile flag, on a guarded `wait` loop, on a `synchronized` check-then-act. The
probe was not kept, so nothing would have noticed any of them coming back. The `idioms` lane
(`CorpusIdiomLaneTest`) is that probe, kept and gated.

**How a row works.** Each correct idiom is written the way a user writes it, and is followed by its
broken twin: the same code with the synchronization removed or put in the wrong place. The agent is
attached as `fields=true,collections=true,arrays=true` with Surefire's own classes excluded, as in
lane one plus element weaving (#1250), and bodies record nothing, except in the rows
`Corpus.idiomManualApiRows()` names with a reason:
the idiom is invisible to every woven call site there, because `ThreadLocalRandom` and
`java.util.Random` are not woven, a check-then-act is no single call, or a pool hands out a holder
around the instance a detector tracks. `IdiomRowPremise` fails the lane if any other body touches
`AsyncTestContext`, and fails a named row whose body no longer does.

**The bar on a correct row** is stricter than either pair lane's:

- nothing at `FACT` tier or above from any detector. A graded detector's report is read at the
  strongest of its findings' tiers, as the runner clamped them and passed them to listeners in
  `findingTiers` (#837); one that arrives without them is read at its evidence cap, the most the
  clamp lets it claim;
- nothing at any tier from the detector the row names. The seed false positives were mostly
  `PROMPT`-tier `AtomicityValidator` findings, which the tier bar alone would let back in;
- a row that pins a severity expects a note instead: the shared `java.util.Random` row must draw
  exactly the `ADVISORY`/`LOW` contention note from `SharedRandomDetector`, and nothing else.

A twin must wake its named detector at its pinned severity. What other detectors say below `FACT` on
a correct row is printed in the lane report rather than asserted.

**Known gaps.** Correct idioms whose ordering the happens-before model does not observe yet are rows
too, listed in `Corpus.idiomKnownGaps()` with the reason, the way `DetectorCoverage` lists refused
detectors. Each must still draw its finding, and the run fails the day a fix makes one silent, until
its entry is deleted, so a closed gap cannot stay listed as open. Every one was run before it was
pinned, and one of the five candidates was at first not a row because it could not be pinned
either way. A validated `StampedLock` optimistic read (the class javadoc's own `Point` example) was
judged by the confirming-read excuse (#311), which clears a point once some reader's validation has
failed and it re-read under the read lock. Whether any validation fails depends on whether a reader
overlapped the writer, so the row was silent in some runs and reported in others, on a point per
round as on one point shared by the run. The agent now weaves `tryOptimisticRead` and `validate`
(#740): reads a validation confirmed count as reads under the lock in shared mode, and reads a
failed one covered are dropped. The pair is a row since, `idiom_stampedLock_validatesItsOptimisticRead`
silent and `idiom_stampedLock_usesAnOptimisticReadUnvalidated` firing, and it held in three
consecutive full runs.

**Four gaps closed by #741.** The `CompletableFuture`, executor submit/get, `Exchanger` and
`AtomicReference` rows were known gaps in run L below, because none of those calls fed the model.
The agent now weaves them: a completion releases the future and a join or get that observed it
acquires it, a task submitted to a JDK executor runs wrapped so it receives its submitter's clock
and leaves its own for the get, an exchange releases what it hands over and acquires what it gets,
and an `AtomicReference` get acquires the store whose value it returned. In the first full run
after (JDK 26, Windows 11), all four correct rows were silent with nothing at `FACT` or above, and
their twins still drew `PROMPT`/`HIGH` from the detector they name; only the holder pool is left in
`Corpus.idiomKnownGaps()`.

**Two pairs moved to the woven path by #745.** The `Thread.start`/`join` and executor submit/get
rows ran on the manual API in run L, recording both halves to `RaceConditionDetector`, because the
agent dropped every access on a thread the runner did not start. The bridge now forwards a thread a
worker starts, from its first access, and a pool thread while it runs a task a worker submitted.
The four bodies record nothing and name `AtomicityValidator`. In the first full run after (JDK 26,
Windows 11), both correct rows were silent with nothing at `FACT` or above, and both twins drew
`PROMPT`/`HIGH` from `AtomicityValidator`. Run L's table below still shows the rows as they were.

**What it found on its first run.** One seed row still drew a finding on the integration branch:
a single writer bumping a volatile with a read-then-write while the other threads read it drew a
`PROMPT`/`HIGH` "mixed read/write compound access" from `AtomicityValidator`.
`RaceConditionDetector` already skips a volatile with one writer, so the two detectors that claim
one model disagreed about the same field. The fix is its own commit, with
`OrderedPublicationTest.aSingleWriterVolatileIsNotAFinding` as the failing-first test; two writers
still report, which keeps `volatile count++` a finding.

Two first drafts of rows measured nothing and were rewritten before they were pinned, which is the
reason every row now writes non-constant values and builds its shared object per round. An
`Exchanger` row whose parcels all held the constant `7` was silent through the one-constant-store
excuse rather than through any ordering. A queue hand-off twin over one `ArrayDeque` shared by the
whole run was silent on `AtomicityValidator`, because orders left in the deque were read in later
rounds and excused as corroborated constructions. With a deque per round it still reported the
orders in some runs and not others, depending on whether a poll caught an offer, so that twin first
pinned `SharedCollectionDetector`, which reports the unguarded deque in every run. Every woven take
was then an ownership hand-off, the unguarded one included. Since #751 and #796 a take out of a plain
`java.util` queue is a hand-off only under a lock the offer shared, a `synchronized` method's
monitor among the locks, so the twin pins `AtomicityValidator`.

Run L (JDK 26, Windows 11, 16 cores), threads=6, invocations=40:

| Row | Expected | Named detector | Named detector said | FACT or above, any detector |
|---|---|---|---|---|
| `idiom_blockingQueue_handsOffAMutableObject` | correct: silent | `AtomicityValidator` | silent | - |
| `idiom_blockingQueue_handsOffThroughAPlainDeque` | twin: fires | `AtomicityValidator` (was `SharedCollectionDetector`, #751) | PROMPT/HIGH | - |
| `idiom_volatileFlag_publishesPlainData` | correct: silent | `AtomicityValidator` | silent | - |
| `idiom_volatileFlag_plainFlagPublishesNothing` | twin: fires | `AtomicityValidator` | PROMPT/HIGH | - |
| `idiom_threadStartJoin_ordersTheChildsWrite` | correct: silent | `RaceConditionDetector` | silent | - |
| `idiom_threadStartJoin_readsBeforeTheJoin` | twin: fires | `RaceConditionDetector` | PROMPT/HIGH | - |
| `idiom_atomicInteger_sharedCounter` | correct: silent | `AtomicityValidator` | silent | - |
| `idiom_atomicInteger_plainCounterLosesUpdates` | twin: fires | `AtomicityValidator` | PROMPT/HIGH | - |
| `idiom_singleWriter_publishesThroughAVolatile` | correct: silent | `AtomicityValidator` | silent | - |
| `idiom_singleWriter_everyThreadWrites` | twin: fires | `AtomicityValidator` | PROMPT/HIGH | - |
| `idiom_concurrentHashMap_publishesAFreshlyBuiltObject` | correct: silent | `AtomicityValidator` | silent | - |
| `idiom_concurrentHashMap_mutatedAfterThePut` | twin: fires | `AtomicityValidator` | PROMPT/HIGH | - |
| `idiom_threadConfined_twoObjectsPerThread` | correct: silent | `AtomicityValidator` | silent | - |
| `idiom_threadConfined_twoObjectsSharedByEveryThread` | twin: fires | `AtomicityValidator` | PROMPT/HIGH | - |
| `idiom_messageDigestPool_checkedOutThroughAQueue` | correct: silent | `SharedMessageDigestDetector` | silent | - |
| `idiom_messageDigestPool_peekedByEveryThread` | twin: fires | `SharedMessageDigestDetector` | VERDICT/HIGH | `SharedMessageDigestDetector` VERDICT/HIGH |
| `idiom_synchronizedList_iterateAndAdd` | correct: silent | `SharedCollectionDetector` | silent | - |
| `idiom_synchronizedList_iterateAndAddUnguarded` | twin: fires | `SharedCollectionDetector` | PROMPT/HIGH | - |
| `idiom_synchronizedCheckThenAct_onAConcurrentHashMap` | correct: silent | `NonAtomicConcurrentMapUpdateDetector` | silent | - |
| `idiom_synchronizedCheckThenAct_withoutTheMonitor` | twin: fires | `NonAtomicConcurrentMapUpdateDetector` | VERDICT/HIGH | `NonAtomicConcurrentMapUpdateDetector` VERDICT/HIGH |
| `idiom_threadLocalRandom_currentOnEveryThread` | correct: silent | `ThreadLocalRandomMisuseDetector` | silent | - |
| `idiom_threadLocalRandom_capturedByOneThread` | twin: fires | `ThreadLocalRandomMisuseDetector` | PROMPT/MEDIUM | - |
| `idiom_guardedWait_loopsOnTheCondition` | correct: silent | `MissedSignalDetector` | silent | - |
| `idiom_guardedWait_waitsWithNoCondition` | twin: fires | `MissedSignalDetector` | PROMPT/CRITICAL | - |
| `idiom_countDownLatch_publishesBeforeTheCountDown` | correct: silent | `AtomicityValidator` | silent | - |
| `idiom_countDownLatch_readersSkipTheAwait` | twin: fires | `AtomicityValidator` | PROMPT/HIGH | - |
| `idiom_sharedRandom_drawnByEveryThread` | correct: LOW note | `SharedRandomDetector` | ADVISORY/LOW | - |
| `idiom_sharedRandom_splittableDrawnByEveryThread` | twin: fires | `SharedSplittableRandomDetector` | VERDICT/HIGH | `SharedSplittableRandomDetector` VERDICT/HIGH |
| `idiom_completableFuture_publishesThroughCompletion` | correct: known gap | `AtomicityValidator` | PROMPT/HIGH | - |
| `idiom_completableFuture_readersSkipTheJoin` | twin: fires | `AtomicityValidator` | PROMPT/HIGH | - |
| `idiom_executorSubmit_futureGetOrdersTheTask` | correct: known gap | `RaceConditionDetector` | PROMPT/HIGH | - |
| `idiom_executorSubmit_readsBeforeTheGet` | twin: fires | `RaceConditionDetector` | PROMPT/HIGH | - |
| `idiom_exchanger_swapsFilledParcels` | correct: known gap | `AtomicityValidator` | PROMPT/HIGH | - |
| `idiom_exchanger_swapsThroughAPlainField` | twin: fires | `AtomicityValidator` | PROMPT/HIGH | - |
| `idiom_atomicReference_publishesAFreshlyBuiltObject` | correct: known gap | `AtomicityValidator` | PROMPT/HIGH | - |
| `idiom_atomicReference_plainFieldPublishesNothing` | twin: fires | `AtomicityValidator` | PROMPT/HIGH | - |

**The holder pool (#747).** Four rows were added after run L. A pool that hands out a wrapper
around one `MessageDigest`, from an `ArrayDeque` behind the pool's monitor, is correct and still
reported: the woven take names the wrapper, the detector tracks the digest inside it, and a monitor
is no edge, so `idiom_digestHolderPool_checkedOutUnderALock` is a known gap. Its declared twin,
`idiom_digestHolderPool_checkoutDeclared`, calls `AsyncTestContext.ownershipTaken(holder.digest)`
after the take and must stay silent. Both have broken twins over `peek()`, one undeclared and one
declared, which must still fire: a declaration cannot turn every thread using one digest at once
into a hand-off.

**The holder pool gap closed by #1752.** A put into a plain collection under a lock now releases
the element under that lock, and a take under the same lock acquires it, so the undeclared row went
silent and `Corpus.idiomKnownGaps()` is empty. The declared row stays, and both `peek()` twins
still fire.

**A check-then-act that puts one instance (#827, #833).** Two rows were added after run L, both on
the manual API with the value overload of `recordCheckThenAct`. In
`idiom_checkThenAct_everyCallerPutsTheRoundsOneInstance` every thread of a round runs get-then-put
on one key with no lock, each putting the round's one generation object, so no put is lost and the
row must stay silent. The object changes every round, so the row also fails if the same-instance
excuse is judged across the run rather than per round; against the detector before #833 it drew
`VERDICT`/`HIGH`. Its twin, `idiom_checkThenAct_everyCallerPutsItsOwnInstance`, has each caller
build its own object and must fire at `HIGH`. In the first full run with #833 the correct row was
silent with nothing at `FACT` or above, and the twin drew `VERDICT`/`HIGH`.

The "FACT or above" column is empty on every correct row. The only findings at that tier are on
twins, from the `VERDICT` detectors whose twin they are. Below `FACT`, no detector other than a
row's named one spoke on any row in this run, correct or twin. In other runs `AtomicityValidator`
also reported on two twins, the deque hand-off and the captured `ThreadLocalRandom`, both of which
share an object with no ordering; neither is a correct row, so neither moved a gate. The deque
hand-off now names `AtomicityValidator`, and `SharedCollectionDetector` reports it below `FACT`.

**What it does not measure.** A correct row that other detectors question below `FACT` passes, and
only the report says so. The idioms are the ones the probe and the model's documented limits named,
not a survey of user code, so a clean lane is a floor under those shapes and no statement about any
other. Work a body hands to a thread in a way the agent does not see, a thread started in unwoven
code, or a task given to `execute` on a `ThreadPoolExecutor` subclass, is still dropped, and no row
measures it.

## The most common mistakes

A throwaway probe wrote common concurrency mistakes as plain code, each beside its fix, with every
detector on and nothing recorded by hand. What fired became rows: three agent-pair pairs
(`THREAD_LOCAL_LEAKS`, `THREAD_POOL`, `COMPLETABLE_FUTURE_COMPLETION_LEAKS`, whose only pairs were
recorded before) and seventeen idiom pairs. The list is a judgement, not a survey of user code.

Six mistakes drew no finding from any detector at first, and each got a fix and then its row: double-checked
locking without `volatile` (#1154), a plain counter in `execute` tasks on a `ThreadPoolExecutor` (#1155),
a parallel `forEach` with one caller (#1156), `AtomicInteger.set(get() + 1)` (#1157), contains-then-add on
a `synchronizedList` (#1159) and a task waiting on its own full pool (#1160). What each fix still leaves
out is filed: [#1172](https://github.com/PIsberg/async-test-lib/issues/1172) and
[#1173](https://github.com/PIsberg/async-test-lib/issues/1173).

**The corpus rejected three first drafts.** #1157 judged the whole atomic, which drew `VERDICT`/`HIGH` on
Spring's `ConcurrentReferenceHashMap` and on Jackson, which read lock-free and update under a lock, so
each read-then-store pair is now judged by the locks it held throughout. It then drew one on Jackson's
`drainStatus`, an `AtomicReference` read in one method and set to a constant in another, so a woven finding
is graded `PROMPT` and storing a status on a reference ends the read (#1174). And the correct row for #1156 was reported, which
exposed a false positive that was not about streams: workers writing under a lock and a joined thread
reading with none. No lock covered the round and a lock is no clock edge, so neither rule cleared it.
`AtomicityValidator` now clears a group when each conflicting pair is covered by one or the other.

**`runAsync` was inconsistent once and is not diagnosed.** A plain counter in eight `runAsync` tasks reported
in two of four lanes in the first probe, and in 9 of 9 lane runs in a later one. Silence is what the model
gives if every task of a run lands on one thread, but no run was caught doing that, so this is a guess. The
pair `idiom_runAsync_*` makes two tasks overlap, which takes the question out of the row.

**A flicker on `tableBusy` turned out to be a false positive (#1171).** Caffeine's spinlock flag drew
`PROMPT`/`HIGH` in about one lane run in four, only when threads overlapped on it, on a documented-safe
class and below the gate. The excuse for a field written with one constant did not apply, because the weaver
leaves untagged a write whose method read the field, and a contended check does. A won spinlock flag's
own accesses are now the lock's protocol, not data. A hand-written bean of the same shape never reproduced
it, with or without rounds, and what differs from Caffeine is not known, so
`idiom_spinLockFlag_contendedInsideCaffeine` measures the real class.

**The probe's first draft misled.** It wrote every body's result to one shared `volatile` field, which drew
`AtomicityValidator` on correct code and on the double-checked locking row alike, and hid that row's
silence. The rows use the lane's `use` method for that reason.

## Reproducing it

```bash
mvn install -DskipTests -Djacoco.skip=true    # the reactor, so the module can resolve the version
mvn -f corpus-eval/pom.xml test               # writes all six lanes under corpus-eval/target/corpus-eval/
```

The generated reports carry the lane, the JVM, the OS, the configuration, the exposure tables and
the per-subject rows for that run. The tables in this document are copies of one such run, not a
second source of truth: when the two disagree, the generated files are right and this document is
stale. Adding `debug=true` to the agent option prints every instrumented type and every class the
JVM refused to re-weave, which is how the round-four numbers above were taken.

## What the gates could not catch, and three that now can

The eval's numbers are trusted because a gate would have failed had they been wrong, so it is worth
asking periodically what a gate would have to see to fail. A sweep on 2026-09-07 ran all four lanes
with a probe that dumped every finding rather than only the one each row names, and the difference
between those two sets is where the answers were.

**A correct twin was held silent only for its own detector.** `everySubjectGotTheOutcomeItsRecordedCallsOblige`
matches a finding to the detector its row names, and `CorpusReport` filtered the per-subject table
the same way. That is the whole question for a `MUST_FIRE` row and half of it for a
`MUST_STAY_SILENT` one: a silent row is this module writing down that a use is correct, so a
VERDICT-tier finding from any of the other 145 detectors on that body is the library saying the
same code is wrong, and it was neither asserted nor printed.

`noCollateralFindingOnASilentRow` closes it at the tier lane one already uses: VERDICT with HIGH or
CRITICAL severity, the same bar as `CorpusReport.isFalsePositive`. The tier is not a softening, and
the first version of this gate was written without it. That version failed immediately, on
`agent_deadlock_noThreadBlockedOnAnother`, whose two nested monitors are held across a
`Thread.sleep` that `SleepInLockDetector` reports at PROMPT/MEDIUM - which looked like harness
scaffolding drawing a finding on a body meant to be clean. Removing the sleep then failed
`AgentRowPremise`: a silent row has to go through the same substituted call sites as the twin it is
paired with, and the firing twin sleeps. So the sleep is load-bearing, the finding is a true
PROMPT-tier observation, and the absolute gate was wrong rather than the row. A silent row's claim
is that its own hazard is absent, not that the body is above every remark 146 detectors could make,
and pricing that difference is what the tier system is for.

Below VERDICT the report prints what the gate does not assert. A new "Collateral findings on silent
rows" section lists every finding a silent row drew from a detector other than its own, so the set
is visible to a reader instead of invisible to everyone; `CorpusGates.collateralOnSilentRows` is
shared between the gate and the report so the two cannot mean different things by "collateral".
The recording lane prints nothing there, and since 2026-09-08 it is not allowed to. Its bar is
absolute: any collateral finding at any tier fails the lane. The asymmetry is deliberate and lives
on `CorpusLane.failsOnAnyCollateral()`, because it follows from how each lane's bodies are written
rather than from how good its detectors are. A recording-lane body is written here to make exactly
the `record*` calls its row is about, and contains nothing else for a detector to remark on
legitimately, so a second detector speaking is either that detector being wrong about correct code
or the row being wrong about what it wrote. An agent-pair body cannot be that clean: `AgentRowPremise`
obliges the silent half to go through the same substituted call sites as its twin, which is how the
`Thread.sleep` above gets there, so that lane keeps the VERDICT/HIGH bar.

The ratchet was free at the moment it was applied. All 119 recording-lane silent rows were already
silent across the whole roster at every tier, and the lane's entire run produces 117 findings for
its 117 must-fire rows and nothing else, so what changed is not the measurement but whether a
regression in it would be noticed. Those 119 rows now hold the strong form by assertion rather than
by luck: not "its detector said nothing" but "none of the 146 said anything".

One detail dates the paragraph above it. `SleepInLockDetector` sat at PROMPT when the uniform bar
was chosen, so "sub-VERDICT collateral is printed rather than asserted" described the exception
exactly. The 2026-09-08 promotion wave moved it to VERDICT, and the tolerated entry is now
VERDICT/MEDIUM: the severity half of the bar holds it, not the tier half. Nothing is wrong, but a
bar argued from one half while resting on the other is one promotion from being wrong, so the gate
now says which half is load-bearing.

Firing rows are out of scope at every tier. Their bodies are wrong on purpose, so a second detector
speaking is a second true positive: both latch detectors report the timed-out await in
`agent_countDownLatch_awaitTimedOut`, and both are right to.

**Nothing showed that a gate could fail.** `CorpusGates` is five hundred lines deciding whether
every number here can be believed, called from four lanes, and no test anywhere fed it input it
should reject. Almost every gate is a stream filtered down to a list that must be empty, which is
exactly the shape that goes quietly green once the filter stops matching: rename what a `Violation`
carries as its detector, change how a subject is attributed, and several would pass over input they
exist to refuse. A lane cannot notice, because a lane that is behaving produces exactly the input a
broken gate also accepts.

`CorpusGatesTest` feeds each gate the minimal input it must reject and asserts it throws, and where
a gate is meant to be selective rather than absolute it also feeds it the neighbouring input it
must accept. A VERDICT/CRITICAL finding on a documented-safe subject fails the false-positive gate;
the identical finding on a documented-unsafe subject passes it, and only the pair shows the gate is
reading the contract rather than the tier. Five gates are still uncovered, for two different
reasons, and both are written down in
[corpus-eval-future-improvements.md](corpus-eval-future-improvements.md) rather than left as a
comment.

**"Add subjects in pairs" was a rule with no gate.** `Corpus.pairedDetectors` counts a detector as
paired if any row names it, direction ignored, so a lone `MUST_FIRE` row satisfied
`EveryDetectorIsPairedTest` - passed, as the README itself points out, by any detector
that fires on everything. All 129 detectors the pair lanes name happen to have both halves, so the
new check costs nothing today and is purely a ratchet; that is the point. The rule was true by
discipline, and discipline is what a gate is for.

The rest of that sweep, the parts not closed here, is
[corpus-eval-future-improvements.md](corpus-eval-future-improvements.md).

## The second promotion wave, and the gap that made it necessary

The promotion channel above was built on 2026-08-29, when the recording lane held twelve pairs and
eleven of them were registered. The lane then grew to 129 pairs across two lanes and nothing went
back. On 2026-09-07 the roster still read nineteen VERDICT, and the reason turned out to be
nothing to do with the evidence.

Registering a pair is a manual step, and no gate anywhere notices one that skips it.
`DetectorTrustCoverageTest` asks whether a VERDICT tier has evidence, which is the direction that
stops an unearned promotion. Nobody had asked the reverse: whether evidence has a tier. So 116
detectors reported at PROMPT while holding a pair this module held to both directions on every
run, and a build gated on `minTrust = VERDICT` ignored every one of them. The measurement was
green every night and changed nothing.

**What qualified, and what did not.** Of the 120 unregistered pairs, 116 name the same class in
both halves, which is the bar this document already states. Four do not and stay held back on the
rule that held three back in the first wave. Of the 116, a further filter applies in the recording
lane: both halves must reach the detector through the same `record*`/`register*` methods, so that
what separates them is the state the calls carry. That leaves 44 after the two filters below,
and they are promoted. **VERDICT goes from 21 of 146 to 65.**

The shape rule is a proxy for "varies the defect and nothing else", which is a judgement no rule
can make, so it is deliberately conservative in both directions it can be wrong:

- It holds back sound pairs. `RESOURCE_LEAKS` pairs opened-never-closed against opened-and-closed,
  where the missing call *is* the defect. The escape hatch is a named entry in
  `PairEvidence.REVIEWED_DESPITE_SHAPE` carrying the reading that justifies it, not a looser rule.
  It is empty.
- It would not have caught the `EXCHANGER` pair, whose halves named the same class and whose flaw
  was in the rationale rather than in the calls. #521 caught that one, and a rule never would have.

Three exclusions are worth stating because each is a different kind of reason. Cross-class pairs
stay held back, as before. `FACT` and `ADVISORY` detectors are not candidates at all: those tiers
classify the kind of claim a finding makes rather than record missing evidence - a `FACT` report
says something was observed and leaves the judgement to the reader - so a pair does not turn one
into a verdict. Two detectors were caught by that after a first pass tried to promote them.

**The rule CI added.** A first pass promoted 47 and three of them were wrong, which the library's
own suite caught on all four legs: `PerFindingTierGateTest` pins `RECORD_MUTABLE_COMPONENT_LEAK` at
`PROMPT`, and said why in its failure message. That detector's report implements `GradedFindings`.
It reports an observed mutation of a shared record's component at VERDICT grade and a shared record
that merely holds a mutable component at PROMPT, and the detector is rated `PROMPT` because a tier
carries the weakest grade the detector can produce. Raising it would let a `minTrust = VERDICT`
gate admit the prompt-grade finding as well, which is a claim the library does not make.

So a graded detector cannot be promoted on a pair at all: the pair exercises one grade and the tier
is a floor over every grade. `SHARED_MEMORY_SEGMENT_RACE` and `VIRTUAL_THREAD_POOLING` were the
other two, and the rule is now derived by reflection over the detector's nested report type rather
than from a list of names, so an eighth detector that starts grading is held back without anyone
remembering to add it. `EveryEligiblePairIsPromotedOrExplainedTest` also refuses a graded detector
that is registered by hand.

That correction is the argument for the whole arrangement, restated. The eligibility rule is a
proxy, it was wrong in a way its author did not anticipate, and what caught it was a test written
by somebody else for a different purpose that stated its own premise out loud. The value was in the
premise being written down: "if this detector is ever promoted, the fixture below stops proving
that a per-finding grade is what fails the gate".

**What now prevents it recurring.** `EveryEligiblePairIsPromotedOrExplainedTest` derives
eligibility from the rows rather than from a list, and fails until a qualifying pair is registered
or explicitly held. The backlog cannot rebuild, because the thing that created it - a manual step
with no gate behind it - is now a gate.

Two defects in that gate were found by checking its output against the rows rather than trusting
it, and both are the kind that would have made it vouch for everything. It first reported every
recording-lane pair as eligible, because asking a lane where the detector has no rows returns
"nothing wrong here". And the call-shape rule is vacuous in the agent lane, where bodies make no
`record*` call at all and every pair therefore compares equal on the empty set; that lane is now
an explicit branch, with `AgentRowPremise` named as what actually holds it to the same property.

**One thing the wave fixed on the way.** `Corpus.recordingByTestMethod` searched only the recording
lane, which silently meant an agent-lane pair could not be registered as evidence at all: the gate
resolving the file's ids would report the row as not existing. Both lanes hold their subjects to
stated outcomes every run, so both can back a tier, and it now searches both.

## Through library bytecode: agent pairs whose call nobody here compiled

Every agent-lane pair up to this point wrote its JDK call in `CorpusAgentPairLaneTest` itself. That
measures the detector's model, and it left the question an evaluating team actually has
unanswered: does the agent see the call when it sits inside a jar nobody on this project compiled?
The two are not the same question. The weaver substitutes a call by exact descriptor and by the
static type of the receiver at the call site, so "seen in a test file" does not imply "seen in
Guava". Lane one answers it for two detectors, `ATOMICITY_VIOLATIONS` and `SHARED_COLLECTIONS`.
For the other sixteen agent-fed detectors there was no evidence either way.

**Ten pairs, twenty rows, all in the agent-pair lane.** Each body calls a public method of Guava,
Jackson or HikariCP and nothing else that the weaver substitutes; the JDK call the detector is fed
by is an instruction inside the library's own class file, woven when it loads. The pair shape is the
one the JDK rows use, the bug against its fix through the same library methods:

| Detector | Body calls | Woven call inside the library | Fires on | Stays silent on |
|---|---|---|---|---|
| `SHARED_MESSAGE_DIGEST` | Guava `Hasher.putBytes` | `MessageDigest.update` in `MessageDigestHashFunction` | one `Hasher` for every thread | a `Hasher` per hash |
| `CALENDAR` | Jackson `StdDateFormat.format` | `Calendar.get` in `StdDateFormat._format` | one `StdDateFormat` | one per call |
| `STRING_BUILDER` | Jackson `JavaType.getGenericSignature` | `StringBuilder.append` in `TypeBase._classSignature` | one builder handed in by every thread | a builder per call |
| `TRY_LOCK_MISUSE` | Guava `Monitor.tryEnter`, `leave` | `ReentrantLock.tryLock`, `unlock` in `Monitor` | `leave()` after a failed `tryEnter()` | `leave()` only inside `if (tryEnter())` |
| `LOCK_LEAKS` | Guava `Monitor.enter` | `ReentrantLock.lock` in `Monitor` | `enter()` with no `leave()` | enter, try, finally leave |
| `LOCK_ORDER` | Guava `Monitor.enter`, `leave` | `ReentrantLock.lock` in `Monitor` | two monitors nested both ways | always A then B |
| `SLEEP_IN_LOCK` | HikariCP `UtilityElf.quietlySleep` inside a Guava `Monitor` | `Thread.sleep` in HikariCP, `ReentrantLock.lock` in Guava | the sleep while the monitor is occupied | the sleep after `leave()` |
| `COUNTDOWN_LATCH` | Guava `Uninterruptibles.awaitUninterruptibly` | `CountDownLatch.await(long, TimeUnit)` | a latch nothing counts down | a latch counted down first |
| `BLOCKING_QUEUE` | Guava `Uninterruptibles.putUninterruptibly` | `BlockingQueue.put` | two puts into a queue of two | puts and takes alternated |
| `SEMAPHORE` | Guava `Uninterruptibles.tryAcquireUninterruptibly` | `Semaphore.tryAcquire(int, long, TimeUnit)` | a permit never released | released in a finally |

Nine were as stated on the first run. The tenth was a detector defect, below.

**Where the finding came from was checked rather than assumed.** A body that calls no woven JDK
method can still be wrong about that, so the lane was run once with
`excludes=com.google;com.fasterxml;com.zaxxer` added to the agent options of the `agent-pairs`
execution. Exactly the ten library MUST_FIRE rows went silent, and none of the other 44 rows
changed outcome. Each of those ten findings therefore came from the library's bytecode and from
nothing in this module. That was a one-off run when this section was written. It is now a fifth lane,
`agent-pairs-library-excluded` ([#544](https://github.com/PIsberg/async-test-lib/issues/544)): every
library row runs again with the libraries on the agent's exclude list, and the run fails if a firing
row still fires, if a library row's package is missing from that list, or if a row did not run its
full 240 executions. Only library rows run in it: 20 of 54 when it was added, in about 16 s. Verified by breaking it:
`agent_guavaMonitorEnter_neverLeft` rewritten to take a `ReentrantLock` in the test body, with its
silent twin taking and releasing one too so the same-calls premise still holds. The agent-pair lane
stayed green, 54 of 54, because the leak is real wherever it is written; the exclusion lane went red
naming exactly that row. That is the regression the lane is for: a library pair quietly turning into
a test-file pair while still being counted as library reach.

**What the first run found.** `agent_hikariSleep_whileOccupyingAMonitor` came out `SILENT but must
fire`, and the row was right. `AgentSleepHooks` passes whatever sits on top of the agent's lockset
to `SleepInLockDetector.recordSleep(ms, monitor)`, and the woven `Lock.lock()` puts a
`ReentrantLock` there. The detector then confirmed the lock with `Thread.holdsLock`, which answers
false for a `java.util.concurrent` lock however long the thread has held it. So every sleep under
`lock()` was dropped, and only intrinsic monitors could ever be reported, although the hook's own
javadoc says both feed it. The JDK pair never saw this because it sleeps inside a `synchronized`
method.

It is fixed in the same change: `ReentrantLock` and `ReentrantReadWriteLock` report their holder
exactly, so they are asked the question the JVM answers for a monitor, and a lock held by another
thread still records nothing. Verified failing-first: two of three new cases in
`SleepInLockOnVirtualThreadsTest` were red before the fix and green after, and the corpus row went
from silent to `fired (1)`. Two shapes were still dropped after it: a `StampedLock` on top of the
lockset, which keeps no owner, and a confirmable lock sitting below an unconfirmable one. Both are
fixed by [#543](https://github.com/PIsberg/async-test-lib/issues/543): the woven sleep now hands the
detector the whole lockset, and a `StampedLock` entry counts when the lock is held in the entry's
mode. `agent_sleepStamped_whileHoldingTheWriteStamp` and its released twin pair that shape through
the agent, and were as stated on their first run.

**Where it stops.** With these pairs, the two #542 added, the commons-lang3 one and the two #545
added below, the Guava service pair (#736) and the Guava HMAC hasher pair (#1321),
21 of the 84 agent-fed detectors are measured in both directions on call sites inside a library.
`LibraryReach` records why the other 33 are not,
and `EveryAgentFedDetectorIsReachedThroughALibraryTest` holds that list to both directions:

| Detector | Why no corpus library reaches it |
|---|---|
| `EXPLICIT_GC` | no corpus library calls `System.gc`, so its pair calls it from the test file |
| `COMPLETABLE_FUTURE_OBTRUDE_ABUSE` | agent-fed through the woven `obtrudeValue` and `obtrudeException`. A firing library row needs a library that overwrites a published future, which their javadoc reserves for error recovery, and no corpus library ships that defect |
| `MISSED_SIGNAL` | agent-fed since #694. A firing library row needs a library method that waits behind an `if`, and no corpus library ships that defect; `agent_wait_behindAnIf` and its looped twin pair it on `jdk:` call sites through the same `MONITOR_ENTRIES` |
| `ABA_PROBLEM` | agent-fed since #817, through the woven `AtomicReference` calls. A firing library row needs a library that pushes a popped node back onto a lock-free stack, and no corpus library ships that defect; `agent_abaStack_nodePushedBackAfterTheRead` and its twin pair it on `jdk:` call sites |
| `SYNCHRONIZED_NON_FINAL` | agent-fed since #793, through the woven monitor entry of `synchronized (owner.field)`. A firing library row needs a library that reassigns a field it synchronizes on, and no corpus library ships that defect; `agent_synchronized_onALockOneOwnerReassigns` and its twin pair it in the test file |
| `CONCURRENT_MAP_CHECK_THEN_ACT` | agent-fed since 2026-10-11, through the woven `Map.get`, `containsKey`, `put` and `remove`. A firing library row needs a documented-unsafe library method that checks a concurrent map and then acts on it, and no corpus library ships that defect; `agent_concurrentMap_containsKeyThenPutRacing` and its twin under the map's monitor pair it in the test file |
| `EXECUTOR_SHUTDOWN` | agent-fed since 2026-10-11, through the woven `Executors` factories and `submit` (#387). A firing library row needs a documented-unsafe library method that creates a pool and leaves it running, and no corpus library ships that defect; `agent_executor_createdAndLeftRunning` and its shut-down twin pair it in the test file |
| `FUTURE_IGNORED` | agent-fed since 2026-10-11, through the `POP` after a woven `submit`. A firing library row needs a library method that drops the future of a task that fails, and no corpus library ships that defect; `agent_future_failingSubmitDiscarded` and its inspected twin pair it in the test file |
| `COMPLETABLE_FUTURE_EXCEPTIONS` | agent-fed since 2026-10-11, through the `POP` after a woven `supplyAsync` or `runAsync`. A firing library row needs a library method that drops a failing async root, and no corpus library ships that defect; `agent_completableFuture_failingRunAsyncDiscarded` and its joined twin pair it in the test file |
| `COMPLETABLE_FUTURE_BLOCKING_CALLBACK` | agent-fed since 2026-10-11, through the woven stage wrapper and blocking calls. A firing library row needs a library callback that blocks on a pending future, and no corpus library ships that defect; `agent_completableFuture_callbackJoinsAPendingFuture` and its twin, whose join finds the future done, pair it in the test file |
| `CF_COMMON_POOL_BLOCKING` | agent-fed since 2026-10-11, through the woven `supplyAsync` and blocking calls. A firing library row needs a library task that sleeps on the common pool, and no corpus library ships that defect; `agent_completableFuture_sleepsOnTheCommonPool` and its dedicated-pool twin pair it in the test file |
| `INTERRUPT_SWALLOWING` | agent-fed since 2026-10-11, through the handler weaver. A firing library row needs a documented-unsafe library method whose InterruptedException handler swallows the interrupt on a path a subject runs, and no corpus library ships that defect; `agent_interrupt_swallowedByAHandler` and its restoring twin pair it in the test file |
| `INTERRUPT_MISHANDLING` | agent-fed since 2026-10-11, through the same handler weaver; `agent_interrupt_mishandledByAHandler` and its rethrowing twin pair it in the test file |
| `SYNCHRONIZED_COLLECTION_ITERATION` | agent-fed since 2026-10-11, through the woven `iterator()`, `stream()` and map views. A firing library row needs a documented-unsafe library method that iterates a synchronized wrapper unguarded, and no corpus library ships that defect; `agent_synchronizedList_iteratedWithoutItsLock` and its guarded twin pair it in the test file |
| `SYSTEM_PROPERTY_MUTATION` | agent-fed since 2026-10-11, through the woven `System.setProperty`, `clearProperty`, `Locale.setDefault` and `TimeZone.setDefault`. A firing library row needs a library method that writes a system property from several threads unguarded, and no corpus library ships that defect; `agent_systemProperty_setByEveryWorker` and its guarded twin pair it in the test file |
| `PROCESS_STREAM_STARVATION` | agent-fed since 2026-10-11, through the woven `Process.waitFor` and the pipe getters. A firing library row needs a library method that starts a child and waits before draining it, and no corpus library starts processes; `agent_process_waitedForBeforeDraining` and its draining twin pair it in the test file |
| `KOTLIN_MUTEX_REENTRANCY` | agent-fed since #1007, through the woven kotlinx `Mutex` `lock`, `tryLock` and `unlock`. kotlinx's own classes are never woven and no other corpus library calls a `Mutex`, so `agent_kotlinMutex_lockedAgainByItsHolder` and its unlocked twin lock one from the test body |

**A library type reached from the test body (#692).** `agent_jctoolsHandOff_offererWritesAfterTheOffer`
and its twin hand an object from one worker to another through the real JCTools `MpscArrayQueue`,
the copy netty shades into `netty-common`, which `netty-buffer` already brings, so no dependency
was added. It is the first agent pair for `ATOMICITY_VIOLATIONS`. The woven `offer` and `poll` sit
in the test body, where the weaver matches `MessagePassingQueue` by the tail of its name, and they
are what names the two owners: with that match disabled the silent twin fires, which is how the
pair was checked. That also makes it the opposite of a library row. Lane five assumes a library
row's finding comes from a call woven inside the library and must vanish when the library is
excluded, and here excluding `io.netty` changes nothing. So `Corpus.BODY_CALL_SITE_ROWS` keeps the
pair out of lane five and out of `LibraryReach`, the two places that claim library bytecode, and it
is an ordinary agent pair everywhere else. The rows line their workers up between the steps: on
their first run each worker finished before the next began, polled its own object, and both rows
were silent for a reason unrelated to the detector. The pair is held in `PairEvidence.HELD_ON_MODEL`
rather than promoted, because a hand-off through a path the agent does not weave still reads as an
alias on correct code.

**The last two, and a reason that was wrong.** Until #545 the table had two more rows.
`SHARED_MATCHER` was there because every corpus library builds a `Matcher` per call, which is the
correct shape and leaves nothing to pair it with. A parameter search over further libraries found
one public API that works on a `Matcher` its caller supplies: Groovy's
`StringGroovyMethods.getCount(Matcher)` resets the matcher and calls `find()` on it in Groovy's own
class file. Groovy states no contract of its own; the ground truth is `Matcher`'s javadoc, the same
kind of evidence as the commons-lang3 `Formatter` pair, and it joins the corpus as a ninth library
in this lane only (`docs/DEPENDENCIES.md`, with every dependency it declares optional).
`agent_groovyMatcherCount_oneMatcherForEveryThread` fires and its per-call twin stays silent.

`LATCH_MISUSE` was there with the reason that no corpus library counts down a latch its caller
supplies, and that reason assumed the wrong condition. `LatchMisuseDetector` also reports a latch
that was awaited, never saw an await return, and was counted down fewer times than its count, which
is the shape of a gate its author believed would open. Guava's timed
`Uninterruptibles.awaitUninterruptibly` makes that await itself, so
`agent_guavaLatchAwait_neverCountedDown` pairs the detector through Guava, already a corpus library,
with no new dependency; its twin counts the latch down first. The extra-countdown condition still
has no library call site, and that is recorded here rather than in the table, because the detector
is reached.

Both firing rows also go silent in the library-exclusion lane, whose exclude list now names
`org.codehaus.groovy`, so each finding comes from the library's bytecode.

**Three confirmed library defects (#1707).** Every library row above shares an object the library
never promised to share. These three pin the library's own bug, each first confirmed with plain
`java` and no agent (`async-findings/reports/` 25, 34 and 35):

| Library | Defect | Row | Outcome pinned |
|---|---|---|---|
| JGroups 5.5.8.Final | `NAKACK2.num_messages_sent++` on a plain `int` from every sender | `agent_jgroupsSend_everyThreadBumpsTheCounter` | `AtomicityValidator` (PROMPT) names the field; silent when one thread sends at a time |
| MINA 2.2.10 | `TextLineEncoder` keeps one `CharsetEncoder` per session | `agent_minaTextLine_oneSessionForEveryThread` | `SharedCharsetCoderDetector` (VERDICT) fires; silent with a session per call |
| DataSketches 7.0.1 | `compact()` throws while other threads write | `LibraryDefectKnownMissTest` | **Miss.** The defect happens in the run and no detector reports |

"It fired" is not enough for JGroups: `AtomicityValidator` also lists other JGroups fields on that
row, so `Corpus.requiredEvidence()` names the counter and `CorpusGates.everyNamedDefectIsNamed`
fails the lane without it. The DataSketches test fails if `compact()` stops throwing (nothing was
measured) and if any detector reports (the miss is closed, or there is new noise). It runs 7.0.1,
not the 9.1.0 of the report, because later releases do not load on the Java 21 leg; `compact()`
throws in 7.0.1 on JDK 21 and 27 alike. The MINA pair is the first to reach
`SHARED_CHARSET_CODER` inside a library.

When this section was first written the table had two more rows, and they were the more useful
finding, because they were agent limits rather than corpus limits. The weaver matched a call only
when its owner was the entry's type or a subtype, so a `SimpleDateFormat` held as a `DateFormat`,
a `StringBuilder` passed as an `Appendable`, and any `NumberFormat.parse` were never substituted.
That is how Jackson, Guava and Spring hold those objects, so a user's own dependencies hit it.

[#542](https://github.com/PIsberg/async-test-lib/issues/542) widened the table to `DateFormat.format`/`parse`,
`Appendable.append` and `NumberFormat.parse`. The first two have thread-safe implementations (a
stateless `DateFormat` subclass, `StringBuffer`, every `Writer`), so their hooks record only when
the runtime receiver is a `SimpleDateFormat` or a `StringBuilder`; `WiderOwnerWeavingSparesConfinedUseTest`
shares one of each safe kind and must stay silent. Three pairs now go through exactly those call
sites: Jackson's `StdDateFormat` parsing RFC 1123 text, which it does with a `SimpleDateFormat` it
holds as a `DateFormat`; Spring's `NumberUtils.parseNumber` with a shared `DecimalFormat`; and
Guava's `Joiner.appendTo` into a shared builder. All six rows were as stated on their first run.
Verified the other way by mutation: removing the `NumberFormat.parse` entries, or the
`Appendable` entries, turns `WiderOwnerWeavingTest` red on exactly that detector.

`SHARED_FORMATTER` was on that list with the reason that no corpus library calls `Formatter.format`,
and that was wrong: the search behind it looked for `Formatter` fields and locals, not parameters.
commons-lang3's `FormattableUtils.append(seq, formatter, ...)`, the helper a `Formattable.formatTo`
implementation calls, pads the text and calls `format` on the `Formatter` it was handed.
`agent_lang3FormattableAppend_oneFormatterForEveryThread` and its per-call twin pair it through that
call and were as stated on their first run (#545).

The same search, widened to parameters, is also what exposed a general agent limit. A library that
counts down a caller's latch usually does it through a method reference, and a throwaway probe on a
shared `StringBuilder` showed that `builder::append` produces no finding while the lambda
`s -> builder.append(s)` does: the call behind a method reference is made from a hidden class the
agent cannot weave. That is [#550](https://github.com/PIsberg/async-test-lib/issues/550), and it
applies to every detector the agent feeds.

**One gate had to change for this.** `AgentRowPremise` compared a firing row against the first
silent row naming the same detector. With a JDK pair and a library pair for one detector, that
would compare the Guava `Monitor` body against the `ReentrantLock` body and report `enter` as a
dropped call. The twin is now the nearest silent row of the same detector and class, the following
one on a tie, and `AgentRowPremiseTwinTest` pins the three shapes that lookup must get right.
Verified by mutation: restoring first-match fails
`backToBackPairsResolveToTheFollowingRow`. A mutation that drops only the class condition survives,
because declaration order already pairs every current row; the condition is a backstop and is
documented as one.

**What these pairs do not show.** The library code is unmodified, but the decision to share an
instance is still written in the test body, so this is "the agent sees a library's call site", not
"the corpus found a bug in Guava". Two rows are also not pure: the `SEMAPHORE` silent half writes
its `release()` in the body, because Guava has no release helper, and the `SLEEP_IN_LOCK` pair
composes two libraries that know nothing of each other, which is how that bug is usually written
but means neither library alone carries the finding.

### async-findings pinned, one test each

Every public async-findings defect has a GitHub issue with label `async-finding`. The light
in-process ones get a `*LibraryDefectTest` here; the rest wait for isolated regression builds
(their issues say why). Each test runs the buggy library under `AsyncTestRunner` with every
detector on, and its twin must stay green, so a run that never raced cannot pass. Versions are the
latest on Maven Central (read 2026-12-05), which are also the versions the reports used.

| Library | Defect | Issue | Test | What catches it | Twin |
|---|---|---|---|---|---|
| HdrHistogram 2.2.2 | `WriterReaderPhaser.flipPhase` drops the interrupt | #1874 | `InterruptSwallowingLibraryDefectTest` | InterruptMonitor (FACT) names the method | JDK code doing the same jobs: no interrupt finding |
| Eclipse Collections 13.0.0 | `ConcurrentHashMap` resize drops the interrupt | #1878 | same | InterruptMonitor (FACT) names `waitForAllResizers` | same |
| Netty 4.2.21 | `HashedWheelTimer.start` drops the interrupt | #1881 | same | InterruptMonitor (FACT) names the method | same |
| Commons JCS 3.2.1 | `putSafe` lets two callers win one key | #1876 | `CommonsJcsLibraryDefectTest` | each call a claim, checked against `SequentialSpec.winners(1)` (#1940); no detector (#1615) | a lock around `putSafe` |
| Commons Configuration 2.15.1 | `getList` throws `ConcurrentModificationException` | #1877 | `CommonsConfigurationLibraryDefectTest` | the body throws | add and read as one locked step |
| Prometheus client_java 1.10.0 | `inc()` racing `clear()` throws or loses later increments | #1880 | `PrometheusClientLibraryDefectTest` | the body throws, or the after-run increment is missing | calls serialized |
| Quartz 2.5.2 | `deleteJob` throws when its trigger completes during the call | #1882 | `QuartzLibraryDefectTest` | the body throws | jobs scheduled an hour ahead |
| Dropwizard Metrics 4.2.40 | `counter` racing `remove` throws a false type error | #1883 | `DropwizardMetricsLibraryDefectTest` | the body throws | calls serialized |
| Apache MINA SSHD 2.20.1 | `ClientChannel.waitFor` and `awaitUninterruptibly` drop the interrupt | #1889 | `InterruptSwallowingLibraryDefectTest` | InterruptMonitor (FACT) names `AbstractClientChannel.waitFor` and `DefaultSshFuture.await0` | a timed wait on a JDK future: no interrupt finding |
| Flyway 13.13.0 | schema creation retries drop the interrupt | #1891 | same | InterruptMonitor (FACT) names `DbSchemas.create` | a retry that restores the interrupt: no finding |
| Liquibase 5.0.4 | concurrent `update()`, one database each, leaves changelog locks held | #1892 | `LiquibaseLibraryDefectTest` | the lock row after `update()` returns | updates one at a time under a lock |
| Agroal 3.3 | closing a connection commits its open transaction | #1895 | `ConnectionPoolLibraryDefectTest` | each lend probed for the balances adding up, checked against `SequentialSpec.cleanLoans(1)` (#1941) | HikariCP 7.1.0 rolls back |
| Agroal 3.3 | two threads closing one handle at once break the pool | #1896 | same | each borrower after the closes gets a working, unshared session | the same closes under a lock |
| Vibur DBCP 26.0 | close never rolls back; the next borrower commits the half | #1898 | same | each lend probed for the balances adding up, checked against `SequentialSpec.cleanLoans(1)` (#1941) | HikariCP 7.1.0 rolls back |
| Apache Velocity 2.5 | `DuckType` caches are plain `HashMap`s every renderer writes | #1913 | `VelocityLibraryDefectTest` | SharedCollectionDetector names `DuckType` after every worker clears the cache under a lock | rendering under a lock: no such finding |
| Apache Camel 4.24.0 | filter and choice counters are plain `long` increments | #1914 | `CamelLibraryDefectTest` | AtomicityValidator (PROMPT) names `FilterProcessor.filtered` and `ChoiceProcessor.notFiltered` | routing under a lock: no finding, every count arrives |
| Spring Security 7.2.0 | simultaneous logins bypass `maximumSessions = 1` | #1890 | `SpringSecurityLibraryDefectTest` | live sessions of the round's user after a rendezvous | the same logins one at a time under a lock |
| Eclipse JGit 7.8.1 | on reftable, threads sharing one `Repository` all win one compare-and-swap | #1908 | `JGitLibraryDefectTest` | each update a claim on its expected tip, checked against `SequentialSpec.winners(1)` (#1940) | read, commit and update as one locked step |
| Netflix Hollow 7.17.0 | `HollowSparseIntegerSet` loses ids on every delta that modifies them | #1928 | `HollowLibraryDefectTest` | ids the set holds after 30 deltas | a `HollowPrimaryKeyIndex` on the same deltas keeps all |
| JGroups 5.5.8 | `NAKACK2` counts sends with `++` on a plain `int` | #1885 | `AgentPairLibraryDefectTest` (#2083), also an agent pair in `Corpus` | AtomicityValidator names `NAKACK2.num_messages_sent` | one sender at a time: no such finding |
| Apache MINA 2.2.10 | `TextLineEncoder` shares one `CharsetEncoder` per session | #1886 | same | SharedCharsetCoderDetector | a session per call: no finding |

Of the first eight, three are named by a detector, all of them lost interrupts; of the second
batch's eight, four are (two lost interrupts, Velocity's and Camel's races), the third batch's three none, and both agent-pair defect tests are (#2083), so nine of twenty-one in all. The rest are caught by an assertion the test author wrote, with async-test-lib supplying the contention and the
rendezvous; [the attribution scorecard](async-findings-attribution.md) counts that split across every
pinned finding (#1937). `AsyncTestConfig.builder()` starts from
deadlock detection alone, as `AsyncTestRunner` documents, so the tests set `detectAll(true)`.

Two results from writing them. Dropwizard's reservoir overshoot (#1875) is not
pinned here: it reproduced in none of 300 fresh reservoirs on the 4-core CI runner, nor of 1000 locally
pinned to 4 cores, nor under `controlledSchedule(true)`, nor on cold code, while the probe's 4 of 4
ran on 16 cores. The reason, found later: a bound of n overshoots only when n + 1 updates are inside
one `put` window at once, which a bound of 4 rarely gets on 4 cores. The isolated build
`async-findings/regressions/dropwizard-metrics/` pins it with a bound of 1 and spin-aligned workers. Two races needed more
than one call per body. Prometheus missed once in 3 runs pinned to 4 cores, so each body makes ten
calls. It missed again in 3 of 17 CI jobs once #2342 had made the library faster: in a warm JVM on 4
cores the race then came after 3.8 rounds on average, and after 1.7 before. So the pinned test now has
3,000 rounds, as has Commons Configuration's, and stops at the first that races; the usefulness
comparison still gives every runner 300 (#2351). The registry race needs a register that loses to
another thread and a remove before the loser reads the name again: over four names it missed once in 5 local runs at one call per body, and once
on CI (Java 26) at ten. Every call now uses one name, and it reproduced 5 of 5 pinned to 4 cores, and
2 of 2 at a tenth of the rounds. Local check: the full module on JDK 27; the new classes 3 times
pinned to 4 cores.

The second batch (#1889 to #1914) adds eight more, with three notes. Velocity caches each class
once per JVM, so its body calls Velocity's own `DuckType.clearCache()` before rendering and every
render writes the cache again, as the first renders after a start or a clear do. The Agroal
double close (#1896) showed up locally as a borrower getting a connection whose H2 session was
already closed (`this.session` is null), not as two holders of one session, which the probe saw
in 2 of 6 runs; either outcome fails the test, the serialized twin gets neither. The Agroal and
Vibur close-with-open-transaction defects need no race at all: the run only supplies borrowers in
parallel, as an application would, and HikariCP doing the same job stays green. Local check: the
eight new tests and their twins passed 5 of 5 runs of the default-test lane pinned to 4 cores
(JDK 27, Windows); the Agroal double close failed as it should in each.

A third batch (#1890, #1908, #1928) completes the light candidates. Spring Security and JGit are
races caught by the invariant after a rendezvous; Hollow's sparse set needs no race, and the run
only reproduces the report's setting, one worker per round applying a delta while the others read.
Local check: the three tests and their twins passed 5 of 5 runs of the default-test lane pinned to
4 cores (JDK 27, Windows). Every remaining `async-finding` issue is P4 and waits for the isolated
regression builds.
