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

**Thymeleaf 3.1.7, `AttributeDefinitions$AttributeDefinitionRepository` list: a false alarm, cause not found.** `SharedCollectionDetector` reports writes from 2 to 5 threads. In the source, every write after startup is under the write lock of a `ReentrantReadWriteLock`, and reads are under its read lock. The 283 writes come mostly from the constructor, which fills the list with the standard HTML attributes, with no lock, while the engine starts. Three reduced copies did not reproduce the report, each with a broken twin that did report:

1. the same read/write lock pattern, with the lock views stored in fields;
2. Thymeleaf's real `AttributeDefinitions`, created before the run and called from every thread;
3. a list filled with no lock in a constructor, published through a `volatile` flag inside the run, then used under the lock.

So the trigger is somewhere in the full engine. Tracked in #1817.

## Not looked at yet

Pebble (`BodyNode.onlyRenderInheritanceSafeNodes`, `FilterExpression.filter`, lists read at `BodyNode.render:38`), Camel (`DirectProducer.cachedConsumer`, `ChoiceProcessor.notFiltered`, `FilterProcessor.filtered`, `DefaultProducerCache.lastUsedProducer`), Thymeleaf's cached-value fields (`computedContentIsWhitespace`, `computedContentIsInlineable`, `associatedProcessorCount`, `VariableExpression.cachedExpression`), EventBus (now a `NonAtomicConcurrentMapUpdateDetector` finding on a get-then-put, plus lists read at `postSingleEvent:393`), and the FreeMarker `HashMap` above.
