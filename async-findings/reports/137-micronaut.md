# Micronaut 5.3.0: two defects, runtime bean registration corrupts the bean index and @Refreshable builds one target per racing thread

Build: `io.micronaut:micronaut-inject`, `micronaut-context` and `micronaut-runtime` 5.3.0 (latest on Maven Central, lastUpdated 2026-12-04, needs JDK 25 to compile its annotation processor), `micronaut-cache-core` and `micronaut-cache-caffeine` 6.2.0, async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 25.0.5, Windows 11, 16 cores. Probe: [probes/micronaut](../probes/micronaut). Agent: `includes=com.example;io.micronaut`, alone and with `fields=true;collections=true`.

Picked for severity: the dependency-injection container under every Micronaut service; `ApplicationContext.registerSingleton` and the `@Refreshable` scope are the two runtime-mutation paths (plugins, config reload), and a defect there corrupts the container for the life of the process.

## Result

Two confirmed defects, both agent-free (plain `ExecutorService` threads, no async-test-lib on the path), both fixed by a small patch that was run.

| # | Defect | Severity | Patched | Known upstream |
|---|---|---|---|---|
| 1 | `DefaultBeanContext.registerSingleton` (and `registerBeanDefinition`) adds to per-type `ArrayList` index lists in `DefaultBeanDefinitionService` that lookups iterate: readers throw `ConcurrentModificationException`, concurrent registrations throw `ArrayIndexOutOfBoundsException`, and a list left with a null slot makes later lookups throw `NullPointerException` | medium | yes, 0 of 100 rounds | no |
| 2 | `RefreshScope.getOrCreate` is get, create, `putIfAbsent`, close the loser: 16 threads first-touching one `@Refreshable` bean construct 16 targets, run 16 `@PostConstruct` and 15 `@PreDestroy` | low to medium | yes, 1 target | no |

Defect 1, plain threads on the shipped 5.3.0 jar (`PlainTest`, JDK 25, agent off, 100 fresh contexts per row):

| Probe | Setup | Result |
|---|---|---|
| `registerSingleton`, inject=true | 16 threads x 20 named singletons of one type | 100 of 100 rounds threw: 16,345 `ConcurrentModificationException`, 11 `ArrayIndexOutOfBoundsException` |
| `registerSingleton`, inject=false | same | 28 of 100 rounds threw (36 `ArrayIndexOutOfBoundsException`) |
| `registerWhileLookup` | 1 thread registers 100 singletons while 4 threads call `getBeansOfType(String)` and `findBean` | 100 of 100 rounds: a reader threw `ConcurrentModificationException` (19,146 throws) |
| earlier run, same probe | one `findBean` after the race | `NullPointerException` from `DefaultBeanDefinitionService` iterator (`Iterator.next()` returned null): the list stays corrupt |

Cause (read in the 5.3.0 sources, then confirmed by the patch): `DefaultBeanDefinitionService.addBeanDefinition(producer)` calls `resolveTypeIndex(t).add(producer)`; the lists come from `COMPUTE_INDEXES_FN`, which returns `new ArrayList<>(20)`. `beanIndex` is a `ConcurrentHashMap` and `all` is a `CopyOnWriteArrayList` ("The collection should be modified only when new bean definition is added ... so we can use CopyOnWriteArrayList", line 92), but the per-type lists are plain. Patch (`src/patched/.../DefaultBeanDefinitionService.java`): `resolveTypeIndex` creates a `CopyOnWriteArrayList` and `createBeans` copies each index list into one. With `-Ppatched`: 0 of 100 rounds threw in all three rows.

