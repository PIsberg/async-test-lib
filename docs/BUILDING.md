# Building from Source

> Extracted from the former `docs/README.md`. See [INDEX.md](INDEX.md) for the full documentation map.

> **Reactor layout.** The build has three modules — `async-test-lib` (the library),
> `async-test-agent` and `async-test-analysis`. Every command below runs from the repository root
> and builds all three. To work on one, add `-pl async-test-agent` (Maven) or use
> `:async-test-agent:test` (Gradle). Artifacts land in `<module>/target/` rather than `target/`.

### Build and test: what the maintainers know

Moved here verbatim from the root `CLAUDE.md` on 2026-08-15 (context diet); the root file keeps
the five commands and links here for the rest.

**Maven is canonical, and it is the only place versions are declared.** CI (`tests.yml`) and
releases (`publish.yml`) run `mvn`. Gradle is a secondary developer build for fast local iteration,
and `build.gradle.kts` reads `pom.xml`'s `<properties>` block at configuration time rather than
restating it, so a shared version is changed in one file and both builds follow. The project
coordinates come from there too, which is why `gradle.properties` declares neither.

Add a shared version to `pom.xml` and read it with `pomVersion("...")`. `BuildMetadataSyncTest`
fails if a version literal reappears in a Gradle file, if the derivation is unwound, or if the
published descriptions stop matching. The only Gradle-declared versions are the ones with no Maven
twin: the `plugins` block and the test-only logback backend, both watched by the gradle Dependabot
ecosystem.

**The builds outside the reactor take their versions from `versions/pom.xml`.** The examples, both
consumer fixtures, the corpus, the load tests and `tools/demo` name no version of their own: every
satellite pom inherits `versions/pom.xml` as its parent (the examples through `examples/pom.xml`),
and every satellite Gradle build applies `versions/versions.settings.gradle.kts`, which turns each
`<name.version>` property into the catalog entry `libs.versions.name.version`. A version change
outside the reactor is one line in `versions/pom.xml`; before, a JUnit bump rewrote 300 example
files and the language fixtures' Gradle twins had drifted a release or more behind their poms.
`SatelliteVersionsTest` fails if a satellite build names a version again, if a settings file does
not apply the script, if `<async-test.version>` differs from the reactor version, if a Gradle
build lists `mavenCentral()` before `mavenLocal()` (it would test the released library, not the
working tree CI publishes locally), or if one of
the five properties both poms declare (JUnit Jupiter and Platform, Surefire, the compiler plugin,
slf4j) differs between them. Dependabot bumps both poms in one PR (`group-by: dependency-name` in
`.github/dependabot.yml`). The one satellite version left where it is, load-tests' JMH Gradle
plugin, has no Maven twin and is watched by the gradle Dependabot ecosystem.

```bash
mvn test                                   # local tier (@Tag("e2e") engine tests excluded)
mvn test -P fast                           # same classes, ~3x faster (no jacoco, 0.5C forks)
mvn test -P fast -Dsuite=detectors         # one suite: core, detectors, agent or governance
mvn test -P e2e                            # full suite: what CI runs (auto via env.CI)
mvn -pl async-test-lib test                # one module
mvn -Dtest=AsyncTestContextTest test       # one class
mvn -pl async-test-lib -am test -Dtest=X -Dsurefire.failIfNoSpecifiedTests=false
                                           # one class in a multi-module run: without that flag
                                           # surefire aborts the *sibling* module with
                                           # "No tests matching pattern". -DfailIfNoTests is a
                                           # different, silently-ignored property.
mvn install -DskipTests -Djacoco.skip=true # the static gate chain CI runs first (~3 min):
                                           # PMD, SpotBugs, Checkstyle, japicmp, javadoc.
                                           # `-P fast` skips all of these — a branch green
                                           # under it can still fail every CI job.
mvn clean install
./gradlew test                             # secondary build (same split; -Pe2e for full)
./gradlew test --tests "se.deversity.asynctest.diagnostics.*"
```

Run locally without a license key with `-Dlicense.mock.mode=true`. CI activates mock mode by itself.

