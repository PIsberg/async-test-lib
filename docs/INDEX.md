# Documentation Index

88 documents, one router. Every path below is relative to this file.

**There are no per-directory indexes, deliberately.** `DocsIndexCoverageTest` requires a direct
link from *this* file to every document under `docs/`, not a transitive one, so a second index in
`architecture/` or `analysis/` would duplicate 27 rows that nothing keeps in step. If you are
browsing the folders on GitHub rather than reading here, the groupings below are the order to
read them in.

Working on the code rather than reading about it? The repository-root
[CLAUDE.md](../CLAUDE.md) is the short orientation map: module layout, build commands, and where
guardrails live.

## Start here

Three paths, depending on why you came.

| You want to | Read, in this order |
|---|---|
| **Use it** | [../README.md](../README.md) for what it is, [QUICK_REFERENCE.md](QUICK_REFERENCE.md) for the one-page cheatsheet, then [BEST_PRACTICES.md](BEST_PRACTICES.md) for how to write an `@AsyncTest` that actually finds bugs |
| **Understand it** | [ARCHITECTURE.md](ARCHITECTURE.md) as the hub, then [architecture/execution-flow.md](architecture/execution-flow.md) for the chain from annotation to report |
| **Change it** | [architecture/adding-a-detector.md](architecture/adding-a-detector.md) for the synchronized change, then [QUALITY_GATES.md](QUALITY_GATES.md) for what must stay green |

## Using the library

### The first hour