Defect 2 (`PlainTest#refreshableDuplicates`, 16 threads call a method on one `@Refreshable` bean whose constructor counts and sleeps 1 ms, 100 fresh contexts): 100 of 100 rounds built more than one target, 1,500 duplicate targets in total, 17 instances alive at once (1 proxy plus 16 targets; a sequential run builds 2: the proxy subclass and one target). `RefreshScope.getOrCreate` reads `refreshableBeans.get(id)`, calls `creationContext.create()` outside any lock (the comment says this avoids `ConcurrentHashMap.computeIfAbsent` "Recursive update", see #12581), then `putIfAbsent` and closes its own copy if it lost. Each loser has already run the constructor and `@PostConstruct`; `@PreDestroy` runs afterwards. A bean standing for a connection pool or a client opens and closes 15 of them. Patch: a monitor per `BeanIdentifier` around re-check, create and publish. With `-Ppatched`: 2 instances (1 proxy, 1 target), 0 duplicates in 100 rounds. Not tried: two refreshable beans that depend on each other (the per-identifier monitors could then be taken in opposite order).

Clean, with what was exercised: `@Singleton` first creation, 16 threads, 200 fresh contexts: 1 construction each (0 bad rounds). `@Refreshable` calls while another thread publishes `RefreshEvent` in a loop, 8 threads x 500 calls, 100 contexts: no exception (the duplicate construction above is the only anomaly). Context `close()` while 8 threads call `getBean`, 100 rounds: 0 hangs, 0 exceptions other than the expected lifecycle ones. `Environment.addPropertySource` from 16 threads while another thread calls `refresh()`, 100 rounds: 0 lost sources, 0 errors (upstream fixed this family in #14138 and #14140). `@Cacheable` without `atomic = true` runs the method more than once per key under contention (14,742 extra calls over 20 keys x 50 rounds), `atomic = true` 0 extra: documented ("non-atomic" in the javadoc of `Cacheable.atomic`, default false), not a defect.

## Upstream search

`gh search issues --repo micronaut-projects/micronaut-core` on 2026-12-06 for registerSingleton, registerBeanDefinition, "ConcurrentModificationException", getBeansOfType, Refreshable, "refreshable duplicate", "created twice": nothing covers either defect. Related and not the same: #9913 (open, `ConcurrentModificationException` while initializing `DefaultBeanContext`), #11753 (open, race injecting a configuration bean into a `@Refreshable` bean), #12581 and #5469 (closed, "Recursive update" in the refresh scope), #14138, #14140, #14175 (closed, environment property-source races). This is a search, not a proof that no report exists.

Reported upstream on 2026-12-07 as [micronaut-projects/micronaut-core#14678](https://github.com/micronaut-projects/micronaut-core/issues/14678) (defect 1; defect 2 offered there), see [the upstream reports list](../upstream-reports.md).

Also reported upstream on 2026-12-07 as [micronaut-projects/micronaut-core#14680](https://github.com/micronaut-projects/micronaut-core/issues/14680) (defect 2), with an asserting `@AsyncTest` and a candidate diff, see [the upstream reports list](../upstream-reports.md).

## async-test-lib

`RegisterTest` (defect 1): 8 workers, 30 rounds, each registers a named singleton and calls `getBeansOfType`, exceptions counted; `detectAll = true`. `RefreshableTest` (defect 2): 16 workers, 1 round, first touch of one refreshable bean. Counts are from the shipped jars.

| Test | Agent | Result | Reported |
|---|---|---|---|
| `RegisterTest` | off | 208 ok, 32 `ConcurrentModificationException` | nothing |
| `RegisterTest` | default | 170 ok, 70 exceptions | `AtomicityValidator` PROMPT on `AbstractBeanResolutionContext.currentQualifier` (a per-call object, the #1871 shape); the ArrayList race is not reported |
| `RegisterTest` | `fields=true;collections=true` | 214 ok, 26 exceptions | `SharedCollectionDetector` PROMPT: six lines reading `java.util.ArrayList (ArrayList): write operations from 8 threads (writes: 240)`, one per list, identical text, no owner class or field; `NonAtomicConcurrentMapUpdateDetector` PROMPT on `ConcurrentHashMap@1` |
| `RegisterTest` | `fields=true;collections=true`, `-Ppatched` | 240 ok, 0 exceptions | `NonAtomicConcurrentMapUpdateDetector` PROMPT only (the lists are gone from the report) |
| `RefreshableTest` | off | 17 constructed, 16 `@PostConstruct`, 15 `@PreDestroy` | nothing |
| `RefreshableTest` | default | same counts | `AtomicityValidator` PROMPT on `currentQualifier` (#1871 shape); duplicate construction not reported |
| `RefreshableTest` | `fields=true;collections=true` | same counts | `AtomicityValidator` and `NonAtomicConcurrentMapUpdateDetector` PROMPT, the latter as "size-then-put on ConcurrentHashMap@1" with no owner; it is gone under the patch, which suggests it is the refresh scope map, but the report does not say |
| `RefreshableTest` | `fields=true;collections=true`, `-Ppatched` | 2 constructed, 1 `@PostConstruct` | `AtomicityValidator`, and `SleepInLockDetector` VERDICT (my patch holds a monitor across the probe bean's 1 ms constructor sleep: expected) |
| `MapShapeTest` (no Micronaut) | `fields=true;collections=true` | 16 created, 15 losers closed | nothing: a plain `get`, create, `putIfAbsent`, close-the-loser on a `ConcurrentHashMap` is silent |

Neither defect is reported by name under any of the three configurations; `fields=true;collections=true` reports the list race and a map race without naming an owner. Drafts: [issue 1](../drafts/micronaut-issue-1.md) (the silent get / create / putIfAbsent shape), [comment on #1993](../drafts/micronaut-comment-on-1993.md) (owner naming now also for `SharedCollectionDetector`), [comment on #1871](../drafts/micronaut-comment-on-1871.md). Main was not run.

## Running it

```bash
cd async-findings/probes/micronaut
export JAVA_HOME="C:/Program Files/Java/jdk-25.0.5.1"             # Micronaut 5.3 needs JDK 25
mvn -B -q test -Dtest='PlainTest#refreshableDuplicates+registerSingleton+registerWhileLookup' -Dprobe.agent=       # the defects, agent off
mvn -B -q test -Ppatched -Dtest='PlainTest#refreshableDuplicates+registerSingleton+registerWhileLookup' -Dprobe.agent=   # patched control
mvn -B -q test -Dtest=RegisterTest                                    # default agent; add -Dprobe.agent= for off
mvn -B -q test -Dtest=RegisterTest -Dprobe.agent="-javaagent:<path>/async-test-agent-1.15.0.jar=includes=com.example;io.micronaut;fields=true;collections=true"
```

`-Ppatched` compiles two copies of the 5.3.0 classes from `src/patched/java` ahead of the jar (same FQCN, test classpath first); without it the shipped jar runs unmodified. `PlainTest` is plain threads, no async-test-lib.

## Not verified

- Other Micronaut modules (HTTP server, data, scheduling with `@Scheduled`, event publishing under load), `@ThreadLocal` and `@RequestScope` scopes, `@EachBean` creation under contention.
- Whether the registration race also loses a registration silently: 0 registrations went missing after a call that returned normally, in 400 rounds, but corrupt rounds were counted separately.
- Linux and macOS, JDK 21 (the library does not compile there), async-test-lib main.