**`.mvn/maven.config` sets the transfer-retry flag every invocation inherits.** On 2026-08-25 the
Examples Reactor shard 1/4 failed on `Unresolveable build extension:
central-publishing-maven-plugin` while the other three shards succeeded in the same run against the
same pom. A build extension resolves before the reactor is read, so nothing in the build could
recover from it. The knob that was missing is narrower than it looks: both transports already retry
three times by default: `DEFAULT_HTTP_RETRY_HANDLER_COUNT` is `3` in `maven-resolver-api`, and
`AbstractHttpClientWagon` reads `Integer.getInteger(key, 3)`. What both default to *off* is
`retryHandler.requestSentEnabled`, which governs a request whose bytes already went out. Setting
the count to 3 changes nothing; that flag is the fix.

**A 429 from Central is retried six times, not three (#1548).** Maven Central answers a burst from a
parallel matrix with 429 Too Many Requests, and a plugin the restored cache lacks then fails the job
in its first minute: four jobs on 2026-11-27, `cyclonedx-maven-plugin` 2.9.3 each time. The
resolver retries 429 and 503 with a backoff of 5 s times the attempt number, obeying a
`Retry-After` header, so three retries wait 30 s in all and six wait 105 s. The count is set under
both names: resolver 2, which Maven 3.10 ships, reads `aether.transport.http.retryHandler.count`
and ignores `aether.connector.http.retryHandler.count`, the name resolver 1.9 (Maven 3.9) reads.
That was measured, not read: against a local server answering 429, Maven 3.10.1 made 4 attempts
with only the old name and 7 with the new one. The same measurement means the
`aether.connector.http.retryHandler.requestSentEnabled` line below does nothing on Maven 3.10, and
resolver 2 has no such setting to move it to.

**Only main saves a CI cache; a pull request restores what main saved.** Retries soften a 429
burst; a restored cache prevents it, and a cache that misses everywhere at once is what causes it.
GitHub gives a repository 10 GB of Actions cache and evicts the least recently used entries past
that. A cache a pull request saves is readable by that pull request alone, so on 2026-12-12, with
the quota at 10.9 GB (one release PR held 21 entries, 6.5 GB, and the findings regression matrix one
entry of 200 to 590 MB per leg), main's entries had been evicted and the next run fetched
everything from Central. Every workflow therefore restores with `actions/cache/restore`, and a job that saves does so
with `actions/cache/save` under `if: github.ref == 'refs/heads/main'`. A pull request that changes
a pom misses the exact key and restores main's previous entry through `restore-keys`, so it fetches
only what changed. `WorkflowMavenCacheTest` pins this. The Gradle jobs' `setup-gradle` keys the
Gradle User Home by job id, so a pull-request-only job reads main's entries only under the id of a
job main runs: `gradle-examples-pr` sets `GRADLE_BUILD_ACTION_CACHE_KEY_JOB: gradle-examples-full`.
Under its own id it found nothing of its kind, restored a test shard's home without the Kotlin
plugin, and fetched that from Central, which answered 429 (#2159). The Locked Files Guard, also
pull-request-only, restores the Guardrail Drift job's `maven-<os>-guardrails-` entry with the same path
list, which is part of an entry's version. No job uses setup-java's `cache:` input, which
saves from every branch and has no read-only switch: the lighter jobs that used it share one
`maven-<os>-shared-` entry, restored everywhere and saved from main only (#2128).

Both property families are set because Maven 3.9 resolves through
`maven-resolver-transport-http`, which reads `aether.connector.http.*` and contains no reference
to any `maven.wagon.*` key (`maven-core` 3.9.9 maps none across), while Maven 3.8 ships only the
wagon transport and reads the other. Two traps in that file, both verified by running them:
Maven 3.8 has **no comment syntax** there and aborts on a `#` line before the build starts, and a
CRLF checkout appends a carriage return to the value, so `true` arrives as `true\r` and
`Boolean.getBoolean` reads it as false. `.gitattributes` pins `.mvn/*.config` to `eol=lf`, and
`MavenTransferRetryTest` fails on a comment, on a CR, and on a workflow step that invokes Maven
after a `cd` or under `working-directory:`. Maven finds `.mvn` by walking up from the working
directory, not from the `-f` argument, so `mvn -f examples/pom.xml` from the root still inherits
it but a step that moves first does not.

**CI builds on JDK 21, 25, 26 and 27.** The JDK 26 static-analysis blocker is gone — `pmd.version` is
now pinned to 7.28.0 (7.26.0 was the first to report 0 `LooseCoupling` violations where 7.17.0 reported 243), and the
test suite runs on 26 and 27 in `tests.yml`, the e2e consumer fixture and the corpus. See
[docs/quality-gates/platforms.md](quality-gates/platforms.md#build-with-jdk-21-25-26-or-27) for what was measured.

A test class tagged `@IsolatedJvm` gets its own JVM, and so does every class of `async-test-agent`;
the other classes of `async-test-lib` share theirs ([test-suite.md](quality-gates/test-suite.md#one-jvm-or-many)).
Nested classes matching `*$*` are excluded
from direct discovery — they run only via JUnit's `EngineTestKit` in meta-tests such as
`AsyncTestLibraryMetaTest`. Those meta-tests carry `@E2E` (= `@Tag("e2e")`) and are excluded from
the default local run; the `e2e` profile (automatic in CI via the `CI` env var) runs them and
re-enables the jacoco check gate. `E2eTagGuardTest` pins the tag set.


### Prerequisites

- **Java 21+**
- **Maven 3.6+** or **Gradle 8.13+** (Gradle wrapper included)

### JUnit compatibility

`async-test-lib` is built against JUnit Jupiter 6.x and runs on the 5.x line as well. The
supported range is **Jupiter 5.9.3 through 6.1.2**.

| Jupiter | Status |
|---|---|
| 5.9.3 | supported — the floor |
| 5.10.5, 5.11.4, 5.12.2, 5.13.4 | supported |
| 6.0.3, 6.1.2 | supported |
| earlier than 5.9.3 | untested; assume unsupported |

This is measured, not asserted. The `junit-compatibility` job in
[`.github/workflows/e2e-tests.yml`](../.github/workflows/e2e-tests.yml) runs the
`consumer-fixture` module — which resolves the library the way a downstream project does and
exercises only the published surface — once per version in that table, the whole module each time (288 tests on 2026-12-09). The job
also asserts that the declared Jupiter version is the one Maven actually resolved, because a
matrix that silently tests one version seven times reports green just as convincingly as one that
works.

You do not need to match the library's own Jupiter version. Declare whichever Jupiter your project
already uses; Maven and Gradle both resolve your direct declaration ahead of the library's
transitive one. To reproduce a single cell locally:

```bash
mvn -f consumer-fixture/pom.xml test -Djunit.jupiter.version=5.10.5 -Dlicense.mock.mode=true
```

Raising the floor is a minor-version change and is announced in the changelog. See
[SUPPORT_POLICY.md](SUPPORT_POLICY.md) for what else is covered.

### Clone the repository

```bash
git clone https://github.com/PIsberg/async-test-lib.git
cd async-test-lib
```

### Maven

```bash
# Run the local tier (plain JUnit; @Tag("e2e") engine tests excluded)
mvn test

# Same test classes, ~3x faster: no coverage agent, forks across half the cores
mvn test -P fast

# One test suite (core, detectors, agent or governance); see "Test suites" below
mvn test -P fast -Dsuite=detectors

# Run the full suite including the e2e tier (what CI runs automatically)
mvn test -P e2e

# Build and install to local Maven repository
mvn clean install

# Run consumer fixture tests (requires install first)
mvn -f consumer-fixture/pom.xml test

# Run example project tests
mvn -f examples/01-completablefuture-exception-handling/pom.xml test
mvn -f examples/02-visibility-volatile-flag/pom.xml test

# Build artifacts only (skip tests)
mvn clean package -DskipTests

# Generate Javadoc
mvn javadoc:javadoc
```

#### Test suites

`-Dsuite=NAME` (Maven) or `-Psuite=NAME` (Gradle) runs one of four suites. Without it, all four
run. Every test class is in exactly one suite: `core` is defined as what the other three leave,
and `TestSuitePartitionTest` pins that, along with the Gradle twin.

| Suite | What it holds | Classes | `-P fast,e2e` |
|---|---|---|---|
| `core` | async-test-lib outside the two packages below (runner, config, extension, SPI, reports, telemetry, benchmark), plus async-test-analysis | 241 | 390 s |
| `detectors` | `se.deversity.asynctest.diagnostics`, the detectors | 238 | 260 s |
| `agent` | the async-test-agent module: weavers and agent end-to-end tests | 201 | 349 s |
| `governance` | `se.deversity.asynctest.architecture`: tests that read the repository itself (docs, workflows, build files, ArchUnit rules), so they do not depend on the JDK | 64 | 251 s |
| all four | | 744 | 1,057 s |

Measured on 2026-12-12 on the 16-core box above, one `mvn test -P fast,e2e -Dsuite=...` per row,
compile included. The 744 class names from the four suite runs equal the full run's, with none
repeated. Running the four one after another takes 1,250 s, against 1,057 s for the full run,
because each run pays the compile again. The split pays off when the suites run side by side, as
in CI, or when you only need one of them:

- a detector change: `detectors`
- the runner, the config or the extension: `core`
- a weaver: `agent`
- a workflow, a doc or a pom: `governance`. Those tests read the files you changed, so this is
  the suite a docs-only change can break.

A suite composes with the other switches. `-P e2e` still decides whether the `@Tag("e2e")` tier
runs inside it, and `-Dtest=X` replaces the suite's selection. Every suite skips the JaCoCo
check, because a partial run cannot meet the whole suite's 70%/65% ratios. Failsafe's
`AgentJarPremainIT` runs in `agent` alone: the other three set `skipITs`, because Failsafe does not
read the suite's includes, and without that it ran once per suite. Gradle's `core` drops the two
packages with the test task's `exclude(...)`, which applies while Gradle scans for test classes; a
`filter { excludeTestsMatching }` applies inside the worker, and under `forkEvery = 1` each of the
about 300 excluded classes still started a JVM, about 390 s of CI's Gradle core shard. The nested
classes and the fixtures are left out the same way since #2336: the `detectors` suite started 521
JVMs for 271 test classes. A misspelt suite fails
the build: Maven's `suite-unknown` profile selects nothing and fails with "No tests were
executed!", and Gradle names the four suites.

**CI runs the suites side by side.** `tests.yml` runs one `Test Shard (JDK, suite)` job per JDK and
suite on Ubuntu, `governance` on JDK 21 alone because it reads the repository rather than
exercising the JDK: 13 jobs where there were four of 15 to 22 minutes. `Test Suite (JDK,
ubuntu-latest)`, the check branch protection requires, downloads its JDK's shard results, fails
unless every shard reported success, and gates the skipped tests over all of their reports. On
JDK 21 it also puts the shards' `target/jacoco-SUITE.exec` files back in place and runs
`mvn verify -DskipTests -P coverage-merge`, which merges them into each module's `jacoco.exec`
before the report and the 70%/65% check read it, so coverage is still judged over the whole suite.
The shards skip the static gates, which `Build Maven Project (JDK)` runs instead
(`mvn clean install -DskipTests`); it no longer waits for the tests. `gradle-tests.yml` does the
same with four `Gradle Test Shard` jobs and `Gradle Build Checks (21)` (the agent jar, PMD,
SpotBugs and the fixtures), gathered by `Gradle Test Suite (21)`. The Windows legs,
which run on `main` and never on a pull request, still run the whole suite in one job.
`CiRunsEverySuiteTest` fails if a shard matrix drops a suite or an aggregator stops waiting for
one, either of which would let a suite stop running in CI with every check green.

#### Local test runtime

A JVM costs about 0.75 s before its first test, and until #2336 every test class had one of its
own. Now the classes of `async-test-lib` share a JVM per fork, and only those tagged `@IsolatedJvm`
get their own ([test-suite.md](quality-gates/test-suite.md#one-jvm-or-many) says which and why).
Measured on 2026-12-29 on a 16-core Windows box, JDK 21, the library module alone, already compiled:

| Command | A JVM per class | Shared |
|---|---|---|
| `mvn test -P fast`, 570 classes | 323 s | **109 s** |
| `./gradlew test -Psuite=detectors -Pe2e`, 271 classes | 490 s, 521 JVMs | **121 s, 30 JVMs** |

`-P fast` turns the JaCoCo agent off and runs forks on half the cores. Coverage used to be the
bulk of the wall clock, because the agent instruments afresh in every JVM and they all append to one
`jacoco.exec`. Past `0.5C` it gets slower again, which is why `-P fast` stops at half the cores,
the default `build.gradle.kts` uses for `maxParallelForks`.

`-Dtest=X`, `-Dgroups=X` and Gradle's `--tests X` name what to run, so they run it in one go with a
JVM per class, whatever X is tagged. Spell the class name out for Gradle: `--tests "*.HappensBeforeTest"`
starts 1 JVM, and it started 633 in 390 s while Gradle still ruled the other classes out inside the
workers, which is what `--tests "*HappensBefore*"` still costs.

The JaCoCo agent instruments only `se.deversity.*`, the classes the report covers (#897); before,
each forked JVM also instrumented JUnit, Byte Buddy and ASM. With JaCoCo on, the library's
`-P e2e` tests took 830 s against 1,292 s before on this box (the earlier run shared the machine
with a Gradle build, so the gap is not clean), and the report's instruction, line, method and
class totals did not change. In CI only the Ubuntu JDK 21 leg of Tests & Build, the one that
uploads to Codecov, runs JaCoCo and its `jacoco-check` gate; the other legs pass
`-Djacoco.skip=true` (#899).

Nothing is gated on the coverage a local `mvn test` produces: `jacoco-check` binds to `verify`,
which `mvn test` never reaches, and `jacoco.check.skip` is true outside `-P e2e`. Run `-P e2e`
or `mvn verify` when the coverage numbers are the point.

The default stays at `forkCount=1`. CI runners have 2 to 4 cores and run the timing-sensitive e2e
tier, so two forks went into CI only after a soak: Tests & Build's Ubuntu legs pass
`-Dsurefire.forkCount=2` (#898). Over 17 runs (51 Ubuntu legs) no leg failed and none timed out,
and the test step's median fell from 1,049 to 619 s on JDK 25 and from 1,066 to 947 s on JDK 21,
which still runs JaCoCo; the pom comment has the full numbers. Windows keeps one fork; macOS is
not run in CI since 2026-12-15.
Tune any run with `-Dsurefire.forkCount=N`. Note that `-DforkCount=N` does **not** work: the POM
sets Surefire's own parameter from the `surefire.forkCount` property, and a configured value beats
a user property, so the flag is silently accepted and ignored.

### Gradle

The Gradle wrapper (`gradlew` / `gradlew.bat`) is included — no local Gradle installation needed.

```bash
# Run the local tier (plain JUnit; @Tag("e2e") engine tests excluded)
./gradlew test

# Run the full suite including the e2e tier (what CI runs)
./gradlew test -Pe2e

# Build and publish to local Maven repository
./gradlew publishToMavenLocal

# Run consumer fixture tests (requires publishToMavenLocal first)
./gradlew -p consumer-fixture test

# Run example project tests (requires publishToMavenLocal first)
./gradlew -p examples/01-completablefuture-exception-handling test
./gradlew -p examples/02-visibility-volatile-flag test

# Build artifacts only (skip tests)
./gradlew assemble -x test

# Generate Javadoc
./gradlew javadoc
```

**The agent jar is shaded in both builds.** `-javaagent:` loads `async-test-agent.jar` on its own,
so the jar has to carry Byte Buddy: nothing on a consumer classpath provides it, and
`ArchitectureTest` forbids the library from carrying it. Maven does that with
`maven-shade-plugin`, relocating `net.bytebuddy` to `se.deversity.asynctest.agent.shaded.bytebuddy`;
Gradle does the same with the Shadow plugin, and both are held to one gate. `AgentJarPremainIT`
attaches the packaged jar to a JVM with every Byte Buddy entry filtered off the classpath and
requires it to reach `main`; Maven runs it under Failsafe, Gradle as
`./gradlew :async-test-agent:agentJarIntegrationTest`, which `gradle-tests.yml` runs in its
`Gradle Build Checks (21)` job, beside the library's test shards (#2094; until then CI ran only `./gradlew test`, which excludes `*IT`, so the
Gradle-built jar was never attached in CI). `GradleCiAttachesTheAgentJarTest` pins the step.

Until [#719](https://github.com/PIsberg/async-test-lib/issues/719) only Maven shaded. The jar
`publishToMavenLocal` published carried `Premain-Class` and none of Byte Buddy, so any JVM
attaching it aborted at startup, and nothing noticed because no test had ever attached a
Gradle-built agent.


> **Windows:** Use `gradlew.bat` instead of `./gradlew`, or run `./gradlew` from Git Bash.

### Code coverage

Coverage is generated automatically when running tests:

- **Maven**: `target/site/jacoco/jacoco.xml` in each module, and after `verify`, the library and the
  agent combined in `async-test-agent/target/site/jacoco-aggregate/jacoco.xml`, which is what CI uploads
  (#1482)
- **Gradle**: `build/reports/jacoco/test/jacocoTestReport.xml`

