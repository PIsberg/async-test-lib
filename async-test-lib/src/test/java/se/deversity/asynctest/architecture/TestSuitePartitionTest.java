package se.deversity.asynctest.architecture;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The test suites ({@code -Dsuite=core|detectors|agent|governance} in Maven, {@code -Psuite=} in
 * Gradle) split the tests so CI can run them side by side and a developer can run the one they
 * are changing. Split runs are only safe if every test class lands in exactly one suite: a class
 * in none never runs in a split CI build, and that failure is silent, because the suites that do
 * run stay green. So core is defined as the complement of the package suites, and this pins that
 * complement, the Surefire defaults each suite keeps, the per-module skips behind the agent suite,
 * and the Gradle twin.
 */
class TestSuitePartitionTest {

    private static final Pattern PROFILE = Pattern.compile(
            "<profile>\\s*<id>suite-([a-z]+)</id>(.*?)</profile>", Pattern.DOTALL);
    private static final Pattern MODULE_PROFILE = Pattern.compile(
            "<profile>\\s*<id>[a-z-]+</id>(.*?)</profile>", Pattern.DOTALL);
    private static final List<String> SUREFIRE_DEFAULT_NAMES =
            List.of("Test*.java", "*Test.java", "*Tests.java", "*TestCase.java");
    private static final String NESTED = "**/*$*";

    @Test
    @DisplayName("Maven and Gradle offer the same four suites")
    void theSuitesAreTheSameInBothBuilds() {
        Set<String> maven = suiteProfiles().keySet();
        assertEquals(Set.of("core", "detectors", "agent", "governance"), maven,
                "pom.xml's suite-* profiles changed; update build.gradle.kts, docs/BUILDING.md and this test");
        String gradle = read(repoRoot().resolve("build.gradle.kts"));
        for (String suite : maven) {
            assertTrue(gradle.contains("\"" + suite + "\""),
                    "build.gradle.kts's -Psuite switch has no \"" + suite + "\" arm; the two builds would run different tests");
        }
    }

    @Test
    @DisplayName("core excludes exactly the packages the package suites take, so every class is in one suite")
    void coreIsTheComplementOfThePackageSuites() {
        Map<String, String> profiles = suiteProfiles();
        Set<String> taken = new TreeSet<>();
        for (String suite : List.of("detectors", "governance")) {
            String dir = packageDirOf(suite, property(profiles.get(suite), "suite.includes"));
            assertTrue(taken.add(dir), suite + " takes a package another suite already takes: " + dir);
        }
        List<String> coreExcludes = split(property(profiles.get("core"), "suite.excludes"));
        assertTrue(coreExcludes.contains(NESTED),
                "core's excludes dropped " + NESTED + ", so it would run the nested EngineTestKit subjects directly");
        Set<String> excluded = coreExcludes.stream().filter(p -> !p.equals(NESTED))
                .map(p -> p.replaceAll("/\\*\\*$", "")).collect(Collectors.toCollection(TreeSet::new));
        assertEquals(taken, excluded,
                "core must exclude exactly the packages detectors and governance include: a package in "
                        + "neither list runs twice, one excluded by core and taken by no suite never runs");
        assertEquals(NESTED, property(pom(), "suite.excludes"),
                "the default suite.excludes is Surefire's own default; the package suites rely on it");
    }

