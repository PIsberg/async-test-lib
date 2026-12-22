# Third-party dependencies

Every library this project uses, why it is there, and how far it travels toward a consumer's
classpath. Ordered by exactly that: the list starts with what `testImplementation
'se.deversity.async-test-lib:async-test-lib'` actually pulls into a consumer's build and ends
with tools that never leave CI.

Versions are deliberately **not** repeated here. They are declared once, in the reactor root
[`pom.xml`](../pom.xml) `<properties>` block (the Gradle build reads them from there —
`BuildMetadataSyncTest` fails if that derivation is unwound), and Dependabot maintains them.
Each entry names its property so the current value is one lookup away. The Maven builds outside
the reactor (`corpus-eval`, `consumer-fixture`, `consumer-fixture-langs`, `examples`) declare their
own versions; a second Maven entry in `.github/dependabot.yml` watches them weekly, one grouped PR
per directory, since the reactor entry never read them and a corpus subject sat on two high
advisories unnoticed (#958). The bumpdeps skill covers the Gradle-only pins Dependabot does not.

## 1. On the consumer's classpath

What the published `async-test-lib` artifact brings along. The bar for this list is high:
this library runs inside other people's test suites, so every entry here is a version its
consumers must be able to live with.

| Library | Property | Why it is here |
|---|---|---|
| `org.junit.jupiter:junit-jupiter-api` | `junit.jupiter.version` | `@AsyncTest` is a JUnit 5 `@TestTemplate`; the annotation, extension SPI and assertion types are the library's public surface. |
| `org.junit.jupiter:junit-jupiter-engine` | `junit.jupiter.version` | The engine the templates execute on; compile scope means a consumer gets a compatible engine transitively instead of having to declare one. |
| `org.slf4j:slf4j-api` | `slf4j.version` | The diagnostic channel ([logging conventions](architecture/logging.md)). API only — the consumer's build chooses the backend, and a library that ships one would hijack somebody else's build log. |
| `org.apiguardian:apiguardian-api` | `apiguardian.version` | `@API` stability markers on public types, so consumers can see which surface is settled and which is experimental. |
| `se.deversity.common:common-license-lib` | `common-license-lib.version` | First-party, not third-party — listed for completeness. Implements the license guard (`LicenseGuard`); mock mode (`-Dlicense.mock.mode=true`) removes the network from tests and CI. |
| `org.junit.platform:junit-platform-launcher` | `junit.platform.version` | `InvalidAsyncTestListener` is a `LauncherDiscoveryListener`, the one hook that sees an `@AsyncTest` method JUnit drops for returning a value, being private or static (#1119, #1146). `provided` scope: Surefire, Gradle and the IDEs bring their own launcher, which is also the only thing that reads the service entry. |
| `org.jspecify:jspecify` | `jspecify.version` | Nullness annotations (`@Nullable`) that NullAway enforces at compile time. `provided` scope and CLASS retention: it never reaches a consumer's runtime classpath. |

## 2. Confined to a sibling artifact

Bytecode libraries a consumer only meets by opting into the artifact that carries them.
`ArchitectureTest` pins both confinements: the library module may reference neither, and
neither library may leak out of its module.

| Library | Property | Why it is here |
|---|---|---|
| `net.bytebuddy:byte-buddy` + `byte-buddy-agent` | `bytebuddy.version` | The optional agent (`async-test-agent`) weaves JavaBean accessors at load time so detectors observe field reads and writes without hand-written hooks ([AGENT.md](AGENT.md)). `byte-buddy-agent` provides the `selfAttach()` path. |
| `org.ow2.asm:asm` | `asm.version` | `StaticPinningScanner` (`async-test-analysis`) reads bytecode to flag `synchronized` blocks that would pin virtual threads — without executing any tests, which is why the module depends on nothing else in the project. One test-scope exception, in that direction only: the module's tests declare `async-test-lib` and `async-test-agent` so that `LibraryStateIsKeyedByIdentityTest` can run ASM over their class files and refuse a map key that carries an identity hash (#803, #895). It is sound because the test reads the classes as bytes and loads none of them, the main classes still cannot see either module, a test-scope dependency does not reach anyone who depends on the artifact, and ASM stays in this module. The agent's own byte-buddy reaches only this module's test class path. The agent also uses it, with `asm-tree` and `asm-analysis`, for the side analysis that tells a woven get-then-set whose stored value is built from the read from one that is not (#1187); it is shaded into the agent jar under `se.deversity.asynctest.agent.shaded.asm`, so it never meets an application's own ASM. |
| `org.ow2.asm:asm-tree` | `asm.version` | Apache-2.0. The `ClassNode` and `MethodNode` the agent's atomic-store analysis reads a class through, and the instruction list it walks. Agent only, shaded into the agent jar with `asm`. Byte Buddy's shaded ASM has no tree package, so this cannot come from it (#1187). |
| `org.ow2.asm:asm-analysis` | `asm.version` | Apache-2.0. The `Analyzer` and `BasicInterpreter` the agent's atomic-store analysis runs over each method, which give the operand-stack and local types the taint pass carries (#1187). Agent only, shaded into the agent jar with `asm`. |

## 3. Test-only, in this repository's own suite

Never published, never transitive.

| Library | Property | Why it is here |
|---|---|---|
| `org.junit.platform:junit-platform-testkit` | `junit.platform.version` | `EngineTestKit` meta-tests (`AsyncTestLibraryMetaTest` and friends) run nested test classes in a controlled engine and assert on the outcome — the only way to test that a failing `@AsyncTest` fails. |
| `com.tngtech.archunit:archunit-junit5` | `archunit.version` | Turns the module-boundary rules above from prose into failing tests (`ArchitectureTest`). |
| `jakarta.persistence:jakarta.persistence-api` | `jakarta.persistence.version` | The `EntityManager` interface, interfaces only, so the persistence-handle tests can drive a `java.lang.reflect.Proxy` handle through the JDBC detector and the agent's handle weaving without a provider or a database (#992). Test scope of `async-test-lib` and `async-test-agent`; the library and the agent reference it by name only. EPL-2.0 / EDL-1.0. |
| `org.eclipse.jdt:ecj` | `ecj.version` | A second Java compiler, used as a compiler rather than as a library: `MissedSignalRotatedLoopWeavingTest` compiles the wait-loop shapes with it because ECJ rotates loops and javac does not, and the agent weaves whatever bytecode is on a user's classpath (#710). Test scope, `async-test-agent` only. |
| `com.code-intelligence:jazzer-api` | `jazzer.version` | Entry points for the scheduled fuzzing workflow (`fuzzing.yml`), which throws generated input at the config and report parsers. |
| IntelliJ Platform test framework (`testFramework(TestFrameworkType.Platform)`) | the platform version in `intellij-plugin/build.gradle.kts` | Boots a headless IDE for `FindingsToolWindowPlatformTest`, the only way to build the plugin's tool window, Refresh action and settings page in a test (#723). Test scope of the standalone `intellij-plugin` build; it never reaches the library. |
| `junit:junit` 4 + `org.junit.vintage:junit-vintage-engine` | pinned in `intellij-plugin/build.gradle.kts` | `BasePlatformTestCase` is a JUnit 3 `TestCase`: JUnit 4 puts it on the classpath and the vintage engine runs it beside the plugin's Jupiter tests. `intellij-plugin` test scope only. |
| `org.apache.maven:maven-plugin-api`, `org.apache.maven:maven-core` | `maven-plugin-api.version` | Apache-2.0. `provided` scope of the standalone `async-test-maven-plugin` build (#1045): the `Mojo` and `MavenProject` types a plugin is written against, supplied by the user's Maven at run time. Kept on 3.9.x because the plugin descriptor takes its minimum Maven from this API and the project pins 3.9.16. |
| `org.apache.maven.plugin-tools:maven-plugin-annotations`, `maven-plugin-plugin` | `maven-plugin-tools.version` | Apache-2.0. The `@Mojo`/`@Parameter` annotations (`provided`) and the plugin that turns them into the plugin descriptor, for `async-test-maven-plugin` only. |
| Gradle TestKit and `java-gradle-plugin` | the Gradle version of the wrapper | Bundled with Gradle, nothing downloaded. `async-test-gradle-plugin` builds with `java-gradle-plugin`, and `AsyncTestPluginFunctionalTest` runs real Gradle builds of a throwaway consumer through TestKit (#1045). |
| `org.jacoco:jacoco-maven-plugin` in `consumer-fixture-langs/quickstart-plugin` | `jacoco-maven-plugin.version` | The reactor's JaCoCo, shared through `versions/pom.xml`. The fixture runs its agent beside async-test's to prove `prepare-agent` composes through `argLine` (#1045). |
| `ch.qos.logback:logback-classic` | `logbackVersion` (in `build.gradle.kts` — no Maven twin, watched by the gradle Dependabot ecosystem) | The one test-only SLF4J backend, bound in the Gradle build so log-contract tests (`ConcurrencyRunnerLogContractTest`, and in the agent module `AttachedByDefaultTest`) can assert what the library actually logs. Declared for the library's and the agent's tests; Maven reaches it transitively. |

## 4. Build toolchain

Compile-time processors and quality gates. A consumer never sees these; CI fails on them.
[QUALITY_GATES.md](QUALITY_GATES.md) documents what each gate enforces and the build quirks
behind them.

| Tool | Property | Why it is here |
|---|---|---|
| Error Prone + NullAway | `error-prone.version`, `nullaway.version` | Compile-time bug patterns, plus nullness enforcement of the JSpecify annotations. A concurrency library that NPEs in somebody's suite is its own counterexample. |
| Checkstyle | `checkstyle.version`, `maven-checkstyle-plugin.version` | Style gate. |
| SpotBugs + FindSecBugs | `spotbugs.version`, `findsecbugs.version` | Bytecode-level bug and security-smell detection. |
| PMD | `pmd.version`, `maven-pmd-plugin.version` | Static analysis. Pinned to a version whose `LooseCoupling` rule is JDK-26-clean — see [quality-gates/platforms.md](quality-gates/platforms.md#build-with-jdk-21-25-26-or-27) for the measurement. |
| JaCoCo | `jacoco-maven-plugin.version` | Line/branch coverage feeding the codecov gate. `async-test-agent` also runs `report-aggregate`, so one report covers the library and the agent (#1482). |
| SonarQube scanner for Maven | `sonar-maven-plugin.version` | LGPL-3.0, build-time only, never on a classpath anyone ships. Sends the analysis to SonarQube Cloud for the agentic-AI quality gate and its dashboard ([quality-gates/new-code-gate.md](quality-gates/new-code-gate.md)). Runs only on the coverage leg of Tests & Build and only where the `SONAR_TOKEN` secret is set. |
| PITest + its JUnit 5 plugin | `pitest-maven.version`, `pitest-junit5-plugin.version` | Mutation testing, 76% threshold — coverage that proves the assertions bite, not just that lines ran. |
| CycloneDX | `cyclonedx-maven-plugin.version` | Generates the CycloneDX 1.6 SBOM, `bom.xml` and `bom.json`, attached to and signed with each release by `publish.yml`; only the JSON is attached to the Maven deployment, so Central gets one SBOM per module (#1391). `sbom.yml` generates the same pair on every pom change and weekly; both verify it with `.github/scripts/verify-sbom.sh`. |
| vibetags | `vibetags.version` | First-party annotation processor that regenerates the guardrail blocks in each module's `CLAUDE.md` from source annotations. |
| `org.codehaus.mojo:build-helper-maven-plugin` | `build-helper-maven-plugin.version` (`pom.xml`, `versions/pom.xml`) | MIT. Adds a test source root and nothing else: `async-test-lib`'s `src/fuzz/java`, and in every `async-findings/regressions/` build the shared `async-findings/usefulness-support/` runner switch (#2083), so 48 independent builds share one copy of it with nothing installed. |
| `org.codehaus.mojo:flatten-maven-plugin` | `flatten-maven-plugin.version` (`versions/pom.xml`) | Apache-2.0. `async-test-maven-plugin` only (#1099): its pom inherits the never-published `versions/pom.xml` and takes its version from a property of it, and Central needs neither. `ossrh` mode writes the pom that is installed and deployed with no parent, a literal version, and the name, licence, developers and scm Central requires. Bound in every build, so e2e-tests.yml resolves the flattened pom long before a release does. |
| `com.gradle.plugin-publish` | pinned in `async-test-gradle-plugin/build.gradle.kts` (a Gradle plugin, no Maven twin; the gradle Dependabot entry for that directory watches it) | The Plugin Portal upload, `publishPlugins`, which `publish.yml` runs in a job of its own after the library is on Central (#1099). It builds the plugin marker and the portal metadata (`website`, `vcsUrl`, `tags`) from the `gradlePlugin {}` block the plugin already had. |

The remaining `maven-*` plugins in the properties block are standard Apache build plumbing
(compiler, jar, source, javadoc, gpg, surefire/failsafe, shade); they are pinned for
reproducibility and Dependabot visibility rather than listed here one by one.

## 5. Language fixtures

Toolchains that exist only so [`consumer-fixture-langs/`](../consumer-fixture-langs/README.md)
can drive `@AsyncTest` from another JVM language. They live in that fixture's own
`pom.xml` `<properties>`, not the reactor root: nothing in the published artifacts, the reactor
build or the Gradle derivation depends on them, and a consumer meets them only by writing tests
in that language.

| Toolchain | Property (in `consumer-fixture-langs/pom.xml`) | Why it is here |
|---|---|---|
| Kotlin (`kotlin-stdlib`, `kotlin-maven-plugin`) | `kotlin.version` | The Kotlin fixture; same version the Kotlin example under `examples/` uses. |
| `org.junit.platform:junit-platform-launcher` in the Kotlin fixture | `junit.platform.version` | Test scope, Kotlin fixture only (#1146): `KotlinSuspendAsyncTestFailsTest` drives the real launcher, as Surefire does, so the library's discovery listener runs. Surefire and Gradle put it on the runtime path only. |
| `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | `kotlinx-coroutines.version` | Apache-2.0. The Kotlin fixture only (#1007): the `runBlocking` rule is proven against the call site kotlinc really emits and the dispatcher workers kotlinx really starts. A stand-in by the same names was all #993 had, and the first `runBlocking` weaver matched a name kotlinx 1.11 no longer compiles to; only the real library showed it. |
| `org.jgroups:jgroups` | `jgroups.version` | Apache-2.0. The agent-pair lane (#1707) and `AgentPairLibraryDefectTest`, which the usefulness comparison runs (#2083). `NAKACK2` counts sent messages with `++` on a plain `int` from every sending thread, a confirmed lost update. One in-JVM channel on `SHARED_LOOPBACK`, so no network. |
| `org.apache.mina:mina-core` | `mina.version` | Apache-2.0. The agent-pair lane (#1707) and `AgentPairLibraryDefectTest` (#2083). `TextLineEncoder` shares one `CharsetEncoder` per session between writing threads, a confirmed message loss, and the only corpus library that reaches `SHARED_CHARSET_CODER`. `ProtocolCodecSession` stands in for the socket. |
| `org.apache.datasketches:datasketches-java` | `datasketches.version` | Apache-2.0. `LibraryDefectKnownMissTest` only (#1707). `compact()` on a shared theta sketch throws while other threads write, and no detector names it. Held at 7.0.1, the newest release the Java 21 leg can load; `versions/pom.xml` has the reason. |
| `org.mybatis:mybatis` | `mybatis.version` | Apache-2.0. `LinearizabilityLibraryDefectTest` only (#1718). Its second-level cache can keep a row older than the last committed write. Every access is legal, so no detector sees it; `OperationHistory` does. |
| `com.h2database:h2` | `h2.version` | MPL-2.0 or EPL-1.0. The same test, the in-memory database MyBatis reads, and test scope in eight regression builds under `async-findings/regressions/` (openjpa, ebean, spring-integration-jdbc, spring-modulith, jberet, cayenne, shardingsphere, r2dbc-pool), where it follows this shared pin. |
| `com.nimbusds:nimbus-jose-jwt` | `nimbus-jose-jwt.version` | Apache-2.0. The same test only: its caching key source can answer from a fetch that began before the lookup did. |
| `com.jayway.jsonpath:json-path` | `json-path.version` | Apache-2.0. `CacheLimitLibraryDefectTest` only (#1719). Its default path cache grows past its limit under concurrent reads, a confirmed defect. |
| `org.hdrhistogram:HdrHistogram` | `hdrhistogram.version` | CC0-1.0 or BSD-2-Clause. `InterruptSwallowingLibraryDefectTest` only (#1874). `WriterReaderPhaser.flipPhase` drops the caller's interrupt. |
| `org.eclipse.collections:eclipse-collections` | `eclipse-collections.version` | EPL-1.0 or EDL-1.0. The same test only (#1878). Its `ConcurrentHashMap` resize swallows the caller's interrupt. |
| `org.apache.commons:commons-jcs3-core` | `commons-jcs3.version` | Apache-2.0. `CommonsJcsLibraryDefectTest` only (#1876). `putSafe` lets two callers win one key. |
| `org.apache.commons:commons-configuration2` | `commons-configuration2.version` | Apache-2.0. `CommonsConfigurationLibraryDefectTest` only (#1877). `getList` throws `ConcurrentModificationException` under the `ReadWriteSynchronizer`. |
| `io.prometheus:prometheus-metrics-core` | `prometheus-metrics.version` | Apache-2.0. `PrometheusClientLibraryDefectTest` only (#1880). `inc()` racing `clear()` throws or loses later increments. |
| `org.quartz-scheduler:quartz` | `quartz.version` | Apache-2.0. `QuartzLibraryDefectTest` only (#1882). `deleteJob` throws when its one-shot trigger completes during the call. |
| `io.dropwizard.metrics:metrics-core` | `dropwizard-metrics.version` | Apache-2.0. `DropwizardMetricsLibraryDefectTest` only (#1883). `counter` racing `remove` throws a false type error. |
| `org.apache.sshd:sshd-core` | `sshd.version` | Apache-2.0. `InterruptSwallowingLibraryDefectTest` only (#1889). `ClientChannel.waitFor` and `awaitUninterruptibly` drop the caller's interrupt. |
| `org.flywaydb:flyway-core` | `flyway.version` | Apache-2.0. The same test only (#1891). Schema creation retries drop the caller's interrupt. |
| `org.liquibase:liquibase-core` | `liquibase.version` | FSL-1.1-ALv2. `LiquibaseLibraryDefectTest` only (#1892). Concurrent `update()` calls leave changelog locks held. |
| `io.agroal:agroal-pool` | `agroal.version` | Apache-2.0. `ConnectionPoolLibraryDefectTest` only (#1895, #1896). Closing a connection commits its open transaction; two concurrent closes break the pool. |
| `org.vibur:vibur-dbcp` | `vibur-dbcp.version` | Apache-2.0. The same test only (#1898). Closing a connection never rolls back; the next borrower commits the half. |
| `org.apache.velocity:velocity-engine-core` | `velocity.version` | Apache-2.0. `VelocityLibraryDefectTest` only (#1913). `DuckType` caches are plain `HashMap`s written by every rendering thread. |
| `org.apache.camel:camel-core` | `camel.version` | Apache-2.0. `CamelLibraryDefectTest` only (#1914). Filter and choice counters are plain `long` increments. |
| `org.springframework.security:spring-security-web` | `spring-security.version` | Apache-2.0. `SpringSecurityLibraryDefectTest` only (#1890). Simultaneous logins bypass `maximumSessions`. |
| `org.springframework:spring-test`, `jakarta.servlet:jakarta.servlet-api` | `spring.version`, `jakarta-servlet.version` | Apache-2.0; EPL-2.0 or GPL-2.0 with Classpath Exception. The same test only: mock requests and sessions for the login. |
| `org.eclipse.jgit:org.eclipse.jgit` | `jgit.version` | EDL-1.0 (BSD-3-Clause). `JGitLibraryDefectTest` only (#1908). On reftable, two compare-and-swaps can win one tip. |
| `com.netflix.hollow:hollow` | `hollow.version` | Apache-2.0. `HollowLibraryDefectTest` only (#1928). `HollowSparseIntegerSet` loses ids under delta updates. |
| `org.cojen:tupl`, `org.cojen:cojen-maker`, `org.cojen:cojen-dirmi` | `tupl.version`, `cojen-maker.version`, `cojen-dirmi.version` | AGPL-3.0 (Tupl), Apache-2.0. Test scope in the isolated `async-findings/regressions/tupl/` build only (#1933, #1934), which is never packaged or published, so nothing is distributed with Tupl in it. Pinned on purpose to 1.9.1, the version the defects were found on. |
| `org.springframework.statemachine:spring-statemachine-core` | `spring-statemachine.version` | Apache-2.0. Test scope in `async-findings/regressions/spring-statemachine/` only (#1907). Pinned on purpose to 4.0.2, which brings its own Spring 6.2; corpus-eval is on Spring 7. |
| `com.orientechnologies:orientdb-core` | `orientdb.version` | Apache-2.0. Test scope in `async-findings/regressions/orientdb/` only (#1915). Pinned on purpose to 3.2.58, which does not start on JDK 25. |
| `org.axonframework:axon-eventsourcing` | `axon.version` | Apache-2.0. Test scope in `async-findings/regressions/axon/` only (#1893). Pinned on purpose to 5.4.2. |
| `io.moquette:moquette-broker`, `org.eclipse.paho:org.eclipse.paho.client.mqttv3` | `moquette.version`, `paho-mqttv3.version` | Apache-2.0 and EPL-1.0; EPL-2.0. Test scope in `async-findings/regressions/moquette/` only (#1911). Moquette pinned to 0.17, the newest on Maven Central; 0.18.x, which #1910 needs, is published only on GitHub. Its open-range `com.bugsnag:bugsnag` dependency is excluded, and its telemetry is turned off in the test. |
| `org.eclipse.milo:milo-sdk-server`, `org.eclipse.milo:milo-sdk-client` | `milo.version` | EPL-2.0. Test scope in `async-findings/regressions/milo/` only (#1948). Pinned to 1.1.8, the newest final release on Maven Central (1.2.0-RC4 is a release candidate), the version report 91 measured. |
| `io.rsocket:rsocket-core`, `rsocket-transport-netty` | `rsocket.version` | Apache-2.0. Test scope in `async-findings/regressions/rsocket/` only (#1953). Pinned on purpose to 1.1.5, the newest on Maven Central (2026-12-22) and the version report 93 measured. |
| `com.hivemq:hivemq-mqtt-client`, `hivemq-community-edition-embedded` | `hivemq-client.version`, `hivemq-broker.version` | Apache-2.0. Test scope in `async-findings/regressions/hivemq-client/` only (#1951): the client under test and the broker it talks to, usage statistics off. The client is pinned on purpose to 1.4.2, the newest on Maven Central (2026-12-22) and the version report 92 measured; the broker is the newest release, 2026.6. |
| `org.janusgraph:janusgraph-core`, `-berkeleyje`, `-inmemory` | `janusgraph.version` | Apache-2.0 (BerkeleyJE comes in transitively). Test scope in `async-findings/regressions/janusgraph/` only (#1926, #1927). Pinned on purpose to 1.2.0. |
| `org.eclipse.rdf4j:rdf4j-repository-sail`, `-sail-memory`, `-sail-nativerdf`, `-sail-lmdb` | `rdf4j.version`, `rdf4j-milestone.version` | EDL-1.0 (BSD-3-Clause); `-sail-lmdb` brings LWJGL and its LMDB natives, BSD-3-Clause. MapDB's open ranges (Kotlin stdlib, Eclipse Collections, Guava) are pinned in both builds' dependencyManagement, at what they resolved to, so no build asks a snapshot repository. Test scope in `async-findings/regressions/rdf4j/` (6.1.0, #1921..#1924) and `rdf4j-milestone/` (6.2.0-M4, #1925) only. The milestone is pinned on purpose: #1925 is a defect of the 6.2.0 pre-releases. |
| `org.apache.artemis:artemis-server`, `artemis-core-client` | `artemis.version` | Apache-2.0. Test scope in `async-findings/regressions/artemis/` only (#1894). Pinned on purpose to 2.57.0; in-VM connector, disk-usage blocking off. |
| `org.apache.qpid:qpid-broker-core`, `-plugins-amqp-1-0-protocol`, `-plugins-memory-store`, `qpid-jms-client` | `qpid-broker.version`, `qpid-jms.version` | Apache-2.0. Test scope in `async-findings/regressions/qpid-broker/` only (#1929). Pinned on purpose to 10.1.1 and 2.11.0; memory store. |
| `org.apache.openjpa:openjpa`, `openjpa-maven-plugin` | `openjpa.version` | Apache-2.0. Test scope and build-time enhancement in `async-findings/regressions/openjpa/` only (#1897). Pinned on purpose to 4.2.0. |
| `io.ebean:ebean`, `ebean-h2`, `ebean-maven-plugin` | `ebean.version`, `ebean-maven-plugin.version` | Apache-2.0. `async-findings/regressions/ebean/` only (#1903); `ebean` is compile scope there because the enhancer reads its version from it. Pinned on purpose to 19.6.0. |
| `org.springframework.integration:spring-integration-jdbc` | `spring-integration.version` | Apache-2.0. Test scope in `async-findings/regressions/spring-integration-jdbc/` only (#1900, #1901). Pinned on purpose to 7.2.0. |
| `org.springframework.modulith:spring-modulith-starter-jdbc`, `org.springframework.boot:spring-boot-starter-jdbc` | `spring-modulith.version`, `spring-boot.version` | Apache-2.0. Test scope in `async-findings/regressions/spring-modulith/` only (#1902). Pinned on purpose to Modulith 2.2.0 on Boot 4.2.0, the versions the report used. |
| `org.springframework.batch:spring-batch-core`, `org.springframework:spring-jdbc`, `io.zonky.test:embedded-postgres` (binaries BOM), `org.postgresql:postgresql` | `spring-batch.version`, `spring-batch-framework.version` (7.1.0, the Framework release spring-batch-core 6.1.0 brings, pinned with it), `embedded-postgres.version`, `embedded-postgres-binaries.version`, `postgresql.version` | Apache-2.0; Apache-2.0; BSD-2-Clause. Test scope in `async-findings/regressions/spring-batch/` and `datanucleus/` only (#1899, #1906). PostgreSQL runs from binaries packaged as jars on Maven Central, no Docker. Both builds also use `slf4j-nop` (`slf4j.version`), and spring-batch HikariCP (`hikaricp.version`), on the shared pins. |
| `org.datanucleus:datanucleus-core`, `-rdbms`, `-api-jakarta`, `jakarta.persistence`, `datanucleus-maven-plugin` | `datanucleus.version`, `datanucleus-api-jakarta.version`, `datanucleus-jakarta-persistence.version`, `datanucleus-maven-plugin.version` | Apache-2.0; EDL-1.0 for `jakarta.persistence`. Test scope and build-time enhancement in `async-findings/regressions/datanucleus/` only (#1906). Pinned on purpose to 6.0.11. |
| `org.jberet:jberet-se`, `jberet-core`, Weld SE, JBoss Marshalling, `wildfly-security-manager`, the Jakarta Batch, CDI, Inject and Transaction APIs, `jboss-logging` | `jberet.version` and eight helper properties, each the newest stable release when added (Weld 7.0.0.Final, where report 64 ran 6.0.4.Final) | EPL-2.0 (JBeret, Jakarta Transaction: or GPL-2.0 with Classpath Exception), Apache-2.0 for the rest; `wildfly-security-manager` names no licence of its own (its parent's is a placeholder), unverified. Test scope in `async-findings/regressions/jberet/` only (#1904). JBeret pinned on purpose to 3.2.0.Final. |
| `org.apache.cayenne:cayenne-server` | `cayenne.version` | Apache-2.0. Test scope in `async-findings/regressions/cayenne/` only (#1905). Pinned on purpose to 4.2.3. |
| `org.apache.paimon:paimon-bundle` | `paimon.version` | Apache-2.0. Test scope in `async-findings/regressions/paimon/` only (#1919). Pinned on purpose to 2.1.1; local warehouse, Avro files, no Hadoop. |
| `org.apache.ignite:ignite-runner`, `ignite-api` | `ignite3.version` | Apache-2.0 (the Gradle-generated poms name none; the repository's licence). Test scope in `async-findings/regressions/ignite3/` only (#1917). Pinned on purpose to 3.1.0; one embedded node. |
| `com.alipay.sofa:jraft-rheakv-core` | `sofa-jraft.version` | Apache-2.0. Test scope in `async-findings/regressions/sofa-jraft/` only (#1916). Pinned on purpose to 1.4.1; three loopback nodes. |
| `org.apache.hudi:hudi-java-client`, Hadoop client API and runtime, `parquet-avro`, `avro`, `kryo-shaded` | `hudi.version`, `hudi-hadoop.version`, `hudi-parquet.version`, `hudi-avro.version`, `hudi-kryo.version` | Apache-2.0; `kryo-shaded` BSD-3-Clause. Test scope in `async-findings/regressions/hudi/` only (#1920). Hudi pinned on purpose to 1.2.1; Avro held at 1.11.5 because 1.12 refuses Hudi's archived timeline classes. |
| `io.delta:delta-kernel-api`, `delta-kernel-defaults`, Hadoop client API and runtime | `delta-kernel.version`, `delta-hadoop.version` | Apache-2.0. Test scope in `async-findings/regressions/delta-kernel/` only (#1909). Pinned on purpose to 4.4.1. |
| `org.apache.rocketmq:rocketmq-broker`, `rocketmq-namesrv`, `rocketmq-client` | `rocketmq.version` | Apache-2.0. Test scope in `async-findings/regressions/rocketmq/` only (#1918). Pinned on purpose to 5.5.1; embedded name server and broker on loopback. |
| `org.apache.thrift:libthrift` | `thrift.version` | Apache-2.0. Test scope in `async-findings/regressions/thrift/` only (#2037..#2039). Pinned on purpose to 0.25.0; loopback servers. |
| `org.apache.shardingsphere:shardingsphere-jdbc` and six of its modules | `shardingsphere.version` | Apache-2.0. Test scope in `async-findings/regressions/shardingsphere/` only (#2005..#2007), on two embedded H2 shards (`h2.version`, `hikaricp.version`, shared pins). Pinned on purpose to 5.5.3. |
| `io.helidon.config:helidon-config`, `io.helidon.webserver:helidon-webserver`, `io.helidon.webclient:helidon-webclient` | `helidon.version` | Apache-2.0. Test scope in `async-findings/regressions/helidon/` only (#2002..#2004), on JDK 27. Pinned on purpose to 27.0.2. |
| `io.micronaut:micronaut-inject`, `-context`, `-runtime`, `-inject-java` (annotation processor) | `micronaut.version` | Apache-2.0. Test scope in `async-findings/regressions/micronaut/` only (#2000, #2001), on JDK 25. Pinned on purpose to 5.3.0. |
| `io.quarkus.arc:arc`, `arc-processor` | `quarkus-arc.version` | Apache-2.0. Test scope in `async-findings/regressions/quarkus-arc/` only (#2011); the processor runs in the test JVM. Pinned on purpose to 4.0.1. |
| `io.smallrye:smallrye-fault-tolerance-standalone` | `smallrye-fault-tolerance.version` | Apache-2.0. Test scope in `async-findings/regressions/smallrye-fault-tolerance/` only (#2018, #2019). Pinned on purpose to 7.1.1. |
| `io.github.openfeign:feign-core`, `feign-java11` | `openfeign.version` | Apache-2.0. Test scope in `async-findings/regressions/openfeign/` only (#2025, #2026); loopback JDK HTTP server. Pinned on purpose to 13.19. |
| `io.r2dbc:r2dbc-pool`, `r2dbc-h2`, `io.projectreactor.addons:reactor-pool`, `io.projectreactor:reactor-core` | `r2dbc-pool.version`, `r2dbc-h2.version`, `r2dbc-reactor-pool.version`, `r2dbc-reactor-core.version` | Apache-2.0. Test scope in `async-findings/regressions/r2dbc-pool/` only (#2016, #2017), over in-memory H2 (`h2.version`, shared pin). Pinned on purpose to 1.0.2.RELEASE, on the reactor versions report 142 ran. |
| `org.apache.dubbo:dubbo` | `dubbo.version` | Apache-2.0. Test scope in `async-findings/regressions/dubbo/` only (#2012); calls in the JVM, QoS off, no registry, netty-all native artifacts excluded. Pinned on purpose to 3.3.7. |
| `org.eclipse.angus:angus-mail` | `angus-mail.version` | EPL-2.0 or GPL-2.0 with Classpath Exception or EDL-1.0. Test scope in `async-findings/regressions/angus-mail/` only (#2027); no mail server. Pinned on purpose to 2.0.5. |
| `org.glassfish.jersey` Grizzly container, HK2, SSE and client | `jersey.version` | EPL-2.0 (or GPL-2.0 with Classpath Exception, EDL-1.0). Test scope in `async-findings/regressions/jersey/` only (#2029); loopback server. Pinned on purpose to 4.0.3. |
| `org.apache.geode:geode-core` | `geode.version` | Apache-2.0. Test scope in `async-findings/regressions/geode/` only (#2030); one cache, no locator, mcast-port 0, HTTP and JMX off. Pinned on purpose to 2.0.4. |
| `org.apache.opennlp:opennlp-tools`, `opennlp-models-sentdetect-en` | `opennlp.version`, `opennlp-models.version` | Apache-2.0. Test scope in `async-findings/regressions/opennlp/` only (#2031); the model is served from loopback, never the real host. Pinned on purpose to 3.0.0. |
| `org.apache.arrow:arrow-memory-core`, `arrow-memory-unsafe` | `arrow.version` | Apache-2.0. Test scope in `async-findings/regressions/arrow/` only (#2035). Pinned on purpose to 20.0.0. |
| `redis.clients:jedis`, `com.github.fppt:jedis-mock` | `jedis.version`, `jedis-mock.version` | MIT, Apache-2.0. Test scope in `async-findings/regressions/jedis/` only (#1988); jedis-mock is an in-JVM Redis-protocol server on loopback, the newest stable when added. Jedis pinned on purpose to 8.1.0. |
| `org.neo4j:neo4j` | `neo4j.version` | GPL-3.0-or-later. Test scope in the isolated `async-findings/regressions/neo4j/` build only (#1990), which is never packaged or published, so nothing is distributed with Neo4j in it. Bolt, HTTP, fleet discovery and usage reporting off. Pinned on purpose to 2026.10.2. |
| `org.lmdbjava:lmdbjava` (with `org.lmdbjava:native`, OpenLDAP Public License 2.8) | `lmdbjava.version` | Apache-2.0. Test scope in `async-findings/regressions/lmdbjava/` only (#1991), with `async-test-agent` for the controlled schedule. Pinned on purpose to 0.9.3. |
| `com.oracle.coherence.ce:coherence` | `coherence.version` | UPL-1.0. Test scope in `async-findings/regressions/coherence/` only (#1994); one member, well-known address 127.0.0.1, no multicast, management off. Pinned on purpose to 26.10. |
| `org.apache.cxf:cxf-rt-transports-http` | `cxf.version` | Apache-2.0. Test scope in `async-findings/regressions/cxf/` only (#1995); no server. Pinned on purpose to 4.2.4. |
| `org.apache.calcite:calcite-core`, `org.apache.calcite.avatica:avatica-core` | `calcite.version`, `calcite-avatica.version` | Apache-2.0. Test scope in `async-findings/regressions/calcite/` only (#2020); in-memory schema. Pinned on purpose to 1.42.0 and the Avatica it declares. |
| `org.apache.solr:solr-core`, `solr-solrj` | `solr.version` | Apache-2.0. Test scope in `async-findings/regressions/solr/` only (#1996); embedded, core under `target/`. Pinned on purpose to 10.1.0. |
| `org.apache.ignite:ignite-core` | `ignite2.version` | Apache-2.0. Test scope in `async-findings/regressions/ignite/` only (#2014); one node on loopback, the update notifier off. Pinned on purpose to 2.18.0. |
| `io.dropwizard.metrics:metrics-core` (regression build) | `dropwizard-metrics-regression.version` | Apache-2.0. Test scope in `async-findings/regressions/dropwizard-metrics/` only (#1875); its own pin, apart from the corpus's `dropwizard-metrics.version`, so a bump there cannot move it off 4.2.40. |
| `org.apache.tinkerpop:tinkergraph-gremlin` | `tinkerpop.version` | Apache-2.0. Test scope in `async-findings/regressions/tinkerpop/` only (#1930..#1932). Pinned on purpose to 3.8.3. |
| Groovy (`org.apache.groovy:groovy`, `gmavenplus-plugin`) | `groovy.version`, `gmavenplus-plugin.version` | The Groovy fixture (plain JUnit 5, not Spock). |
| Scala 3 (`scala3-library_3`, `scala-maven-plugin`) | `scala.version`, `scala-maven-plugin.version` | The Scala fixture. |
| Clojure (`org.clojure:clojure`, `clojure-maven-plugin`) | `clojure.version`, `clojure-maven-plugin.version` | The Clojure fixture; `gen-class` AOT is the only way to put JUnit annotations on a Clojure class. |

## 6. Corpus subjects

Third-party libraries that [`corpus-eval/`](../corpus-eval) exercises as *subjects* rather than
uses as tools. They are on that standalone module's test classpath only: nothing in the reactor,
the published artifacts or the Gradle derivation resolves them, and a consumer never meets them.
The module picks classes whose own javadoc states a thread-safety contract, which is what makes it
possible to say whether a finding on them is a true or a false positive
([corpus-eval.md](analysis/corpus-eval.md)).

| Library | Property (in `corpus-eval/pom.xml`) | Why it is here |
|---|---|---|
| `org.apache.commons:commons-lang3` | `commons-lang3.version` | Apache-2.0. Supplies six subjects with per-class contracts, from `MutableInt` ("this method is not thread safe") to `FastDateFormat` ("fast and thread-safe version of SimpleDateFormat"). |
| `org.apache.commons:commons-collections4` | `commons-collections4.version` | Apache-2.0. Eleven map, bag and comparator subjects, including the `SynchronizedBag` decorator as a documented-safe case and `LRUMap` as a documented-unsafe one. |
| `com.google.guava:guava` | `guava.version` | Apache-2.0. Sixteen subjects spanning both contracts, and the source of the lock-free internals (`LocalCache`, `AbstractFutureState`) that the eval measures the noise floor against. |
| `com.fasterxml.jackson.core:jackson-databind` | `jackson.version` | Apache-2.0. Four subjects and the only class in the corpus that states both contracts about itself: `ObjectMapper` is documented safe once configured and documented unsafe once reconfigured, which is one subject each. `ObjectReader` and `ObjectWriter` add the immutable mutant-factory idiom. |
| `com.github.ben-manes.caffeine:caffeine` | `caffeine.version` | Apache-2.0. Two documented-safe subjects: the cache itself and its `asMap()` view, whose javadoc promises a computation runs atomically. A cache with its own eviction machinery is a shape no other corpus subject has. |
| `io.netty:netty-buffer` | `netty.version` | Apache-2.0. One documented-safe subject, the pooled allocator. Deliberately only the allocator: `ByteBuf` implementations state no thread-safety contract of their own, so putting them in the same bucket would dilute the documented-safe denominator with classes whose ground truth is inferred. |
| `org.springframework:spring-core` | `spring.version` | Apache-2.0. One documented-safe subject, `ConcurrentReferenceHashMap`, whose javadoc claims the design constraints of `ConcurrentHashMap`. Lock-striped segments over reference-typed entries, which is another mechanism the corpus had no subject for. |
| `com.zaxxer:HikariCP` | `hikaricp.version` | Apache-2.0. Recording lane, and the connection pool of `async-findings/regressions/spring-batch/` (#1899) and `shardingsphere/` (#2005..#2007), which follow this shared pin. A real connection pool is the one shape the corpus could not reach any other way: `JdbcConnectionSharedDetector` is recording-fed, so its exposure was zero, and a pool is the documented *fix* the detector's own message recommends while looking exactly like the defect it reports. It is not in the unmodified lanes because a pool needs something to pool, and a stub `DataSource` would break their claim that no line of the subject is ours. |
| `org.apache.groovy:groovy` | `groovy.version` | Apache-2.0, and every dependency it declares is optional, so it adds one jar. Agent-pair lane only (#545). `StringGroovyMethods.getCount(Matcher)` calls `reset()` and `find()` on the `Matcher` its caller passes, in Groovy's own class file, which makes it the one public API across the surveyed libraries that lets `SHARED_MATCHER` be measured on a library call site: every corpus library before it builds a `Matcher` per call. Groovy states no thread-safety contract of its own; the ground truth is `java.util.regex.Matcher`'s ("not safe for use by multiple concurrent threads"), the same kind of evidence as the commons-lang3 `FormattableUtils` pair. |
| `net.java.dev.jna:jna` | `jna.version` | Apache-2.0 or LGPL-2.1, at the user's choice; one jar carrying its own `jnidispatch` for Windows, Linux and macOS. Agent-pair lane only (#2195). With direct mapping (`Native.register`) a class's own `static native` methods are bound to a C function, so the two `agent_jniCall_*` rows make a real JNI call that blocks in the kernel (`usleep`, or kernel32's `Sleep`) from a woven class, which is the call site `NativeCallWeaver` rewrites. A JDK class has no public native method that blocks, and a native library of the repo's own would need a C toolchain on every CI runner. It is a body call site, so lane five and `LibraryReach` leave it out. |
| `org.apache.commons:commons-pool2` | `commons-pool2.version` | Apache-2.0, no runtime dependencies. The agent-pair lane (#2183) and `CommonsPool2IsReadableTest`, which checks that the private names the library reads exist in the real pools (#2212). The two `agent_genericObjectPool_*` rows borrow and return a connection through the real `GenericObjectPool`, whose `borrowObject` and `returnObject` the agent weaves at the call site, with a factory that resets the connection in `passivateObject` on the returning thread and `activateObject` on the borrowing one (#2208): the pool-frame excuse is proven against the pool it was written for, not a look-alike. A body call site, so lane five and `LibraryReach` leave it out. |
| `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | `kotlinx-coroutines.version` | Apache-2.0. Agent-pair lane only (#1007). The two `agent_nettyThread_runBlocking*` rows call its real `BuildersKt.runBlockingK` from the test body on a Netty event-loop thread, the Ktor-on-Netty shape, so the woven call site is the one a Kotlin caller compiles to. It is a body call site, like the JCTools hand-off, so lane five and `LibraryReach` leave it out. |
