# Apache Commons Configuration 2.15.1: `getList` throws ConcurrentModificationException under the ReadWriteSynchronizer

**Verdict:** confirmed defect (**[P1]**: documented thread-safe `ReadWriteSynchronizer` setup throws `ConcurrentModificationException` on `getList`). A `BaseConfiguration` given a `ReadWriteSynchronizer` (the documented way to make a configuration thread-safe) throws `ConcurrentModificationException` from `getList` while another thread calls `addProperty` on the same key. Without the agent it failed 3 of 3 runs, with 46 to 54 exceptions each. A fix that holds the read lock while the list is copied passed 5 of 5 runs with the agent and 3 of 3 without. Not submitted upstream. I did not check Commons Configuration's Jira for an existing report.

## How @AsyncTest was used

Probe: `async-findings/probes/configuration2/`, class `ConfigurationSynchronizerProbeTest`. The same test with no agent is in `configuration2-noagent/`.

- `config = new BaseConfiguration(); config.setSynchronizer(new ReadWriteSynchronizer());`
- Body: `config.addProperty("key" + k, threadName)` on one of 8 keys, then `config.getList("key" + j)`, then a walk of `config.getKeys()`. An exception from either read is counted, and the first stack trace of each kind is kept.
- `@AfterEach`: no read threw, and the values stored equal the values added.
- `@AsyncTest(threads = 6, invocations = 300, detectAll = true)`, agent `fields=true;collections=true;includes=com.example;org.apache.commons.configuration2`.

## Output

```
[AsyncTest] SharedCollectionDetector trust=PROMPT (a prompt to verify; synchronization the library cannot see may make this correct)
ConfigurationSynchronizerProbeTest.tearDown:38 getList calls that threw ==> expected: <0> but was: <5>

PROBE-EXC getList java.util.ConcurrentModificationException
  at java.base/java.util.ArrayList.forEach(ArrayList.java:1614)
  at se.deversity.asynctest.AgentCollectionHooks.iterableForEach(AgentCollectionHooks.java:382)
  at org.apache.commons.configuration2.AbstractConfiguration.getList(AbstractConfiguration.java:974)
```

Without the agent the counts were 54, 52 and 46 in three runs. The `AgentCollectionHooks` frame is the agent's woven `forEach` and is absent there. The exception comes from the library, not the agent.

SharedCollectionDetector flagged an unsynchronized collection shared across threads. That fits this defect, but the report does not name the `getList` site. The invariant in `@AfterEach` is what pinned it down.

## Analysis

From `commons-configuration2-2.15.1-sources.jar`:

- `AbstractConfiguration.getList(String, List)` (line 963 on) calls `getProperty(key)`, which takes and releases the synchronizer's read lock. It then iterates the returned value with `l.forEach(elem -> list.add(interpolate(elem)))` (line 974) **after the lock is released**.
- `BaseConfiguration.getPropertyInternal` returns `store.get(key)` itself, which is the configuration's internal `ArrayList` for a key that has several values.
- `BaseConfiguration.addPropertyDirect` (lines 57-73) appends to that same internal list under the write lock (`valueList.add(value)`).

So the reader walks the live internal list with no lock held, while a writer modifies it. The synchronizer protects the lookup and not the copy. A caller who followed the thread-safety guide gets a `ConcurrentModificationException`. In the window before that, the copy can also be inconsistent.

## Fix

**Candidate, verified:** hold the read lock across the lookup and the copy. A shadowing copy of `AbstractConfiguration` in `probes/configuration2-fix/` and `configuration2-fix-noagent/` contains:

```java
public List<Object> getList(final String key, final List<?> defaultValue) {
    beginRead(false);
    try {
        return getListUnderRead(key, defaultValue);   // the original body, unchanged
    } finally {
        endRead();
    }
}
```

`ReadWriteSynchronizer` uses a `ReentrantReadWriteLock`, so the nested `getProperty` read lock is reentrant. Results: 5 of 5 passes with the agent and 3 of 3 without it. The originals failed 1 of 1 with the agent and 3 of 3 without. The `getKeys` walk also passed in every fixed run.

- Not verified: other accessors that copy a stored collection after `getProperty` returns, such as `getStringArray` and `getCollection`, very likely have the same window. I did not test them.
- Upstream, a cleaner fix is to have `getProperty` return a snapshot for list values, or to make each `get*` conversion run inside `beginRead`/`endRead`.
