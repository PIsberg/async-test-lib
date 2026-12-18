# Load tests

A standalone Gradle build that measures what the library costs the suite it runs inside. It
resolves `async-test-lib` from `mavenLocal()` rather than the reactor, so it measures a published
artefact, and it can point at any released version for a comparison.

```bash
./gradlew publishToMavenLocal                     # from the repo root, first
./gradlew -p load-tests test                      # throughput + memory stress
./gradlew -p load-tests jmh                       # microbenchmarks (~20 min)

./gradlew -p load-tests test -PasyncTestVersion=1.6.0    # compare against a release
./gradlew -p load-tests test -PloadTestFast=true         # CI subset
./gradlew -p load-tests jmh -PjmhIncludes=DetectorLifecycleBenchmark   # one class while iterating
./gradlew -p load-tests jmh -PjmhIncludes=DetectorLifecycleBenchmark,AsyncTestBenchmark   # several, joined into one A|B pattern
```

Results land in `results/<version>/` (`jmh.json`, `throughput.csv`, `memory.csv`, `env.txt`) and
the plots in `results/_plots/` are regenerated from them by `tools/`.

## What each benchmark measures, and what it cannot

**`AsyncTestBenchmark`** runs a whole `@AsyncTest` end to end through `EngineTestKit`. That is the
number a user feels, and it is the right shape for tracking release over release.

It is the wrong instrument for detector cost. Turning all 127 detectors on moves its total by about
1.5% (188.9 ms vs 186.1 ms at 2 threads, measured on 1.7.0), which is inside the run-to-run spread:
a detector that got ten times slower would not show up. If you are changing a detector, do not
conclude anything from these numbers.

**`DetectorLifecycleBenchmark`** isolates the two costs that scale with the detector set, both paid
once per `@AsyncTest` method:

| Benchmark | What it covers |
|---|---|
| `contextConstruction_allDetectors` | building the full 127-detector registry |
| `contextConstruction_noDetectors` | the same construction with every detector off — the floor |
| `analyzeSweep_allDetectors` | the end-of-run sweep asking every detector "did you see anything?" |
| `engineHarnessOnly` | a plain `@Test` through the same `EngineTestKit` path, so the harness cost `AsyncTestBenchmark` includes is a measured number rather than an assumption |

The construction pair is the useful reading, not either number alone. Against 1.7.0-RC5,
all-detectors measured 594 µs ± 82 and the no-detector floor 567 µs ± 114. Those overlap, so the
honest conclusion is that building 127 detectors is *not measurable* at this resolution, not that
it costs 27 µs — quoting the difference of two overlapping intervals is the same mistake this file
warns about two paragraphs up.

Most of that floor is fixed setup, and it has been attributed. A tighter loop outside JMH
(200 iterations, warmed) splits construction as: 961 µs with every detector off, 1766 µs with all
127 on, and **331 µs for `ServiceLoader` discovery of the `DetectorFactory` services alone** — all
127 provider classes re-resolved on every `AsyncTestContext` construction, i.e. once per
`@AsyncTest` method, to produce a list that cannot change while the JVM runs.

That is a third of the no-detector floor and it is deliberately **not** fixed here. Caching it
means sharing `DetectorFactory` instances across tests instead of building fresh ones per test,
which changes observable semantics of a published extension point — and
[roadmap-v2.md](../docs/analysis/roadmap-v2.md) Train 3 already has the dual-registry question
open over that same code. 331 µs against the 170 ms below is not worth pre-empting that decision.

`analyzeSweep_allDetectors` is why this class exists. It first measured **170 ms** per sweep, and
attributing that detector by detector put 99.2% of a 290 ms profile in `UncommittedChangesDetector` (since removed)
alone, which forked `git status` on every call. With the subprocess cached per JVM the same
benchmark on the same machine measures **32.5 µs ± 6.6** — the one number in this file where before
and after are separated by four orders of magnitude rather than by measurement noise.
`UncommittedChangesDetectorTest` pins the at-most-once contract.

The construction numbers moved between those two runs as well (399 µs and 269 µs the second time),
but their error bars are ±523 and ±25, the machine was under different load, and nothing in the
change touches construction. Do not read that as an improvement.

Meanwhile the stored 1.7.0 `AsyncTestBenchmark` result moves 2.8 ms between no detectors and all
127 — on the same OS and JDK, and far less than the sweep above would predict. Whatever explains
the difference, the end-to-end benchmark did not surface a cost this large, and that is the case
for keeping both benchmarks rather than either alone.

