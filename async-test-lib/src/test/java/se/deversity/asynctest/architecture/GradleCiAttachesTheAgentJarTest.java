package se.deversity.asynctest.architecture;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Gradle CI job attaches the agent jar the Gradle build packages (#2094).
 *
 * <p>The Gradle build excludes {@code *IT} from {@code test}, because {@code test} runs against
 * class directories, and runs {@code AgentJarPremainIT} against its shaded jar in
 * {@code agentJarIntegrationTest} instead (#719). The workflow ran only {@code ./gradlew test}, so
 * that task existed and nothing ran it: the jar Gradle shades, with its manifest and relocations,
 * was never attached to a JVM in CI. Maven's own jar is attached by Failsafe in every
 * {@code mvn install}.
 */
class GradleCiAttachesTheAgentJarTest {

    private static final String WORKFLOW = ".github/workflows/gradle-tests.yml";

    @Test
    @DisplayName("the Gradle job runs agentJarIntegrationTest, the only place *IT runs in that build")
    void theGradleJobAttachesItsAgentJar() {
        String workflow = read(repoRoot().resolve(WORKFLOW));
        assertTrue(workflow.contains("run: ./gradlew :async-test-agent:agentJarIntegrationTest"),
                "gradle-tests.yml must run :async-test-agent:agentJarIntegrationTest, or the agent jar the "
                        + "Gradle build packages is never attached anywhere (#2094)");
        String root = read(repoRoot().resolve("build.gradle.kts"));
        assertTrue(root.contains("excludeTestsMatching(\"*IT\")"),
                "if test stops excluding *IT, this step duplicates it and can go: revisit #2094");
    }

    private static String read(Path path) {
        try {
            return Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read " + path, e);
        }
    }

    /** Walks up from the working directory to the reactor root, as Maven and Gradle both start below it. */
    private static Path repoRoot() {
        Path dir = Path.of("").toAbsolutePath();
        for (int i = 0; i < 6 && dir != null; i++) {
            if (Files.isRegularFile(dir.resolve("settings.gradle.kts"))
                    && Files.isRegularFile(dir.resolve("pom.xml"))) {
                return dir;
            }
            dir = dir.getParent();
        }
        throw new IllegalStateException("Could not find the reactor root above "
                + Path.of("").toAbsolutePath());
    }
}
