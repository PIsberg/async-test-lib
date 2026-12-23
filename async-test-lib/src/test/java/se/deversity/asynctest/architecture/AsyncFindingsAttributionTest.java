package se.deversity.asynctest.architecture;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Counts how each pinned async-findings defect is caught, from the {@code // caught-by} line its
 * test declares, and holds {@code docs/analysis/async-findings-attribution.md} to those counts
 * (#1937).
 *
 * <p><strong>The failure this prevents.</strong> "Found with async-test-lib" reads as "a detector
 * found it", and for most findings an assertion the probe's author wrote did. Without a count, that
 * overstatement is free, and a detector that stops naming a finding, or a ready-made check that
 * takes one over, changes nothing anyone sees. Every pinned test now says which it is:
 *
 * <ul>
 *   <li>{@code DETECTOR <name>}: the test asserts a detector reports it;</li>
 *   <li>{@code SPEC <name>}: a ready-made check ({@code SequentialSpec}, {@code RunOutcomes}) fails it;</li>
 *   <li>{@code INVARIANT}: an assertion the test author wrote fails it;</li>
 *   <li>{@code EXCEPTION}: the library throws and the run fails, with no check written;</li>
 *   <li>{@code MISS}: the test pins that the defect happens and nothing reports it.</li>
 * </ul>
 *
 * <p>The line goes right after the {@code package} line, one per finding:
 * {@code // caught-by #1874: DETECTOR InterruptMonitor}. Every {@code *LibraryDefect*Test} in
 * corpus-eval and every test class of an isolated build under {@code async-findings/regressions/}
 * must carry at least one. A {@code DETECTOR} line needs the file to read findings or name the
 * detector; a {@code SPEC} line needs the file to call the method it names. The page's summary and
 * its row table are a function of the lines, and this test is that function.
 */
class AsyncFindingsAttributionTest {

    private static final Path PAGE = Path.of("docs", "analysis", "async-findings-attribution.md");
    private static final List<String> KINDS = List.of("DETECTOR", "SPEC", "INVARIANT", "EXCEPTION", "MISS");
    private static final Pattern MARK = Pattern.compile("^// caught-by (#\\d+): ([A-Z]+)(?: (.+))?$");

    private record Mark(String issue, String where, String test, String kind, String detail) { }

    @Test
    @DisplayName("every pinned async-findings test says how it catches its defect")
    void everyPinnedTestDeclaresHowItCatches() {
        List<String> problems = new ArrayList<>();
        List<Mark> marks = marks(problems);
        assertTrue(marks.size() >= 90, "expected the pinned tests, found " + marks.size() + " caught-by lines");
        if (!problems.isEmpty()) {
            fail(String.join("\n", problems));
        }
    }

    @Test
    @DisplayName("the attribution page shows the counts and rows the caught-by lines give")
    void pageMatchesDeclarations() throws IOException {
        List<Mark> marks = marks(new ArrayList<>());
        String page = Files.readString(repoRoot().resolve(PAGE), StandardCharsets.UTF_8);
        String expected = summary(marks) + "\n\n" + rows(marks);
        for (String line : expected.split("\n")) {
            if (!line.isBlank() && !page.contains(line)) {
                fail(PAGE + " does not match the caught-by lines. They give:\n\n" + expected);
            }
        }
        long pageRows = page.lines().filter(l -> l.matches("\\| #\\d+ \\|.*")).count();
        assertTrue(pageRows == marks.size(), PAGE + " has " + pageRows + " rows for " + marks.size()
                + " caught-by lines. They give:\n\n" + expected);
    }

    private static List<Mark> marks(List<String> problems) {
        Path root = repoRoot();
        List<Mark> marks = new ArrayList<>();
        for (Path file : javaFiles(root.resolve("corpus-eval/src/test/java"), root.resolve("async-findings/regressions"))) {
            String rel = root.relativize(file).toString().replace('\\', '/');
            String text = read(file);
            String where = rel.startsWith("corpus-eval/") ? "corpus-eval" : "regressions/" + rel.split("/")[2];
            String test = file.getFileName().toString().replace(".java", "");
            StringBuilder code = new StringBuilder();
            List<Mark> here = new ArrayList<>();
            for (String line : text.split("\\R")) {
                if (!line.startsWith("// caught-by ")) {
                    code.append(line).append('\n');
                    continue;
                }
                Matcher m = MARK.matcher(line);
                if (!m.matches() || !KINDS.contains(m.group(2))) {
                    problems.add(rel + ": not a caught-by line: " + line);
                    continue;
                }
                here.add(new Mark(m.group(1), where, test, m.group(2), m.group(3) == null ? "" : m.group(3)));
            }
            boolean required = rel.startsWith("async-findings/regressions/") && test.endsWith("Test")
                    || rel.startsWith("corpus-eval/") && test.contains("LibraryDefect") && test.endsWith("Test");
            if (required && here.isEmpty()) {
                problems.add(rel + ": a pinned async-findings test with no // caught-by line after its package line");
            }
            for (Mark mark : here) {
                String body = code.toString();
                if (("DETECTOR".equals(mark.kind()) || "SPEC".equals(mark.kind())) && mark.detail().isEmpty()) {
                    problems.add(rel + ": " + mark.kind() + " needs a name: " + mark.issue());
                } else if ("DETECTOR".equals(mark.kind()) && !body.contains(mark.detail())
                        && !body.contains("findings") && !body.contains("violations")) {
                    problems.add(rel + ": " + mark.issue() + " says DETECTOR but the file neither names "
                            + mark.detail() + " nor reads findings");
                } else if ("SPEC".equals(mark.kind())
                        && !body.contains(mark.detail().substring(mark.detail().lastIndexOf('.') + 1) + "(")) {
                    problems.add(rel + ": " + mark.issue() + " says SPEC " + mark.detail() + " but never calls it");
                }
            }
            marks.addAll(here);
        }
        marks.sort(Comparator.comparing(Mark::issue).thenComparing(Mark::where).thenComparing(Mark::test));
        return marks;
    }

    static String summary(List<Mark> marks) {
        StringBuilder out = new StringBuilder("| Caught by | Tests | Findings |\n|---|---|---|\n");
        for (String kind : KINDS) {
            List<Mark> of = marks.stream().filter(m -> m.kind().equals(kind)).toList();
            out.append("| ").append(kind).append(" | ").append(of.size()).append(" | ")
                    .append(of.stream().map(Mark::issue).distinct().count()).append(" |\n");
        }
        out.append("| all | ").append(marks.size()).append(" | ")
                .append(marks.stream().map(Mark::issue).distinct().count()).append(" |");
        return out.toString();
    }

    static String rows(List<Mark> marks) {
        StringBuilder out = new StringBuilder("| Finding | Build | Test | Caught by | How |\n|---|---|---|---|---|");
        for (Mark m : marks) {
            out.append("\n| ").append(m.issue()).append(" | ").append(m.where()).append(" | `").append(m.test())
                    .append("` | ").append(m.kind()).append(" | ").append(m.detail()).append(" |");
        }
        return out.toString();
    }

    private static List<Path> javaFiles(Path... dirs) {
        Set<Path> files = new TreeSet<>();
        for (Path dir : dirs) {
            try (Stream<Path> walk = Files.walk(dir)) {
                walk.filter(p -> p.toString().endsWith(".java"))
                        .filter(p -> !p.toString().replace('\\', '/').contains("/target/"))
                        .forEach(files::add);
            } catch (IOException e) {
                throw new UncheckedIOException("Could not walk " + dir, e);
            }
        }
        return new ArrayList<>(files);
    }

    private static String read(Path path) {
        try {
            return Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Path repoRoot() {
        Path dir = Path.of("").toAbsolutePath();
        for (int i = 0; i < 6 && dir != null; i++) {
            if (Files.isRegularFile(dir.resolve("pom.xml")) && Files.isDirectory(dir.resolve("docs"))) {
                return dir;
            }
            dir = dir.getParent();
        }
        throw new IllegalStateException("Could not find the reactor root above " + Path.of("").toAbsolutePath());
    }
}
