package se.deversity.asynctest.architecture;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.diagnostics.DetectorTrust;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The completeness gate for {@code examples/}.
 *
 * <p>{@code DetectorCoverageTest} in {@code consumer-fixture} already pins the other half of
 * this: every {@code DetectorType} must have exactly one fixture method. Nothing pinned the
 * examples, and they had drifted — six detectors shipped with no example at all, and one
 * example was missing from the index table. Both are the kind of gap that is invisible until
 * somebody goes looking, which is what a gate is for.
 *
 * <p>What this test guarantees, precisely: every {@code *Detector} and {@code *Monitor} class
 * the library ships is named in the <em>source</em> of at least one example, and the three
 * places an example has to be registered agree with the directories on disk, and every example
 * has a {@code README.md} that names a detector its source uses. Every {@link DetectorType} but the
 * ones listed with a reason is used by the code of an example, comments not counted.
 *
 * <p>The scan covers {@code .java} and {@code .kt} only, deliberately. An earlier draft
 * included {@code .md} and was too weak to be worth having: a row in the index table names the
 * detector class, so the gate stayed green for a detector whose example directory had been
 * deleted. Requiring the name in code means something has to actually reference the class.
 *
 * <p>What it still does not guarantee: that the example is any good. A detector switched on in a
 * test that never exercises it satisfies this gate. That is a weaker promise than the consumer fixture's,
 * which reflects over real {@code @AsyncTest} annotations, and it is the honest limit of a
 * text scan. Treat a pass as "nobody forgot the example", not "the example demonstrates the
 * detector".
 */
@DisplayName("examples/ covers every detector and stays registered in both builds")
class ExampleCoverageTest {

    /** Directories under {@code examples/} that are build output rather than an example. */
    private static final Set<String> NOT_AN_EXAMPLE = Set.of("build", "target");

    /** What the name of a detector or monitor class looks like. */
    private static final Pattern COMPONENT_NAME = Pattern.compile("\\b\\w+(?:Detector|Monitor)\\b");

    @Test
    @DisplayName("every shipped Detector and Monitor is named by at least one example")
    void everyDetectionComponentHasAnExample() {
        Path root = repoRoot();
        Set<String> components = detectionComponents(root);
        assertTrue(components.size() > 100,
                "Expected to find the detector set; found only " + components.size()
                        + " — the scan is probably looking in the wrong place");

        String corpus = exampleCorpus(root);
        List<String> missing = components.stream()
                .filter(c -> !namedIn(corpus, c))
                .toList();

        assertTrue(missing.isEmpty(),
                "Every detector shipped by the library needs an example under examples/. "
                        + "Missing: " + missing
                        + ". Add one modelled on examples/129-confined-arena-thread-escape, "
                        + "register it in examples/pom.xml and examples/settings.gradle.kts, "
                        + "and add its row to examples/README.md.");
    }

    /**
     * Detectors no example switches on, each with the reason.
     *
     * <p>{@code LIVELOCKS} reports a round that timed out with its workers still running, so a
     * demonstration of it is a test that hangs until its timeout. {@code examples/07-livelock} says so,
     * and why its own subject is not reported.
     */
    private static final Set<DetectorType> NOT_SWITCHED_ON = EnumSet.of(DetectorType.LIVELOCKS);

    /**
     * A detector named in a comment has no example.
     *
     * <p>{@link #everyDetectionComponentHasAnExample()} reads comments too, and eleven examples in a
     * row had nothing else: their {@code @AsyncTest} was commented out for a release that had long
     * shipped, and ten of them ran {@code assertTrue(true)} in its place (#2304). Here comments and string literals are left
     * out, and a detector counts when an example names its {@link DetectorType} constant, calls its
     * accessor on {@link AsyncTestContext}, or uses its class.
     */
    @Test
    @DisplayName("every detector is switched on, fed or constructed by the code of an example")
    void everyDetectorIsUsedByTheCodeOfAnExample() {
        String code = withoutCommentsAndStrings(exampleCorpus(repoRoot()));
        Set<String> words = IDENTIFIER.matcher(code).results().map(MatchResult::group)
                .collect(Collectors.toSet());

        List<String> unused = new ArrayList<>();
        for (DetectorTrust.Row row : DetectorTrust.rows()) {
            if (!NOT_SWITCHED_ON.contains(row.type())
                    && Collections.disjoint(words, namesInCode(row))) {
                unused.add(row.type() + " (" + row.detectorClass() + ")");
            }
        }

        assertTrue(unused.isEmpty(),
                "No example uses these detectors outside a comment: " + unused + ". Write the "
                        + "demonstration as code: an @AsyncTest with includes = DetectorType.X, "
                        + "@Disabled with a reason when it is meant to fail.");
    }

