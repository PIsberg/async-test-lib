package se.deversity.asynctest.architecture;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CI runs the library's tests as one job per suite (docs/BUILDING.md#test-suites) and gathers each
 * JDK's suites into the check branch protection requires. That split is only as complete as its
 * wiring: a suite missing from a shard matrix never runs in CI, and an aggregator that stops waiting
 * for a shard, or stops checking its result, reports green over a suite that failed or never ran.
 * Both failures are silent, since every check that does run stays green, so this pins the wiring.
 */
class CiRunsEverySuiteTest {

    private static final String SUITES = "[ core, detectors, agent, governance ]";

    @Test
    @DisplayName("tests.yml runs every suite on every JDK, governance on 21 alone, and Test Suite waits for all of them")
    void theMavenShardsCoverEverySuite() {
        String tests = job(".github/workflows/tests.yml", "test-shard", "test");
        assertTrue(tests.contains("suite: " + SUITES), "test-shard must run the suites " + SUITES);
        for (String jdk : new String[] {"25", "26", "27"}) {
            assertTrue(tests.contains("- java-version: '" + jdk + "'\n            suite: governance"),
                    "governance reads the repository, so it is excluded on JDK " + jdk + " and runs on 21");
        }
        assertTrue(!tests.contains("suite: core\n") && !tests.contains("suite: detectors\n")
                        && !tests.contains("suite: agent\n"),
                "only governance may be excluded from a JDK; the other suites exercise the JDK");
        assertTrue(tests.contains("name: shard-${{ matrix.java-version }}-${{ matrix.suite }}")
                        && tests.contains("echo \"$OUTCOME\" > \"shard-outcomes/$JAVA-$SUITE\""),
                "each shard must upload its outcome under shard-<jdk>-<suite>");

        String gather = job(".github/workflows/tests.yml", "test", "test-other-os");
        assertTrue(gather.contains("needs: test-shard") && gather.contains("if: ${{ !cancelled() }}"),
                "Test Suite must wait for the shards and run when one failed, so the check turns red");
        assertTrue(gather.contains("pattern: shard-${{ matrix.java-version }}-*"),
                "Test Suite must download its own JDK's shards");
        assertTrue(gather.contains("expected=\"core detectors agent\"")
                        && gather.contains("if [ \"$JAVA\" = 21 ]; then expected=\"$expected governance\"; fi")
                        && gather.contains("shard-outcomes/$JAVA-$suite"),
                "Test Suite must fail unless every suite's shard reported success");
        assertTrue(gather.contains("skipped_tests_gate.py"), "Test Suite gates the shards' skips together");
    }

    @Test
    @DisplayName("gradle-tests.yml runs every suite and Gradle Test Suite waits for them and the build checks")
    void theGradleShardsCoverEverySuite() {
        String shards = job(".github/workflows/gradle-tests.yml", "gradle-test-shard", "gradle-build-checks");
        assertTrue(shards.contains("suite: " + SUITES), "gradle-test-shard must run the suites " + SUITES);
        assertTrue(shards.contains("./gradlew test jacocoTestReport \"-Psuite=$SUITE\""),
                "each Gradle shard must run its suite");
        String gather = job(".github/workflows/gradle-tests.yml", "gradle-test", "intellij-plugin");
        assertTrue(gather.contains("needs: [ gradle-test-shard, gradle-build-checks ]")
                        && gather.contains("if: ${{ !cancelled() }}"),
                "Gradle Test Suite must wait for the shards and the build checks, and run when one failed");
        assertTrue(gather.contains("for part in core detectors agent governance checks; do"),
                "Gradle Test Suite must fail unless every suite and the build checks reported success");
    }

    /** The text of job {@code id}, up to job {@code next}. */
    private static String job(String workflow, String id, String next) {
        String text = read(repoRoot().resolve(workflow)).replace("\r\n", "\n");
        Matcher start = Pattern.compile("(?m)^  " + Pattern.quote(id) + ":\\s*$").matcher(text);
        assertTrue(start.find(), "no '" + id + "' job in " + workflow);
        Matcher end = Pattern.compile("(?m)^  " + Pattern.quote(next) + ":\\s*$").matcher(text);
        assertTrue(end.find(start.end()), "no '" + next + "' job after '" + id + "' in " + workflow);
        return text.substring(start.start(), end.start());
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
