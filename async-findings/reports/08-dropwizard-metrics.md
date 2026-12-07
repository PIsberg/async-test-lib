# Dropwizard Metrics 4.2.40: ExponentiallyDecayingReservoir overfills its bound

**Verdict:** confirmed defect (**[P3]**: bounded cold-start capacity overshoot, no crash or lost count). A reservoir built to hold 4 samples held 6 under concurrent updates, without the agent as well as with it. The detector's finding is correct about the pattern. A candidate fix passed five runs with the agent. Reported upstream on 2026-12-07 (see Upstream below).

## How @AsyncTest was used

Probes: `async-findings/probes/metrics/` (counters and reservoir bound) and `probes/metrics-noagent/` (the same bound test with no `-javaagent`).

1. `DropwizardMetricsProbeTest`: one `MetricRegistry` with a counter, a meter and a histogram, all updated by every body. `@AfterEach` checks each count equals the number of updates.
   - `@AsyncTest(threads = 6, invocations = 300, detectAll = true)`. Passed: all counts matched.
2. `ReservoirBoundProbeTest`: `new Histogram(new ExponentiallyDecayingReservoir(4, 0.015))`. Each body calls `histogram.update(n)`. `@AfterEach` asserts that the snapshot holds at most 4 samples.
   - Same annotation. This is the probe that found the overfill.

## Output

From `DropwizardMetricsProbeTest`, the detector reported:

```
NonAtomicConcurrentMapUpdateDetector trust=PROMPT
  finding trust=PROMPT severity=HIGH: Non-atomic 'isEmpty-then-remove' on ConcurrentSkipListMap@1:
  36 time(s) a thread checked the map, another thread wrote to it, then the first put as if its check still held
  ... A bounded map overfills and a one-time seed runs twice. ...
```

From `ReservoirBoundProbeTest`, the assertion failed:

```
org.opentest4j.AssertionFailedError: reservoir holds 6 samples, bound is 4
```

The detector also reported 7 occurrences of the same pattern on that run. The bound failure appeared in the
same run as the detector finding, in every run I recorded with the agent (4 of 4 runs of the original) and in 2 of 3
runs with no agent. The one passing no-agent run is in the log history, so the overfill is a race, not a fixed sequence.

## Analysis

Read from `metrics-core-4.2.40-sources.jar`, `com/codahale/metrics/ExponentiallyDecayingReservoir.java`, `update(long, long)`:

- `values` is a `ConcurrentSkipListMap`. The lock taken for regular updates is the read side of a `ReentrantReadWriteLock`, so
  updates run concurrently with one another.
- The insert chooses its branch with `if (newCount <= size || values.isEmpty())`, then `values.put(priority, sample)`.
  Once the count is past the bound, the `isEmpty` test can send several threads down the unbounded `put` at once.
- The other branch inserts with `putIfAbsent` and then removes exactly one entry. An extra entry added on the first branch is never
  removed later, because each later insert also removes only one. So the excess persists.

The detector's description of the pattern matches this. What it could not know is that the consequence is a size violation,
which only the bound test shows.

## Fix

**Candidate, tested with the agent only:** replace the branch with an unconditional insert followed by a trim to the bound.
A shadowing copy of the class in `probes/metrics-fix/` contains:

```java
count.incrementAndGet();
values.put(priority, sample);
while (values.size() > size) {
    values.pollFirstEntry();
}
```

- Verified: `ReservoirBoundProbeTest` passed 5 of 5 runs with the agent (the original failed 4 of 4).
- Not verified: the same fixed class without the agent, since that run was not done. Not verified: that the reservoir keeps the highest priorities
  as the original intends. `pollFirstEntry` removes the lowest priority, which is the same choice the original makes, but no test checks it.
- Known risk: when two threads trim the same excess they can remove one entry too many, so the reservoir could hold fewer than
  4 samples. The bound test does not check for under-filling.

**Upstream fix:** make the insert and the trim one step, or keep the first branch bounded, and add a test that checks both the bound
and the kept priorities. The bound test in `probes/metrics/` is the starting point. This belongs in Dropwizard's own suite and was not submitted.

**In async-test-lib:** nothing needed. The detector's pattern finding is correct about this code. Its line about the bound is the useful part.

## Upstream

Reported upstream on 2026-12-07 as [dropwizard/metrics#5501](https://github.com/dropwizard/metrics/issues/5501), with a candidate that decides fill-or-replace under a small lock from the samples held, see [the upstream reports list](../upstream-reports.md).
