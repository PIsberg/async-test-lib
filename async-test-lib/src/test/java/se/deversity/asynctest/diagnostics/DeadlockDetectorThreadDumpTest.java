package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

    /**
     * #2312. `@AsyncTest` runs its workers on virtual threads unless told otherwise, and
     * {@code ThreadMXBean} reports none of them: the dump said that there was no deadlock. Where the
     * JDK's own dump names the locks (25 and later) the cycle is drawn, and where it does not (21 to
     * 24) the dump says that nobody could tell. Both name the two threads and where they stand.
     */
    @Test
    @DisplayName("a deadlock of the run's virtual threads is drawn, or said to be out of this JDK's sight")
    void aDeadlockOfVirtualThreadsIsNotDenied() throws Exception {
        DeadlockDetector run = new DeadlockDetector();
        run.enableVirtualThreadScan();
        try (Deadlock own = new Deadlock(Thread.ofVirtual(), "virtual-a", "virtual-b")) {
            run.attributeTo(own::has, () -> true);
            String dump = dump(run::printRunThreadDump);

            assertFalse(dump.contains("No circular deadlocks detected"), "there is one: " + dump);
            String stacks = between(dump, "--- Virtual Threads ---", "=== LOCK ANALYSIS ===");
            assertTrue(stacks.contains("\"virtual-a\" virtual Id=") && stacks.contains("\"virtual-b\" virtual Id="), dump);
            assertTrue(stacks.contains("DeadlockDetectorThreadDumpTest"), "with the line each one stands on: " + dump);
            if (DeadlockDetector.canSeeVirtualThreadDeadlocks()) {
                assertTrue(dump.contains("Application threads are deadlocked"), dump);
                assertTrue(dump.contains("*** CIRCULAR DEADLOCK DETECTED ***"), dump);
                String drawn = between(dump, "CIRCULAR DEADLOCK GRAPH", "=== DETAILED");
                assertTrue(drawn.contains("Cycle #1:") && drawn.contains("(CYCLE START)"), dump);
                assertTrue(drawn.contains("\"virtual-a\"") && drawn.contains("\"virtual-b\""), dump);
                assertTrue(drawn.contains("waiting for lock: java.util.concurrent.locks.ReentrantLock"), dump);
            } else {
                assertFalse(dump.contains("Application threads are deadlocked"), dump);
                assertTrue(dump.contains("No circular deadlock among platform threads"), dump);
                assertTrue(dump.contains("cannot be ruled out"), dump);
                assertTrue(dump.contains("useVirtualThreads = false"), "and says how to find out: " + dump);
            }
        }
    }

    @Test
    @DisplayName("a deadlock of virtual threads that is not this run's is named, and not drawn as its own")
    void aDeadlockOfOtherVirtualThreadsIsNotTheRuns() throws Exception {
        DeadlockDetector run = new DeadlockDetector();
        run.enableVirtualThreadScan();
        run.attributeTo(id -> false, () -> true);
        try (Deadlock ignored = new Deadlock(Thread.ofVirtual(), "beside-v-a", "beside-v-b")) {
            String dump = dump(run::printRunThreadDump);

            assertFalse(dump.contains("*** CIRCULAR DEADLOCK DETECTED ***"), dump);
            assertFalse(between(dump, "=== RAW", "=== LOCK ANALYSIS ===").contains("beside-v-a"),
                    "another run's threads are not this run's to list: " + dump);
            assertEquals(DeadlockDetector.canSeeVirtualThreadDeadlocks(), dump.contains("  \"beside-v-a\" (Thread-"),
                    "this run may wait for a lock that one of them holds: " + dump);
        }
    }

    @Test
    @DisplayName("a run on virtual threads that did not deadlock lists the ones that wait")
    void aWaitingVirtualThreadIsListed() throws Exception {
        DeadlockDetector run = new DeadlockDetector();
        run.enableVirtualThreadScan();
        CountDownLatch never = new CountDownLatch(1);
        Thread waiter = Thread.ofVirtual().name("virtual-waiter").start(() -> {
            try {
                never.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        run.attributeTo(id -> id == waiter.threadId(), () -> true);
        try {
            while (waiter.getState() != Thread.State.WAITING) {
                Thread.onSpinWait();
            }
            String dump = dump(run::printRunThreadDump);

            assertTrue(dump.contains("\"virtual-waiter\" virtual Id=" + waiter.threadId()), dump);
            assertEquals(DeadlockDetector.canSeeVirtualThreadDeadlocks(),
                    dump.contains("No circular deadlocks detected, but test timed out."),
                    "said only where somebody looked at virtual threads: " + dump);
            assertEquals(DeadlockDetector.canSeeVirtualThreadDeadlocks(), dump.contains("virtual-waiter (WAITING)"), dump);
        } finally {
            waiter.interrupt();
            waiter.join(5_000);
        }
    }

    @Test
    @DisplayName("a dump that was told not to look at virtual threads does not speak for them")
    void aScanThatIsSwitchedOffIsSaid() {
        String before = System.getProperty(DeadlockDetector.VIRTUAL_SCAN_PROPERTY);
        System.setProperty(DeadlockDetector.VIRTUAL_SCAN_PROPERTY, "false");
        try {
            DeadlockDetector run = new DeadlockDetector();
            run.enableVirtualThreadScan();
            String dump = dump(run::printRunThreadDump);

            assertTrue(dump.contains("No circular deadlock among platform threads"), dump);
            assertTrue(dump.contains("-D" + DeadlockDetector.VIRTUAL_SCAN_PROPERTY + "=false"), dump);
            assertFalse(dump.contains("--- Virtual Threads ---"), dump);
        } finally {
            if (before == null) {
                System.clearProperty(DeadlockDetector.VIRTUAL_SCAN_PROPERTY);
            } else {
                System.setProperty(DeadlockDetector.VIRTUAL_SCAN_PROPERTY, before);
            }
        }
    }

    /** What the finding tells the reader to call has to show the deadlock that the finding is about. */
    @Test
    @DisplayName("the whole JVM's dump draws a deadlock of virtual threads where the JDK shows one")
    void theWholeDumpShowsVirtualThreadsToo() throws Exception {
        try (Deadlock ignored = new Deadlock(Thread.ofVirtual(), "whole-a", "whole-b")) {
            String dump = dump(DeadlockDetector::printThreadDump);

            assertTrue(dump.contains("\"whole-a\" virtual Id=") && dump.contains("\"whole-b\" virtual Id="), dump);
            assertEquals(DeadlockDetector.canSeeVirtualThreadDeadlocks(),
                    dump.contains("  [Thread-") && dump.contains(" \"whole-a\"]"), dump);
        }
    }

    /** The drawing on a JDK that cannot see the cycle itself, from a dump that JDK 27 wrote. */
    @Test
    @DisplayName("a captured JDK 27 dump is drawn with each thread, its lock and the holder")
    void aCapturedDumpIsDrawn() {
        String json = VirtualThreadLockGraphTest.fixture("virtual-thread-deadlock-jdk27.json");
        List<VirtualThreadLockGraph.Cycle> cycles = VirtualThreadLockGraph.scanDump(json).orElseThrow();
        VirtualThreadLockGraph.Cycle cycle = cycles.get(0);
        VirtualThreadDump virtual = VirtualThreadDump.of(VirtualThreadLockGraph.parse(json), id -> true, cycles, List.of());

        String dump = dump(() -> DeadlockDetector.printThreadDump(ids -> new long[0], virtual));

        String drawn = between(dump, "CIRCULAR DEADLOCK GRAPH", "=== DETAILED");
        assertTrue(drawn.contains("  [Thread-" + cycle.threadIds().get(0) + " \"" + cycle.threadNames().get(0) + "\"]\n"
                + "     │   waiting for lock: " + cycle.monitors().get(0) + "\n"
                + "     ▼   held by lock owner: Thread-" + cycle.threadIds().get(1) + "\n"), dump);
        assertTrue(drawn.contains("Cycle #" + cycles.size() + ":"), "every cycle of the dump, numbered: " + dump);
        assertFalse(dump.contains("No circular deadlock"), dump);
    }

    @Test
    @DisplayName("a run with very many virtual threads lists some of them, those in a cycle first")
    void aStressRunsDumpStaysReadable() {
        List<VirtualThreadLockGraph.DumpedThread> many = new java.util.ArrayList<>();
        for (int i = 0; i < 1_000; i++) {
            many.add(new VirtualThreadLockGraph.DumpedThread(String.valueOf(100 + i), "many-" + i, true, null,
                    List.of(), "WAITING", List.of("Some.frame(Some.java:1)"), null, null));
        }
        VirtualThreadLockGraph.Cycle cycle = new VirtualThreadLockGraph.Cycle(
                List.of("many-998", "many-999"), List.of("1098", "1099"), List.of("x", "y"));
        VirtualThreadDump virtual = VirtualThreadDump.of(many, id -> true, List.of(cycle), List.of());

        String raw = between(dump(() -> DeadlockDetector.printThreadDump(ids -> new long[0], virtual)),
                "--- Virtual Threads ---", "=== LOCK ANALYSIS ===");

        assertTrue(raw.contains("\"many-998\"") && raw.contains("\"many-999\""), "the deadlocked ones: " + raw);
        assertEquals(VirtualThreadDump.LISTED, raw.split(" virtual Id=", -1).length - 1);
        assertTrue(raw.contains("and " + (1_000 - VirtualThreadDump.LISTED) + " more"), raw);
        assertTrue(raw.contains("Thread.dump_to_file"), "and how to get them all: " + raw);
    }

    private static String between(String dump, String from, String to) {
        int start = dump.indexOf(from);
        int end = dump.indexOf(to, Math.max(start, 0));
        assertTrue(start >= 0 && end > start, "expected '" + from + "' and then '" + to + "' in: " + dump);
        return dump.substring(start, end).replace(System.lineSeparator(), "\n");
    }

    /** Two threads that wait for each other's lock from the constructor's return until {@link #close}. */
    private static final class Deadlock implements AutoCloseable {

        private final Thread one;
        private final Thread other;

        Deadlock(String oneName, String otherName) {
            this(Thread.ofPlatform().daemon(), oneName, otherName);
        }

        Deadlock(Thread.Builder threads, String oneName, String otherName) {
            ReentrantLock first = new ReentrantLock();
            ReentrantLock second = new ReentrantLock();
            CyclicBarrier bothHold = new CyclicBarrier(2);
            one = threads.name(oneName).unstarted(deadlocker(first, second, bothHold));
            other = threads.name(otherName).unstarted(deadlocker(second, first, bothHold));
            one.start();
            other.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            // Queued is not yet parked, and the JVM calls it a deadlock only once both are.
            while (!first.hasQueuedThreads() || !second.hasQueuedThreads()
                    || one.getState() != Thread.State.WAITING || other.getState() != Thread.State.WAITING) {
                assertTrue(System.nanoTime() < deadline, "the two threads never deadlocked");
                Thread.onSpinWait();
            }
        }

        boolean has(long threadId) {
            return one.threadId() == threadId || other.threadId() == threadId;
        }

        @Override
        public void close() throws InterruptedException {
            one.interrupt();
            other.interrupt();
            one.join(5_000);
            other.join(5_000);
        }
    }

    private static Runnable deadlocker(ReentrantLock mine, ReentrantLock theirs, CyclicBarrier bothHold) {
        return () -> {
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
        };
    }
}