### Numbers today (2026-12-04)

The numbers above are from the 1.7.0 era and are kept for the history. They no longer describe the
library. Measured on 2026-12-04, JDK 25.0.5, Windows 11, 16 CPUs, the same benchmark settings, in
µs per operation:

| Benchmark | 1.15.0 era (before #1682) | after #1682 |
|---|---|---|
| `contextConstruction_noDetectors` | 13,967 ± 1,558 | 150 ± 42 |
| `contextConstruction_allDetectors` | 29,204 ± 2,860 | 14,168 ± 1,123 |
| `analyzeSweep_allDetectors` | 14,210 ± 1,314 | 12,986 ± 908 |

Almost all of this is thread dumps. A thread dump here means the JVM writes every thread's state
to a temp file and the library reads it back: about 3 ms with 20 threads, 6 ms with 200, and more
inside JMH. It is the only way to see a deadlock between virtual threads.

- Before #1682, `DeadlockDetector` took one dump before every run, even with every other detector
  off. That was the whole 14 ms floor. It now notes a thread id instead and takes no dump there.
- Before #1830, `StaticInitDeadlockDetector` also took one dump when it was built, and a run's
  sweep took two (one per detector). A sampling profile of the warmed loop put 70% of construction
  and 76% of the sweep in that dump. It now notes a thread id too, and one sweep shares one dump.

Measured for #1830 on 2026-12-12, JDK 25.0.5, Windows 11, back to back on one machine, in µs per
operation:

| Benchmark | before #1830 | after #1830 |
|---|---|---|
| `contextConstruction_allDetectors` | 3,832 ± 1,915 | 522 ± 343 |
| `analyzeSweep_allDetectors` | 3,425 ± 1,273 | 3,974 ± 473 |

The sweep did not move, and cannot here: the benchmark analyses one warm context again and again,
and `StaticInitDeadlockDetector` caches its live sample after the first pass, so every later pass
reads only `DeadlockDetector`'s dump, before and after. A real run analyses each context once and
saves one dump there; `DeadlockDetectorTest` and `AnalysisSweepThreadDumpTest` pin that by count.

## Reading a comparison

Compare like for like: same machine, same JDK, back to back. `results/<version>/env.txt` records
what a stored run was measured on, and a comparison against a run from different hardware is not a
comparison. JMH's `scoreError` is part of the result — `engineHarnessOnly` above measured
463 µs ± 673 µs, which says "small" and nothing more precise than that.

## The performance contract, in two halves

The book this repository follows (*Vibe Architecture*, ch17b) asks for a performance contract with
an inner-loop half and a ring half, and the two are deliberately different instruments:

- **Inner loop, asserted:** `RunnerAllocationBudgetTest` (in `async-test-lib`, e2e tier, so every
  CI leg) fails when one all-detector `@AsyncTest` run allocates more than 80,000 bytes per body
  execution. That ceiling is 3.0x the 25,985 to 26,599 bytes measured on 2026-08-15 by watching
  the test fail with a 1-byte ceiling; allocation is what the runner and detectors control and it
  is stable across machines, which is why it can gate where wall-clock cannot. An empty body
  cannot see a record path, so the same test also runs a body that records through the common
  ones and fails when that costs more than 25,000 bytes per execution beyond the empty body
  (1.37x the highest of 10,897 to 18,203 measured on JDK 21, 24 and 26, #752, #812), close
  enough that a 16-byte object per access turns it red. A third body also gives an object back
  to a pool 16 times and fails above 120,000 bytes per execution beyond the recording body (1.13x
  the highest of 77,628 to 105,981 measured on JDK 21, 25 and 27, #2141).
- **Nightly ring, compared:** `load-tests.yml` runs this fast sweep every night at 04:00 UTC and
  `tools/compare-baseline.sh` joins the fresh `throughput.csv` / `memory.csv` rows with the newest
  committed `results/<version>/` set, printing a `::warning::` above 1.5x (median ms) or 2.0x
  (all-detector KB). Warn-only, because the paragraph above is true: baselines are recorded on
  whichever machine cut the release. The first comparison, 1.7.0 against 1.6.0, already sat at
  1.6x on the small rows, which is the kind of number the ring exists to make visible and a
  human exists to interpret.
