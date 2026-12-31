package se.deversity.asynctest;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.telemetry.ControlledSchedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code scheduleDepth} sets how many priority drops a controlled round makes: depth - 1 (#2111).
 * The default of 3 makes two, which never switch one worker out twice while its peer still has work.
 */
class ScheduleDepthTest {

    /** Enough for depth 4 to reach the window on every run: the seeds are fixed, so this is a count, not a chance. */
    private static final int SEEDS = 3_000;

    /**
     * The order a, b, a, b, a needs three switches, two of them taking the turn from the same worker.
     * Dropwizard Metrics #1883 is that shape in a library.
     */
    @Test
    void aWindowThatNeedsAWorkerSwitchedOutTwiceIsReachedAtDepthFourAndNotAtThree() throws Exception {
        assertEquals(0, roundsOrdered("ababa", 3), "two drops cannot make three switches");
        assertTrue(roundsOrdered("ababa", 4) > 0, "three drops can");
    }

    /** What seeds 1 to 16 scheduled in the published 1.16.0, before a depth could be chosen. */
    private static final List<String> ORDERS_OF_1_16_0 = List.of("bbaaa", "aaabb", "baaab", "aaabb", "bbaaa", "aaabb",
            "bbaaa", "babaa", "abbaa", "bbaaa", "aaabb", "babaa", "aabba", "abbaa", "aaabb", "bbaaa");

    /** A seed a user kept from an earlier release must still mean what it did. */
    @Test
    void theDefaultDepthSchedulesAsItDidBefore() throws Exception {
        int compared = 0;
        for (int i = 0; i < ORDERS_OF_1_16_0.size(); i++) {
            String now = order(ControlledSchedule.open(2, i + 1L));
            if (!"escaped".equals(now)) {
                assertEquals(ORDERS_OF_1_16_0.get(i), now, "seed " + (i + 1));
                compared++;
            }
        }
        assertTrue(compared >= 8, "only " + compared + " rounds ran without an escape");
    }

    @Test
    void theAnnotationAndTheBuilderCarryTheDepth() throws Exception {
        AsyncTest ann = Annotated.class.getDeclaredMethod("deep").getAnnotation(AsyncTest.class);
        assertEquals(5, AsyncTestConfig.from(ann).scheduleDepth);
        assertEquals(3, AsyncTestConfig.builder().build().scheduleDepth, "PCT at depth 3 unless asked");
    }

    static class Annotated {
        @AsyncTest(controlledSchedule = true, scheduleDepth = 5)
        void deep() { }
    }

    @Test
    void aDepthOutOfRangeOrWithoutAControlledScheduleIsRefused() {
        for (int depth : new int[] {0, -1, 33}) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> AsyncTestConfig.builder().controlledSchedule(true).scheduleDepth(depth).build());
            assertTrue(e.getMessage().contains("scheduleDepth") && e.getMessage().contains("" + depth), e.getMessage());
        }
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> AsyncTestConfig.builder().scheduleDepth(4).build());
        assertTrue(e.getMessage().contains("controlledSchedule"), e.getMessage());
    }

    /** A seed replays an interleaving only at the depth it was drawn at, so the line must name it. */
    @Test
    void theLineAFailingRunPrintsNamesADepthThatIsNotTheDefault() {
        String four = failingRunsStderr(4);
        assertTrue(Pattern.compile("@AsyncTest\\(threads = 2, replaySeed = -?\\d+L, scheduleDepth = 4, controlledSchedule = true\\)")
                .matcher(four).find(), four);
        String three = failingRunsStderr(3);
        assertFalse(three.contains("scheduleDepth"), three);
    }

    private static String failingRunsStderr(int depth) {
        PrintStream previous = System.err;
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (PrintStream capture = new PrintStream(buffer, true, StandardCharsets.UTF_8)) {
            System.setErr(capture);
            assertThrows(AssertionError.class, () -> AsyncTestRunner.run(
                    AsyncTestConfig.builder().threads(2).invocations(1).controlledSchedule(true).scheduleDepth(depth)
                            .licenseMockMode(true).build(),
                    () -> { throw new AssertionError("the body's own"); }));
        } finally {
            System.setErr(previous);
        }
        return buffer.toString(StandardCharsets.UTF_8);
    }

    private static int roundsOrdered(String wanted, int depth) throws Exception {
        int hits = 0;
        for (long seed = 1; seed <= SEEDS; seed++) {
            if (wanted.equals(order(ControlledSchedule.open(2, seed, depth)))) {
                hits++;
            }
        }
        return hits;
    }

    /** {@return the order the round's two workers took their steps in} or "escaped" when the OS had a say in it. */
    private static String order(ControlledSchedule schedule) throws Exception {
        StringBuffer order = new StringBuffer();
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread[] workers = {worker(schedule, 0, "a", 3, order, failed), worker(schedule, 1, "b", 2, order, failed)};
        try {
            for (Thread worker : workers) {
                worker.start();
            }
            for (Thread worker : workers) {
                worker.join();
            }
        } finally {
            schedule.close();
        }
        assertEquals(null, failed.get());
        return schedule.summary().escapes() == 0 ? order.toString() : "escaped";
    }

    private static Thread worker(ControlledSchedule schedule, int slot, String name, int steps, StringBuffer order,
                                 AtomicReference<Throwable> failed) {
        return new Thread(() -> {
            try {
                schedule.enter(slot);
                try {
                    for (int i = 0; i < steps; i++) {
                        if (i > 0) {
                            ControlledSchedule.point();
                        }
                        order.append(name);
                    }
                } finally {
                    schedule.leave();
                }
            } catch (Throwable e) {
                failed.set(e);
            }
        });
    }
}