    /** What code that uses the detector of {@code row} has to name, any one of them. */
    private static Set<String> namesInCode(DetectorTrust.Row row) {
        Set<String> names = new TreeSet<>(Set.of(row.type().name(), row.detectorClass()));
        for (Method method : AsyncTestContext.class.getMethods()) {
            if (method.getReturnType().getSimpleName().equals(row.detectorClass())) {
                names.add(method.getName());
            }
        }
        return names;
    }

    private static final Pattern IDENTIFIER = Pattern.compile("\\b[A-Za-z_]\\w*\\b");

    /** A text block, a string, a char literal or a comment: whichever starts first wins. */
    private static final Pattern STRING_OR_COMMENT = Pattern.compile(
            "\"\"\"[\\s\\S]*?\"\"\"|\"(?:\\\\.|[^\"\\\\\\n])*+\"|'(?:\\\\.|[^'\\\\\\n])*+'"
                    + "|/\\*[\\s\\S]*?\\*/|//[^\\n]*+");

    private static String withoutCommentsAndStrings(String source) {
        return STRING_OR_COMMENT.matcher(source).replaceAll(" ");
    }

    @Test
    @DisplayName("Maven modules, Gradle includes and the directories on disk agree")
    void everyExampleIsRegisteredInBothBuilds() {
        Path root = repoRoot();
        Set<String> dirs = exampleDirs(root);
        Set<String> modules = matches(read(root.resolve("examples/pom.xml")),
                "<module>([^<]+)</module>");
        Set<String> includes = matches(read(root.resolve("examples/settings.gradle.kts")),
                "include\\(\":([^\"]+)\"\\)");

        // assertTrue on the differences rather than assertEquals on the sets: with 130-odd
        // examples, an assertEquals failure prints both lists in full and buries the one
        // entry that actually differs.
        assertTrue(minus(dirs, modules).isEmpty() && minus(modules, dirs).isEmpty(),
                "examples/pom.xml <modules> must list exactly the example directories. "
                        + "Missing from the pom: " + minus(dirs, modules)
                        + ". Listed but not on disk: " + minus(modules, dirs));
        assertTrue(minus(dirs, includes).isEmpty() && minus(includes, dirs).isEmpty(),
                "examples/settings.gradle.kts include(...) must list exactly the example "
                        + "directories. Missing from settings: " + minus(dirs, includes)
                        + ". Listed but not on disk: " + minus(includes, dirs));
    }

    @Test
    @DisplayName("every example has a row in the examples/README.md index")
    void everyExampleIsInTheIndexTable() {
        Path root = repoRoot();
        Set<String> dirs = exampleDirs(root);
        String readme = read(root.resolve("examples/README.md"));
        Set<String> linked = matches(readme, "\\]\\((\\d[^)/]*)/\\)");

        List<String> missing = dirs.stream().filter(d -> !linked.contains(d)).toList();
        assertTrue(missing.isEmpty(),
                "The index table in examples/README.md is how anyone finds an example, so an "
                        + "unlisted one may as well not exist. Missing rows for: " + missing);
    }

