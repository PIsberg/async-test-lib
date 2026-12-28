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
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The weekly mutation run is several jobs, each mutating a part of the classes, and one that adds
 * their reports up and judges the threshold (#2315). A shard passes whatever it scores, so the run is
 * only as good as that last job: one that did not wait for the shards, ran without one of them, or
 * judged nothing would be green for a library whose tests stopped biting. This pins the wiring;
 * {@code mutation_shards.py --self-test}, which the job runs first, covers the arithmetic.
 */
class MutationShardsTest {

    private static final String WORKFLOW = read(repoRoot().resolve(".github/workflows/mutation.yml"));

    @Test
    @DisplayName("the matrix lists shard 1 to MUTATION_SHARDS, and each shard mutates its own part")
    void everyShardHasAJob() {
        Matcher count = Pattern.compile("(?m)^  MUTATION_SHARDS: (\\d+)$").matcher(WORKFLOW);
        assertTrue(count.find(), "mutation.yml has no MUTATION_SHARDS");
        String expected = IntStream.rangeClosed(1, Integer.parseInt(count.group(1)))
                .mapToObj(String::valueOf).collect(Collectors.joining(", ", "[ ", " ]"));
        String shard = job("mutate", "mutation-testing");

        assertTrue(shard.contains("shard: " + expected),
                "a shard without a job leaves its classes without a score; expected " + expected);
        assertTrue(shard.contains("mutation_shards.py . targets \"$SHARD\" \"$MUTATION_SHARDS\"")
                        && shard.contains("\"-DtargetClasses=$TARGETS\""),
                "each shard must mutate the classes the script gives it, and no others");
        assertTrue(shard.contains("set -o pipefail"), "mvn's exit code must survive the pipe into tee");
        assertTrue(shard.contains("name: pit-shard-${{ matrix.shard }}")
                        && shard.contains("path: async-test-lib/target/pit-reports/**"),
                "each shard must upload its report under the name the last job reads");
    }

    @Test
    @DisplayName("the score is judged over every shard, also when one failed, against the pom's threshold")
    void theLastJobJudgesTheWholeScore() {
        String score = job("mutation-testing", "concurrency-tests");

        assertTrue(score.contains("needs: mutate") && score.contains("if: ${{ !cancelled() }}"),
                "the score must wait for the shards and run when one failed, so that it is red and says which");
        assertTrue(score.contains("pattern: pit-shard-*") && score.contains("path: pit-shards"),
                "the score must read every shard's report");
        assertTrue(score.contains("mutation_shards.py . --self-test")
                        && score.contains("mutation_shards.py . score pit-shards \"$MUTATION_SHARDS\""),
                "the score must be judged over all of them");
        assertTrue(!score.contains("continue-on-error"), "a score below the threshold must fail the run");
    }

    @Test
    @DisplayName("only a shard may lower the threshold: the pom's applies to every other run")
    void thePomStillHoldsTheThreshold() {
        String pom = read(repoRoot().resolve("async-test-lib/pom.xml"));

        Matcher threshold = Pattern.compile("<pit\\.mutationThreshold>(\\d+)</pit\\.mutationThreshold>").matcher(pom);
        assertTrue(threshold.find() && Integer.parseInt(threshold.group(1)) >= 70,
                "async-test-lib/pom.xml must hold the threshold as pit.mutationThreshold");
        assertTrue(pom.contains("<mutationThreshold>${pit.mutationThreshold}</mutationThreshold>"),
                "and pitest must read it, or a full run locally passes at any score");
        assertEquals(1, WORKFLOW.split("-Dpit\\.mutationThreshold=0", -1).length - 1,
                "only the shards of mutation.yml pass 0");
    }

    /** The text of job {@code id}, up to job {@code next}. */
    private static String job(String id, String next) {
        Matcher start = Pattern.compile("(?m)^  " + Pattern.quote(id) + ":\\s*$").matcher(WORKFLOW);
        assertTrue(start.find(), "no '" + id + "' job in mutation.yml");
        Matcher end = Pattern.compile("(?m)^  " + Pattern.quote(next) + ":\\s*$").matcher(WORKFLOW);
        assertTrue(end.find(start.end()), "no '" + next + "' job after '" + id + "' in mutation.yml");
        return WORKFLOW.substring(start.start(), end.start());
    }

    private static String read(Path path) {
        try {
            return Files.readString(path, StandardCharsets.UTF_8).replace("\r\n", "\n");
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
