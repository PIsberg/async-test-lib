package se.deversity.asynctest.architecture;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A test shard that stops printing leaves a thread dump of its JVMs behind (#2363).
 *
 * <p>On 2026-12-31 the JDK 27 core shard stopped between two test classes, both of its test JVMs
 * within 0.25 s of each other, and the step limit killed it 57 minutes later. The required check was
 * red and the log named no cause. The shards run Maven under
 * {@code .github/scripts/run-watched.sh} since; this runs that script, with stand-ins for the JDK's
 * tools so that no other JVM on the machine is touched.
 */
class HungShardLeavesAThreadDumpTest {

    private static final String SCRIPT = ".github/scripts/run-watched.sh";

    private record Run(int exit, String output) {
    }

    @Test
    @DisplayName("#2363: the shards run their suite under the watchdog, and upload the dump")
    void theShardsAreWatched() throws IOException {
        String workflow = Files.readString(WorkflowMavenCacheTest.repoRoot().resolve(".github/workflows/tests.yml"), StandardCharsets.UTF_8)
                .replace("\r\n", "\n");
        int step = workflow.indexOf("- name: Run the suite\n");
        assertTrue(step >= 0, "tests.yml has no step 'Run the suite'");
        String body = workflow.substring(step, workflow.indexOf("\n      - name:", step));
        assertTrue(body.contains("run: bash " + SCRIPT + " 300 \"shard-outcomes/threads-$JAVA-$SUITE.txt\" mvn -B verify "),
                "the shard's Maven command does not run under " + SCRIPT + ", so a hang names no cause: " + body);
        assertTrue(body.contains("JAVA: ${{ matrix.java-version }}"), "the dump's name needs JAVA: " + body);
        String after = workflow.substring(step);
        String upload = after.substring(after.indexOf("- name: Upload the shard's results"));
        assertTrue(upload.substring(0, upload.indexOf("retention-days")).contains("            shard-outcomes/\n"),
                "the shard's artifact does not carry shard-outcomes/, where the dump is");
    }

    @Test
    @DisplayName("#2363: a command that goes silent has every JVM dumped once, and keeps its exit code")
    void aSilentCommandIsDumped(@TempDir Path dir) throws Exception {
        Path dump = dir.resolve("out/threads.txt");
        // Silent until the dump is written, however slow the machine is, and a little longer: it must not repeat.
        Run run = watched(dir, 1, dump, "echo started; for i in $(seq 400); do grep -q complete '" + slashes(dump)
                + "' 2> /dev/null && break; sleep 0.5; done; sleep 3; echo ended; exit 3");

        assertEquals(3, run.exit(), "the command's own exit code decides the step: " + run.output());
        assertTrue(run.output().contains("started") && run.output().contains("ended"), run.output());
        String text = Files.readString(dump, StandardCharsets.UTF_8);
        for (String expected : List.of("stack of 101", "stack of 202", "virtual threads of 101", "virtual threads of 202")) {
            assertEquals(2, text.split(expected, -1).length, "'" + expected + "' once in the file: " + text);
            assertEquals(2, run.output().split(expected, -1).length, "'" + expected + "' once in the log: " + run.output());
        }
    }

    @Test
    @DisplayName("#2363: a command that keeps printing is not dumped, however long it takes")
    void aTalkingCommandIsLeftAlone(@TempDir Path dir) throws Exception {
        Path dump = dir.resolve("out/threads.txt");
        Run run = watched(dir, 10, dump, "for i in $(seq 24); do echo line $i; sleep 0.5; done");

        assertEquals(0, run.exit(), run.output());
        assertTrue(run.output().contains("line 24"), run.output());
        assertFalse(Files.exists(dump), "dumped a command that was never silent: " + run.output());
    }

    /** Runs {@code command} under the script, with a {@code jps} that lists JVMs 101 and 202. */
    private static Run watched(Path dir, int quietSeconds, Path dump, String command) throws Exception {
        String bash = WorkflowMavenCacheTest.bash();
        Assumptions.assumeTrue(bash != null, "no bash on this machine to run the script with (Git Bash on Windows)");
        Path tools = Files.createDirectories(dir.resolve("tools"));
        tool(tools, "jps", "echo 101; echo 202");
        tool(tools, "jstack", "echo \"stack of $2\"");
        tool(tools, "jcmd", "for file; do :; done; echo \"virtual threads of $1\" > \"$file\"");

        List<String> line = new ArrayList<>(List.of(bash, slashes(WorkflowMavenCacheTest.repoRoot().resolve(SCRIPT)),
                String.valueOf(quietSeconds), slashes(dump), "bash", "-c", command));
        Path log = dir.resolve("log.txt");
        ProcessBuilder builder = new ProcessBuilder(line).redirectErrorStream(true).redirectOutput(log.toFile());
        // Windows calls it Path unless a shell renamed it, and this map tells case apart: a PATH added beside it left the
        // script with either the JDK's own jps or no mktemp, depending on which of the two bash took.
        String path = builder.environment().keySet().stream().filter("PATH"::equalsIgnoreCase).findFirst().orElse("PATH");
        builder.environment().merge(path, tools.toString(), (old, first) -> first + java.io.File.pathSeparator + old);
        Process process = builder.start();
        if (!process.waitFor(5, TimeUnit.MINUTES)) {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            throw new AssertionError("the script did not finish in 5 minutes: " + Files.readString(log, StandardCharsets.UTF_8));
        }
        return new Run(process.exitValue(), Files.readString(log, StandardCharsets.UTF_8));
    }

    private static void tool(Path dir, String name, String body) throws IOException {
        Path file = Files.writeString(dir.resolve(name), "#!/usr/bin/env bash\n" + body + "\n", StandardCharsets.UTF_8);
        assertTrue(file.toFile().setExecutable(true) || Files.isExecutable(file), "cannot make " + file + " executable");
    }

    private static String slashes(Path path) {
        return path.toString().replace('\\', '/');
    }
}