    /**
     * The index row links to the directory, and what a reader finds there is its README.
     *
     * <p>Examples 146 to 172 were added without one, 27 in a row, and every other gate in this
     * class stayed green (#2303). The detector has to be named, so that an empty or copied file
     * does not count; the examples that name no detector in their source are left out of that half.
     */
    @Test
    @DisplayName("every example has a README.md that names a detector its source uses")
    void everyExampleHasAReadme() {
        Path root = repoRoot();
        Set<String> components = detectionComponents(root);

        List<String> missing = new ArrayList<>();
        List<String> silent = new ArrayList<>();
        for (String dir : exampleDirs(root)) {
            Path example = root.resolve("examples").resolve(dir);
            Path readme = example.resolve("README.md");
            if (!Files.isRegularFile(readme)) {
                missing.add(dir);
                continue;
            }
            Set<String> used = componentsIn(sourceUnder(example), components);
            if (!used.isEmpty() && Collections.disjoint(used, componentsIn(read(readme), components))) {
                silent.add(dir + " (uses " + used + ")");
            }
        }

        assertTrue(missing.isEmpty(),
                "Every example needs a README.md: what the bug is, what the fix is, and what the "
                        + "detector reports. Missing in: " + missing);
        assertTrue(silent.isEmpty(),
                "These READMEs name none of the detectors their example uses: " + silent);
    }

    /**
     * A prose claim about how many examples there are.
     *
     * <p>Three alternatives, each anchored on a word, so a version number or a detector count
     * cannot match. The first catches "the 148 examples" and "99 of the 148 examples"; the
     * second catches "builds all 148 and runs their enabled tests", where the noun arrives
     * too late for the first to reach it; the third catches "All 148 example projects", which is
     * how the pipeline table in {@code docs/quality-gates/ci-coverage.md} words it.
     */
    private static final Pattern EXAMPLE_COUNT = Pattern.compile(
            "\\b(\\d{2,4}) examples\\b|builds all (\\d{2,4})\\b|\\b(\\d{2,4}) example projects\\b");

    /**
     * Every file that states how many examples there are, which is more than the index.
     *
     * <p>{@code examples/README.md} was the only one read until 2026-09-17, and the other three
     * had all stopped at 127 while 148 directories were on disk: the pipeline table and the
     * sampling paragraphs in {@code docs/quality-gates/ci-coverage.md}, and the comment above the every-4th
     * sample in both workflows that implement it. A reader deciding whether a library-only pull
     * request covers the examples reads those, not the index.
     */
    private static final List<String> FILES_CLAIMING_AN_EXAMPLE_COUNT = List.of(
            "examples/README.md",
            "docs/quality-gates/ci-coverage.md",
            ".github/workflows/e2e-tests.yml",
            ".github/workflows/gradle-tests.yml");

    @Test
    @DisplayName("every file stating an example count states the real number of examples")
    void proseExampleCountsMatchTheDirectoriesOnDisk() {
        Path root = repoRoot();
        int expected = exampleDirs(root).size();

        List<String> wrong = new ArrayList<>();
        for (String file : FILES_CLAIMING_AN_EXAMPLE_COUNT) {
            Matcher m = EXAMPLE_COUNT.matcher(read(root.resolve(file)));
            while (m.find()) {
                String digits = m.group(1) != null ? m.group(1)
                        : m.group(2) != null ? m.group(2) : m.group(3);
                if (Integer.parseInt(digits) != expected) {
                    wrong.add(file + ": " + m.group().trim() + " (should be " + expected + ")");
                }
            }
        }

        assertTrue(wrong.isEmpty(),
                "these files state an example count that is not " + expected + ", which "
                        + "is how many example directories exist. Stale claims: " + wrong
                        + ". This is the same failure mode DetectorCatalogCoverageTest exists to "
                        + "prevent for detector counts: a number a reader can check in a minute, "
                        + "and that costs more trust than its size deserves when it fails. It "
                        + "drifted to 134 while 148 directories were on disk, which is what #323 "
                        + "was opened for.");
    }

    // ------------------------------------------------------------------ helpers

    /** Every {@code *Detector} / {@code *Monitor} class in the library's main sources. */
    private static Set<String> detectionComponents(Path root) {
        Path main = root.resolve("async-test-lib/src/main/java");
        try (Stream<Path> files = Files.walk(main)) {
            Set<String> names = new TreeSet<>();
            files.filter(Files::isRegularFile)
                    .map(p -> p.getFileName().toString())
                    .filter(n -> n.endsWith("Detector.java") || n.endsWith("Monitor.java"))
                    .map(n -> n.substring(0, n.length() - ".java".length()))
                    // The SPI interface and its adapter are contracts, not detectors, and the base
                    // class detectors extend (#918) detects nothing on its own.
                    .filter(n -> !n.equals("Detector") && !n.equals("LegacyDetector")
                            && !n.equals("AbstractInstanceDetector"))
                    .forEach(names::add);
            return names;
        } catch (IOException e) {
            throw new UncheckedIOException("Could not scan " + main, e);
        }
    }

