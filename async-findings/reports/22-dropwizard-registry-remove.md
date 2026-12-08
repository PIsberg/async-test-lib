# Dropwizard Metrics 4.2.40: `MetricRegistry.counter(name)` throws "already used for a different type of metric" while the name is being removed

**Verdict:** confirmed defect (**[P3]**, low severity: `counter(name)` racing `remove(name)` throws false type-mismatch `IllegalArgumentException`). The get-or-create methods (`counter`, `meter`, `histogram`, `timer`, `gauge`) throw `IllegalArgumentException: <name> is already used for a different type of metric` when another thread removes the same name at the wrong moment, although only one metric type is ever registered under it. With the agent: 3 of 3 runs failed (3 to 5 exceptions each). Without it: 2 of 9 runs failed. A retry-loop fix passed 5 of 5 with the agent and 6 of 6 without. This is the second Dropwizard finding after [08-dropwizard-metrics.md](08-dropwizard-metrics.md). Reported upstream on 2026-12-07 (see Upstream below).

## How @AsyncTest was used

Probe: `async-findings/probes/metrics/RegistryRemoveRaceProbeTest`. The no-agent copy is in `probes/metrics-noagent/`.

- One `MetricRegistry` per test. Body: pick a name `c0`..`c3`; one time in three call `registry.remove(name)`, otherwise `registry.counter(name).inc()`. Only counters are ever created.
- `@AfterEach`: no call threw, with the first stack trace of each exception printed.
- `@AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)`, agent `...;includes=com.example;com.codahale.metrics`, async-test-lib from main `146fb6060`.

## Output

```
RegistryRemoveRaceProbeTest.tearDown:29 counter()/remove() calls that threw ==> expected: <0> but was: <3>
PROBE-EXC java.lang.IllegalArgumentException: c3 is already used for a different type of metric
  at com.codahale.metrics.MetricRegistry.getOrAdd(MetricRegistry.java:529)
  at com.codahale.metrics.MetricRegistry.counter(MetricRegistry.java:192)
```

With the agent the counts were 3, 4 and 5. Without it, 2 of 9 runs failed (`but was: <1>`, `but was: <2>`, the same message).

## Analysis

`MetricRegistry.getOrAdd` (4.2.40 sources, lines 515-530):

```java
final Metric metric = metrics.get(name);
if (builder.isInstance(metric)) {
    return (T) metric;
} else if (metric == null) {
    try {
        return register(name, builder.newMetric());
    } catch (IllegalArgumentException e) {        // another thread registered it first
        final Metric added = metrics.get(name);
        if (builder.isInstance(added)) {
            return (T) added;
        }
    }
}
throw new IllegalArgumentException(name + " is already used for a different type of metric");
```

Thread A sees no metric and calls `register`. Thread B registers the name first, so A's `register` throws. Then thread C removes the name. A's re-read returns `null`, `isInstance(null)` is false, and A falls through to the type-clash exception. The registry never held a metric of another type. The message sends the reader looking for a naming collision that does not exist. Applications that remove and re-create metrics are exposed: per-tenant or per-connection metrics removed when the entity goes away, and reporters that reset metrics.

## Fix

**Candidate, verified:** loop until the name holds a metric of the right type, or one of a different type:

```java
while (true) {
    final Metric metric = metrics.get(name);
    if (builder.isInstance(metric)) {
        return (T) metric;
    }
    if (metric != null) {
        throw new IllegalArgumentException(name + " is already used for a different type of metric");
    }
    try {
        return register(name, builder.newMetric());
    } catch (IllegalArgumentException e) {
        // lost a registration race, or the name was removed again: look again
    }
}
```

- Verified with a shadowing `com.codahale.metrics.MetricRegistry` in `probes/metrics-fix/` (5 of 5 with the agent) and `probes/metrics-fix-noagent/` (6 of 6 without). The originals failed 3 of 3 with the agent and 2 of 9 without.
- `register` also throws `IllegalArgumentException` for a `MetricSet` or a null name. `getOrAdd` never passes either, so the loop does not swallow a real error. The loop ends as soon as the race stops recurring.
- A tighter upstream fix: `metrics.computeIfAbsent(name, n -> builder.newMetric())`, with the listener notification moved after it.

## The rest of this iteration

- **Logback 1.6.8, reconfigured live** (`probes/logback-reconfig/LogbackResetProbeTest`): one thread at a time does `ctx.reset()` and installs a new appender, as Spring Boot and JMX reconfiguration do. The other threads log and call `getLogger`. Logging never threw, `getLogger(name)` kept one instance per name, and afterwards exactly one appender was attached and received one event once. Clean. AtomicityValidator (PROMPT) on `Logger.effectiveLevelInt`, `COWArrayList.ourCopy` and the `Logger.additive` flag, not investigated.
- **Commons Configuration 2.15.1 `FileBasedConfigurationBuilder`**: `getConfiguration()` racing `resetResult()`. It never threw and always returned the file's content. Clean. (The `getList` defect in [11](11-commons-configuration2.md) is a different class.)

## Upstream

Reported upstream on 2026-12-07 as [dropwizard/metrics#5500](https://github.com/dropwizard/metrics/issues/5500), see [the upstream reports list](../upstream-reports.md).
