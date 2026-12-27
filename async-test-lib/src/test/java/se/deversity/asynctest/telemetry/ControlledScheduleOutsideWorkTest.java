package se.deversity.asynctest.telemetry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Which round, and which threads, {@link ControlledSchedule#workStarting} counts for (#2297). */
@Timeout(60)
class ControlledScheduleOutsideWorkTest {

    @Test
    void onlyTheOpenRoundOfTheRunCounts() {
        Object run = new Object();
        Object other = new Object();
        ControlledSchedule round = ControlledSchedule.open(1, 1L, 3, run);
        ControlledSchedule beside = ControlledSchedule.open(1, 1L, 3, other);
        try {
            ControlledSchedule.workStarting(run);
            assertEquals(1, round.summary().outside());
            assertEquals(0, beside.summary().outside(), "the other run's round has nothing to do with it");
            round.close();
            ControlledSchedule.workStarting(run);
            assertEquals(1, round.summary().outside(), "a closed round is over, and its run is let go of");
            ControlledSchedule next = ControlledSchedule.open(1, 2L, 3, run);
            try {
                ControlledSchedule.workStarting(run);
                assertEquals(1, next.summary().outside());
            } finally {
                next.close();
            }
        } finally {
            round.close();
            beside.close();
        }
    }

    /** Such a thread runs nothing woven until it has its turn, so what it starts with is in the round. */
    @Test
    void aThreadTheRoundAdoptedJoinsItAtItsFirstPoint() throws InterruptedException {
        Object run = new Object();
        ControlledSchedule round = ControlledSchedule.open(1, 1L, 3, run);
        try {
            round.enter(0);
            Thread adopted = new Thread(() -> ControlledSchedule.workStarting(run), "adopted");
            ControlledSchedule.starting(adopted);
            adopted.start();
            adopted.join();
            ControlledSchedule.workStarting(run); // as the worker, in its own turn
            round.leave();
            assertEquals(0, round.summary().outside());
        } finally {
            round.close();
        }
    }
}
