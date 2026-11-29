package se.deversity.asynctest.agent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.nio.charset.Charset;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A body that makes objects and drops them on one thread runs to the end on a small heap under the
 * agent (#1595).
 *
 * <p>Under the agent every woven access to a fresh object kept a record, a per-instance state, and
 * through {@code SelfGuard}'s hand-off counters the object itself, to the end of the run. The
 * issue's body, 2,000 short-lived holders and builders per call at 6 threads, ran the test JVM out
 * of heap at {@code -Xmx512m} and again at {@code -Xmx3g}; a parser, a file system or an ORM under
 * test does the same. The same body runs here in a child JVM with {@value #HEAP} of heap, the agent
 * attached and every detector on, and must finish every round.
 */
@Tag("e2e")
class ConfinedChurnRetentionTest {

    private static final String HEAP = "-Xmx256m";
    private static final int ROUNDS = 150;

    @Test
    @DisplayName("#1595: 150 rounds of 6 x 2,000 confined objects run to the end on 256 MB of heap")
    void confinedChurnFitsASmallHeap() throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Process child = new ProcessBuilder(List.of(java, HEAP, "-Djdk.attach.allowAttachSelf=true",
                "-Dlicense.mock.mode=true", "-cp", System.getProperty("java.class.path"),
                ConfinedChurnMain.class.getName(), String.valueOf(ROUNDS)))
                .redirectErrorStream(true).start();
        String[] output = new String[1];
        Thread reader = new Thread(() -> {
            try {
                output[0] = new String(child.getInputStream().readAllBytes(), Charset.defaultCharset());
            } catch (java.io.IOException e) {
                output[0] = e.toString();
            }
        });
        reader.start();
        boolean finished = child.waitFor(5, TimeUnit.MINUTES);
        if (!finished) {
            child.destroyForcibly();
        }
        reader.join(10_000);
        String tail = output[0] == null ? "" : output[0].substring(Math.max(0, output[0].length() - 3000));
        assertTrue(finished, "the child did not finish within 5 minutes on " + HEAP + ":\n" + tail);
        assertEquals(0, child.exitValue(), "the child failed on " + HEAP + ":\n" + tail);
        assertTrue(tail.contains(ConfinedChurnMain.MARKER), "the child exited 0 without running every round:\n" + tail);
    }
}
