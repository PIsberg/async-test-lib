package se.deversity.asynctest.telemetry;

import org.junit.jupiter.api.Test;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicIntegerArray;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How {@link Perturbation} hands pauses to threads and tasks a worker starts and takes them back
 * (#2073), through the calls the agent's hooks make, with no agent: the worker is the test thread.
 * {@code PerturbationAdoptionTest} in the agent module measures that the adopted ones pause.
 */
class PerturbationLifecycleTest {

    @Test
    void aTaskRunInlineOnAWorkerGivesTheWorkerItsPausesBack() {
        AtomicIntegerArray windows = Perturbation.newWindows(1);
        Perturbation round = Perturbation.open(1L, windows);
        try {
            round.enter(0);
            Perturbation.window();
            Object before = Perturbation.taskStarting(Perturbation.submitting()); // a caller-runs task
            Perturbation.window(); // the task's own, not the worker's
            Perturbation.taskEnded(before);
            Perturbation.window();
        } finally {
            round.leave();
            round.close();
        }
        assertEquals(2, windows.get(0), "the worker's record counts its own two windows, not the task's");
    }

    @Test
    void aPoolThreadDropsTheTaskPausesOfAClosedRound() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        Perturbation round = Perturbation.open(2L, Perturbation.newWindows(1));
        try {
            round.enter(0);
            Object submitted = Perturbation.submitting();
            // A task that started and never ended, as one cut off by its round's timeout.
            pool.submit(() -> Perturbation.taskStarting(submitted)).get();
            assertTrue(pool.submit(Perturbation::hasPauses).get(), "the task took pauses of its own");
            round.leave();
            round.close();
            assertFalse(pool.submit(Perturbation::hasPauses).get(),
                    "a pool thread kept a closed round's pauses into whatever it runs next");
        } finally {
            round.close();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void aStartedThreadThatNeverReachesAWindowIsForgottenAtClose() {
        Perturbation round = Perturbation.open(3L, Perturbation.newWindows(1));
        Thread child = new Thread(() -> { });
        try {
            round.enter(0);
            Perturbation.starting(child);
            assertTrue(Perturbation.adoptionPending(child));
        } finally {
            round.leave();
            round.close();
        }
        assertFalse(Perturbation.adoptionPending(child), "a closed round kept the thread it never saw run");
    }

    @Test
    void aThreadStartedAfterItsRoundClosedIsNotAdopted() {
        // Another run's round stays open, so the JVM-wide "nothing is perturbing" shortcut is off.
        Perturbation other = Perturbation.open(6L, Perturbation.newWindows(1));
        Perturbation round = Perturbation.open(4L, Perturbation.newWindows(1));
        Thread child = new Thread(() -> { });
        try {
            round.enter(0);
            round.close(); // a body still running after its round timed out
            Perturbation.starting(child);
            round.leave();
            assertFalse(Perturbation.adoptionPending(child), "a thread was registered against a closed round");
        } finally {
            other.close();
        }
    }

    @Test
    void aKeyAMapNeverHashesIsNotHashedByTheHook() {
        Object key = new Object() {
            @Override
            public int hashCode() {
                throw new StackOverflowError("a cyclic key"); // an IdentityHashMap never calls this
            }
        };
        Perturbation round = Perturbation.open(8L, Perturbation.newWindows(1));
        try {
            round.enter(0);
            Perturbation.key(new java.util.IdentityHashMap<>(), key, false);
            Perturbation.key(new java.util.IdentityHashMap<>(), key, true);
        } finally {
            round.leave();
            round.close();
        }
    }

    @Test
    void aWriteOfOneKeyIsNotAWindowForAReadOfItsNeighbour() {
        AtomicIntegerArray windows = Perturbation.newWindows(1);
        Perturbation round = Perturbation.open(9L, windows);
        java.util.Map<Integer, Integer> map = new java.util.HashMap<>();
        try {
            round.enter(0);
            Perturbation.key(map, 4, false);
            Perturbation.key(map, 5, true); // hashes 4 and 5 differ only in their lowest bit
        } finally {
            round.leave();
            round.close();
        }
        assertEquals(0, windows.get(0), "a put of 5 after a get of 4 counted as a window");
    }

    @Test
    void aBoxedKeyBuiltTwiceIsOneKeyInASortedMap() {
        AtomicIntegerArray windows = Perturbation.newWindows(1);
        Perturbation round = Perturbation.open(10L, windows);
        java.util.Map<Long, String> map = new java.util.TreeMap<>();
        long id = 1_000L;
        try {
            round.enter(0);
            Perturbation.key(map, Long.valueOf(id), false);
            Perturbation.key(map, Long.valueOf(id), true); // a second Long: above 127, not cached
        } finally {
            round.leave();
            round.close();
        }
        assertEquals(1, windows.get(0), "a get then a put of the same id was no window");
    }

    @Test
    void manyHandedTasksShareTheWorkersPauseBudget() {
        Perturbation round = Perturbation.open(5L, Perturbation.newWindows(1));
        try {
            round.enter(0);
            for (int i = 0; i < 1_000; i++) {
                Object before = Perturbation.taskStarting(Perturbation.submitting());
                Perturbation.window(); // one window per task: after the first, each draws a pause there
                Perturbation.taskEnded(before);
            }
        } finally {
            round.leave();
            round.close();
        }
        // Unbounded, 1,000 one-window tasks took 1.5 s of pauses. One worker's budget is 3.
        assertEquals(3, round.adoptedPausesTaken(), "pauses the adopted tasks took");
    }

    @Test
    void aRoundAfterOneThatAdoptedManySpreadsTheBudgetOverItsTasks() {
        int spread = 0;
        for (long seed = 1; seed <= 10; seed++) {
            if (lastPausingTask(seed) > 10) {
                spread++;
            }
        }
        // First come, the budget went to the first few tasks of every round: no seed got past
        // task 3. Spread, the last pause lands anywhere among the 1,000.
        assertTrue(spread >= 7, "seeds whose last pause came after task 10: " + spread + " of 10");
    }

    @Test
    void anAdmittedTaskTakesOnePauseSoTheBudgetReachesSeveralTasks() {
        int pausingTasks = 0;
        for (long seed = 1; seed <= 20; seed++) {
            pausingTasks += pausingTasks(seed);
        }
        // Three pauses each, the first admitted task or two spent the budget: 25 over these 20
        // seeds. One each, about as many tasks pause as are admitted, up to the budget of 3: 35.
        assertTrue(pausingTasks >= 30, "tasks that paused over 20 seeds: " + pausingTasks);
    }

    /** {@return how many of 1,000 three-window tasks paused in a second round} */
    private static int pausingTasks(long seed) {
        AtomicIntegerArray windows = Perturbation.newWindows(1);
        int pausing = 0;
        for (int r = 0; r < 2; r++) {
            Perturbation round = Perturbation.open(seed * 17 + r, windows);
            try {
                round.enter(0);
                for (int i = 0; i < 1_000; i++) {
                    int before = round.adoptedPausesTaken();
                    Object task = Perturbation.taskStarting(Perturbation.submitting());
                    Perturbation.window();
                    Perturbation.window();
                    Perturbation.window();
                    Perturbation.taskEnded(task);
                    if (r == 1 && round.adoptedPausesTaken() > before) {
                        pausing++;
                    }
                }
            } finally {
                round.leave();
                round.close();
            }
        }
        return pausing;
    }

    /** {@return the last of 1,000 one-window tasks to pause in a second round, or -1} */
    private static int lastPausingTask(long seed) {
        AtomicIntegerArray windows = Perturbation.newWindows(1);
        int lastPausingTask = -1;
        for (int r = 0; r < 2; r++) {
            Perturbation round = Perturbation.open(seed * 31 + r, windows);
            try {
                round.enter(0);
                for (int i = 0; i < 1_000; i++) {
                    int before = round.adoptedPausesTaken();
                    Object task = Perturbation.taskStarting(Perturbation.submitting());
                    Perturbation.window();
                    Perturbation.taskEnded(task);
                    if (r == 1 && round.adoptedPausesTaken() > before) {
                        lastPausingTask = i;
                    }
                }
            } finally {
                round.leave();
                round.close();
            }
        }
        return lastPausingTask;
    }
}
