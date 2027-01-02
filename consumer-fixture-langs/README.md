# Consumer fixture: JVM languages

`@AsyncTest` driven from Kotlin, Groovy, Scala and Clojure, each module a downstream consumer
of the published `async-test-lib` artifact (resolved from `mavenLocal()` first, then Central,
exactly like [`consumer-fixture/`](../consumer-fixture/README.md)). It exists so "works from
other JVM languages" is a claim CI checks on every build rather than a sentence in the README.

The investigation behind it, and what each language needed:
[docs/analysis/jvm-languages-plan.md](../docs/analysis/jvm-languages-plan.md).

## What each module proves

Every module has the same two classes, and the pair is the point:

| Class | Body | Asserted in `@AfterAll` |
|---|---|---|
| `LostUpdateIsReportedTest` | eight threads write one field, no lock, `recordFieldWrite` hook | `AsyncFindings.assertReported("RaceConditionDetector")` |
| `GuardedCounterStaysSilentTest` | the same write and hook under the language's monitor lock | `AsyncFindings.assertNotReported("RaceConditionDetector")` |

`RaceConditionDetector` records `Thread.holdsLock(owner)` on the accessing thread at access
time, so the guarded twin (`synchronized(this)` in Kotlin and Groovy, `this.synchronized` in
Scala, `(locking this ...)` in Clojure) must stay silent while the unguarded twin must be
reported. One class alone would pass against a detector that reports every write, or one that
reports nothing. Both directions were broken deliberately on 2026-08-16 (lock removed from the
guarded twin, lock added to the unguarded twin) in Kotlin and Clojure and both assertions went
red with the expected messages.

The assertion lives in `@AfterAll` because detectors analyse after the last round; a finding
cannot be observed from inside the test body. `failOn = FailOn.NONE` keeps the report from
failing the test itself, so the `@AfterAll` assertion is the only thing that can go red.

## Kotlin only: the wait-loop shape a compiler chooses

Kotlin carries a second pair the other three languages do not, because it is the only toolchain
here that could disagree with javac about how a loop is compiled.

| Class | Body | Asserted in `@AfterAll` |
|---|---|---|
| `KotlinDoWhileWaitIsReportedTest` | `do { wait() } while (!ready)` after a lost notify | a `MissedSignal` finding is present |
| `KotlinWaitLoopIsNotReportedTest` | the same bounded poll written as `while (!ready)` | no `MissedSignal` finding |

