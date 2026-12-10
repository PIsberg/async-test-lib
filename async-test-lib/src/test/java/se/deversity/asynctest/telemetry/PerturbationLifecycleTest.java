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
            round.leave();
            assertEquals(2, windows.get(0), "the worker's record counts its own two windows, not the task's");
        } finally {
            round.close();
        }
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
    void manyHandedTasksShareTheWorkersPauseBudget() {
        Perturbation round = Perturbation.open(5L, Perturbation.newWindows(1));
        long start = System.nanoTime();
        try {
            round.enter(0);
            for (int i = 0; i < 1_000; i++) {
                Object before = Perturbation.taskStarting(Perturbation.submitting());
                Perturbation.window(); // one window per task: after the first, each draws a pause there
                Perturbation.taskEnded(before);
            }
            round.leave();
        } finally {
            round.close();
        }
        long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        // Unbounded, about 0.5 ms per task: half a second. The budget is 3 pauses of at most 1 ms.
        assertTrue(ms < 200, "1,000 one-window tasks took " + ms + " ms of pauses");
    }
}
