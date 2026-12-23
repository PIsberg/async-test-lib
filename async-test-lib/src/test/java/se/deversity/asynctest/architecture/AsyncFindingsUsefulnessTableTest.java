package se.deversity.asynctest.architecture;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Holds {@code docs/analysis/async-findings-usefulness.md} (#1936) to the corpus-eval tests it
 * measures, and to its own rows.
 *
 * <p><strong>The failure this prevents.</strong> The page compares each pinned defect under five
 * runners, from runs too long for CI ({@code async-findings/usefulness-compare.sh}, about 40
 * minutes). What CI can check is that the page still measures the tests that exist: a defect test
 * added without its {@code @Tag("async-finding-N")} would run as a twin and turn a catch into a
 * false alarm, a finding the page lacks would read as never measured, and a summary edited by hand
 * would disagree with the rows below it.
 */
class AsyncFindingsUsefulnessTableTest {

    private static final Path PAGE = Path.of("docs", "analysis", "async-findings-usefulness.md");
    private static final Path REGRESSIONS = Path.of("async-findings", "regressions");
    private static final Path CORPUS = Path.of("corpus-eval", "src", "test", "java", "com", "example", "corpus");
    private static final Pattern MARK = Pattern.compile("(?m)^// caught-by #(\\d+): ([A-Z]+)");
    private static final Pattern TAG = Pattern.compile("@Tag\\(\"async-finding-(\\d+)\"\\)");
    private static final Pattern TEST = Pattern.compile("(?m)^    @Test$");
    private static final Pattern TAG_ON_TEST = Pattern.compile("(?m)^    @Test\\R    @Tag\\(\"async-finding-(\\d+)\"\\)$");
    private static final Path SUPPORT = Path.of("async-findings", "usefulness-support", "src", "test", "java",
            "com", "example", "regressions", "usefulness", "Usefulness.java");
    private static final String CELL = "(\\d+/\\d+|no check)";
    private static final Pattern ROW = Pattern.compile("^\\| #(\\d+) \\| ([A-Za-z][A-Za-z0-9]*\\.[A-Za-z][A-Za-z0-9]*) \\| ([A-Z]+) \\|"
            + "( " + CELL + " \\|){5}$");
    private static final Pattern TWIN = Pattern.compile("^\\| ([A-Za-z][A-Za-z0-9]*\\.[A-Za-z][A-Za-z0-9]*) \\|( " + CELL + " \\|){5}$");
    private static final Pattern BODIES = Pattern.compile("^\\| #(\\d+) \\|( (\\d+|-) \\|){5}$");
    private static final Pattern SIZE = Pattern.compile("^\\| #(\\d+) \\| (\\d+) \\| (\\d+) \\| [^|]+ \\|$");
    private static final List<String> MODES = List.of("1 thread", "Plain threads", "@AsyncTest defaults",
            "Defaults + agent", "As pinned");

    @Test
    @DisplayName("every corpus-eval defect test tags its finding, and keeps a twin")
    void everyDefectMethodIsTagged() throws IOException {
        List<String> problems = new ArrayList<>();
        Map<String, String> kinds = tagged(problems);
        assertTrue(kinds.size() >= 20, "expected the corpus-eval defects, found " + kinds.size());
        if (!problems.isEmpty()) {
            fail(String.join("\n", problems));
        }
    }

    @Test
    @DisplayName("the usefulness page has one row per tagged finding, and its summary is its rows")
    void pageMatchesTheTestsAndItsRows() throws IOException {
        Map<String, String> kinds = tagged(new ArrayList<>());
        List<String> lines = Files.readAllLines(repoRoot().resolve(PAGE), StandardCharsets.UTF_8);
        Map<String, String[]> rows = new TreeMap<>();
        Map<String, String[]> bodies = new TreeMap<>();
        Map<String, Integer> sizes = new TreeMap<>();
        Map<String, String> tests = new TreeMap<>();
        List<String[]> twins = new ArrayList<>();
        String section = "";
        for (String line : lines) {
            if (line.startsWith("## ")) {
                section = line;
                continue;
            }
            Matcher row = ROW.matcher(line);
            if (section.equals("## Every finding") && row.matches()) {
                assertEquals(kinds.get(row.group(1)), row.group(3), "#" + row.group(1) + "'s kind on the page");
                rows.put(row.group(1), cells(line, 4));
                tests.put(row.group(1), row.group(2));
            }
            if (section.equals("## Bodies until the catch") && BODIES.matcher(line).matches()) {
                bodies.put(line.split(" \\| ")[0].replace("| #", "").trim(), cells(line, 2));
            }
            Matcher size = SIZE.matcher(line);
            if (section.equals("## Test code per finding") && size.matches()) {
                String f = size.group(1);
                int method = Integer.parseInt(size.group(2));
                int cls = Integer.parseInt(size.group(3));
                assertTrue(method > 0 && cls >= method, "#" + f + ": a test method has lines, and its class at least as many");
                assertEquals(classLines(tests.get(f)), cls, "#" + f + "'s class lines: rerun async-findings/usefulness-compare.sh");
                String adds = line.substring(line.lastIndexOf(" | ") + 3, line.length() - 2);
                String kind = kinds.get(f);
                assertTrue(adds.startsWith("nothing") || !"SPEC".equals(kind) || adds.contains("ready-made"),
                        "#" + f + " is SPEC, so a plain test needs its own check: " + adds);
                assertTrue(adds.startsWith("nothing") || !"DETECTOR".equals(kind) || adds.contains("cannot read the finding"),
                        "#" + f + " is DETECTOR, so a plain test cannot read the finding: " + adds);
                assertTrue(sizes.put(f, method) == null, "#" + f + " has two test code rows");
            }
            Matcher twin = TWIN.matcher(line);
            if (section.equals("## Twins") && twin.matches()) {
                twins.add(cells(line, 2));
            }
        }
        assertEquals(kinds.keySet(), rows.keySet(), PAGE + " must have one row per tagged corpus-eval finding;"
                + " rerun async-findings/usefulness-compare.sh");
        assertTrue(!twins.isEmpty(), PAGE + " lists no twins");
        assertEquals(rows.keySet(), bodies.keySet(), PAGE + " must give the bodies until the catch for every finding"
                + " (#2083); rerun async-findings/usefulness-compare.sh");
        assertEquals(rows.keySet(), sizes.keySet(), PAGE + " must give each finding's test code size (#2083);"
                + " rerun async-findings/usefulness-compare.sh");
        for (Map.Entry<String, String[]> row : rows.entrySet()) {
            for (int m = 0; m < MODES.size(); m++) {
                String caught = row.getValue()[m];
                boolean never = caught.equals("no check") || caught.startsWith("0/");
                assertEquals(never, bodies.get(row.getKey())[m].equals("-"), "#" + row.getKey() + " under "
                        + MODES.get(m) + ": a dash in the bodies table exactly where no run caught it (" + caught + ")");
            }
        }
        for (int m = 0; m < MODES.size(); m++) {
            int every = 0;
            int some = 0;
            int never = 0;
            for (String[] cells : rows.values()) {
                String c = cells[m];
                if (c.equals("no check") || c.startsWith("0/")) {
                    never++;
                } else if (c.split("/")[0].equals(c.split("/")[1])) {
                    every++;
                } else {
                    some++;
                }
            }
            int fails = 0;
            int runs = 0;
            for (String[] cells : twins) {
                if (!cells[m].equals("no check")) {
                    String[] c = cells[m].split("/");
                    fails += Integer.parseInt(c[1]) - Integer.parseInt(c[0]);
                    runs += Integer.parseInt(c[1]);
                }
            }
            String summary = "| " + MODES.get(m) + " | " + every + " | " + some + " | " + never + " | "
                    + fails + " of " + runs + " |";
            assertTrue(lines.contains(summary), PAGE + "'s summary must be its rows: expected " + summary);
        }
    }

    private static final String REPLAY_SECTION = "## Does the printed seed replay the failing round";
    private static final String RATIO = " \\| ((\\d+)/(\\d+)|-)";
    private static final Pattern REPLAY = Pattern.compile("^\\| #(\\d+) \\| [A-Za-z][A-Za-z0-9]*\\.[A-Za-z][A-Za-z0-9]* \\| ([A-Z]+)"
            + " \\| (yes|no|timed out) \\| (yes|none) \\| (\\d+|-) \\| (run \\d+, round \\d+|-)"
            + RATIO + RATIO + RATIO + RATIO + " \\|$");

    @Test
    @DisplayName("the replay section has one row per tagged finding, and its sentence is its rows")
    void replaySectionMatchesTheTestsAndItsRows() throws IOException {
        // The section (#1943) comes from a run too long for CI, like the rest of the page; a finding
        // added since, or a count edited by hand, would make the replay claim say more than was measured.
        Map<String, String> kinds = tagged(new ArrayList<>());
        List<String> lines = Files.readAllLines(repoRoot().resolve(PAGE), StandardCharsets.UTF_8);
        Map<String, Matcher> rows = new TreeMap<>();
        String section = "";
        for (String line : lines) {
            if (line.startsWith("## ")) {
                section = line;
                continue;
            }
            Matcher row = REPLAY.matcher(line);
            if (section.equals(REPLAY_SECTION) && row.matches()) {
                assertEquals(kinds.get(row.group(1)), row.group(2), "#" + row.group(1) + "'s kind in the replay section");
                assertTrue(rows.put(row.group(1), row) == null, "#" + row.group(1) + " has two replay rows");
            }
        }
        assertEquals(kinds.keySet(), rows.keySet(), PAGE + " must give the replay of every tagged corpus-eval finding;"
                + " rerun async-findings/usefulness-compare.sh");
        int missed = 0;
        int byReport = 0;
        int afterRun = 0;
        int round = 0;
        int later = 0;
        int unclear = 0;
        int not = 0;
        for (Matcher r : rows.values()) {
            boolean seed = r.group(4).equals("yes");
            int[] counts = new int[4];
            for (int c = 0; c < 4; c++) {
                String cell = r.group(7 + 3 * c);
                assertEquals(seed, !cell.equals("-"), "#" + r.group(1) + ": replay counts exactly where a seed was printed");
                if (seed) {
                    counts[c] = Integer.parseInt(r.group(8 + 3 * c));
                    assertEquals(r.group(9), r.group(9 + 3 * c), "#" + r.group(1) + ": as many runs in every column");
                }
            }
            if (seed) {
                int runs = Integer.parseInt(r.group(9));
                assertTrue(runs >= 10, "#" + r.group(1) + ": at least 10 replays, found " + runs);
                assertTrue(counts[0] <= counts[2] && counts[1] <= counts[3],
                        "#" + r.group(1) + ": a catch in round 1 is a catch");
            }
            if (!r.group(3).equals("yes")) {
                missed++;
            } else if (!seed) {
                if (r.group(2).equals("DETECTOR")) {
                    byReport++;
                } else {
                    afterRun++;
                }
            } else {
                int runs = Integer.parseInt(r.group(9));
                // The page's rule (UsefulnessComparison.replayVerdict): every replay, at most half the other seeds.
                if (counts[0] == runs && counts[1] * 2 <= runs) {
                    round++;
                } else if (counts[2] == runs && counts[3] * 2 <= runs) {
                    later++;
                } else if (counts[3] * 2 > runs) {
                    unclear++;
                } else {
                    not++;
                }
            }
        }
        String sentence = "Of " + rows.size() + " defects, the controlled run missed " + missed + ", caught " + byReport
                + " through a detector's report and " + afterRun + " through a check after the run, neither with a round's seed"
                + " printed. Of the " + (round + later + unclear + not) + " that printed one, " + round + " replay their failing"
                + " round, " + later + " replay the catch in a later round, " + unclear + " cannot tell, since most other seeds"
                + " catch it too, and " + not + " do not replay every time.";
        assertTrue(lines.contains(sentence), PAGE + "'s replay sentence must be its rows: expected " + sentence);
    }

    /**
     * The code lines of a corpus-eval test class, counted as {@code UsefulnessComparison.classLines} counts
     * them: not blank, not a comment line, not the package line or an import.
     */
    private static int classLines(String test) throws IOException {
        Path source = repoRoot().resolve("corpus-eval/src/test/java/com/example/corpus")
                .resolve(test.substring(0, test.indexOf('.')) + ".java");
        return (int) Files.readAllLines(source, StandardCharsets.UTF_8).stream().filter(l -> {
            String t = l.strip();
            return !t.isEmpty() && !t.startsWith("//") && !t.startsWith("/*") && !t.startsWith("*")
                    && !l.startsWith("package ") && !l.startsWith("import ");
        }).count();
    }

    private static String[] cells(String line, int from) {
        String[] parts = line.split(" \\| ");
        String[] cells = new String[MODES.size()];
        for (int i = 0; i < cells.length; i++) {
            cells[i] = parts[from - 1 + i].replace("|", "").trim();
        }
        return cells;
    }

    @Test
    @DisplayName("the regression builds run corpus-eval's plain runner, line for line")
    void thePlainRunnerCopiesMatch() throws IOException {
        // The page measures corpus-eval's copy (its size, PlainRunnerTest); the regression builds
        // compile usefulness-support's, so a fix made in one copy only would split the comparison (#2083).
        assertEquals(plainRunner(CORPUS.resolve("LibraryDefectRuns.java")), plainRunner(SUPPORT),
                "the plain-runner regions of LibraryDefectRuns and Usefulness differ; change both");
    }

    private static String plainRunner(Path source) throws IOException {
        String src = Files.readString(repoRoot().resolve(source), StandardCharsets.UTF_8).replace("\r\n", "\n");
        int from = src.indexOf("// plain-runner-start");
        int to = src.indexOf("// plain-runner-end");
        assertTrue(from >= 0 && to > from, source + " has no plain-runner-start/end region");
        return src.substring(from, to);
    }

    @Test
    @DisplayName("every regression-build defect test tags its finding, and keeps a twin")
    void everyRegressionDefectMethodIsTagged() throws IOException {
        // A regression build may pin several variants of one defect (sofa-jraft's three conditional
        // writes), so a finding needs at least one tagged method there, not exactly one (#2083).
        List<String> problems = new ArrayList<>();
        int marked = 0;
        Path regressions = repoRoot().resolve(REGRESSIONS);
        List<Path> tests;
        try (Stream<Path> walk = Files.walk(regressions)) {
            tests = walk.filter(p -> p.toString().endsWith("Test.java"))
                    .filter(p -> p.toString().replace('\\', '/').contains("/src/test/java/")).sorted().toList();
        }
        for (Path f : tests) {
            String src = Files.readString(f, StandardCharsets.UTF_8);
            String name = regressions.relativize(f).toString().replace('\\', '/');
            Matcher m = MARK.matcher(src);
            List<String> marks = new ArrayList<>();
            while (m.find()) {
                if ("MISS".equals(m.group(2))) {
                    // Nothing catches it, so it is no row of the comparison, and must not count as a twin.
                    if (!src.contains("    @Test\n    @Tag(\"recorded-miss\")\n")
                            && !src.contains("    @Test\r\n    @Tag(\"recorded-miss\")\r\n")) {
                        problems.add(name + ": #" + m.group(1) + " is a MISS with no @Tag(\"recorded-miss\")"
                                + " on the line after its @Test");
                    }
                } else {
                    marks.add(m.group(1));
                }
            }
            List<String> tags = TAG_ON_TEST.matcher(src).results().map(r -> r.group(1)).toList();
            if (TAG.matcher(src).results().count() != tags.size()) {
                problems.add(name + ": an async-finding tag that is not the line after a method's @Test;"
                        + " a tag in a comment, on the class or on a helper marks nothing");
            }
            for (String mark : marks) {
                marked++;
                if (!tags.contains(mark)) {
                    problems.add(name + ": #" + mark + " has no @Tag(\"async-finding-" + mark
                            + "\") on a method that pins it");
                }
            }
            for (String tag : tags) {
                if (!marks.contains(tag)) {
                    problems.add(name + ": @Tag(\"async-finding-" + tag + "\") has no caught-by line");
                }
            }
            if (!tags.isEmpty() && TEST.matcher(src).results().count() <= tags.size()) {
                problems.add(name + ": every @Test is a tagged defect; keep the twin that must stay green");
            }
        }
        assertTrue(marked >= 60, "expected the regression builds' caught-by lines, found " + marked);
        if (!problems.isEmpty()) {
            fail(String.join("\n", problems));
        }
    }

    private static final String REGRESSION_SECTION = "## The regression builds";
    private static final List<String> REGRESSION_MODES = List.of("1 thread", "Plain threads", "@AsyncTest defaults", "As pinned");
    private static final String REGRESSION_CELL = "(\\d+/\\d+|no check|not run)";
    private static final Pattern REGRESSION_ROW = Pattern.compile("^\\| #(\\d+) \\| ([a-z0-9-]+) \\| ([A-Z]+) \\|"
            + "( " + REGRESSION_CELL + " \\|){4}$");
    private static final Pattern REGRESSION_BODIES = Pattern.compile("^\\| #(\\d+) \\|( (\\d+|-) \\|){4}$");
    private static final Pattern REGRESSION_TWIN = Pattern.compile("^\\| ([a-z0-9-]+) \\| [A-Za-z][A-Za-z0-9]*\\.[A-Za-z][A-Za-z0-9]* \\|"
            + "( " + REGRESSION_CELL + " \\|){4}$");
    private static final Pattern NOT_MEASURED = Pattern.compile("#(\\d+) \\(([a-z0-9-]+)\\)");

    @Test
    @DisplayName("the regression section has a row or a not-measured entry per tagged finding, and its summary is its rows (#2083)")
    void regressionSectionMatchesTheTestsAndItsRows() throws IOException {
        // The section comes from a CI dispatch (findings-regressions.yml with usefulness-runs), far too long
        // for a build; what a build can check is that it still names every tagged regression finding once,
        // with the kind its caught-by line gives and the build it lives in, and that nothing was edited by hand.
        Map<String, String> kinds = new TreeMap<>();
        Map<String, String> builds = new TreeMap<>();
        Path regressions = repoRoot().resolve(REGRESSIONS);
        try (Stream<Path> walk = Files.walk(regressions)) {
            for (Path f : walk.filter(p -> p.toString().endsWith("Test.java")).sorted().toList()) {
                String src = Files.readString(f, StandardCharsets.UTF_8);
                List<String> tags = TAG_ON_TEST.matcher(src).results().map(r -> r.group(1)).toList();
                Matcher m = MARK.matcher(src);
                while (m.find()) {
                    if (tags.contains(m.group(1))) {
                        kinds.put(m.group(1), m.group(2));
                        builds.put(m.group(1), regressions.relativize(f).getName(0).toString());
                    }
                }
            }
        }
        assertTrue(kinds.size() >= 60, "expected the tagged regression findings, found " + kinds.size());

        List<String> lines = Files.readAllLines(repoRoot().resolve(PAGE), StandardCharsets.UTF_8);
        Map<String, String[]> rows = new TreeMap<>();
        Map<String, String[]> bodies = new TreeMap<>();
        Map<String, String> notMeasured = new TreeMap<>();
        List<String[]> twins = new ArrayList<>();
        boolean inSection = false;
        String sub = "";
        for (String line : lines) {
            if (line.startsWith("## ")) {
                inSection = line.equals(REGRESSION_SECTION);
                continue;
            }
            if (!inSection) {
                continue;
            }
            if (line.startsWith("### ")) {
                sub = line;
                continue;
            }
            Matcher row = REGRESSION_ROW.matcher(line);
            if (sub.equals("### Every regression finding") && row.matches()) {
                assertEquals(kinds.get(row.group(1)), row.group(3), "#" + row.group(1) + "'s kind in the regression section");
                assertEquals(builds.get(row.group(1)), row.group(2), "#" + row.group(1) + "'s build in the regression section");
                assertTrue(rows.put(row.group(1), regressionCells(line, 4)) == null, "#" + row.group(1) + " has two rows");
            }
            if (sub.equals("### Bodies until the catch in the regression builds") && REGRESSION_BODIES.matcher(line).matches()) {
                bodies.put(line.split(" \\| ")[0].replace("| #", "").trim(), regressionCells(line, 2));
            }
            if (sub.equals("### Regression twins that failed") && REGRESSION_TWIN.matcher(line).matches()) {
                twins.add(regressionCells(line, 3));
            }
            if (line.startsWith("Not measured (")) {
                Matcher n = NOT_MEASURED.matcher(line);
                while (n.find()) {
                    assertEquals(builds.get(n.group(1)), n.group(2), "#" + n.group(1) + "'s build in the not-measured line");
                    notMeasured.put(n.group(1), n.group(2));
                }
            }
        }
        assertTrue(rows.size() >= 40, PAGE + " has no regression section; render it with REGRESSION_ROWS set");
        for (String f : notMeasured.keySet()) {
            assertTrue(!rows.containsKey(f), "#" + f + " is both measured and listed as not measured");
        }
        java.util.Set<String> named = new java.util.TreeSet<>(rows.keySet());
        named.addAll(notMeasured.keySet());
        assertEquals(kinds.keySet(), named, PAGE + " must give every tagged regression finding a row or a not-measured"
                + " entry; rerun async-findings/usefulness-compare.sh with REGRESSION_ROWS");
        assertEquals(rows.keySet(), bodies.keySet(), PAGE + " must give the bodies until the catch for every measured"
                + " regression finding");
        for (Map.Entry<String, String[]> row : rows.entrySet()) {
            for (int m = 0; m < REGRESSION_MODES.size(); m++) {
                String caught = row.getValue()[m];
                boolean never = !caught.contains("/") || caught.startsWith("0/");
                assertEquals(never, bodies.get(row.getKey())[m].equals("-"), "#" + row.getKey() + " under "
                        + REGRESSION_MODES.get(m) + ": a dash exactly where no run caught it (" + caught + ")");
            }
        }
        for (int m = 0; m < REGRESSION_MODES.size(); m++) {
            int every = 0;
            int some = 0;
            int never = 0;
            int notRun = 0;
            for (String[] cells : rows.values()) {
                String c = cells[m];
                if (c.equals("not run")) {
                    notRun++;
                } else if (c.equals("no check") || c.startsWith("0/")) {
                    never++;
                } else if (c.split("/")[0].equals(c.split("/")[1])) {
                    every++;
                } else {
                    some++;
                }
            }
            int fails = 0;
            for (String[] cells : twins) {
                if (cells[m].contains("/")) {
                    String[] c = cells[m].split("/");
                    fails += Integer.parseInt(c[1]) - Integer.parseInt(c[0]);
                }
            }
            // The twin runs that passed every time are not listed, so only the failures can be summed.
            String summary = "| " + REGRESSION_MODES.get(m) + " | " + every + " | " + some + " | " + never + " | "
                    + notRun + " | " + fails + " of ";
            assertTrue(lines.stream().anyMatch(l -> l.startsWith(summary)),
                    PAGE + "'s regression summary must be its rows: expected a line starting " + summary);
        }
    }

    private static String[] regressionCells(String line, int from) {
        String[] parts = line.split(" \\| ");
        String[] cells = new String[REGRESSION_MODES.size()];
        for (int i = 0; i < cells.length; i++) {
            cells[i] = parts[from - 1 + i].replace("|", "").trim();
        }
        return cells;
    }

    /** Finding number to its caught-by kind, for every tagged defect method; problems collects the gaps. */
    private static Map<String, String> tagged(List<String> problems) throws IOException {
        Map<String, String> kinds = new TreeMap<>();
        try (Stream<Path> files = Files.list(repoRoot().resolve(CORPUS))) {
            for (Path f : files.filter(p -> p.getFileName().toString().matches(".*LibraryDefect.*Test\\.java")).sorted().toList()) {
                String src = Files.readString(f, StandardCharsets.UTF_8);
                String name = f.getFileName().toString();
                Map<String, String> marks = new TreeMap<>();
                Matcher m = MARK.matcher(src);
                while (m.find()) {
                    marks.put(m.group(1), m.group(2));
                }
                List<String> tags = new ArrayList<>();
                Matcher t = TAG.matcher(src);
                while (t.find()) {
                    tags.add(t.group(1));
                }
                for (Map.Entry<String, String> mark : marks.entrySet()) {
                    boolean miss = mark.getValue().equals("MISS");
                    long count = tags.stream().filter(mark.getKey()::equals).count();
                    if (!miss && count != 1) {
                        problems.add(name + ": #" + mark.getKey() + " needs exactly one @Tag(\"async-finding-"
                                + mark.getKey() + "\") on the method that pins it, found " + count);
                    }
                    if (!miss) {
                        kinds.put(mark.getKey(), mark.getValue());
                    }
                }
                for (String tag : tags) {
                    if (!marks.containsKey(tag)) {
                        problems.add(name + ": @Tag(\"async-finding-" + tag + "\") has no caught-by line");
                    }
                }
                if (src.lines().map(String::strip).filter(l -> !l.startsWith("//") && !l.startsWith("*"))
                        .anyMatch(l -> l.contains("ThreadLocalRandom"))) {
                    problems.add(name + ": draws from ThreadLocalRandom, which no replay seed controls; take the body's"
                            + " draws from LibraryDefectRuns.random() (#1943)");
                }
                if (src.lines().map(String::strip).filter(l -> !l.startsWith("//") && !l.startsWith("*"))
                        .anyMatch(l -> l.contains("AsyncTestConfig.builder()"))) {
                    problems.add(name + ": builds its config with AsyncTestConfig.builder(); take it from"
                            + " LibraryDefectRuns.builder() or config(), or the replay measurement (#1943) runs it"
                            + " without the controlled schedule and the seed it measures");
                }
                long tests = TEST.matcher(src).results().count();
                if (!marks.containsValue("MISS") && tests <= tags.size()) {
                    problems.add(name + ": every @Test is a tagged defect; keep the twin that must stay green");
                }
            }
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
        return kinds;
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