The agent's `MISSED_SIGNAL` rule reads the shape the compiler emitted, not the source: a correct
predicate loop and `do { wait() } while (...)` differ in their backward jump. A compiler that
rotates loops puts the test after the body, which under a javac-only rule reads as the bug and
would report every bounded poll in the codebase. ECJ rotates, javac does not, and kotlinc was
checked by hand at 2.4.10 and by nothing since ([#710], [#714]). This pair is what re-checks it on
every Kotlin bump. Verified by breaking it: inverting the javac-shape half of the rule in
`CollectionAccessWeaver` turns the silent test red and leaves the firing one green, which is what a
kotlinc that started rotating loops would look like.

Unlike the four-language pair above, these two need the agent, because `collections=true` is what
substitutes `Object.wait`. Both builds attach `async-test-agent` with `-javaagent` rather than a
self-attach, so a refused attach fails rather than turning the gates into skips, and both scope
`includes=` to `com.example.kotlinfixture` so the race-condition pair keeps running unwoven. That
package sits outside `se.deversity.asynctest` deliberately: the weaver refuses to substitute inside
the library's own root, so a wait bean under `se.deversity.asynctest.fixture` is never woven at all
and both tests would measure nothing. The firing half is what caught that.

## Kotlin only: a copy made in the standard library

`KotlinCollectionCopyIsReportedTest` takes a snapshot of a shared list with `toList()`, and of a map with `toMap()`,
without the lock their writers hold, and requires a `SharedCollection` finding for both and none for the same snapshot
under the lock ([#2375]). The agent knows those calls by the class and the name kotlinc compiles them to, so this is
what notices when a Kotlin release moves them.

## `kotlin-modulepath`: the same coroutines in a named module

The other modules run on the class path, where kotlin stdlib is part of the unnamed module. This one
has a `module-info.java` that requires `kotlin.stdlib`, `kotlinx.coroutines.core` and
`se.deversity.asynctest`, so surefire puts them on the module path. There the agent has to give the
real `kotlin.stdlib` a read edge to the library and open `kotlin.coroutines.jvm.internal` to it
before a coroutine step can be told from a thread ([#1468], [#1572]). `ModulePathCoroutinesTest`
asserts the four module names, so a build that fell back to the class path fails, and then that the
lost update between two coroutines on one thread is reported and its `Mutex`-guarded twin is not.
Maven only: Gradle would need a module path wired by hand for a module of mixed Kotlin and Java.

## `RunnerDefaultAttachTest`: the default agent attach from each language

`AsyncTestRunner.run` attaches `async-test-agent` by default when it is on the test classpath and
no flag is set, scoped to the package of the body's own class (#1042). Each module carries a
`RunnerDefaultAttachTest` in a `com.example.<lang>runner` package that proves it for that
language's body ([#1068]): a bare increment the body reaches is reported by `AtomicityValidator`
and the same increment under a lock is not, with the agent only on the classpath. The body is a
Kotlin lambda, a Scala function, a dynamic-Groovy closure coerced with `as AsyncTestRunner.Body`,
and a Clojure `reify`.

The Groovy one is why the others exist. A coerced closure is a JDK proxy whose class lives in
`jdk.proxyN`, so the runner scoped the weaving there and wove nothing of the caller's; the test
went red ("the bare increment was not reported: []") until the runner learned to fall back to the
first caller frame outside itself, the JDK and the Groovy runtime for a proxy body. Kotlin, Scala
and Clojure compile the body into the caller's package and passed on the first run. Breaking it
with `-Dasynctest.agent=off` turns the Kotlin one red on its "should have attached" assertion.

Each runs in a JVM of its own, a separate surefire execution (`runner-default-attach`) and Gradle
task (`runnerDefaultAttach`, which `test` depends on), because the runner decides the attach once
per JVM and only while no agent is running: the Kotlin module starts the agent with `-javaagent`
for its wait fixtures, and in the other modules the first run would be a library-package fixture,
for which the default declines to weave. The executions name the class with `<test>`, not an
`<include>` pattern: under Surefire 3.6.0 an `<include>` ending in `.class` selects the class and
then runs nothing. Clojure has no Gradle build here, so it runs under Maven only.

## `quickstart`: the README's quick start, as a build

Java rather than another language, and here because this aggregator is where CI already builds
consumers against the fresh artifact under both Maven and Gradle. Its `build.gradle.kts` is the
README's Gradle agent snippet line for line, its `pom.xml` plugin blocks are the hand-written Maven
wiring in `docs/agent/attaching.md`, and `QuickStartAgentSnippetTest` in the library fails when a
snippet and its build drift apart. `CounterTest` is the
README's `counter++` example, and it checks that the race reaches the severity the README's `failOn`
names (#2371), which the snippet test holds to the README. It fails unless the test JVM was started with
`-javaagent:<async-test-agent jar>`, so the runner's runtime fallback, which JEP 451 says a future
JDK will refuse, cannot pass for it; then it requires the race reported and the same increment
under a lock left silent. Verified by breaking it: without the surefire `argLine` the test goes red
on the `-javaagent:` assertion even though the fallback still finds the race.

## `quickstart-plugin`: the quick start through the build plugins

The same `CounterTest`, with the agent attached by the build plugins (#1045) instead of the
hand-written snippets: `async-test:prepare-agent` under Maven, beside `jacoco:prepare-agent`, and
`id("se.deversity.async-test")` under Gradle. The Maven block is the README's Maven quick start
(#1100), which `QuickStartAgentSnippetTest` checks. That plugin is on Maven Central from 1.14.0 on
([#1099](https://github.com/PIsberg/async-test-lib/issues/1099)) and the Gradle one is not on its
portal yet (#1114), but this fixture never resolves a published one: Gradle takes the plugin from `../async-test-gradle-plugin` as an included build
(`settings.gradle.kts`), and Maven needs it installed first, on its own, without the
`versions/pom.xml` it inherits, because the installed pom is the flattened one the release deploys
and resolving it with no parent in the repository is what proves that. The test fails unless `-javaagent:` names
the agent with this build's `includes=`, and, under Maven only, JaCoCo's agent is there too: those
are the two agents a hand-written `argLine` used to drop one of. Verified by breaking it: with the
plugin removed from the Gradle build the test goes red at initialization.

[#710]: https://github.com/PIsberg/async-test-lib/issues/710
[#714]: https://github.com/PIsberg/async-test-lib/issues/714
[#1068]: https://github.com/PIsberg/async-test-lib/issues/1068
[#1468]: https://github.com/PIsberg/async-test-lib/issues/1468
[#1572]: https://github.com/PIsberg/async-test-lib/issues/1572
[#2375]: https://github.com/PIsberg/async-test-lib/issues/2375

## Run it

```bash
mvn install -DskipTests -Djacoco.skip=true      # publish the in-progress artifact to ~/.m2
mvn -f versions/pom.xml install                  # the parent async-test-maven-plugin inherits
mvn -f async-test-maven-plugin/pom.xml install   # for quickstart-plugin
mvn -f consumer-fixture-langs/pom.xml test       # all four languages, quickstart and quickstart-plugin
./gradlew -p consumer-fixture-langs test         # Kotlin, Groovy, Scala, quickstart and quickstart-plugin
```

Clojure and `kotlin-modulepath` are Maven-only. Gradle has no first-party Clojure plugin, clojurephant's AOT model
differs from `clojure-maven-plugin`'s, and Maven is the canonical build here.

## Per-language notes

**Kotlin.** Nothing to configure. Annotation attributes are named arguments; the JUnit lifecycle
methods live in a `companion object` with `@JvmStatic`. Kotlin properties compile to
`getX`/`setX`, so the agent's default accessor weaving sees them. A `suspend fun` is not
JUnit-invokable; wrap a coroutine body in `runBlocking`. `KotlinSuspendAsyncTestFailsTest` pins
that an `@AsyncTest suspend fun` fails with a message saying so (#1146). `by lazy` is `SYNCHRONIZED` by default.

**Groovy.** Plain JUnit 5, not Spock: Spock is its own JUnit Platform engine and `@AsyncTest`
is a Jupiter `@TestTemplate`, so it does not run inside a `Specification`.
`gmavenplus-plugin` needs `<targetBytecode>21</targetBytecode>`; Groovy 5 refuses the 1.8
default with `Target bytecode 1.8 isn't accepted by Groovy 5.0.0-alpha-1 or newer`.

**Scala.** `@AsyncTest` on a `def` in a `class` is discovered as-is; `@BeforeAll`/`@AfterAll`
go on the companion `object`, which Scala 3 exposes through static forwarders. A `var`
compiles to accessors `x()` and `x_$eq(v)`, not `getX`/`setX`, so the agent's default accessor
weaving does not see Scala fields; the explicit hook does, and `-Dasynctest.agent=fields=true`
weaves the field instructions themselves. Under sbt, Jupiter needs `sbt-jupiter-interface`.

**Clojure.** No annotation syntax, so the test class is a `gen-class` and the annotations are
metadata on the method signatures. Three things that are not obvious:
- `int` annotation elements need an actual `Integer`. Clojure literals are `Long`, and
  `gen-class` hands the value to ASM unchanged, so `{:threads 8}` compiles but discovery throws
  `AnnotationTypeMismatchException ... (Found data of type java.lang.Long[8])`. Write
  `#=(int 8)`; the read-eval produces an `Integer`. `(int 8)` without `#=` is not evaluated.
- Static lifecycle methods take `^{:static true}` on the signature vector, not on the name:
  `^{:static true} [^{org.junit.jupiter.api.AfterAll {}} afterAll [] void]`. On the name it
  compiles to an instance method and JUnit refuses it.
- The namespace must be AOT-compiled (`clojure-maven-plugin` `testCompile`), and Surefire must
  include `**/*Test`, because the class is named by `:name`, not by the file. Not
  `**/*Test.class`: Surefire 3.6.0 lists the classes that pattern matches and then runs none, and
  the gen-class pair ran 0 tests, green, until #1078. The parent `pom.xml` now sets
  `failIfNoTests`, so a module that runs nothing fails.
`clojure.test` `deftest` cannot use `@AsyncTest`; `programmatic_runner_test.clj` runs the same
two directions through `AsyncTestRunner.run(config, body)` from plain deftests, executed by
`clojure-maven-plugin`'s `test` goal in a forked Clojure process (so `licenseMockMode` is set on
the config, not through Surefire).

## Versions

Every version, the library's included, comes from `versions/pom.xml`: the parent `pom.xml`
inherits it, and the Gradle build reads the same properties as `libs.versions.*` through
`settings.gradle.kts`. The Kotlin Gradle plugin, which a `plugins {}` block resolves before any
build code runs, comes through the catalog's `libs.plugins.kotlin.jvm` alias. The Gradle files used
to repeat the toolchain versions and had drifted (Groovy 5.1.0, Scala 3.8.4 and Kotlin 2.4.10 while
the poms said 6.0.0, 3.10.0 and 2.4.21); `SatelliteVersionsTest` now fails on a literal.
