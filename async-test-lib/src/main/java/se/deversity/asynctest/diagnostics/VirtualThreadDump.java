package se.deversity.asynctest.diagnostics;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongPredicate;

import org.jspecify.annotations.Nullable;

/**
 * The virtual threads a printed thread dump is about (#2312).
 *
 * <p>{@code ThreadMXBean} leaves virtual threads out of its dump and out of
 * {@code findDeadlockedThreads()}, and {@code @AsyncTest} runs its workers on them by default. A
 * dump made of its answers alone told a run whose workers had deadlocked that there was no deadlock,
 * and named neither worker. This is the other half, read from the JVM's JSON thread dump by
 * {@link VirtualThreadLockGraph}: where the threads stand, and the cycles among them on a JDK whose
 * dump names locks. On one that does not, {@link #unseen()} says so, because "nobody could look" must
 * not read as "there is none".
 *
 * @param threads   the virtual threads to list, those in a cycle first
 * @param cycles    the cycles the verdict is about
 * @param elsewhere cycles that are not this run's: an earlier test's, or those of a run beside it
 * @param unseen    why nobody could look for a cycle, as a sentence, or null when somebody did
 * @param owners    who holds each monitor of the JVM: its identity to the owner's thread id
 */
record VirtualThreadDump(List<VirtualThreadLockGraph.DumpedThread> threads,
                         List<VirtualThreadLockGraph.Cycle> cycles,
                         List<VirtualThreadLockGraph.Cycle> elsewhere,
                         @Nullable String unseen,
                         Map<String, String> owners) {

    /** How many threads are listed at the most: a virtual-thread stress run has thousands. */
    static final int LISTED = 64;

    /** Nothing to say about virtual threads, as for a run on platform threads. */
    static final VirtualThreadDump NONE = new VirtualThreadDump(List.of(), List.of(), List.of(), null, Map.of());

    /**
     * {@return what a JVM whose dump names locks says}
     *
     * @param all       every thread of the JVM's dump
     * @param shown     which thread ids to list; platform threads are left out whatever it says
     * @param cycles    the cycles the verdict is about
     * @param elsewhere the other cycles
     */
    static VirtualThreadDump of(List<VirtualThreadLockGraph.DumpedThread> all, LongPredicate shown,
                                List<VirtualThreadLockGraph.Cycle> cycles,
                                List<VirtualThreadLockGraph.Cycle> elsewhere) {
        return new VirtualThreadDump(virtualThreads(all, shown, cycles), cycles, elsewhere, null,
                VirtualThreadLockGraph.monitorOwners(all));
    }

    /**
     * {@return what is left to say when nobody could look for a cycle: the reason and the stacks}
     *
     * @param all    every thread of the JVM's dump, or none when no dump was read
     * @param shown  which thread ids to list; platform threads are left out whatever it says
     * @param reason why, as a sentence
     */
    static VirtualThreadDump unseen(List<VirtualThreadLockGraph.DumpedThread> all, LongPredicate shown, String reason) {
        return new VirtualThreadDump(virtualThreads(all, shown, List.of()), List.of(), List.of(), reason, Map.of());
    }

    /** {@return the whole JVM's virtual threads and every cycle among them} */
    static VirtualThreadDump ofTheJvm() {
        try (ThreadDumpSweep oneDump = ThreadDumpSweep.open()) {
            List<VirtualThreadLockGraph.DumpedThread> all = VirtualThreadLockGraph.threads();
            if (VirtualThreadLockGraph.canSeeMonitors()) {
                return of(all, id -> true, VirtualThreadLockGraph.scan().orElse(List.of()), List.of());
            }
            // A dump without a single virtual thread answers the question on every JDK; no dump does not.
            boolean noneToAskAbout = !all.isEmpty()
                    && all.stream().noneMatch(VirtualThreadLockGraph.DumpedThread::virtual);
            return noneToAskAbout ? NONE : unseen(all, id -> true, thisJdkCannotTell());
        }
    }

    /** {@return why a JDK whose thread dump names no locks cannot answer} */
    static String thisJdkCannotTell() {
        return "The thread dump of this JDK (" + Runtime.version() + ") does not name the locks they wait for; "
                + "from JDK 25 it does.";
    }

    private static List<VirtualThreadLockGraph.DumpedThread> virtualThreads(
            List<VirtualThreadLockGraph.DumpedThread> all, LongPredicate shown,
            List<VirtualThreadLockGraph.Cycle> cycles) {
        Set<String> inACycle = new HashSet<>();
        cycles.forEach(cycle -> inACycle.addAll(cycle.threadIds()));
        List<VirtualThreadLockGraph.DumpedThread> deadlocked = new ArrayList<>();
        List<VirtualThreadLockGraph.DumpedThread> others = new ArrayList<>();
        for (VirtualThreadLockGraph.DumpedThread thread : all) {
            if (thread.virtual() && inACycle.contains(thread.tid())) {
                deadlocked.add(thread);
            } else if (thread.virtual() && shown.test(DeadlockDetector.idOf(thread.tid()))) {
                others.add(thread);
            }
        }
        deadlocked.addAll(others);
        return List.copyOf(deadlocked);
    }

    /** Prints each listed thread's state, lock and stack, as {@code ThreadInfo} prints a platform thread's. */
    void printStacks() {
        if (threads.isEmpty()) {
            return;
        }
        System.err.println("--- Virtual Threads ---\n");
        for (VirtualThreadLockGraph.DumpedThread thread : listed()) {
            System.err.println(headOf(thread));
            for (String frame : thread.stack()) {
                System.err.println("\tat " + frame);
            }
            System.err.println();
        }
        int left = threads.size() - LISTED;
        if (left > 0) {
            System.err.println("... and " + left + " more virtual threads. While the JVM runs, 'jcmd "
                    + ProcessHandle.current().pid() + " Thread.dump_to_file -format=json <file>' writes them all.\n");
        }
    }

    /**
     * Draws the cycles the verdict is about, as those of platform threads are drawn.
     *
     * @param firstNumber the number of the first one
     */
    void printCycles(int firstNumber) {
        int number = firstNumber;
        for (VirtualThreadLockGraph.Cycle cycle : cycles) {
            System.err.println("Cycle #" + number + ":");
            int size = cycle.threadIds().size();
            for (int i = 0; i < size; i++) {
                System.err.println("  " + labelOf(cycle, i));
                System.err.println("     │   waiting for lock: " + cycle.monitors().get(i));
                System.err.println("     ▼   held by lock owner: Thread-" + cycle.threadIds().get((i + 1) % size));
            }
            System.err.println("  " + labelOf(cycle, 0) + " (CYCLE START)");
            System.err.println();
            number++;
        }
    }

    /** Lists the threads that were blocked or waiting, on a JDK whose dump tells the state. */
    void printWaiting() {
        for (VirtualThreadLockGraph.DumpedThread thread : listed()) {
            String state = thread.state();
            if (!"BLOCKED".equals(state) && !"WAITING".equals(state) && !"TIMED_WAITING".equals(state)) {
                continue;
            }
            System.err.println(thread.name() + " (" + state + ")");
            String lock = lockOf(thread);
            if (lock != null) {
                System.err.println("  Waiting on: " + lock);
            }
            String owner = ownerOf(thread);
            if (owner != null) {
                System.err.println("  Lock owner: Thread-" + owner);
            }
        }
    }

    /** {@return one line for each thread of a cycle that is not this run's} */
    List<String> deadlockedElsewhere() {
        List<String> lines = new ArrayList<>();
        for (VirtualThreadLockGraph.Cycle cycle : elsewhere) {
            for (int i = 0; i < cycle.threadIds().size(); i++) {
                lines.add("  \"" + cycle.threadNames().get(i) + "\" (Thread-" + cycle.threadIds().get(i)
                        + ") waiting for " + cycle.monitors().get(i));
            }
        }
        return lines;
    }

    private List<VirtualThreadLockGraph.DumpedThread> listed() {
        return threads.subList(0, Math.min(LISTED, threads.size()));
    }

    private static String labelOf(VirtualThreadLockGraph.Cycle cycle, int member) {
        return "[Thread-" + cycle.threadIds().get(member) + " \"" + cycle.threadNames().get(member) + "\"]";
    }

    private String headOf(VirtualThreadLockGraph.DumpedThread thread) {
        StringBuilder head = new StringBuilder("\"" + thread.name() + "\" virtual Id=" + thread.tid());
        if (thread.state() != null) {
            head.append(' ').append(thread.state());
        }
        String lock = lockOf(thread);
        if (lock != null) {
            head.append(" on ").append(lock);
        }
        String owner = ownerOf(thread);
        if (owner != null) {
            head.append(" owned by Id=").append(owner);
        }
        return head.toString();
    }

    private static @Nullable String lockOf(VirtualThreadLockGraph.DumpedThread thread) {
        return thread.blockedOn() != null ? thread.blockedOn() : thread.parkBlocker();
    }

    private @Nullable String ownerOf(VirtualThreadLockGraph.DumpedThread thread) {
        String monitor = thread.blockedOn();
        return monitor != null ? owners.get(monitor) : thread.parkBlockerOwner();
    }
}
