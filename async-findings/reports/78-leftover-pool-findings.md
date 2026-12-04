# Leftover pool and cache findings, first pass (#1755)

**Setup.** The 8 probes #1755 named, rerun on the fixes for #1752, #1753 and #1754 (branch `fix/1754-helper-under-monitor`, installed locally as 1.15.0), JDK 27, Windows 11. Five probes (Pebble, FreeMarker, Mustache, EventBus, Velocity) still pin 1.14.4 in their `pom.xml`; for this pass their copies were pointed at 1.15.0. One run each.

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

## Not looked at yet

Camel (`DirectProducer.cachedConsumer`, `ChoiceProcessor.notFiltered`, `FilterProcessor.filtered`, `DefaultProducerCache.lastUsedProducer`), EventBus (now a `NonAtomicConcurrentMapUpdateDetector` finding on a get-then-put, plus lists read at `postSingleEvent:393`), and the FreeMarker `HashMap` above.