    @Test
    @DisplayName("each package suite is Surefire's default test names under one package that has tests")
    void eachPackageSuiteSelectsTests() {
        Map<String, String> profiles = suiteProfiles();
        String gradle = read(repoRoot().resolve("build.gradle.kts"));
        for (String suite : List.of("detectors", "governance")) {
            String dir = packageDirOf(suite, property(profiles.get(suite), "suite.includes"));
            Path tests = repoRoot().resolve("async-test-lib/src/test/java").resolve(dir);
            assertTrue(countTests(tests) > 0,
                    suite + " selects " + dir + ", which holds no *Test.java: the suite would run nothing and pass");
            String dotted = dir.replace('/', '.') + ".*";
            assertTrue(gradle.contains("includeTestsMatching") && gradle.contains("\"" + dotted + "\""),
                    "build.gradle.kts must include " + dotted + " for " + suite);
            // core drops the package with the task's class-file pattern, which Gradle applies while it
            // scans for test classes. A filter's excludeTestsMatching is applied inside the test worker,
            // and with forkEvery = 1 each excluded class still cost a JVM: the 300 classes of the two
            // packages added about 390 s to CI's Gradle core shard (PR #2126).
            assertTrue(gradle.contains("\"" + dir + "/**\""),
                    "build.gradle.kts must exclude(\"" + dir + "/**\") from core, at class scan time");
        }
        assertFalse(gradle.contains("excludeTestsMatching(\"se.deversity.asynctest."),
                "core must not exclude a package with excludeTestsMatching: under forkEvery = 1 every excluded "
                        + "class still starts a JVM");
    }

    @Test
    @DisplayName("the agent suite is the async-test-agent module: the other modules skip under it, it skips under core")
    void theAgentSuiteIsAModule() {
        assertTrue(skipsUnder("async-test-lib", "agent"), "async-test-lib must skip its tests under -Dsuite=agent");
        assertTrue(skipsUnder("async-test-analysis", "agent"), "async-test-analysis must skip its tests under -Dsuite=agent");
        assertTrue(skipsUnder("async-test-agent", "core"), "async-test-agent must skip its tests under -Dsuite=core");
        assertTrue(countTests(repoRoot().resolve("async-test-agent/src/test/java")) > 0,
                "async-test-agent holds no *Test.java; the agent suite would run nothing and pass");
    }

    @Test
    @DisplayName("every suite skips the JaCoCo check, and is declared after e2e so that skip wins")
    void aSuiteDoesNotGateWholeSuiteCoverage() {
        String pom = pom();
        int e2e = pom.indexOf("<id>e2e</id>");
        for (Map.Entry<String, String> profile : suiteProfiles().entrySet()) {
            assertEquals("true", property(profile.getValue(), "jacoco.check.skip"),
                    "suite-" + profile.getKey() + " runs part of the tests and must not hold them to the 70%/65% gate");
            assertTrue(pom.indexOf("<id>suite-" + profile.getKey() + "</id>") > e2e,
                    "suite-" + profile.getKey() + " is declared before e2e, whose jacoco.check.skip=false would win in CI");
        }
    }

    @Test
    @DisplayName("the agent jar's integration test runs in the agent suite and no other")
    void onlyTheAgentSuiteRunsTheIntegrationTests() {
        // Failsafe's includes are not the suite's: without skipITs, AgentJarPremainIT ran in every
        // suite that builds async-test-agent, three times per JDK in CI, and the shards' identical
        // failsafe-reports paths raced each other when Test Suite downloaded them into one tree,
        // which left a corrupt TEST-*.xml for the skipped-tests gate (PR #2126, JDK 27).
        for (Map.Entry<String, String> suite : suiteProfiles().entrySet()) {
            if (suite.getKey().equals("agent")) {
                assertFalse(suite.getValue().contains("<skipITs>"),
                        "suite-agent must run the agent module's integration tests");
            } else {
                assertTrue(suite.getValue().contains("<skipITs>true</skipITs>"),
                        "suite-" + suite.getKey() + " must set skipITs: only the agent suite runs AgentJarPremainIT");
            }
        }
    }

