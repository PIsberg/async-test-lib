package se.deversity.asynctest.runner;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestRunner;
import se.deversity.asynctest.E2E;
import se.deversity.asynctest.Preset;

import java.lang.management.ManagementFactory;
import java.nio.charset.Charset;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A body that spins on virtual threads keeps their carriers after its run gave up on it, and every
 * later run in the JVM timed out with it (#1786).
 *
 * <p>Each case runs in a JVM of its own with a fixed number of carriers: in the suite's own JVM the
 * spinning threads would starve the tests beside it.
 */
@E2E
class HeldCarriersTest {

    @Test
    void aRunAfterASpinningOneUsesPlatformThreadsUntilTheCarriersAreFree() throws Exception {
        List<String> lines = inAJvmWith(1, "spin");
        assertTrue(lines.contains("second passed virtual=false"),
                "a test that did nothing wrong must not time out with the one before it: " + lines);
        assertTrue(lines.contains("third passed virtual=true"),
                "with the carriers free again a run is back on virtual threads: " + lines);
        assertTrue(lines.stream().anyMatch(l -> l.contains("runner.carriers.held") && l.contains("heldBy=first")), "the log says why, and names the test to fix: " + lines);
    }

    @Test
    void aRunAfterOneLeftParkedStaysOnVirtualThreads() throws Exception {
        List<String> lines = inAJvmWith(1, "park");
        assertTrue(lines.contains("second passed virtual=true"),
                "a parked virtual thread holds no carrier: " + lines);
        assertFalse(lines.stream().anyMatch(l -> l.contains("runner.carriers.held")), lines.toString());
    }

    @Test
    void aTimeoutBesideAnEarlierTestsSpinningThreadsNamesThatTest() throws Exception {
        List<String> lines = inAJvmWith(8, "timeout");
        assertTrue(lines.stream().anyMatch(l -> l.startsWith("second failed")
                && l.contains("2 virtual thread(s) left by an earlier test (first) are still running")),
                "the second test timed out and the reader must see who may have caused it: " + lines);
        assertTrue(lines.stream().anyMatch(l -> l.startsWith("first failed") && !l.contains("earlier test")),
                "the first has nobody to blame: " + lines);
    }

    @Test
    void aRunTooWideForPlatformThreadsSaysWhoHoldsTheCarriersInsteadOfTimingOut() throws Exception {
        List<String> lines = inAJvmWith(1, "wide");
        assertTrue(lines.stream().anyMatch(l -> l.startsWith("second failed No virtual thread could start")
                && l.contains("(first)") && l.contains("300 threads")),
                "the second run cannot start, and must name the test to fix (#1790): " + lines);
        assertTrue(lines.contains("third passed virtual=true"), "with the carriers free it runs: " + lines);
    }

    @Test
    void aTimeoutBesideSpinningThreadsTheBodyStartedSaysTheCarriersAreHeld() throws Exception {
        List<String> lines = inAJvmWith(1, "own");
        assertTrue(lines.contains("first passed virtual=true"), "its body only started the thread: " + lines);
        assertTrue(lines.stream().anyMatch(l -> l.startsWith("second failed")
                && l.contains("No new virtual thread can start")),
                "nobody but the body knows that thread, yet the reader must see why the run hung (#1790): " + lines);
        assertTrue(lines.stream().anyMatch(l -> l.startsWith("third failed")
                && !l.contains("No new virtual thread can start")), "free carriers are not blamed: " + lines);
    }

    @Test
    void aParkedWorkerIsNotBlamedAndAnEndedOneIsForgotten() throws Exception {
        Thread parked = Thread.ofVirtual().start(LockSupport::park);
        while (parked.getState() != Thread.State.WAITING) {
            Thread.sleep(1);
        }
        int before = AbandonedWorkers.remembered();
        AbandonedWorkers.remember(List.of(parked), "parked");
        assertEquals(before + 1, AbandonedWorkers.remembered());
        assertEquals("", AbandonedWorkers.timeoutNote(), "a parked thread holds no carrier");

        LockSupport.unpark(parked);
        parked.join();
        AbandonedWorkers.testsHoldingTheCarriers();
        assertEquals(before, AbandonedWorkers.remembered(), "an ended thread must not be kept");
    }

    private static List<String> inAJvmWith(int carriers, String what) throws Exception {
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Djdk.virtualThreadScheduler.parallelism=" + carriers,
                "-Dasync-test.quiesce.grace.ms=100"));
        // The coverage agent of this JVM, when it has one, so that what the child runs is counted too.
        ManagementFactory.getRuntimeMXBean().getInputArguments().stream()
                .filter(arg -> arg.startsWith("-javaagent:") && arg.contains("jacoco")).forEach(command::add);
        command.addAll(List.of("-cp", System.getProperty("java.class.path"), Runs.class.getName(), what));
        Process child = new ProcessBuilder(command)
                .redirectErrorStream(true)
                .start();
        try {
            List<String> lines = child.inputReader(Charset.defaultCharset()).lines().toList();
            assertTrue(child.waitFor(60, TimeUnit.SECONDS), "child JVM did not exit: " + lines);
            assertEquals(0, child.exitValue(), lines.toString());
            return lines;
        } finally {
            child.destroyForcibly();
        }
    }

    /** The child JVM's main class: runs a body that leaves its threads behind, then others. */
    static final class Runs {

        private static volatile boolean stop;

        private Runs() {
        }

        public static void main(String[] args) throws Throwable {
            if ("own".equals(args[0])) {
                run("first", 1, 4_000, () -> Thread.ofVirtual().start(() -> {
                    while (!stop) {
                        Thread.onSpinWait();
                    }
                }));
                run("second", 2, 500, () -> { });
                stop = true;
                Thread.sleep(500);
                run("third", 2, 500, () -> Thread.sleep(30_000));
                System.exit(0);
            }
            boolean park = "park".equals(args[0]);
            run("first", 2, 500, () -> {
                while (!stop) {
                    if (park) {
                        LockSupport.park(); // returns at once only until the interrupt is cleared
                        Thread.interrupted();
                    } else {
                        Thread.onSpinWait();
                    }
                }
            });
            if ("timeout".equals(args[0])) {
                run("second", 2, 500, () -> Thread.sleep(30_000));
                System.exit(0);
            }
            run("second", "wide".equals(args[0]) ? 300 : 2, 4_000, () -> { });
            stop = true;
            Thread.sleep(500);
            run("third", 2, 4_000, () -> { });
            System.exit(0);
        }

        private static void run(String name, int threads, long timeoutMs, AsyncTestRunner.Body body) throws Throwable {
            boolean[] virtual = new boolean[1];
            try {
                AsyncTestRunner.run(name, AsyncTestConfig.builder().licenseMockMode(true).preset(Preset.NONE)
                        .threads(threads).invocations(1).timeoutMs(timeoutMs).build(), () -> {
                            virtual[0] = Thread.currentThread().isVirtual();
                            body.run();
                        });
                System.out.println(name + " passed virtual=" + virtual[0]);
            } catch (AssertionError e) {
                System.out.println(name + " failed " + e.getMessage().replace('\n', ' '));
            }
        }
    }
}
