# Mutation testing, fuzzing and benchmarking

Part of the [Quality Gates guide](../QUALITY_GATES.md).

## Mutation testing

PITest gates the mutation score at **>= 76%**. Measured **81%** (9019 mutations, 7272
killed) on 2026-09-06 by run 34017000749 - the first CI run of this job ever to complete.
Every attempt before it died in the coverage phase, so the 77.5% previously quoted here was a
local measurement rather than the gate's own; see #479. The margin absorbs run-to-run
`TIMED_OUT` jitter. 1.13.0 dropped it to 74% (run 37846845047): it deleted about 1,150 mutants
that tests almost always killed, which left the hooks the agent weaves into user code, never called
by this module's tests, a larger share. Three tests now call those hooks directly and compare each
with the JDK call it replaces (`AsyncTestConfigBuilderFluencyTest`, `AgentStageHooksMatchTheJdkTest`,
`TelemetryRegistryHooksMatchTheJdkTest`); a new hook belongs in the matching table. With all three
the gate measured 79% (9645 of 12216 killed, 695 with no coverage, run 37872957654, 2026-10-09).
The next complete run, 52266684513 of 2026-12-28, measured 75% (23012 of 30494 killed, 1756 with no coverage), below the
threshold: every hook takes a step of a controlled round, and removing `ControlledSchedule.point()` from one failed no test
of this module. `EveryHookTakesAStepTest` and `TelemetryRegistryHooksMatchTheJdkTest` call each hook in a round now, and
fail for one that takes no step. With them the gate measured 78% (23855 of 30530 detected, 1578 with no coverage, run
52300307458, 2026-12-28).
It is never bound to `verify`; `mutation.yml` runs it weekly
(Sundays 02:00 UTC) and on demand from the Actions tab, and that run fails below the threshold.
Until 2026-08-15 nothing in CI ran it at all, while `CONTRIBUTING.md` said it ran on a schedule.

