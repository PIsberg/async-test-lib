package se.deversity.asynctest;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A failed controlled round prints which thread was stopped where, beside the seed that replays it (#2337). */
class InterleavingOfAFailedRoundTest {

    private static final String HEADING = "[AsyncTest] How the round ran, one thread at a time";

    private int balance;

    private final AtomicInteger done = new AtomicInteger();

    private void reset() {
        balance = 0;
        done.set(0);
    }

    private static AsyncTestConfig.Builder controlled() {
        return AsyncTestConfig.builder().threads(2).controlledSchedule(true).timeoutMs(60_000).licenseMockMode(true);
    }

    /** A lost update: the second thread to finish finds one deposit missing when the first was stopped between its two steps. */
    private void deposit() {
        int seen = balance;
        AsyncTestContext.schedulePoint();
        balance = seen + 1;
        if (done.incrementAndGet() % 2 == 0) {
            int sum = balance;
            balance = 0;
            if (sum != 2) {
                throw new AssertionError("a deposit was lost");
            }
        }
    }

    @Test
    @DisplayName("the thread that was stopped in the middle is named with the line, and the seed prints the same again")
    void aLostUpdateShowsItsInterleaving() {
        // The update is lost as well when both threads are stopped half way; this looks for the seed that stops one of them.
        long seed = 0;
        String err = "";
        while (!err.contains("(2 switches, 1 in the middle of a thread's work):")) {
            assertTrue(++seed <= 200, "no seed in 1..200 lost an update by stopping one thread");
            err = exactRun(controlled().invocations(1).replaySeed(seed).build(), this::deposit);
        }

        assertTrue(err.indexOf(HEADING) > err.indexOf("Failure with replaySeed=" + seed + "L"), err);
        List<String> turns = turns(err);
        assertEquals(3, turns.size(), err);
        assertTrue(turns.get(0).matches("first: 1 point, paused at InterleavingOfAFailedRoundTest\\.deposit"
                + "\\(InterleavingOfAFailedRoundTest\\.java:\\d+\\)"), err);
        assertEquals("second: 1 point, ran to its end", turns.get(1), err);
        assertEquals("first: 0 points, ran to its end", turns.get(2), err);
        // What the line says is what repeats it, threads and all (#2338).
        Matcher printed = Pattern.compile("@AsyncTest\\(threads = (\\d+), replaySeed = (-?\\d+)L, controlledSchedule = true\\) replays this interleaving\\.")
                .matcher(err);
        assertTrue(printed.find(), err);
        String again = exactRun(AsyncTestConfig.builder().threads(Integer.parseInt(printed.group(1)))
                .replaySeed(Long.parseLong(printed.group(2))).controlledSchedule(true).invocations(1).licenseMockMode(true).build(), this::deposit);
        assertEquals(turns, turns(again), again);
    }

    @Test
    @DisplayName("a round whose threads never reach a point says that none was stopped half way")
    void bodiesThatRanWhole() {
        String err = exactRun(controlled().invocations(1).build(), () -> {
            throw new AssertionError("whatever the order");
        });
        assertTrue(err.contains(HEADING + " (1 switch, none in the middle of a thread's work):"), err);
    }

    @Test
    @DisplayName("a controlled run that timed out shows its last round")
    void aTimeout() {
        String err = stderrOf(() -> assertThrows(AssertionError.class, () -> AsyncTestRunner.run(
                controlled().invocations(1).timeoutMs(1_500).build(), () -> Thread.sleep(60_000))));
        assertTrue(err.contains(HEADING), err);
        assertTrue(err.contains("left the schedule"), err);
    }

    @Test
    @DisplayName("nothing is printed for a run that passes, nor for one the machine interleaved")
    void otherwiseNothing() {
        String passed = stderrOf(() -> AsyncTestRunner.run(controlled().invocations(5).build(), AsyncTestContext::schedulePoint));
        assertFalse(passed.contains(HEADING), passed);
        String uncontrolled = failingRun(AsyncTestConfig.builder().threads(2).invocations(1).licenseMockMode(true).build(),
                () -> {
                    throw new AssertionError("the body's own");
                });
        assertFalse(uncontrolled.contains(HEADING), uncontrolled);
    }

    /** {@return the printed turns, with the threads called "first" and "second" in the order they appear} */
    private static List<String> turns(String err) {
        List<String> names = new ArrayList<>();
        List<String> turns = new ArrayList<>();
        Matcher m = Pattern.compile("(?m)^ +\\d+\\. (\\S+): (.*?)\\R").matcher(err);
        while (m.find()) {
            if (!names.contains(m.group(1))) {
                names.add(m.group(1));
            }
            turns.add((names.indexOf(m.group(1)) == 0 ? "first" : "second") + ": " + m.group(2));
        }
        return turns;
    }

    /**
     * What a run prints in which no worker escaped, so that its interleaving is all that ran. On a loaded machine the
     * schedule can take a worker that got no processor for one that blocked, and the line about the seed then says so (#1063).
     */
    private String exactRun(AsyncTestConfig config, AsyncTestRunner.Body body) {
        for (int attempt = 0; attempt < 20; attempt++) {
            reset();
            String err = stderrOf(() -> {
                try {
                    AsyncTestRunner.run(config, body);
                } catch (AssertionError failed) {
                    assertFalse(failed.getMessage().isEmpty());
                }
            });
            if (!err.contains("may interleave differently")) {
                return err;
            }
        }
        throw new AssertionError("a worker escaped in each of 20 runs");
    }

    private static String failingRun(AsyncTestConfig config, AsyncTestRunner.Body body) {
        return stderrOf(() -> assertThrows(AssertionError.class, () -> AsyncTestRunner.run(config, body)));
    }

    private interface Action {
        void run() throws Throwable;
    }

    private static String stderrOf(Action action) {
        PrintStream previous = System.err;
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (PrintStream capture = new PrintStream(buffer, true, StandardCharsets.UTF_8)) {
            System.setErr(capture);
            action.run();
        } catch (Throwable t) {
            throw new AssertionError("the run itself failed", t);
        } finally {
            System.setErr(previous);
        }
        return buffer.toString(StandardCharsets.UTF_8);
    }
}
