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
 * nested layout a download of the workflow's artifacts gives.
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
        Path dir = root.resolve("rows/usefulness-" + build + "/" + build); // as gh run download lays it out
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(mode + "-1.tsv"), HEADER + String.join("\n", lines) + "\n");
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
