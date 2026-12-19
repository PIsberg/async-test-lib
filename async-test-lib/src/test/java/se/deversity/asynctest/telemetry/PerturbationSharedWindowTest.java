package se.deversity.asynctest.telemetry;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicIntegerArray;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A body that updates many objects of its own before the one it shares still pauses in the shared
 * window (#2074): one of its pauses is drawn over the windows two workers have both reached.
 */
class PerturbationSharedWindowTest {

    private static final int PRIVATE_WINDOWS = 60;
    private static final int ROUNDS = 40;
    private static final String FIELD = "Box.n";

    /** Rounds in which some worker paused in the window it met last, after its private ones. */
    private static int roundsPausedLast(boolean shared) {
        AtomicIntegerArray windows = Perturbation.newWindows(2);
        int paused = 0;
        for (int round = 1; round <= ROUNDS; round++) {
            Perturbation perturbation = Perturbation.open(round * 7919L, windows);
            try {
                boolean here = false;
                for (int slot = 0; slot < 2; slot++) {
                    perturbation.enter(slot);
                    try {
                        for (int i = 0; i < PRIVATE_WINDOWS; i++) {
                            // Objects no other body ever touches, new in each round.
                            update(1 + i + PRIVATE_WINDOWS * (slot + 2 * round));
                        }
                        int before = Perturbation.pausesChosen();
                        update(shared ? -1 : -1 - slot);
                        here |= Perturbation.pausesChosen() > before;
                        assertTrue(Perturbation.pausesChosen() <= Perturbation.PAUSES_PER_BODY,
                                "the cap on a body's pauses holds");
                    } finally {
                        perturbation.leave();
                    }
                }
                paused += here ? 1 : 0;
            } finally {
                perturbation.close();
            }
        }
        return paused;
    }

    /** The pauses each of {@code tasks} tasks a round hands out chose, over {@link #ROUNDS} rounds. */
    private static int[] pausesOfTasks(int tasks, boolean[] lastWindowPaused) {
        AtomicIntegerArray windows = Perturbation.newWindows(2);
        int[] chosen = new int[ROUNDS * tasks];
        for (int round = 0; round < ROUNDS; round++) {
            Perturbation perturbation = Perturbation.open((round + 1) * 7919L, windows);
            try {
                perturbation.enter(0);
                try {
                    for (int task = 0; task < tasks; task++) {
                        Object before = Perturbation.taskStarting(Perturbation.submitting());
                        try {
                            for (int i = 0; i < PRIVATE_WINDOWS; i++) {
                                update(1 + i + PRIVATE_WINDOWS * (task + tasks * round));
                            }
                            int early = Perturbation.pausesChosen();
                            update(-1);
                            chosen[round * tasks + task] = Perturbation.pausesChosen();
                            lastWindowPaused[round] |= Perturbation.pausesChosen() > early;
                        } finally {
                            Perturbation.taskEnded(before);
                        }
                    }
                } finally {
                    perturbation.leave();
                }
            } finally {
                perturbation.close();
            }
        }
        return chosen;
    }

    @Test
    @DisplayName("a task a worker hands on pauses in the window the tasks share, behind its private ones (#2224)")
    void aHandedTaskPausesInTheSharedWindow() {
        boolean[] last = new boolean[ROUNDS];
        pausesOfTasks(2, last);
        int paused = 0;
        for (boolean here : last) {
            paused += here ? 1 : 0;
        }
        assertTrue(paused >= ROUNDS - 5, "paused in the shared window in " + paused + " of " + ROUNDS + " rounds");
    }

    @Test
    @DisplayName("with more tasks than the budget, each keeps one pause or none, the shared one included (#2224)")
    void theSharedPauseIsPartOfTheBudget() {
        int tasks = 12; // the budget of two workers is 6
        int[] chosen = pausesOfTasks(tasks, new boolean[ROUNDS]);
        int pausing = 0;
        for (int i = tasks; i < chosen.length; i++) { // the first round knows of no earlier tasks
            assertTrue(chosen[i] <= 1, "an admitted task keeps one pause, not " + chosen[i]);
            pausing += chosen[i];
        }
        int handed = chosen.length - tasks;
        assertTrue(pausing > handed / 4 && pausing < handed * 3 / 4,
                "half the tasks are admitted; " + pausing + " of " + handed + " chose a pause");
    }

    private static void update(int identity) {
        Perturbation.field(identity, FIELD, false);
        Perturbation.field(identity, FIELD, true);
    }

    @Test
    @DisplayName("a shared window behind 60 private ones is paused in, once two workers have reached it")
    void aSharedWindowKeepsItsPause() {
        int paused = roundsPausedLast(true);
        assertTrue(paused >= ROUNDS - 5, "the workers learn the window in the first rounds, and pause in it in"
                + " every later one; paused in " + paused + " of " + ROUNDS);
    }

    @Test
    @DisplayName("the same window, private to each worker, keeps the chance it had")
    void aPrivateWindowIsNotFavoured() {
        int paused = roundsPausedLast(false);
        assertTrue(paused < ROUNDS / 3, "nothing is shared, so the last window is one of " + (PRIVATE_WINDOWS + 1)
                + "; paused in " + paused + " of " + ROUNDS);
    }

    @Test
    @DisplayName("the record still tells the worker count")
    void theRecordTellsTheWorkerCount() {
        Perturbation perturbation = Perturbation.open(1L, Perturbation.newWindows(5));
        try {
            assertEquals(5 * Perturbation.PAUSES_PER_BODY, perturbation.budget());
        } finally {
            perturbation.close();
        }
    }
}