That run is eight jobs and one that judges (#2315). One job over all the classes was cut off at its 300 minutes from
2026-11-15 on, and a run that is cut off computes no score; GitHub ends any job on its runners after 360. Each shard
mutates a part of the classes with all the tests, so its verdicts are those of a full run. PIT sends every test class to
its coverage pass however few classes it mutates, so each shard pays for that pass. `.github/scripts/mutation_shards.py`
computes the parts from the sources, adds the eight `mutations.xml` up, prints the classes with the most undetected
mutants, and judges the sum against `pit.mutationThreshold` in `async-test-lib/pom.xml`. A shard without a report fails
the run, whatever the others score. `MutationShardsTest` pins that wiring in the default `mvn test`. The check of the
concurrency tests (below their floors in `.github/concurrency-kill-floors.txt`, see [test-suite.md](test-suite.md)) is a
job of its own beside them, and takes about 5 minutes.

The score covers `async-test-lib` only: `mutation.yml` runs `-pl async-test-lib`. The corpus eval's
gate logic (`CorpusGates`, `DetectorCoverage`, `PairEvidence`, `SilentRowPremise`,
`AgentRowPremise`) is not in it, by decision (#672): it lives in `corpus-eval`'s test sources, where
PIT has nothing to mutate, and is covered instead by the enumerated both-direction cases in
`CorpusGatesTest`. The reasoning is in
[corpus-eval-future-improvements.md](../analysis/corpus-eval-future-improvements.md).

```bash
mvn org.pitest:pitest-maven:mutationCoverage                 # full run, more than 5 h on a 4-core runner
mvn org.pitest:pitest-maven:mutationCoverage -DtargetClasses=se.deversity.asynctest.diagnostics.Shared* -Dpit.mutationThreshold=0
```

Quirks: `parseSurefireArgLine=false` is required because JaCoCo's late-bound `@{argLine}` crashes
pitest, so the needed JVM flags are duplicated in the plugin's `jvmArgs`. `parseSurefireConfig=false`
(2026-08-31) keeps pitest from inheriting surefire's local `excludedGroups=e2e`: before it, a
developer's full run silently scored the fast tier only (74%) while the CI job — where the e2e
profile clears the exclusion — scored the whole suite (77.5%), so the same command measured two
different things. Reports are non-timestamped, so each run overwrites `target/pit-reports/`.

Allocation budgets are not measured under pitest. Its coverage pass runs every test class in one
JVM, where other classes' type profiles change what the JIT can prove about a measured path, and a
record-path budget in `SharedStatefulCryptoDetectorTest` failed there on 2026-10-04 while passing
in its own JVM and in a scoped pitest run, so that week computed no score (#951). The plugin's
`jvmArgs` set `-Dasynctest.mutationRun=true`, and every test that reads a thread allocation counter
calls `AllocationBudgets.assumeMeasurable()` first, which skips it there. Surefire still measures
each budget in a JVM of its own. The used heap is not measured there either, since it holds what every other class
left: `SwapPublicationWindowTest` failed on it on 2026-12-27 (#2311). `AllocationBudgetUnderMutationTest` requires
both the property and the call, so a new test of either kind cannot reintroduce the failure. `SharedJvmGuard`
([one JVM or many](test-suite.md)) compares nothing when the property is set, for the same reason.

That one JVM also keeps the threads that earlier classes deadlocked on purpose. From 2026-11-29 to 2026-12-27 no weekly
run computed a score, because a test took their deadlock for its own (#2311). A test that asks about deadlocks builds
a `DeadlockDetector` first and asks that, which leaves out what was there before. To check that the coverage pass is
green without the two hours of mutants, add `-Dpit.dryRun=true` (plain `-DdryRun` is ignored); it takes about 20 minutes on a desktop.
A green pass still ends in `Mutation score of 0 is below threshold`; a red one says which tests `did not pass without mutation`.

Surviving mutants are dominated by diagnostic output and timing-heuristic detectors — killing them
would require flaky timing-forced tests, so they are deliberately tolerated. Mutation analysis has
caught real wiring bugs: see the excludes-branch gap in
[configuration-resolution.md](../architecture/configuration-resolution.md) and the deadlock baselining
below.

### JVM-global vs instance state

Detectors that query JVM-wide facilities (`ThreadMXBean`, thread dumps) must baseline pre-existing
state at construction so they only report what the monitored test caused. `DeadlockDetector.analyze()`
excludes thread ids already deadlocked when the detector was created — otherwise leaked deadlocked
threads from earlier tests in a shared JVM cause false positives. Found by mutation testing. Its
static `hasDeadlock()` stays JVM-wide by design.

## Fuzzing

`async-test-lib/src/fuzz/java/se/deversity/asynctest/fuzz/` holds standalone Jazzer harnesses,
excluded from pitest. They exercise parsing and config surfaces rather than the concurrency engine.
`fuzzing.yml` runs them every Monday against the Jazzer CLI.

That schedule first fuzzed anything on 2026-08-10. Every scheduled run from at least 2026-06-29
until then failed without executing the harness, behind three stacked defects, each hidden by the
one in front of it:

1. harden-runner's egress allowlist omitted `release-assets.githubusercontent.com`, the host GitHub
   serves release assets from, so the Jazzer download died on `curl: (7) Failed to connect`.
2. `tar -xzf jazzer_linux.tar.gz jazzer` extracted only the launcher. That binary is a thin driver
   that loads `jazzer_standalone.jar` from its own directory, so it aborted at startup.
3. `-artifact_prefix` accepts only a directory that already exists. libFuzzer will not create one,
   and aborts with `The required directory "fuzzing-findings/" does not exist`.

What let all three survive was `continue-on-error: true` on the fuzz step. It was meant to keep a
fuzzing *finding* from failing the build, but it also swallowed Jazzer failing to *start*. That
blanket tolerance is gone. Jazzer's exit code is still ignored, but the step now requires
libFuzzer's `INITED` line in the log, which appears only after the target class has loaded and the
initial corpus has run. A finding stays an artifact; a toolchain or classpath failure is a red job.
The assertion caught defects 2 and 3 on its first two runs.

The CLI archive is checked against a SHA-256 recorded in the workflow before anything in it runs
([#867](https://github.com/PIsberg/async-test-lib/issues/867)): a release asset can be replaced
behind an unchanged URL, and this binary executes against the library's classes. Bumping the CLI
version means recording the new archive's hash in the same edit. `WorkflowDownloadIntegrityTest`
fails any workflow step that downloads a release asset without `sha256sum -c`.

The first genuine run executed 7,382,051 inputs in 121 s (61,008 exec/s), grew coverage from 29 to
699 features, and found no defect in `AsyncTestConfig.Builder`. It instruments the config surface
itself — `AsyncTestConfig`, `AsyncTestConfig$Builder`, `FailOn`, `DetectorType` — not merely the
harness.

They sit in `src/fuzz/java` rather than `src/test/java` for one reason: OpenSSF Scorecard's fuzzing
check discards every path containing `/src/test/` before it scans for the
`com.code_intelligence.jazzer.api.FuzzedDataProvider` import, so a harness kept under the test root
is invisible to it and the repo scores 0 on Fuzzing however much fuzzing actually happens. The
filter is in Scorecard's `checks/fileparser/listing.go`, in `isTestdataFile`.

The directory is wired in as an extra test-source root twice, once per build, and the two must stay
in agreement: `build-helper-maven-plugin`'s `add-fuzz-test-source` execution in
`async-test-lib/pom.xml`, and the `sourceSets` block in the root `build.gradle.kts`. Both compile
the harnesses into the ordinary test output, so the Jazzer classpath stays
`async-test-lib/target/test-classes`.

## Benchmarking

Opt-in invocation timing with baseline regression classification (STABLE / REGRESSION /
IMPROVEMENT), gated by the `enableBenchmarking` flag.

`benchmark/BenchmarkRecorder` times every round — its hot path is allocation-free, no autoboxing,
lock-free in the common case — and persists baselines compared by `BenchmarkComparator`. The
`[BENCHMARK]` log lines and the `benchmark.invocation.times` metric are consumed by dashboards;
never rename or remove them without flagging the dashboard change. Full guide:
[BENCHMARKING.md](../BENCHMARKING.md).