    private static Set<String> exampleDirs(Path root) {
        Path examples = root.resolve("examples");
        try (Stream<Path> entries = Files.list(examples)) {
            Set<String> dirs = new TreeSet<>();
            entries.filter(Files::isDirectory)
                    .map(p -> p.getFileName().toString())
                    .filter(n -> !n.startsWith("."))
                    .filter(n -> !NOT_AN_EXAMPLE.contains(n))
                    .forEach(dirs::add);
            return dirs;
        } catch (IOException e) {
            throw new UncheckedIOException("Could not list " + examples, e);
        }
    }

    /**
     * All {@code .java} and {@code .kt} source under {@code examples/}, concatenated.
     *
     * <p>Markdown is excluded on purpose — see the class javadoc. Including it made the gate
     * satisfiable by an index-table row alone.
     */
    private static String exampleCorpus(Path root) {
        return sourceUnder(root.resolve("examples"));
    }

    /** All {@code .java} and {@code .kt} source under {@code dir}, build output left out. */
    private static String sourceUnder(Path dir) {
        StringBuilder sb = new StringBuilder(1 << 16);
        try (Stream<Path> files = Files.walk(dir)) {
            files.filter(Files::isRegularFile)
                    .filter(ExampleCoverageTest::isSource)
                    .filter(p -> !isBuildOutput(dir, p))
                    .forEach(p -> sb.append(read(p)).append('\n'));
        } catch (IOException e) {
            throw new UncheckedIOException("Could not scan " + dir, e);
        }
        return sb.toString();
    }

    private static boolean isSource(Path p) {
        String n = p.getFileName().toString();
        return n.endsWith(".java") || n.endsWith(".kt");
    }

    private static boolean isBuildOutput(Path examples, Path file) {
        for (Path part : examples.relativize(file)) {
            String n = part.toString();
            if (NOT_AN_EXAMPLE.contains(n) || n.startsWith(".")) {
                return true;
            }
        }
        return false;
    }

    /** The {@code components} that {@code text} names, found in one pass over it. */
    private static Set<String> componentsIn(String text, Set<String> components) {
        Set<String> named = new TreeSet<>();
        COMPONENT_NAME.matcher(text).results()
                .map(MatchResult::group)
                .filter(components::contains)
                .forEach(named::add);
        return named;
    }

    /** Word-boundary match, so {@code SharedRandomDetector} does not satisfy a longer sibling. */
    private static boolean namedIn(String corpus, String className) {
        int from = 0;
        while (true) {
            int i = corpus.indexOf(className, from);
            if (i < 0) {
                return false;
            }
            int after = i + className.length();
            boolean trailingIdent = after < corpus.length()
                    && (Character.isLetterOrDigit(corpus.charAt(after)) || corpus.charAt(after) == '_');
            if (!trailingIdent) {
                return true;
            }
            from = after;
        }
    }

    private static Set<String> matches(String text, String regex) {
        Set<String> found = new TreeSet<>();
        var m = java.util.regex.Pattern.compile(regex).matcher(text);
        while (m.find()) {
            found.add(m.group(1));
        }
        return found;
    }

    private static List<String> minus(Set<String> a, Set<String> b) {
        List<String> only = new ArrayList<>(a);
        only.removeAll(b);
        return only;
    }

    private static Path repoRoot() {
        Path dir = Path.of("").toAbsolutePath();
        for (int i = 0; i < 6 && dir != null; i++) {
            if (Files.isRegularFile(dir.resolve("settings.gradle.kts"))
                    && Files.isRegularFile(dir.resolve("pom.xml"))
                    && Files.isDirectory(dir.resolve("examples"))) {
                return dir;
            }
            dir = dir.getParent();
        }
        throw new IllegalStateException(
                "Could not find the reactor root (a directory holding pom.xml, "
                        + "settings.gradle.kts and examples/) above " + Path.of("").toAbsolutePath());
    }

    private static String read(Path path) {
        try {
            return Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read " + path, e);
        }
    }
}
