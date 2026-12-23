# Prometheus client_java 1.10.0: `inc()` racing `clear()` throws NullPointerException or loses every later increment

**Verdict:** confirmed defect (**[P1]**: `NullPointerException` crash + silent permanent loss of all subsequent increments). Two failures come from one race, both reproduced without the agent:

1. `Counter.inc()` (and every unlabelled metric's update) throws `NullPointerException: ... the return value of "Counter.getNoLabels()" is null`.
2. Worse and silent: after the race the metric caches a data point that `clear()` already removed. Every later `inc()` goes to that detached point, and `collect()` never shows it.

A fix that orders `clear()` against the cache fill passed 5 of 5 runs with the agent and 5 of 5 without, with no NPE. Not submitted upstream. I did not search the project's issues.

## How @AsyncTest was used

1. `PrometheusCounterHistogramProbeTest` (`probes/prometheus/`) checked that labelled counter increments and histogram observations are all counted, with scrapes during recording. It passed, and AtomicityValidator (PROMPT) reported one field:

   ```
   [AsyncTest] AtomicityValidator trust=PROMPT
     - io.prometheus.metrics.core.metrics.StatefulMetric.noLabels: mixed read/write compound access across 6 threads
     - io.prometheus.metrics.core.metrics.StatefulMetric.noLabels: state changed between check/use windows on 6 threads
   ```

2. That field is a lazily filled cache, and `clear()` resets it. So `PrometheusClearRaceProbeTest` targets the interaction: an unlabelled `Counter`, and a body that calls `clear()` one time in eight and `inc()` otherwise. `@AfterEach`: once quiescent, one more `inc()` must raise `collect()` by exactly 1.
   - `@AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)`, agent `fields=true;collections=true;includes=com.example;io.prometheus`, async-test-lib from main `1b9c0134f`.
3. `PrometheusClearRacePlainTest` (`probes/prometheus-noagent/`) is plain JUnit with no agent. Over 2000 attempts, 4 threads meet at a barrier: one calls `clear()` 50 times, three call `inc()` 50 times. Then the same one-more-`inc()` check runs.

## Output

With the agent, failing 3 of 3 runs:

```
Caused by: java.lang.NullPointerException: Cannot invoke "io.prometheus.metrics.core.metrics.Counter$DataPoint.inc(long)"
because the return value of "io.prometheus.metrics.core.metrics.Counter.getNoLabels()" is null
```

Without the agent, every one of 3 runs printed the same NPE from the racing threads (`Exception in thread "Thread-444" java.lang.NullPointerException: ... getNoLabels() is null`). 1 of the 3 runs also failed the visibility check:

```
counters (of 2000) where a later inc() was lost ==> expected: <0> but was: <1>
```

## Analysis

`StatefulMetric.java` (1.10.0 sources):

```java
@Nullable private volatile T noLabels;            // "Shortcut for data.get(Collections.emptyList())"

public void clear() {
  data.clear();
  noLabels = null;
}

protected T getNoLabels() {
  if (noLabels == null) {
    noLabels = (T) labelValues();                  // creates the point in data, then caches it
  }
  return noLabels;                                 // second read of the volatile
}
```

- **NPE:** `getNoLabels` reads `noLabels` twice. A `clear()` between the write and the `return` makes it return `null`, and `Counter.inc()` dereferences that.
- **Lost increments:** thread A finds `noLabels == null` and `labelValues()` creates point X in `data`. Thread B's `clear()` then empties `data` and nulls `noLabels`. A then stores X into `noLabels`. From then on every `inc()` hits X, which is no longer in `data`. `collect()` sees an empty map and builds a fresh zero point, so the counter reads 0 however often it is incremented, until the next `clear()`.

`clear()` is public and documented for resetting a metric. Any application that resets a metric while other threads record into it is exposed: a test fixture between cases, or a periodic reset of a gauge-style counter.

## Fix

**Candidate, verified:** read the field once, and make the cache fill and `clear()` exclude each other:

```java
public void clear() {
  synchronized (this) {
    data.clear();
    noLabels = null;
  }
}

protected T getNoLabels() {
  T result = noLabels;                    // one read on the fast path
  if (result == null) {
    synchronized (this) {
      result = noLabels;
      if (result == null) {
        result = (T) labelValues();
        noLabels = result;
      }
    }
  }
  return result;
}
```

The fast path stays lock-free. An `inc()` racing a `clear()` can still land on the point that is being cleared, which is the expected meaning of "concurrent with a reset". It can no longer leave a detached point cached, and it can no longer return `null`.

- Verified with shadowing copies of `StatefulMetric` in `probes/prometheus-fix/` (agent) and `probes/prometheus-fix-noagent/`: 5 of 5 passes each, and 0 `NullPointerException` lines in the no-agent logs. The originals failed 3 of 3 with the agent and showed the NPE in 3 of 3 without it.
- The shadow drops the `@StableApi` and `@Nullable` annotations because their jars are not on the probe's classpath. Behaviour is unchanged.
- Labelled metrics (`labelValues(...)` on a `ConcurrentHashMap`) were not probed against `clear()`. They may keep a reference to a cleared point the same way when a caller caches the returned data point. Not tested.

## Upstream

Reported upstream on 2026-12-07 as [prometheus/client_java#2751](https://github.com/prometheus/client_java/issues/2751), see [the upstream reports list](../upstream-reports.md). The search that day found #971 (closed by #972), which fixed the single-threaded case of the same field.
