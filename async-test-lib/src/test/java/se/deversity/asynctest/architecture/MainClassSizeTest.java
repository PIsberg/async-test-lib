package se.deversity.asynctest.architecture;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Makes the growth of a large main class a decision instead of a drift (#2132).
 *
 * <p>Between 2026-11-07 and 2026-12-12 {@code AgentConcurrencyUtilHooks} went from 4,227 lines back
 * to 9,219 and {@code TelemetryRegistry} from 4,127 to 8,062, in steps of up to 970 lines, and
 * nothing asked at any of them whether the code belonged there. So each class over {@link #UNLISTED}
 * lines of code has a ceiling here, and a change that passes it has to raise the number in its own
 * diff or put the code elsewhere.
 *
 * <p>Lines of code are counted, not lines: nearly half of these files is javadoc, and a ceiling on
 * all of it would be met by deleting documentation.
 */
class MainClassSizeTest {

    /** The most lines of code a main class not in {@link #CEILINGS} may have. */
    private static final int UNLISTED = 1_000;

    /** How far under its ceiling a class may be before the ceiling has to come down. */
    private static final int SLACK = 400;

    /** File name to its ceiling in lines of code; about 5% over the size when it was last set. */
    private static final Map<String, Integer> CEILINGS = Map.ofEntries(
            Map.entry("AgentConcurrencyUtilHooks.java", 5_750),
            Map.entry("TelemetryRegistry.java", 4_450),
            Map.entry("CollectionAccessWeaver.java", 3_450),
            Map.entry("AgentCollectionHooks.java", 2_250),
            Map.entry("AsyncTestContext.java", 2_100), // a field and two accessors per detector: 10 lines each
            Map.entry("AtomicityValidator.java", 1_700),
            Map.entry("ConcurrencyRunner.java", 1_550),
            Map.entry("AgentSharedInstanceHooks.java", 1_550),
            Map.entry("FieldAccessWeaver.java", 1_450),
            Map.entry("HappensBefore.java", 1_400),
            Map.entry("ControlledSchedule.java", 1_350),
            Map.entry("AgentIoHooks.java", 1_350),
            Map.entry("NonAtomicConcurrentMapUpdateDetector.java", 1_250),
            Map.entry("DetectorRegistry.java", 1_250),
            Map.entry("InterruptHandlerWeaver.java", 1_200),
            Map.entry("MissedSignalDetector.java", 1_250));

    @Test
    @DisplayName("no main class outgrows its ceiling, and no ceiling is left far above its class")
    void everyMainClassKeepsToItsCeiling() throws IOException {
        Map<String, Integer> sizes = mainClassSizes();
        assertTrue(sizes.size() > 300, "expected the main sources of three modules, found " + sizes.size());
        assertEquals(List.of(), problems(sizes, CEILINGS));
    }

    @Test
    void aClassThatGrewShrankOrWentIsNamed() {
        Map<String, Integer> ceilings = Map.of("Hooks.java", 2_000, "Split.java", 2_000, "Gone.java", 2_000);
        List<String> problems = problems(new TreeMap<>(Map.of(
                "Hooks.java", 2_001, "Split.java", 1_599, "New.java", 1_001, "Small.java", 1_000)), ceilings);

        assertEquals(4, problems.size(), problems.toString());
        assertTrue(problems.get(0).startsWith("Hooks.java has 2001"), problems.toString());
        assertTrue(problems.get(1).startsWith("New.java has 1001"), problems.toString());
        assertTrue(problems.get(2).startsWith("Split.java has 1599"), problems.toString());
        assertTrue(problems.get(3).startsWith("Gone.java"), problems.toString());
        assertEquals(List.of(), problems(Map.of("Hooks.java", 2_000, "Split.java", 1_600, "Gone.java", 1_700), ceilings));
    }

    @Test
    void commentsAndBlankLinesAreNotCode() {
        assertEquals(3, linesOfCode(List.of(
                "/* licence */", "package a;", "", "/**", " * Says { something.", " */",
                "class A { // counted", "    // not counted", "    /* one", "       two */", "}")));
    }

    /** {@return one line per class past its ceiling, too far under it, or listed and gone} */
    private static List<String> problems(Map<String, Integer> sizes, Map<String, Integer> ceilings) {
        List<String> problems = new ArrayList<>();
        sizes.forEach((file, lines) -> {
            Integer ceiling = ceilings.get(file);
            if (lines > (ceiling == null ? UNLISTED : ceiling)) {
                problems.add(file + " has " + lines + " lines of code, over its ceiling of "
                        + (ceiling == null ? UNLISTED : ceiling) + ". Put the new code in a class of its own, or"
                        + " raise the ceiling in MainClassSizeTest and say in the PR why it belongs there.");
            } else if (ceiling != null && lines < ceiling - SLACK) {
                problems.add(file + " has " + lines + " lines of code, far under its ceiling of " + ceiling
                        + ". Lower the ceiling so the room is not grown back into.");
            }
        });
        new TreeMap<>(ceilings).keySet().stream().filter(file -> !sizes.containsKey(file)).forEach(
                file -> problems.add(file + " has a ceiling and is no longer a main class. Remove its row."));
        return problems;
    }

    private static Map<String, Integer> mainClassSizes() throws IOException {
        Map<String, Integer> sizes = new TreeMap<>();
        for (String module : List.of("async-test-lib", "async-test-agent", "async-test-analysis")) {
            try (Stream<Path> files = Files.walk(repoRoot().resolve(Path.of(module, "src", "main", "java")))) {
                for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                    // Two files of one name (the two DetectorRegistry): the larger speaks.
                    sizes.merge(file.getFileName().toString(), linesOfCode(Files.readAllLines(file)), Math::max);
                }
            }
        }
        return sizes;
    }

    private static int linesOfCode(List<String> lines) {
        int code = 0;
        boolean inComment = false;
        for (String line : lines) {
            String text = line.strip();
            if (inComment) {
                inComment = !text.contains("*/");
            } else if (text.startsWith("/*")) {
                inComment = !text.contains("*/");
            } else if (!text.isEmpty() && !text.startsWith("//")) {
                code++;
            }
        }
        return code;
    }

    private static Path repoRoot() {
        Path dir = Path.of("").toAbsolutePath();
        while (dir != null) {
            if (Files.isRegularFile(dir.resolve("pom.xml")) && Files.isDirectory(dir.resolve("docs"))) {
                return dir;
            }
            dir = dir.getParent();
        }
        throw new IllegalStateException("no pom.xml with a docs directory above " + Path.of("").toAbsolutePath());
    }
}
