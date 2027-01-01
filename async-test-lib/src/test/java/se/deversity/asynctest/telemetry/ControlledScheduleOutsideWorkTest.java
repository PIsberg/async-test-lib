package se.deversity.asynctest.telemetry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Which round, and which threads, {@link ControlledSchedule#workStarting} (#2297) and
 * {@link UnwrappedTasks} (#2313) count for.
 */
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

    /** Nothing says that such a task starts: it is known by its class at its first point, and counted once. */
    @Test
    void aTaskHandedOverAsItIsCountsAtItsFirstPoint() throws InterruptedException {
        Object run = new Object();
        ControlledSchedule round = ControlledSchedule.open(1, 1L, 3, run);
        try {
            round.enter(0);
            Runnable lambda = () -> {
                ControlledSchedule.point();
                ControlledSchedule.point();
            };
            elsewhere(lambda);
            assertEquals(0, round.summary().outside(), "no worker handed it over yet, so it is anybody's");
            UnwrappedTasks.handing(lambda);
            elsewhere(ControlledSchedule::point);
            assertEquals(0, round.summary().outside(), "another task of the program");
            elsewhere(lambda);
            assertEquals(1, round.summary().outside());
            UnwrappedTasks.handing(new Inheriting());
            elsewhere(new Inheriting());
            assertEquals(2, round.summary().outside(), "its run() is its superclass's");
            lambda.run();
            round.leave();
            assertEquals(2, round.summary().outside(), "run by the worker, it is part of the worker's turn");
        } finally {
            round.close();
        }
    }

    /** A task handed over in one round may run in the next one of the same run, and in no other run's. */
    @Test
    void aTaskHandedOverAsItIsStaysTheRuns() throws InterruptedException {
        Object run = new Object();
        Runnable task = ControlledSchedule::point;
        ControlledSchedule first = ControlledSchedule.open(1, 1L, 3, run);
        try {
            first.enter(0);
            UnwrappedTasks.handing(task);
            first.leave();
        } finally {
            first.close();
        }
        ControlledSchedule others = ControlledSchedule.open(1, 1L, 3, new Object());
        try {
            elsewhere(task);
            assertEquals(0, others.summary().outside());
            ControlledSchedule next = ControlledSchedule.open(1, 2L, 3, run);
            try {
                elsewhere(task);
                assertEquals(1, next.summary().outside());
                assertEquals(0, others.summary().outside());
            } finally {
                next.close();
            }
        } finally {
            others.close();
        }
    }

    /** A thread that is at work in woven code all the while reads its stack a few times and not at each point. */
    @Test
    void aBusyThreadLooksLessAndLessOftenUntilThereIsNews() {
        ControlledSchedule round = ControlledSchedule.open(1, 1L, 3, new Object());
        try {
            round.enter(0);
            int looks = 0;
            for (int i = 0; i < 1_000; i++) {
                looks += UnwrappedTasks.looksNow(7) ? 1 : 0;
            }
            assertEquals(10, looks, "at points 1, 2, 4 ... 512");
            assertTrue(UnwrappedTasks.looksNow(8), "a round was opened, which a left-over may meet");
            UnwrappedTasks.looksNow(8);
            assertFalse(UnwrappedTasks.looksNow(8), "the third point");
            UnwrappedTasks.handing((Runnable) ControlledSchedule::point);
            assertTrue(UnwrappedTasks.looksNow(8), "a task was handed over");
            round.leave();
        } finally {
            round.close();
        }
    }

    @Test
    void aTaskIsSeenOnAThreadThatWasBusyBefore() throws InterruptedException {
        ControlledSchedule round = ControlledSchedule.open(1, 1L, 3, new Object());
        try {
            round.enter(0);
            Runnable task = UnwrappedTasks.handing(ControlledSchedule::point);
            CyclicBarrier turn = new CyclicBarrier(2);
            Thread loop = new Thread(() -> {
                for (int i = 0; i < 1_000; i++) {
                    ControlledSchedule.point();
                }
                meet(turn);
                meet(turn);
                task.run();
            }, "loop");
            loop.start();
            meet(turn);
            assertEquals(0, round.summary().outside());
            UnwrappedTasks.handing(task);
            meet(turn);
            loop.join();
            round.leave();
            assertEquals(1, round.summary().outside());
        } finally {
            round.close();
        }
    }

    private static void meet(CyclicBarrier turn) {
        try {
            turn.await(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Such a thread may be at work for the body, so the line about the seed names it; the first one stands for all (#2321). */
    @Test
    void aThreadNobodyKnowsIsNamedAndNotCounted() throws InterruptedException {
        ControlledSchedule round = ControlledSchedule.open(1, 1L, 3, new Object());
        try {
            round.enter(0);
            ControlledSchedule.point();
            assertNull(round.summary().stranger(), "a worker is none");
            Runnable known = ControlledSchedule::point;
            UnwrappedTasks.handing(known);
            elsewhere(known);
            assertNull(round.summary().stranger(), "counted as outside, which says more");
            elsewhere(() -> ControlledSchedule.point());
            assertEquals("elsewhere", round.summary().stranger());
            Thread unnamed = Thread.ofVirtual().start(() -> ControlledSchedule.point());
            unnamed.join();
            round.leave();
            assertEquals("elsewhere", round.summary().stranger());
            assertEquals(1, round.summary().outside());
        } finally {
            round.close();
        }
        ControlledSchedule next = ControlledSchedule.open(1, 1L, 3, new Object());
        try {
            Thread unnamed = Thread.ofVirtual().start(() -> ControlledSchedule.point());
            unnamed.join();
            assertEquals("#" + unnamed.threadId(), next.summary().stranger());
        } finally {
            next.close();
        }
    }

    /** Every pool of the program runs a {@code FutureTask}, so its class does not tell whose it is. */
    @Test
    void aTaskOfTheJdksOwnClassIsNobodys() throws InterruptedException {
        ControlledSchedule round = ControlledSchedule.open(1, 1L, 3, new Object());
        try {
            round.enter(0);
            UnwrappedTasks.handing(new FutureTask<>(() -> null));
            UnwrappedTasks.handing(null);
            elsewhere(new FutureTask<>(() -> {
                ControlledSchedule.point();
                return null;
            }));
            round.leave();
            assertEquals(0, round.summary().outside());
        } finally {
            round.close();
        }
    }

    private static void elsewhere(Runnable task) throws InterruptedException {
        Thread thread = new Thread(() -> task.run(), "elsewhere");
        thread.start();
        thread.join();
    }

    private static class PointsWhenRun implements Runnable {
        @Override
        public void run() {
            ControlledSchedule.point();
        }
    }

    private static final class Inheriting extends PointsWhenRun {
    }
}
