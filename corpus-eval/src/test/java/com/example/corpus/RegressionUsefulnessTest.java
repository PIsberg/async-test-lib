package com.example.corpus;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The regression section's handling of runs that did not end in a plain PASS or FAIL (#2083): a mode
 * with no rows, a skipped test, a class that failed before its tests ran, a row cut short, and the
 * nested layout a download of the workflow's artifacts gives; and rows a {@code <build>@<label>}
 * directory brings from another host for a test the build's own leg skipped (#2119).
 */
class RegressionUsefulnessTest {

    private static final String HEADER = "# mode=library jdk=27.0.1 cores=4 os=Linux\n";

    @TempDir
    Path root;

    private Path regressions() throws Exception {
        Path src = root.resolve("regressions/b/src/test/java/x/ATest.java");
        Files.createDirectories(src.getParent());
        Files.writeString(src, "// caught-by #1: INVARIANT\n// caught-by #2: SPEC x\n// caught-by #3: INVARIANT\n");
        return root.resolve("regressions");
    }

    private Path rows(String build, String mode, String... lines) throws Exception {
        return rowsOn(HEADER, build, mode, lines);
    }

    private Path rowsOn(String header, String build, String mode, String... lines) throws Exception {
        Path dir = root.resolve("rows/usefulness-" + build + "/" + build); // as gh run download lays it out
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(mode + "-1.tsv"), header + String.join("\n", lines) + "\n");
        return root.resolve("rows");
    }

    @Test
    void runsThatCheckedNothingAreNeitherCatchesNorMisses() throws Exception {
        Path regressions = regressions();
        rows("b", "single", "ATest\tdefect\t1\tFAIL\t5\t0\tmissed", "ATest\ttwin\ttwin\tPASS\t5\t0\t");
        rows("b", "defaults", "ATest\tdefect\t1\tPASS\t5\t3\t", "ATest\tother\t2\tSKIP\t0\t0\tdisabled: windows only",
                "ATest\tthird\t3\tERROR\t0\t0\tthe class failed before this test ran: boom",
                "ATest\ttwin\ttwin\tSKIP\t0\t0\taborted: x", "ATest\tcut\t1\tPAATest\tdefect\t1\tPASS\t5\t3\t");
        String page = RegressionUsefulness.section(rows("b", "pinned", "ATest\tdefect\t1\tPASS\t5\t2\t"), regressions);
        assertTrue(page.contains("| #1 | b | INVARIANT | 0/1 | not run | 1/1 | 1/1 |"), page);
        assertTrue(page.contains("Disabled or aborted where measured, so not counted: #2 (b)"), page);
        assertTrue(page.contains("Not run in some run because their class failed first"), page);
        assertTrue(page.contains("#3 (b)") && !page.contains("did not run): #3"),
                "a finding whose class failed is listed once, as not run, not as a build with no rows: " + page);
        assertTrue(page.contains("Twins disabled or aborted in some run, so not counted there: b ATest.twin"), page);
        assertTrue(page.contains("1 row was cut short"), page);
        assertTrue(page.contains("JDK 27.0.1 for b"), page);
    }

    @Test
    void aBuildMeasuredOnAnotherHostAddsOnlyWhatItsLegCouldNotRun() throws Exception {
        // #2119: a test disabled on the CI runner's OS is measured elsewhere, in a <build>@<label> directory.
        Path regressions = regressions();
        rows("b", "single", "ATest\tdefect\t1\tFAIL\t5\t0\tmissed",
                "ATest\tother\t2\tSKIP\t0\t0\tdisabled: windows only", "ATest\ttwin\ttwin\tPASS\t5\t0\t");
        rows("b", "pinned", "ATest\tdefect\t1\tPASS\t5\t2\t",
                "ATest\tother\t2\tSKIP\t0\t0\tdisabled: windows only", "ATest\ttwin\ttwin\tPASS\t5\t0\t");
        String windows = "# mode=library jdk=25.0.5 cores=16 os=Windows 11\n";
        rowsOn(windows, "b@windows", "single", "ATest\tdefect\t1\tPASS\t5\t1\t",
                "ATest\tother\t2\tFAIL\t5\t0\tmissed", "ATest\ttwin\ttwin\tFAIL\t5\t0\tlost");
        Path rows = rowsOn(windows, "b@windows", "pinned", "ATest\tdefect\t1\tPASS\t5\t1\t",
                "ATest\tother\t2\tPASS\t5\t4\t", "ATest\ttwin\ttwin\tPASS\t5\t0\t");
        String page = RegressionUsefulness.section(rows, regressions);
        assertTrue(page.contains("| #1 | b | INVARIANT | 0/1 |"),
                "the main leg's rows for a finding it ran are not summed with the other host's: " + page);
        assertTrue(page.contains("| #2 | b | SPEC | 0/1 | not run | not run | 1/1 |"),
                "a finding the main leg skipped is measured on the other host: " + page);
        assertTrue(!page.contains("not counted: #2"), "a finding measured elsewhere is not listed as unmeasured: " + page);
        assertTrue(!page.contains("ATest.twin |") && page.contains("b@windows ATest.twin"),
                "a twin the main leg ran keeps the main leg's runs: " + page);
        assertTrue(page.contains("of the 1 regression builds") && page.contains("up to 1 runs per mode"), page);
        assertTrue(page.contains("on Linux, 4 cores;") && page.contains("#2 (b) on Windows 11, 16 cores, JDK 25.0.5"),
                "the host of each measurement is named: " + page);
    }

    @Test
    void anotherHostCountsOnlyForATestItsLegSkippedAndTheFirstLabelWins() throws Exception {
        Path regressions = regressions();
        String windows = "# mode=library jdk=25.0.5 cores=16 os=Windows 11\n";
        String mac = "# mode=library jdk=25.0.5 cores=8 os=Mac OS X\n";
        rows("b", "pinned", "ATest\tdefect\t1\tPASS\t5\t2\t",
                "ATest\tother\t2\tSKIP\t0\t0\tdisabled: windows only",
                "ATest\tthird\t3\tERROR\t0\t0\tthe class failed before this test ran: boom",
                "ATest\ttwin\ttwin\tSKIP\t0\t0\tdisabled: windows only");
        rowsOn(windows, "b@windows", "pinned", "ATest\tother\t2\tPASS\t5\t4\t",
                "ATest\tthird\t3\tPASS\t5\t1\t", "ATest\ttwin\ttwin\tFAIL\t5\t0\tlost");
        Path rows = rowsOn(mac, "b@mac", "pinned", "ATest\tother\t2\tFAIL\t5\t0\tmissed");
        String page = RegressionUsefulness.section(rows, regressions);
        assertTrue(page.contains("| #2 | b | SPEC | not run | not run | not run | 0/1 |"),
                "the first label in name order (b@mac) to measure a skipped test is the only one counted: " + page);
        assertTrue(!page.contains("| #3 | b"), "a test its leg ran but could not start is not taken from "
                + "another host as if the OS skipped it: " + page);
        assertTrue(page.contains("#2 (b) on Mac OS X, 8 cores") && page.contains("b ATest.twin on Windows 11, 16 cores"),
                "each measurement, a twin's included, is named with its host: " + page);
        assertTrue(page.contains("b@windows #2") && page.contains("b@windows #3"),
                "rows another host brought that do not count are listed, not dropped silently: " + page);
    }

    @Test
    void aTestItsLegRecordedNothingForIsTakenFromAnotherHost() throws Exception {
        // As rdf4j's leg left #1922: a test disabled on the runner's OS wrote no row at all there.
        Path regressions = regressions();
        rows("b", "pinned", "ATest\tdefect\t1\tPASS\t5\t2\t");
        Path rows = rowsOn("# mode=library jdk=25.0.5 cores=16 os=Windows 11\n", "b@windows", "pinned",
                "ATest\tother\t2\tPASS\t5\t4\t");
        String page = RegressionUsefulness.section(rows, regressions);
        assertTrue(page.contains("| #2 | b | SPEC | not run | not run | not run | 1/1 |")
                && page.contains("#2 (b) on Windows 11"), page);
    }

    @Test
    void anotherHostWithoutItsBuildsOwnRowsCountsNothing() throws Exception {
        Path regressions = regressions();
        Path rows = rowsOn("# mode=library jdk=25.0.5 cores=16 os=Windows 11\n", "b@windows", "pinned",
                "ATest\tdefect\t1\tPASS\t5\t2\t");
        String page = RegressionUsefulness.section(rows, regressions);
        assertTrue(!page.contains("| #1 | b") && page.contains("b@windows #1"), page);
    }

    @Test
    void aRecordedMissIsNotAFindingNobodyMeasured() throws Exception {
        // A miss has no test that catches it, so its build writes only a twin's row (#1884).
        Path regressions = regressions();
        Files.writeString(regressions.resolve("b/src/test/java/x/MissTest.java"), "// caught-by #4: MISS no detector\n");
        String page = RegressionUsefulness.section(rows("b", "pinned", "ATest\tdefect\t1\tPASS\t5\t2\t"), regressions);
        assertTrue(page.contains("#2 (b), #3 (b)") && !page.contains("#4"), page);
    }

    @Test
    void aLegMeasuredTwiceIsRefusedRatherThanSummed() throws Exception {
        Path regressions = regressions();
        rows("b", "single", "ATest\tdefect\t1\tFAIL\t5\t0\tmissed");
        Path again = root.resolve("rows/usefulness-b-again/b");
        Files.createDirectories(again);
        Files.writeString(again.resolve("single-1.tsv"), HEADER + "ATest\tdefect\t1\tPASS\t5\t1\t\n");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> RegressionUsefulness.section(root.resolve("rows"), regressions));
        assertTrue(e.getMessage().contains("two row directories for b"), e.getMessage());
    }
}