| Document | Purpose |
|----------|---------|
| [../README.md](../README.md) | Project overview and quick start |
| [QUICK_REFERENCE.md](QUICK_REFERENCE.md) | One-page cheatsheet |
| [USAGE.md](USAGE.md) | Full `@AsyncTest` parameter reference, detectors, examples. Hub for the rows below |
| [usage/getting-started.md](usage/getting-started.md) | Installing with Maven or Gradle, and annotating your first test |
| [usage/configuration-options.md](usage/configuration-options.md) | Every `@AsyncTest` parameter and the detectors each phase enables, with context accessors and examples |
| [usage/other-ways-to-run.md](usage/other-ways-to-run.md) | The optional agent, `AsyncTestRunner` without the annotation, and manual legacy diagnostics |
| [usage/examples.md](usage/examples.md) | Race condition, opting out of expensive detectors, deadlock, and virtual-thread stress tests |
| [usage/results-and-practices.md](usage/results-and-practices.md) | Reading a finding, adopting into an existing suite, reproducing a failure, and configuration advice |
| [API reference](https://pisberg.github.io/async-test-lib/api/latest/) | Generated javadoc, one directory per release. Built by `javadoc.yml`, not committed |

### Writing tests that find things

| Document | Purpose |
|----------|---------|
| [BEST_PRACTICES.md](BEST_PRACTICES.md) | How to write an `@AsyncTest` that actually finds bugs |
| [CONFIGURATION.md](CONFIGURATION.md) | Configuration options in depth |
| [DETECTOR_CATALOG.md](DETECTOR_CATALOG.md) | All 179 detectors with buggy-vs-fixed examples, their trust tiers and what feeds each. Hub for the rows below |
| [detector-catalog/01-foundations.md](detector-catalog/01-foundations.md) | Entries 1 to 8. Phases 1 to 3: deadlock, visibility, carrier pinning, pool deadlock, lock and ThreadLocal leaks, non-atomic collection updates, livelock |
| [detector-catalog/02-phase-2-core-and-monitors.md](detector-catalog/02-phase-2-core-and-monitors.md) | Entries 9 to 28. Phase 2 core and monitors: false sharing, ABA, lock order, memory ordering, semaphores, CompletableFuture, SimpleDateFormat, parallel streams |
| [detector-catalog/03-phase-2-additional-and-utilities.md](detector-catalog/03-phase-2-additional-and-utilities.md) | Entries 29 to 44. Phase 2 additional concurrency and utilities: latches, barriers, locks, double-checked locking, Phaser, StampedLock, ForkJoinPool |
| [detector-catalog/04-hygiene-and-resources.md](detector-catalog/04-hygiene-and-resources.md) | Entries 45 to 52. Phases 3 and 4: races, busy-waiting, atomicity, interrupts, thread leaks, sleep in a lock, unbounded queues, starvation |
| [detector-catalog/05-common-types-and-virtual-threads.md](detector-catalog/05-common-types-and-virtual-threads.md) | Entries 53 to 62. Phases 5 and 6: Calendar, shared collections, Timer, copy-on-write, StringBuilder, structured concurrency, ScopedValue, virtual threads |
| [detector-catalog/06-patterns-lifecycle-environment.md](detector-catalog/06-patterns-lifecycle-environment.md) | Entries 63 to 81. Phases 7 to 9: HTTP clients, stream closing, caches, executor shutdown, nested monitors, InheritableThreadLocal, ConcurrentMap recursion, ForkJoinTask blocking |
| [detector-catalog/07-types-and-operations.md](detector-catalog/07-types-and-operations.md) | Entries 82 to 96. Phases 11 and 12: Matcher, DecimalFormat, WeakReference, MessageDigest, MDC, system properties, explicit GC, deprecated thread APIs, uncaught exceptions |
| [detector-catalog/08-categories-primitives-async.md](detector-catalog/08-categories-primitives-async.md) | Entries 97 to 110. Phases 13 to 15: daemon threads, notify, SecureRandom, JDBC connections, stateful crypto, this-escape, ThreadLocalRandom, spurious wakeups, tryLock |
| [detector-catalog/09-stateful-jdk-and-coordination.md](detector-catalog/09-stateful-jdk-and-coordination.md) | Entries 111 to 120. Phases 17 and 19: ByteBuffer, charset coders, checksums, FileChannel position, iterators, contended atomics, JSON mappers, latches, executors, futures |
| [detector-catalog/10-jdk-25-26.md](detector-catalog/10-jdk-25-26.md) | Entries 121 to 126. Phases 16 and 18: StableValue, StructuredTaskScope, Gatherer, LazyConstant, final-field mutation and KDF, wired into `detectAll` |
| [detector-catalog/11-flow-and-ffm.md](detector-catalog/11-flow-and-ffm.md) | Entries 127 to 135. Phases 19 and 20: Flow publishers, confined arenas, memory segments, VarHandle, records, static-init deadlock, virtual-thread pooling, thread-per-task, SplittableRandom |
| [detector-catalog/12-futures-scale-structured.md](detector-catalog/12-futures-scale-structured.md) | Entries 136 to 149. Phases 22 to 24: CompletableFuture publication, lambda capture, virtual-thread scale, JDK 26 scopes and lazy constants |
| [detector-catalog/13-lifecycle-and-io.md](detector-catalog/13-lifecycle-and-io.md) | Entries 150 to 163. Phase 27: resource lifecycle, I/O and context hand-off: a close racing its operations, a pooled object used after return, returned twice or lent twice, an alien callback run under its caller's lock, blocking I/O made under a lock, a timed-out attempt that still writes, context lost across an async hand-off, FileLocks taken by two threads of one JVM, selector key sets used off the loop, asynchronous channel overlaps and buffers in flight, mapped buffers used after unmap or past truncation, coroutines that catch their own cancellation and go on, coroutines still running after the run ends, overlapping emit on a FlowCollector and coroutines stuck on an open Channel, virtual threads holding their carrier inside blocking native calls |
| [detector-catalog/14-synchronizers-and-executors.md](detector-catalog/14-synchronizers-and-executors.md) | Entries 164 to 179. Phase 28: misused synchronizers, executors and JDK services: a lock or condition used through its intrinsic monitor, a future whose task a full pool dropped in silence, one `ServiceLoader` used by several threads, a pool its unbounded queue keeps at its core size, a Cleaner action that blocks the Cleaner's thread, a file written after another thread had written it since the check, a blocking call inside the function of a `ConcurrentHashMap`, a `CompletableFuture` completed under a lock, a live view read while its collection changes, a context class loader left on a pool thread, a cleaning action that holds its own object, an SSLEngine two threads wrap with, a park with a lock held or an interrupt nobody clears, a compare-and-set that fails on an equal value, a class loader threads share that locks itself, shutdown hooks that pile up |
| [ASYNC_ASSERT.md](ASYNC_ASSERT.md) | `AsyncAssert` — polling for side effects that land asynchronously, and `assertDeliveryRecovers` with `LoopbackLink`, for a delivery that comes late after a dropped connection, and `assertSettles`, for a client that keeps reconnecting — `AsyncFindings`, for asserting on what the detectors reported, `AsyncTestContext.rendezvous()`, for making a round's workers meet mid-body, `RunOutcomes`, for asserting that something happened exactly once, at most once, or with distinct values, or that every call was called back exactly once, and `OperationHistory`, for asserting that every round's results are linearizable |
| [MIGRATION.md](MIGRATION.md) | Moving an existing test suite onto `@AsyncTest` |
| [migration/1.13.0.md](migration/1.13.0.md) | Upgrading from 1.12 to 1.13.0: the breaking changes, which ones compile and still change what runs, and the exact rewrite for each |

### Reading what it found

| Document | Purpose |
|----------|---------|
| [OBSERVABILITY.md](OBSERVABILITY.md) | `AsyncTestListener` — hooking test events into logging, metrics, CI |
| [TROUBLESHOOTING.md](TROUBLESHOOTING.md) | Common issues and fixes |

### Running it somewhere else

| Document | Purpose |
|----------|---------|
| [CI_INTEGRATION.md](CI_INTEGRATION.md) | GitHub Actions / Jenkins / GitLab CI setup |
| [JVM_LANGUAGES.md](JVM_LANGUAGES.md) | `@AsyncTest` from Kotlin, Groovy, Scala and Clojure: what each needs, what the agent sees, and which native test frameworks it does not run inside |
| [../intellij-plugin/README.md](../intellij-plugin/README.md) | IntelliJ IDEA companion plugin |

### Optional extras

| Document | Purpose |
|----------|---------|
| [AGENT.md](AGENT.md) | Optional Byte Buddy agent — auto-record field access without manual hooks, and the notices the runner prints when a detector cannot see. Hub for the rows below |
| [agent/overview.md](agent/overview.md) | What the agent records, why hand-written hooks fall short, backpressure and overhead |
| [agent/attaching.md](agent/attaching.md) | The launch flag, with and without arguments, runtime self-attach, and build snippets |
| [agent/consuming-events.md](agent/consuming-events.md) | `TelemetryBridge`, the raw callback, `TelemetryRegistry.buffer()`, and the event identifier format |
| [agent/scope-and-filtering.md](agent/scope-and-filtering.md) | The built-in ignores and how `includes` / `excludes` interact with them |
| [agent/diagnostics.md](agent/diagnostics.md) | What the runner reports when a detector cannot see, and fixes for common attach failures |
| [agent/limitations.md](agent/limitations.md) | What the agent does not see, stated plainly |
| [agent/weaving.md](agent/weaving.md) | The exact instructions each weaver inserts, in which mode, and the module openings: the contract the hooks read |
| [BENCHMARKING.md](BENCHMARKING.md) | Optional throughput-regression tracking |
| [../load-tests/README.md](../load-tests/README.md) | The JMH/stress suite — what each benchmark can and cannot measure |
| [LICENSING.md](LICENSING.md) | Issuing a commercial licence to a customer, the flags they run with, expiry and renewal. Hub for the rows below |
| [licensing/paddle-keygen.md](licensing/paddle-keygen.md) | Operator runbook for a sale through Paddle, with the key minted by Keygen |
| [licensing/lemon-squeezy.md](licensing/lemon-squeezy.md) | Operator runbook for a sale through Lemon Squeezy, including a purchase made with the wrong address |
| [licensing/customer-message.md](licensing/customer-message.md) | The copy-paste message for the customer: flags, expiry and renewal |
| [licensing/offline.md](licensing/offline.md) | What happens during an outage, issuing an offline license file, and what is wired up |

## Understanding the internals

Read [ARCHITECTURE.md](ARCHITECTURE.md) first; it is the hub these hang off. The order below is
the order the pieces appear in a run, not alphabetical.

| Document | Purpose |
|----------|---------|
| [ARCHITECTURE.md](ARCHITECTURE.md) | **Architecture hub** — links to one file per topic below |
| [architecture/principles.md](architecture/principles.md) | Separation of concerns, thread safety, opt-in complexity, zero overhead |
| [architecture/execution-flow.md](architecture/execution-flow.md) | The `@AsyncTest` → extension → interceptor → runner → registry chain, the key supporting types, and the invariants the runner must not break |
| [architecture/configuration-resolution.md](architecture/configuration-resolution.md) | How `includes` / `excludes` / `detectAll` / `Preset` resolve, and the `failOn` gate |
| [architecture/contention-engine.md](architecture/contention-engine.md) | `SpinContentionBarrier`, telemetry ring buffer, agent, pinning scanner |
| [architecture/detector-architecture.md](architecture/detector-architecture.md) | The 18 phases, the common detector pattern, wiring a new one |
| [architecture/detector-spi.md](architecture/detector-spi.md) | `Detector` / `DetectorFactory` SPI for third-party detectors: identity by `id()`, `excludeIds`, and why 1.13.0 removed the built-in bridge |
| [architecture/reporting-pipeline.md](architecture/reporting-pipeline.md) | `Violation` → `Formatter` → report listeners |
| [architecture/observability.md](architecture/observability.md) | Listener system, seen from the inside |
| [architecture/logging.md](architecture/logging.md) | The two output channels, the `domain.event key=value` format, and which log events are pinned by tests |
| [architecture/controlled-schedule.md](architecture/controlled-schedule.md) | The rules that keep a `controlledSchedule` seed replayable: what `grant()` may read, escapes, adopted threads and tasks, rendezvous |
| [architecture/runtime-guarantees.md](architecture/runtime-guarantees.md) | License guard; the worker `latch.countDown()` guarantee |
| [architecture/design-patterns.md](architecture/design-patterns.md) | ThreadLocal context, detector recording, barrier synchronization |
| [architecture/file-structure.md](architecture/file-structure.md) | Where each package and class lives |

## Changing it

| Document | Purpose |
|----------|---------|
| [architecture/adding-a-detector.md](architecture/adding-a-detector.md) | The synchronized five-file change, the thread-safety idiom, hot-path constraints |
| [BUILDING.md](BUILDING.md) | Building from source with Maven and Gradle |
| [QUALITY_GATES.md](QUALITY_GATES.md) | What must stay green — static analysis, coverage, mutation testing, japicmp, and the build quirks behind them. Hub for the rows below |
| [quality-gates/test-suite.md](quality-gates/test-suite.md) | Test conventions and the license guard |
| [quality-gates/platforms.md](quality-gates/platforms.md) | Building on JDK 21, 25, 26 or 27, and which operating systems a change is tested on |
| [quality-gates/static-analysis.md](quality-gates/static-analysis.md) | find-sec-bugs, NullAway, the other promoted checks, and the API gates |
| [quality-gates/ci-coverage.md](quality-gates/ci-coverage.md) | What the E2E check actually covers, and what a docs-only change runs |
| [quality-gates/mutation-fuzzing-benchmarks.md](quality-gates/mutation-fuzzing-benchmarks.md) | The PIT mutation gate and JVM-global versus instance state, the Jazzer fuzzing job, and the benchmarking gate |
| [quality-gates/examples-and-demos.md](quality-gates/examples-and-demos.md) | Running the disabled example demonstrations, and the demo recording |
| [quality-gates/review-lanes.md](quality-gates/review-lanes.md) | The guardrail jobs and the AI review lanes behind the invariants |
| [quality-gates/new-code-gate.md](quality-gates/new-code-gate.md) | SonarQube's agentic-AI quality gate, condition by condition, and how SonarQube Cloud is turned on |
| [architecture/guardrails.md](architecture/guardrails.md) | How the `@AI*` guardrails are generated, the three vibetags config files, and why Gradle needs `-Avibetags.root` |
| [DEPENDENCIES.md](DEPENDENCIES.md) | Every third-party library, why it is used, and how far it travels toward a consumer's classpath |
| [WORKFLOW.md](WORKFLOW.md) | Running the load-tests subproject, capturing release baselines, and what `load-tests.yml` runs in CI |
| [architecture/diagrams.md](architecture/diagrams.md) | C4, sequence, class, activity and deployment diagrams + PlantUML sources |
| [diagrams/README.md](diagrams/README.md) | The PlantUML sources and their rendered PNGs, one row per diagram |
| [diagrams/GENERATE_DIAGRAMS.md](diagrams/GENERATE_DIAGRAMS.md) | Rendering the PlantUML sources locally (CLI, server or IDE plugin) |
| [CHANGELOG.md](CHANGELOG.md) | Version history, 1.14.0 and newer |
| [CHANGELOG-ARCHIVE.md](CHANGELOG-ARCHIVE.md) | Version history, 1.13.2 and older |

## Releasing & distributing

| Document | Purpose |
|----------|---------|
| [RELEASE.md](RELEASE.md) | **Canonical release process** — automated (`v*` tag → `mvn deploy -P release`) and manual steps |
| [DISTRIBUTION.md](DISTRIBUTION.md) | Distribution/technical reference — artifacts, channels, dependencies, install methods, versioning |
| [SUPPORT_POLICY.md](SUPPORT_POLICY.md) | Versioning, support windows and end-of-life — what an adopting team can rely on, and for how long |

## Analysis

Point-in-time findings, evaluations and plans. These record what was true when they were written —
read them for the reasoning, not as current reference. Where a number in one has since drifted, the
document says so rather than being edited in place.

### Plans and open questions

| Document | Purpose |
|----------|---------|
| [analysis/linearizability-checking.md](analysis/linearizability-checking.md) | Design note for `OperationHistory` (#924): recording each worker's operations, searching for a real-time-consistent sequential order under a `SequentialSpec`, the bounds that keep the search honest, and what the prototype leaves out |
| [analysis/roadmap-v2.md](analysis/roadmap-v2.md) | The 2.0 plan: three trains, only the last of which breaks compatibility. Carries a re-measured status section — Trains 1 and 2 have not started, and every metric the plan exists to reduce has grown. Also the feature roadmap (history-based checking); every open item links its GitHub issue |
| [analysis/production-readiness.md](analysis/production-readiness.md) | Remaining work to reach GA / external usability |
| [analysis/modularization.md](analysis/modularization.md) | Investigation: should the library be split into Maven submodules, and what blocks it |
| [analysis/test-profiles-and-detector-gaps.md](analysis/test-profiles-and-detector-gaps.md) | Investigation: splitting the suite into a fast local tier and a CI-only e2e tier, and which bug classes the detectors miss |
| [analysis/jvm-languages-plan.md](analysis/jvm-languages-plan.md) | Plan: `@AsyncTest` from Kotlin, Groovy, Scala and Clojure (all four verified 2026-08-16), the per-language traps, and the fixtures, CI job and two library items that make it first-class |

### Measured evidence

| Document | Purpose |
|----------|---------|
| [../async-findings/README.md](../async-findings/README.md) | The famous-OSS probe hunt of 2026-11-28: 104 probe builds over widely used Java libraries, the results index and one report per signal, which the issues from #1576 on cite. The probes are outside the reactor and CI and pin the library versions their reports name; the isolated regression builds under `regressions/` run in `findings-regressions.yml` |
| [analysis/async-findings-usefulness.md](analysis/async-findings-usefulness.md) | What `@AsyncTest` adds over a plain threaded test: each corpus-eval async-findings defect under one thread, a hand-written threaded test, `@AsyncTest` defaults with and without the agent, and its pinned settings, and whether the seed a failing round prints replays it under a controlled schedule (#1943), generated by `async-findings/usefulness-compare.sh` (#1936) |
| [analysis/async-findings-attribution.md](analysis/async-findings-attribution.md) | How each pinned async-findings defect is caught (detector, ready-made check, the author's assertion, an exception, or a recorded miss), declared by a `// caught-by` line in each test and counted by `AsyncFindingsAttributionTest` (#1937) |
| [analysis/async-findings-precision.md](analysis/async-findings-precision.md) | How often a `VERDICT` or `FACT` report on the async-findings probes was right: one row per report with the issue that fixed each wrong one, rerun on the current build, summary derived by `AsyncFindingsPrecisionTableTest` (#1942) |
| [analysis/agent-feed-audit.md](analysis/agent-feed-audit.md) | Which agent-fed detector already reports five recording-only bug classes on unmodified code (none fully does), measured and pinned by `AgentFeedOverlapAuditTest`, and the seam for each port |
| [analysis/detector-accuracy-eval.md](analysis/detector-accuracy-eval.md) | Measured detector behavior on buggy code vs its synchronized twin, enforced by `DetectorAccuracyEvalTest` |
| [analysis/corpus-eval.md](analysis/corpus-eval.md) | Measured detector behavior on 139 subjects with a documented thread-safety contract, with the exposure denominator every rate is over, produced by the standalone `corpus-eval` module and its own `corpus.yml` workflow |
| [analysis/corpus-eval-future-improvements.md](analysis/corpus-eval-future-improvements.md) | What the corpus eval does not gate yet, found by the 2026-09-07 sweep: severity is unpinned on a firing row, five gates have no failing-direction test, the module README's own counts are unchecked, and a refusal is reviewed by nothing |
| [analysis/regression-sweep.md](analysis/regression-sweep.md) | What the downstream sweep is, the failure each of its rules prevents, and the result of the latest run: three unrelated consuming projects run against the artifact on Maven Central |
| [analysis/vibe-architecture-scorecard.md](analysis/vibe-architecture-scorecard.md) | Self-audit against the *Vibe Architecture* health scorecard (2026-08-15): 42 to 56 of 66, what each gate enforces, and the deferred decisions |

### History and troubleshooting

| Document | Purpose |
|----------|---------|
| [analysis/refactoring-history.md](analysis/refactoring-history.md) | The v1.2.0 refactor — what was broken up and why |
| [analysis/comparison.md](analysis/comparison.md) | How async-test differs from JUnit, stress tests, ThreadSanitizer |
| [analysis/codecov-troubleshooting.md](analysis/codecov-troubleshooting.md) | Coverage-upload troubleshooting |

> **Routing is enforced, and it is not transitive.** `DocsIndexCoverageTest` fails the build when a
> document under `docs/` is not linked from this index, or when any relative link in the doc set
> points at a file that does not exist. The link must come from this file directly, which is why a
> new document needs a row here and not only a mention in a neighbouring doc, and why there are no
> per-directory indexes to drift out of step with this one.
>
> The only document exempt is `docs/README.md`, a redirect stub that points back here.

> **Removed docs.** `docs/CLAUDE.md` held the module layout, build commands and inlined architecture
> notes; the orientation half moved to the repository-root [CLAUDE.md](../CLAUDE.md) and the rest
> into the `architecture/` topic files that already owned those subjects. `docs/README.md` was a
> 2461-line duplicate of the project README and is now a stub. `DISTRIBUTION_SETUP.md`,
> `DISTRIBUTION_COMPLETE.md`, `SUMMARY.md` and `PRE_RELEASE_CHECKLIST.md` went in an earlier
> consolidation — use `RELEASE.md` and `DISTRIBUTION.md` instead.
