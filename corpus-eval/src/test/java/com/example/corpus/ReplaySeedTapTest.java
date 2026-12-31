package com.example.corpus;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;
import se.deversity.asynctest.FailOn;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The replay measurement (#1943) reads the seed a failing run prints. If the runner's line changed
 * shape, the measurement would record every defect as "no seed printed" and nothing would fail;
 * this test fails instead.
 */
class ReplaySeedTapTest {

    private static AsyncTestConfig.Builder controlled() {
        return AsyncTestConfig.builder().threads(2).timeoutMs(30_000)
                .licenseMockMode(true).failOn(FailOn.NONE).controlledSchedule(true);
    }

    /**
     * A lost update that only some interleavings produce: both workers read the round's cell before
     * either writes it. Which rounds lose one depends on where the schedule switches, so a seed that
     * replays the failing round loses it again.
     */
    private static void lostUpdateRun(AsyncTestConfig config) throws Throwable {
        AtomicInteger started = new AtomicInteger();
        Map<Integer, AtomicInteger> cells = new ConcurrentHashMap<>();
        AsyncTestRunner.run(config, () -> {
            AtomicInteger cell = cells.computeIfAbsent(started.getAndIncrement() / 2, k -> new AtomicInteger());
            int read = cell.get();
            AsyncTestContext.schedulePoint();
            cell.set(read + 1);
            AsyncTestContext.rendezvous();
            if (cell.get() != 2) {
                throw new IllegalStateException("lost update: the round's cell reads " + cell.get()
                        + ", round " + List.copyOf(cells.entrySet()).stream().filter(e -> e.getValue() == cell)
                                .map(Map.Entry::getKey).findFirst().orElseThrow() + ";");
            }
        });
    }

    private static UsefulnessComparison.SeedLine tapped(AsyncTestConfig config) {
        UsefulnessComparison.SeedTap tap = UsefulnessComparison.SeedTap.install();
        try {
            Throwable failure = assertThrows(Throwable.class, () -> lostUpdateRun(config));
            assertTrue(LibraryDefectRuns.causeChain(failure).contains("lost update"), () -> String.valueOf(failure));
            return tap.first();
        } finally {
            tap.uninstall();
        }
    }

    /**
     * Rounds the failing run gets. A round loses the update only when a priority drop lands between
     * a worker's read and its write; with the agent attached at its defaults, as an earlier test in
     * the same JVM can leave it, that came up in about 7% of rounds, and 50 rounds missed in 1 of 30
     * runs locally and once on CI (JDK 27). At 200 a miss is near one in a million.
     */
    private static final int ROUNDS = 200;

    @Test
    void aFailingControlledRunPrintsASeedTheTapReadsAndThatSeedReplaysTheFailingRound() {
        UsefulnessComparison.SeedLine line = tapped(controlled().invocations(ROUNDS).build());
        assertNotNull(line, "no seed line was read from the failing run");
        for (int retry = 0; retry < 3 && line.escapes() > 0; retry++) {
            line = tapped(controlled().invocations(ROUNDS).build()); // a stalled worker escaped: that seed need not replay
            assertNotNull(line, "no seed line was read from the failing run");
        }
        assertEquals(0, line.escapes(), "three failing runs in a row escaped the schedule; their seeds need not replay");
        UsefulnessComparison.SeedLine failing = line;
        for (int i = 0; i < 3; i++) {
            // One round on the seed: it fails only if the seed's schedule loses the update again.
            UsefulnessComparison.SeedLine again = tapped(controlled().invocations(1).replaySeed(failing.seed()).build());
            assertNotNull(again, "the replay printed no seed line");
            assertEquals(failing.seed(), again.seed());
        }
    }

    /** A failing run's printed run seed, and the round it failed in. */
    private record FailedRun(UsefulnessComparison.RunSeedLine line, String round) {
    }

    private static FailedRun failedRun(AsyncTestConfig config) {
        UsefulnessComparison.SeedTap tap = UsefulnessComparison.SeedTap.install();
        try {
            Throwable failure = assertThrows(Throwable.class, () -> lostUpdateRun(config));
            String said = LibraryDefectRuns.causeChain(failure);
            int at = said.indexOf(", round ");
            assertTrue(at > 0, () -> String.valueOf(failure));
            return new FailedRun(tap.runSeed(), said.substring(at, said.indexOf(';', at)));
        } finally {
            tap.uninstall();
        }
    }

    @Test
    void thePrintedRunSeedFailsTheSameRoundAgain() {
        FailedRun failed = failedRun(controlled().invocations(ROUNDS).build());
        for (int retry = 0; retry < 5 && (failed.line() == null || failed.line().escapes() > 0); retry++) {
            failed = failedRun(controlled().invocations(ROUNDS).build()); // round 0 prints none; an escaped one need not replay
        }
        assertNotNull(failed.line(), "no run seed line was read from a run that failed after its first round");
        assertEquals(0, failed.line().escapes(), "six failing runs in a row escaped the schedule");
        for (int i = 0; i < 3; i++) {
            AsyncTestConfig again = controlled().invocations(ROUNDS).runSeed(failed.line().seed()).build();
            assertEquals(failed.round(), failedRun(again).round(), "the run seed draws every round's seed again");
        }
    }

    @Test
    void theTapReadsTheRunSeedOfAControlledRunOnly() {
        UsefulnessComparison.RunSeedLine completed = UsefulnessComparison.RunSeedLine.parse(
                "[AsyncTest] Every round of 4 thread(s) completed under controlledSchedule, on seeds drawn from runSeed=-9L. If a check after the run fails, @AsyncTest(threads = 4, runSeed = -9L, controlledSchedule = true) replays the run. Over the run, 12 time(s) a worker stopped without reaching a scheduling point and left the schedule, so a replay may interleave differently.");
        assertNotNull(completed);
        assertEquals(-9L, completed.seed());
        assertEquals(12, completed.escapes());
        assertNull(UsefulnessComparison.RunSeedLine.parse(
                "[AsyncTest] 3 round(s) of 4 thread(s) completed before the failure, on seeds drawn from runSeed=9L. If the failure needs what they left behind, @AsyncTest(threads = 4, runSeed = 9L) repeats the random choices of every round."),
                "a run without a controlled schedule has no interleaving to replay");
    }

    /** A depth other than the default is named in every line (#2111), and the lines say the same otherwise. */
    @Test
    void theTapReadsTheLinesOfADeeperSchedule() {
        UsefulnessComparison.SeedLine exact = UsefulnessComparison.SeedLine.parse(
                "[AsyncTest] Failure with replaySeed=-42L — @AsyncTest(threads = 4, replaySeed = -42L, scheduleDepth = 4, controlledSchedule = true) replays this interleaving.");
        assertNotNull(exact);
        assertEquals(0, exact.escapes());
        UsefulnessComparison.SeedLine escaped = UsefulnessComparison.SeedLine.parse(
                "[AsyncTest] Failure with replaySeed=7L — @AsyncTest(threads = 4, replaySeed = 7L, scheduleDepth = 4, controlledSchedule = true) runs the round again, but 3 time(s) a worker stopped without reaching a scheduling point (blocked, slept or waited) and left the schedule, so it may interleave differently.");
        assertNotNull(escaped);
        assertEquals(3, escaped.escapes());
        UsefulnessComparison.RunSeedLine run = UsefulnessComparison.RunSeedLine.parse(
                "[AsyncTest] Every round of 4 thread(s) completed under controlledSchedule, on seeds drawn from runSeed=-9L. If a check after the run fails, @AsyncTest(threads = 4, runSeed = -9L, scheduleDepth = 4, controlledSchedule = true) replays the run.");
        assertNotNull(run);
        assertEquals(-9L, run.seed());
    }

    @Test
    void theTapReadsBothShapesOfTheLineAndNothingElse() {
        UsefulnessComparison.SeedLine exact = UsefulnessComparison.SeedLine.parse(
                "[AsyncTest] Failure with replaySeed=-42L — @AsyncTest(threads = 4, replaySeed = -42L, controlledSchedule = true) replays this interleaving.");
        assertNotNull(exact);
        assertEquals(-42L, exact.seed());
        assertEquals(0, exact.escapes());
        UsefulnessComparison.SeedLine escaped = UsefulnessComparison.SeedLine.parse(
                "[AsyncTest] Failure with replaySeed=7L — @AsyncTest(threads = 4, replaySeed = 7L, controlledSchedule = true) runs the round again, but 3 time(s) a worker stopped without reaching a scheduling point (blocked, slept or waited) and left the schedule, so it may interleave differently.");
        assertNotNull(escaped);
        assertEquals(7L, escaped.seed());
        assertEquals(3, escaped.escapes());
        UsefulnessComparison.SeedLine raced = UsefulnessComparison.SeedLine.parse(
                "[AsyncTest] Failure with replaySeed=7L — @AsyncTest(threads = 4, replaySeed = 7L, controlledSchedule = true) runs the round again, but 1 time(s) a worker stopped without reaching a scheduling point (blocked, slept or waited) and left the schedule, and 2 time(s) work started on a thread the schedule does not control (a scheduled, batch or fork/join task, or a stage of a future), so it may interleave differently.");
        assertNotNull(raced);
        assertEquals(3, raced.escapes(), "work that started beside the round costs the replay as much (#2297)");
        UsefulnessComparison.RunSeedLine racedRun = UsefulnessComparison.RunSeedLine.parse(
                "[AsyncTest] Every round of 4 thread(s) completed under controlledSchedule, on seeds drawn from runSeed=-9L. If a check after the run fails, @AsyncTest(threads = 4, runSeed = -9L, controlledSchedule = true) replays the run. Over the run, 2 time(s) work started on a thread the schedule does not control (a scheduled, batch or fork/join task, or a stage of a future), so a replay may interleave differently.");
        assertNotNull(racedRun);
        assertEquals(2, racedRun.escapes());
        assertNull(UsefulnessComparison.SeedLine.parse(
                "[AsyncTest] Failure with replaySeed=7L — @AsyncTest(threads = 4, replaySeed = 7L) repeats the seed's random choices, not how the threads interleaved. With controlledSchedule = true a failing round names a seed that repeats both."),
                "a run without a controlled schedule has no interleaving to replay");
        assertNull(UsefulnessComparison.SeedLine.parse("an unrelated line"));
    }
}