    @Test
    @DisplayName("a misspelt -Dsuite fails the build instead of running all four suites")
    void anUnknownSuiteFails() {
        String pom = pom();
        Matcher m = PROFILE.matcher(pom);
        String unknown = null;
        while (m.find()) {
            if (m.group(1).equals("unknown")) {
                unknown = m.group(2);
            }
        }
        assertTrue(unknown != null, "pom.xml lost suite-unknown, so -Dsuite=detector would quietly run everything");
        assertTrue(unknown.contains("<name>suite</name>") && !unknown.contains("<value>"),
                "suite-unknown must activate on any -Dsuite");
        assertEquals("true", property(unknown, "suite.failIfNoTests"));
        assertTrue(pom.indexOf("<id>suite-unknown</id>") < pom.indexOf("<id>suite-core</id>"),
                "suite-unknown must be declared before the real suites, which override it");
        assertTrue(pom.contains("<failIfNoTests>${suite.failIfNoTests}</failIfNoTests>"),
                "Surefire's failIfNoTests must read suite.failIfNoTests: as a profile property alone it was ignored");
        for (Map.Entry<String, String> suite : suiteProfiles().entrySet()) {
            assertEquals("false", property(suite.getValue(), "suite.failIfNoTests"),
                    "suite-" + suite.getKey() + " must reset suite.failIfNoTests, or a module it selects nothing in fails");
        }
    }

    private static boolean skipsUnder(String module, String suite) {
        Matcher m = MODULE_PROFILE.matcher(read(repoRoot().resolve(module).resolve("pom.xml")));
        while (m.find()) {
            String body = m.group(1);
            if (body.contains("<value>" + suite + "</value>") && body.contains("<skipTests>true</skipTests>")) {
                return true;
            }
        }
        return false;
    }

    /** The one package directory a suite's includes cover, checking each include is a Surefire default name under it. */
    private static String packageDirOf(String suite, String includes) {
        Set<String> dirs = new TreeSet<>();
        List<String> names = new ArrayList<>();
        for (String include : split(includes)) {
            int at = include.indexOf("/**/");
            assertTrue(at > 0, suite + "'s include " + include + " is not <package dir>/**/<name>");
            dirs.add(include.substring(0, at));
            names.add(include.substring(at + 4));
        }
        assertEquals(1, dirs.size(), suite + " should take one package: " + dirs);
        assertEquals(SUREFIRE_DEFAULT_NAMES, names,
                suite + " should keep Surefire's default test names, or a test core runs would run in no suite");
        return dirs.iterator().next();
    }

    private static Map<String, String> suiteProfiles() {
        Map<String, String> profiles = new LinkedHashMap<>();
        Matcher m = PROFILE.matcher(pom());
        while (m.find()) {
            profiles.put(m.group(1), m.group(2));
        }
        profiles.remove("unknown");
        return profiles;
    }

    private static String property(String xml, String name) {
        Matcher m = Pattern.compile("<" + Pattern.quote(name) + ">([^<]*)</" + Pattern.quote(name) + ">").matcher(xml);
        assertTrue(m.find(), "no <" + name + "> in the block read");
        return m.group(1).strip();
    }

    private static List<String> split(String list) {
        return Arrays.stream(list.split(",")).map(String::strip).filter(s -> !s.isEmpty()).toList();
    }

    private static long countTests(Path dir) {
        if (!Files.isDirectory(dir)) {
            return 0;
        }
        try (Stream<Path> files = Files.walk(dir)) {
            return files.filter(p -> p.getFileName().toString().endsWith("Test.java")).count();
        } catch (IOException e) {
            throw new UncheckedIOException("Could not list " + dir, e);
        }
    }

    private static String pom() {
        return read(repoRoot().resolve("pom.xml"));
    }

    private static String read(Path path) {
        try {
            return Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read " + path, e);
        }
    }

    private static Path repoRoot() {
        Path dir = Path.of("").toAbsolutePath();
        for (int i = 0; i < 6 && dir != null; i++) {
            if (Files.isRegularFile(dir.resolve("pom.xml")) && Files.isDirectory(dir.resolve(".github"))) {
                return dir;
            }
            dir = dir.getParent();
        }
        throw new IllegalStateException("Could not find the reactor root above " + Path.of("").toAbsolutePath());
    }
}
