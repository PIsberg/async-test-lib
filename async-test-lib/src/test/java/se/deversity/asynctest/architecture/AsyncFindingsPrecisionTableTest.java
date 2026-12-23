package se.deversity.asynctest.architecture;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Derives the precision summary in {@code docs/analysis/async-findings-precision.md} from the
 * page's own row table, so the percentages cannot drift from the rows (#1942).
 *
 * <p><strong>The failure this prevents.</strong> The page is the evidence behind the README's
 * precision sentence. A row added, reclassified or marked fixed without the summary being redone
 * would leave a precision figure that no row supports, the same drift
 * {@code DetectorCatalogCoverageTest} stops for detector counts. The table is the data; the summary
 * is a function of it, and this test is that function.
 *
 * <p>Precision for {@code VERDICT} counts a benign report against it (the tier says the code is
 * wrong); for {@code FACT} a benign report counts for it (the tier states an observation). The floor
 * counts every report not determined as wrong. "After" drops a row whose After cell starts with
 * {@code silent} and counts one that starts with {@code right} as right.
 */
class AsyncFindingsPrecisionTableTest {

    private static final Path PAGE = Path.of("docs", "analysis", "async-findings-precision.md");
    private static final Set<String> TIERS = Set.of("VERDICT", "FACT");
    private static final List<String> OUTCOMES = List.of("right", "benign", "wrong", "not determined");
    private static final Set<String> AFTER = Set.of("silent (measured)", "silent (closed, not rerun)",
            "right (measured)", "same (measured)", "same (open)", "same (not rerun)");

    private record Row(int number, String tier, String outcome, String after) { }

    @Test
    @DisplayName("the precision summary is the one the report rows give")
    void summaryMatchesRows() throws IOException {
        String page = Files.readString(repoRoot().resolve(PAGE), StandardCharsets.UTF_8)
                .replace("\r\n", "\n"); // a Windows checkout with autocrlf has CRLF lines
        List<Row> rows = rows(page);
        assertTrue(rows.size() >= 90, "expected the full report table, parsed " + rows.size() + " rows");

        String expected = summary(rows);
        for (String line : expected.split("\n")) {
            if (!page.contains(line)) {
                fail("The summary in " + PAGE + " does not match its rows. The rows give:\n" + expected);
            }
        }
    }

    @Test
    @DisplayName("the rows are numbered in order and use the page's vocabulary")
    void rowsAreWellFormed() throws IOException {
        String page = Files.readString(repoRoot().resolve(PAGE), StandardCharsets.UTF_8)
                .replace("\r\n", "\n"); // a Windows checkout with autocrlf has CRLF lines
        List<Row> rows = rows(page);
        for (int i = 0; i < rows.size(); i++) {
            Row row = rows.get(i);
            assertEquals(i + 1, row.number(), "row numbers must run 1..n");
            assertTrue(TIERS.contains(row.tier()), "row " + row.number() + ": tier " + row.tier());
            assertTrue(OUTCOMES.contains(row.outcome()), "row " + row.number() + ": outcome " + row.outcome());
            assertTrue(AFTER.contains(row.after()), "row " + row.number() + ": after " + row.after());
            assertTrue(!row.after().startsWith("silent") || "wrong".equals(row.outcome()),
                    "row " + row.number() + ": only a wrong report can fall silent");
        }
    }

    private static List<Row> rows(String page) {
        int start = page.indexOf("## Every report");
        assertTrue(start >= 0, "no '## Every report' section in " + PAGE);
        List<Row> rows = new ArrayList<>();
        for (String line : page.substring(start).split("\n")) {
            if (!line.matches("\\| \\d+ \\|.*")) {
                continue;
            }
            String[] cells = line.split("(?<!\\\\)\\|");
            // cells[0] is empty: | # | Report | Library | Detector | Tier | Outcome | Issue | After | Note |
            rows.add(new Row(Integer.parseInt(cells[1].trim()), cells[5].trim(), cells[6].trim(), cells[8].trim()));
        }
        return rows;
    }

    static String summary(List<Row> rows) {
        StringBuilder out = new StringBuilder();
        for (String tier : List.of("VERDICT", "FACT")) {
            for (String phase : List.of("before", "after")) {
                Map<String, Integer> count = new LinkedHashMap<>();
                OUTCOMES.forEach(o -> count.put(o, 0));
                for (Row row : rows) {
                    if (!row.tier().equals(tier)) {
                        continue;
                    }
                    String outcome = row.outcome();
                    if ("after".equals(phase)) {
                        if (row.after().startsWith("silent")) {
                            continue;
                        }
                        if (row.after().startsWith("right")) {
                            outcome = "right";
                        }
                    }
                    count.merge(outcome, 1, Integer::sum);
                }
                int right = count.get("right");
                int benign = count.get("benign");
                int wrong = count.get("wrong");
                int open = count.get("not determined");
                int good = "VERDICT".equals(tier) ? right : right + benign;
                int determined = right + benign + wrong;
                int reports = determined + open;
                out.append("| ").append(tier).append(" | ").append(phase).append(" | ").append(reports)
                        .append(" | ").append(right).append(" | ").append(benign).append(" | ").append(wrong)
                        .append(" | ").append(open).append(" | ").append(percent(good, determined))
                        .append(" | ").append(percent(good, reports)).append(" |\n");
            }
        }
        return out.toString().strip();
    }

    private static String percent(int part, int whole) {
        return Math.round(100.0 * part / whole) + "%";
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
