package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What {@link DeadlockDetector#printThreadDump()} prints, the dump a timed-out run shows. Pinned
 * from the outside, by the sections and lines a reader looks for, so the method can change shape
 * without changing what it says.
 */
class DeadlockDetectorThreadDumpTest {

    /** What {@code print} writes to stderr. */
    private static String dump(Runnable print) {
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        PrintStream previous = System.err;
        System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            print.run();
        } finally {
            System.setErr(previous);
        }
        return captured.toString(StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("a timeout with no deadlock lists the blocked and waiting threads")
    void aTimeoutWithoutADeadlockListsTheWaitingThreads() throws Exception {
        CountDownLatch never = new CountDownLatch(1);
        Thread waiter = new Thread(() -> {
            try {
                never.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "dump-probe-waiter");
        waiter.setDaemon(true);
        waiter.start();
        try {
            while (waiter.getState() != Thread.State.WAITING) {
                Thread.onSpinWait();
            }
            // A run's own dump, not the whole JVM's: PIT runs every test class in one JVM, where the
            // deadlock tests before this one have left threads that never end (#2311).
            String dump = dump(new DeadlockDetector()::printRunThreadDump);

            assertTrue(dump.contains("ASYNC-TEST DEADLOCK / TIMEOUT DETECTED"), dump);
            assertTrue(dump.contains("=== RAW THREAD DUMP ==="), dump);
            assertTrue(dump.contains("=== LOCK ANALYSIS ==="), dump);
            assertTrue(dump.contains("No circular deadlocks detected, but test timed out."), dump);
            assertTrue(dump.contains("--- Blocked/Waiting Threads ---"), dump);
            assertTrue(dump.contains("dump-probe-waiter (WAITING)"), dump);
            assertTrue(dump.indexOf("No circular deadlocks detected")
                    < dump.indexOf("dump-probe-waiter (WAITING)"), "listed after the verdict: " + dump);
            // #1491: the dump said CRITICAL "threads are deadlocked" before asking whether any were.
            assertTrue(!dump.contains("Application threads are deadlocked"),
                    "a timeout with no deadlock must not open by claiming one: " + dump);
        } finally {
            waiter.interrupt();
            waiter.join(5_000);
        }
    }

    @Test
    @DisplayName("a real lock cycle is drawn as a graph, then each thread's chain")
    void aDeadlockIsDrawnAsACycle() throws Exception {
        try (Deadlock ignored = new Deadlock("dump-probe-a", "dump-probe-b")) {
            String dump = dump(DeadlockDetector::printThreadDump);

            assertTrue(dump.contains("*** CIRCULAR DEADLOCK DETECTED ***"), dump);
            assertTrue(dump.contains("CIRCULAR DEADLOCK GRAPH"), dump);
            assertTrue(dump.contains("Cycle #1:"), dump);
            assertTrue(dump.contains("\"dump-probe-a\"") && dump.contains("\"dump-probe-b\""), dump);
            assertTrue(dump.contains("(CYCLE START)"), dump);
            assertTrue(dump.contains("=== DETAILED DEADLOCKED THREAD INFOS ==="), dump);
            assertTrue(dump.contains("Waiting for lock: ") && dump.contains("Lock held by: Thread-"), dump);
            assertTrue(!dump.contains("No circular deadlocks detected"), dump);
            assertTrue(dump.contains("Application threads are deadlocked"),
                    "a real cycle still opens with the CRITICAL deadlock line (#1491): " + dump);
        }
    }

    @Test
    @DisplayName("a deadlock an earlier test left behind is named, and not called this run's")
    void aDeadlockFromBeforeTheRunIsNotTheRuns() throws Exception {
        try (Deadlock ignored = new Deadlock("leaked-a", "leaked-b")) {
            DeadlockDetector run = new DeadlockDetector();
            String dump = dump(run::printRunThreadDump);

            assertTrue(!dump.contains("Application threads are deadlocked"),
                    "the run that timed out did not deadlock: " + dump);
            assertTrue(!dump.contains("*** CIRCULAR DEADLOCK DETECTED ***"), dump);
            assertTrue(dump.contains("No circular deadlocks detected, but test timed out."), dump);
            // Still said: the run may be waiting for a lock that one of the two will never release.
            // How many there are is not: other classes may have left theirs in this JVM too, as in PIT's one.
            assertTrue(dump.contains(" deadlocked thread(s) in this JVM are not this run's"), dump);
            assertTrue(dump.contains("  \"leaked-a\" (Thread-") && dump.contains("  \"leaked-b\" (Thread-"), dump);

            try (Deadlock own = new Deadlock("own-a", "own-b")) {
                String both = dump(run::printRunThreadDump);
                String drawn = both.substring(both.indexOf("CIRCULAR DEADLOCK GRAPH"),
                        both.indexOf("are not this run's"));

                assertTrue(both.contains("Application threads are deadlocked"), both);
                assertTrue(drawn.contains("\"own-a\"") && drawn.contains("\"own-b\""), both);
                assertTrue(!drawn.contains("leaked-"), "drawn as if it were this run's: " + both);
                String elsewhere = both.substring(both.indexOf("are not this run's"));
                assertTrue(elsewhere.contains("  \"leaked-a\" (Thread-") && !elsewhere.contains("\"own-"), both);
            }
        }
    }

    @Test
    @DisplayName("a deadlock of a run beside this one is named, and not called this run's")
    void aDeadlockOfAnotherRunIsNotTheRuns() throws Exception {
        DeadlockDetector run = new DeadlockDetector();
        run.attributeTo(id -> false, () -> true);
        try (Deadlock ignored = new Deadlock("beside-a", "beside-b")) {
            String dump = dump(run::printRunThreadDump);

            assertTrue(dump.contains("No circular deadlocks detected, but test timed out."), dump);
            assertTrue(dump.contains("  \"beside-a\" (Thread-"), dump);
        }
    }

    /** Two threads that wait for each other's lock from the constructor's return until {@link #close}. */
    private static final class Deadlock implements AutoCloseable {

        private final Thread one;
        private final Thread other;

        Deadlock(String oneName, String otherName) {
            ReentrantLock first = new ReentrantLock();
            ReentrantLock second = new ReentrantLock();
            CyclicBarrier bothHold = new CyclicBarrier(2);
            one = deadlocker(oneName, first, second, bothHold);
            other = deadlocker(otherName, second, first, bothHold);
            one.start();
            other.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!first.hasQueuedThreads() || !second.hasQueuedThreads()) {
                assertTrue(System.nanoTime() < deadline, "the two threads never deadlocked");
                Thread.onSpinWait();
            }
        }

        @Override
        public void close() throws InterruptedException {
            one.interrupt();
            other.interrupt();
            one.join(5_000);
            other.join(5_000);
        }
    }

    private static Thread deadlocker(String name, ReentrantLock mine, ReentrantLock theirs, CyclicBarrier bothHold) {
        Thread thread = new Thread(() -> {
            try {
                mine.lockInterruptibly();
                try {
                    bothHold.await();
                    theirs.lockInterruptibly();
                    theirs.unlock();
                } finally {
                    mine.unlock();
                }
            } catch (Exception e) {
                Thread.currentThread().interrupt();
            }
        }, name);
        thread.setDaemon(true);
        return thread;
    }
}
