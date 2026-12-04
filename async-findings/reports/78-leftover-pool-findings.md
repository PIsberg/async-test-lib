# Leftover pool and cache findings, first pass (#1755)

**Setup.** The 8 probes #1755 named, rerun on the fixes for #1752, #1753 and #1754 (branch `fix/1754-helper-under-monitor`, installed locally as 1.15.0), then on the #1820 fix (branch `fix/1755-read-after-last-write`), JDK 27, Windows 11. Five probes (Pebble, FreeMarker, Mustache, EventBus, Velocity) still pin 1.14.4 in their `pom.xml`; for this pass their copies were pointed at 1.15.0. One run each.

## Now silent

| Library | Finding in #1755 | Now |
|---|---|---|
| HikariCP 7.1.0 | `PoolEntry.connection` | silent |
| FreeMarker | `TemplateElement.childBuffer`, `BuiltIn.target`, `CachedTemplate.lastChecked` | silent; only a `SharedCollectionDetector` note on a `HashMap` read in `BuiltIn.newBuiltIn` is left |

## Looked at in the source

**Mustache.java 0.9.14, `GuardedBinding.prevWrappers`: a real race, harmless.** The field is `volatile`, so a reader always sees a whole array. The finding is about `createAndGet`, which checks the array and then replaces it in two steps with no lock. Two threads can interleave there, and one can put back an older, shorter array. The next call then misses its wrapper, gets it again through the `synchronized` `getWrapper`, and rebuilds the array. So it fixes itself and only costs time. The finding is accurate at PROMPT level.

**Velocity 2.4.1, `DuckType$Types.cache`: a real race in Velocity, still in 2.5.** Each value of the enum `DuckType.Types` holds a plain `HashMap` that every rendering thread reads and writes with no lock (`set` and `get`, lines 57 to 65). Writing a `HashMap` from two threads at once can lose entries or damage the table. Here a lost entry only means the value is computed again, and the maps hold few classes, so the damage is unlikely to show. Velocity 2.5, the latest release, has the same code. Not yet reported upstream.

**Pebble 4.2.0 and Thymeleaf 3.1.7 lists: false alarms, cause found and fixed in #1820.** Both libraries build a value on one thread and fill a list in it. Then they publish it: Pebble through `ConcurrentHashMap.computeIfAbsent`, Thymeleaf through a `volatile` flag set under a lock. After that, the same thread keeps reading the list while other threads read it too. Every reader comes after every write, so only reads overlap. But the detector only checked whether a reader came after the builder's *latest* use, which was a read, so it counted the earlier writes against the reader. #1820 also checks the latest write. On that branch, Pebble's `BodyNode.render` list reports and Thymeleaf's attribute list report (#1817) are gone.

**Pebble 4.2.0 fields: real races, harmless.** `RootNode.render` sets `BodyNode.onlyRenderInheritanceSafeNodes` to `true` on every render. `FilterExpression.filter` is a plain field filled in on first use. Every rendering thread writes both with no lock, but they all write the same value, so a lost or late write changes nothing.

**Thymeleaf 3.1.7 cached-value fields: accurate, harmless.** `computedContentIsWhitespace`, `computedContentIsInlineable`, `associatedProcessorCount` and `VariableExpression.cachedExpression` are `volatile` caches: a thread computes the value if it is missing and stores it. Two threads can both compute it, but they get the same answer, so the only cost is the extra work.

**Camel 4.23.0, `FilterProcessor.filtered` and `ChoiceProcessor.notFiltered`: a real race in Camel, still in 4.24.0 and on `main`.** These counters back the "filtered" statistics of a `filter` and the "otherwise" count of a `choice`. Every thread routing a message runs `filtered++` or `notFiltered++` on a plain `long`, with no lock, so increments are lost. Measured with plain threads and no agent (`async-findings/probes/camel-counters`): 8 threads sent 400,000 messages that all matched. The counters showed 373,223 to 390,668, so 2.3% to 6.7% of the counts were lost, in each of 9 runs across 4.23.0 and 4.24.0 (16 cores, JDK 27). Routing itself is unaffected; only the statistics are too low. Not yet reported upstream.

**Camel 4.23.0, `DirectProducer.cachedConsumer` and `DefaultProducerCache.lastUsedProducer`: accurate, harmless.** The first is a `volatile` cache that checks a counter before it is reused. The second is a plain one-slot cache of a producer that was already created and started elsewhere. Either way, a thread that misses the cache just looks the value up again.

**EventBus 3.3.1, get-then-put on `SubscriberMethodFinder.METHOD_CACHE`: accurate, harmless.** `findSubscriberMethods` looks the subscriber class up in a `ConcurrentHashMap`, and if it is missing, builds the list of methods and puts it in. Two threads can both build it, but they build equal lists, so one simply replaces the other. With the #1820 fix, the list reads at `postSingleEvent:393` are no longer reported.

**FreeMarker 2.3.35, `BuiltIn.BUILT_INS_BY_NAME`: a false alarm, already tracked in #1616.** The map is filled once by `putBI`, a helper the class's static initializer calls, and only read afterwards. The JVM makes every thread wait for a static initializer to finish, so every reader sees the full map. The agent skips a static initializer's own calls but not those of a helper it calls, which is #1616's first case. Still reported with the #1820 fix.

## Summary

Every finding #1755 listed now has a verdict:

| Finding | Verdict |
|---|---|
| HikariCP `PoolEntry.connection`, FreeMarker fields | fixed by #1752 to #1754 |
| Pebble and Thymeleaf lists | detector false alarm, fixed in #1820 |
| FreeMarker `BUILT_INS_BY_NAME` | detector false alarm, #1616 |
| **Camel filter and choice counters** | **real bug in Camel: 2.3% to 6.7% of counts lost** |
| **Velocity `DuckType` caches** | **real race in Velocity: unlocked `HashMap`** |
| Mustache, Pebble fields, Thymeleaf fields, Camel caches, EventBus | real races, harmless by design |
