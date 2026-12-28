package se.deversity.asynctest.diagnostics;

import java.lang.management.ManagementFactory;
import java.lang.management.MonitorInfo;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.LongPredicate;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

import org.jspecify.annotations.Nullable;

import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;

/**
 * Enhanced deadlock detector that analyzes thread dumps and identifies
 * circular lock dependencies, thread states, and provides actionable diagnostics.
 *
 * <p>Instances baseline the JVM at construction: threads already deadlocked when the
 * detector is created (e.g. leaked by an earlier test in a shared JVM) are excluded
 * from {@link #analyze()}, so only deadlocks that form during the monitored test are
 * reported. The static {@link #hasDeadlock()} remains a JVM-wide snapshot by design.
 *
 * <p><strong>Virtual threads, and what it takes to see them.</strong>
 * {@code ThreadMXBean.findDeadlockedThreads()} reports platform threads, so a circular monitor
 * wait between {@code @AsyncTest} workers running on virtual threads, which is the default, is
 * not a cycle it can close. {@link VirtualThreadLockGraph} closes it from a different source: the
 * JVM's own JSON thread dump does include virtual threads and, on JDKs whose dump names the
 * monitors each thread holds and is blocked on, carries the whole wait-for graph. The registry
 * turns that scan on through {@link #enableVirtualThreadScan()} whenever the runner is on virtual
 * threads, and the report then names both threads and both monitors.
 *
 * <p>Where the dump is thin - measured on JDK 21 and 24, against JDK 26 where it is not - the
 * question cannot be answered and the report comes back clean. That is not the same as no
 * deadlock, which is what {@link #canSeeVirtualThreadDeadlocks()} exists to let callers say, and
 * what the runner announces once per JVM at INFO ({@code runner.detector.inert}). Setting
 * {@code @AsyncTest(useVirtualThreads = false)} gets the finding on any JDK. See issue #367 and
 * {@code examples/06-deadlock}, measured both ways. A {@code ReentrantLock} cycle among virtual
 * threads is closed from the same dump on JDK 25 and later, which name a parked thread's lock
 * owner (#1384).
 *
 * <p><strong>Whose deadlock.</strong> Runs overlap when test classes execute in parallel, and a
 * cycle that forms during one run is visible to every run in the JVM. The runner therefore tells
 * each detector which threads are its run's ({@link #attributeTo}): a new cycle is reported when
 * one of its members is a worker of this run or a thread the run started, or when no other run was
 * in progress, so its threads can only be this run's. Otherwise it is the other run's to report,
 * and reporting it here failed a clean test under {@code failOn = CRITICAL} (#1385). Without the
 * runner, as when the detector is created by hand, every new cycle is reported.
 */
public class DeadlockDetector {

    /** Switches the virtual-thread scan off, for anyone who would rather have the milliseconds. */
    public static final String VIRTUAL_SCAN_PROPERTY = "async-test.deadlock.virtual-scan";

    /**
     * Thread ids that were already deadlocked when this detector was created.
     * Deadlocked threads never terminate, so their ids cannot be recycled and
     * remain valid exclusion keys for the detector's lifetime.
     */
    private final Set<Long> preexistingDeadlockedThreads;

    /**
     * The id the first thread started after the scan was enabled gets at the least: a virtual-thread
     * cycle is new only when one of its members has an id this high (#1682).
     *
     * <p>The same exclusion the platform baseline above makes, for the same reason: in a JVM that
     * reuses forks, a deadlock leaked by an earlier test never resolves, and reporting it against
     * every later test would bury the one that caused it. It no longer costs a thread dump per
     * run: thread ids only grow, so a cycle that was there before has only older members. A cycle
     * that forms during the run among threads that all predate it is not reported either; the
     * run's workers, and every thread its body starts, are newer.
     */
    private volatile long firstNewThreadId = Long.MAX_VALUE;

    /**
     * Whether {@link #analyze()} should read the JVM's thread dump for virtual-thread cycles.
     *
     * <p>Off unless the registry turns it on, because it costs a thread dump and buys nothing on a
     * platform-thread run: {@code findDeadlockedThreads()} already sees those cycles, and the scan
     * deliberately drops any cycle without a virtual member so one deadlock stays one finding.
     */
    private volatile boolean virtualScanEnabled;

    /**
     * Why nobody can look for a deadlock of the run's virtual threads, as a sentence, or null when
     * somebody can or the run has none. The dump of a timed-out run says it instead of "no deadlock"
     * (#2312).
     */
    private volatile @Nullable String virtualThreadsUnseen;

    /** Whether a thread id is one of the run's threads; null reports every new cycle (#1385). */
    private volatile @Nullable LongPredicate runThreads;

    /** Whether another run was in progress at some moment of this one (#1385). */
    private volatile BooleanSupplier otherRunsOverlapped = () -> false;

    /**
     * Limits {@link #analyze()} to cycles this run can own (#1385).
     *
     * <p>A new cycle is reported when one of its members satisfies {@code runThreads}, or when
     * {@code otherRunsOverlapped} answers {@code false}, so no other run could own it: a deadlock
     * between threads the body started, which the runner can only attribute with the agent, stays
     * reported whenever the run had the JVM to itself.
     *
     * @param runThreads          whether a thread id is a worker of the run or a thread it started
     * @param otherRunsOverlapped whether another run was in progress at some moment of this one
     */
    public void attributeTo(LongPredicate runThreads, BooleanSupplier otherRunsOverlapped) {
        this.runThreads = runThreads;
        this.otherRunsOverlapped = otherRunsOverlapped;
    }

    /** {@return whether a new cycle with these members is this run's to report} */
    private boolean belongsToThisRun(long[] members) {
        LongPredicate owns = runThreads;
        if (owns == null) {
            return true;
        }
        for (long id : members) {
            if (owns.test(id)) {
                return true;
            }
        }
        return !otherRunsOverlapped.getAsBoolean();
    }

    /**
     * Whether a deadlock between virtual threads is visible on this JVM.
     *
     * <p>{@code ThreadMXBean.findDeadlockedThreads()} never sees one. The JVM's own JSON thread
     * dump does, on JDKs whose dump names monitors, which is what this reports; measured absent on
     * 21 and 24 and present on 26. The runner uses it to decide whether a clean deadlock report
     * means "no deadlock" or "nobody could ask", and announces the second at INFO. See issue #367.
     *
     * @return {@code true} when a cycle among virtual threads would be reported here
     */
    public static boolean canSeeVirtualThreadDeadlocks() {
        return VirtualThreadLockGraph.canSeeMonitors();
    }

    /**
     * Turns on the virtual-thread scan and captures what was already deadlocked.
     *
     * <p>Called by {@code DetectorRegistry} when deadlock detection and virtual threads are both
     * on, which is the default pair. Costs one thread dump in {@link #analyze()}, and none at all
     * on a JDK whose dump names no monitors (21 to 24), where it could find nothing (#1682); set
     * {@code -Dasync-test.deadlock.virtual-scan=false} to keep the old behaviour, in which a
     * deadlock between the runner's own workers is not reported at all.
     */
    public void enableVirtualThreadScan() {
        if (!Boolean.parseBoolean(System.getProperty(VIRTUAL_SCAN_PROPERTY, "true"))) {
            virtualThreadsUnseen = "-D" + VIRTUAL_SCAN_PROPERTY + "=false switched off the look at them.";
            return;
        }
        firstNewThreadId = Thread.ofVirtual().unstarted(() -> { }).threadId();
        virtualScanEnabled = VirtualThreadLockGraph.canSeeMonitors();
        virtualThreadsUnseen = virtualScanEnabled ? null : VirtualThreadDump.thisJdkCannotTell();
    }

    /**
     * {@return whether a member of {@code cycle} was started after the scan was enabled}
     *
     * <p>A cycle whose members all predate the detector was leaked by an earlier test, or formed
     * among threads the run did not start. Ids, not names: every unnamed virtual thread is named
     * "", so names made one leaked cycle hide every later one (#1503). A member the dump gives no
     * id counts as old.
     *
     * @param cycle            a cycle the dump closed
     * @param firstNewThreadId the lowest id a thread started after the scan was enabled can have
     */
    static boolean formedAfter(VirtualThreadLockGraph.Cycle cycle, long firstNewThreadId) {
        for (long id : idsOf(cycle.threadIds())) {
            if (id >= firstNewThreadId) {
                return true;
            }
        }
        return false;
    }
    /**
     * Creates a DeadlockDetector.
     */
    public DeadlockDetector() {
        long[] existing = ManagementFactory.getThreadMXBean().findDeadlockedThreads();
        if (existing == null || existing.length == 0) {
            preexistingDeadlockedThreads = Set.of();
        } else {
            Set<Long> ids = new HashSet<>();
            for (long id : existing) {
                ids.add(id);
            }
            preexistingDeadlockedThreads = Set.copyOf(ids);
        }
    }
    /**
     * Prints every thread's stack, then a lock analysis that draws each deadlock cycle the JVM
     * reports and, when it reports none, lists the threads that were blocked or waiting. The whole
     * JVM's, whoever deadlocked; a run that timed out prints {@link #printRunThreadDump()}.
     *
     * <p>Virtual threads are part of it: up to {@value VirtualThreadDump#LISTED} are listed, and a
     * cycle among them is drawn where {@link #canSeeVirtualThreadDeadlocks()}. Where not, the dump
     * says that it cannot tell (#2312).
     */
    public static void printThreadDump() {
        printThreadDump(ids -> ids, VirtualThreadDump.ofTheJvm());
    }

    /**
     * Prints the thread dump a timed-out run shows: {@link #printThreadDump()}, with a verdict about
     * this run alone (#2311).
     *
     * <p>The cycles it draws are those {@link #analyze()} reports. Other deadlocked threads, which an
     * earlier test left behind or a run beside this one caused, are named at the end instead: they
     * are not why this run timed out, unless it waits for a lock one of them holds.
     *
     * <p>For a run on virtual threads it lists those of the run and draws their cycles too, or says
     * that this JDK cannot tell (#2312).
     *
     * @since 1.17.0
     */
    public void printRunThreadDump() {
        printThreadDump(this::reportable, virtualThreadsOfTheRun());
    }

    /**
     * {@return the run's virtual threads and their cycles, or none when the scan was never asked for,
     * as on a run whose workers are platform threads}
     */
    private VirtualThreadDump virtualThreadsOfTheRun() {
        String unseen = virtualThreadsUnseen;
        if (firstNewThreadId == Long.MAX_VALUE) {
            return unseen == null ? VirtualThreadDump.NONE : VirtualThreadDump.unseen(List.of(), id -> false, unseen);
        }
        LongPredicate owns = runThreads;
        boolean aloneInTheJvm = !otherRunsOverlapped.getAsBoolean();
        LongPredicate ofTheRun = id -> (owns != null && owns.test(id)) || (aloneInTheJvm && id >= firstNewThreadId);
        try (ThreadDumpSweep oneDump = ThreadDumpSweep.open()) {
            List<VirtualThreadLockGraph.DumpedThread> all = VirtualThreadLockGraph.threads();
            if (unseen != null) {
                return VirtualThreadDump.unseen(all, ofTheRun, unseen);
            }
            List<VirtualThreadLockGraph.Cycle> own = new ArrayList<>();
            List<VirtualThreadLockGraph.Cycle> elsewhere = new ArrayList<>();
            for (VirtualThreadLockGraph.Cycle cycle : VirtualThreadLockGraph.scan().orElse(List.of())) {
                (reportable(cycle) ? own : elsewhere).add(cycle);
            }
            return VirtualThreadDump.of(all, ofTheRun, own, elsewhere);
        }
    }

    /**
     * Prints the dump.
     *
     * @param own     picks, of the deadlocked platform thread ids, those the verdict is about
     * @param virtual the virtual threads, and the cycles among them the verdict is about
     */
    static void printThreadDump(UnaryOperator<long[]> own, VirtualThreadDump virtual) {
        ThreadMXBean threadMXBean = ManagementFactory.getThreadMXBean();

        System.err.println("\n=======================================================");
        System.err.println("   ASYNC-TEST DEADLOCK / TIMEOUT DETECTED");
        System.err.println("   ENHANCED THREAD DUMP WITH LOCK ANALYSIS");
        System.err.println("=======================================================\n");

        ThreadInfo[] threadInfos = threadMXBean.dumpAllThreads(true, true);
        long[] found = threadMXBean.findDeadlockedThreads();
        long[] everyDeadlocked = found == null ? NO_THREADS : found;
        long[] deadlockedThreads = own.apply(everyDeadlocked);
        boolean deadlocked = deadlockedThreads.length > 0 || !virtual.cycles().isEmpty();

        // Only a cycle the JVM reports is a deadlock. Said before asking, the CRITICAL line opened
        // every timeout's dump, a slow but correct body included, and contradicted both the
        // run's own timeout headline and the "no circular deadlocks" verdict below it (#1491).
        if (deadlocked) {
            System.err.println(IssueSeverity.CRITICAL.format() + ": Application threads are deadlocked");
            System.err.println("Impact: " + IssueSeverity.CRITICAL.getDescription());
            System.err.println();
        }

        System.err.println("=== RAW THREAD DUMP ===\n");
        for (ThreadInfo threadInfo : threadInfos) {
            System.err.println(threadInfo.toString());
        }
        virtual.printStacks();

        System.err.println("\n=== LOCK ANALYSIS ===\n");
        if (deadlocked) {
            printDeadlock(deadlockedThreads, threadInfos, virtual);
        } else {
            printTimeoutWithoutDeadlock(threadInfos, virtual);
        }
        printDeadlockedElsewhere(everyDeadlocked, deadlockedThreads, threadInfos, virtual);

        System.err.println("\n=======================================================\n");
    }

    /** Draws each cycle among {@code deadlockedThreads}, then every deadlocked thread's lock chain. */
    private static void printDeadlock(long[] deadlockedThreads, ThreadInfo[] threadInfos, VirtualThreadDump virtual) {
        System.err.println("*** CIRCULAR DEADLOCK DETECTED ***");
        System.err.println("Deadlocked threads: " + Arrays.toString(LongStream.concat(Arrays.stream(deadlockedThreads),
                virtual.cycles().stream().flatMapToLong(cycle -> Arrays.stream(idsOf(cycle.threadIds())))).toArray()));
        System.err.println();

        Map<Long, ThreadInfo> threadMap = new HashMap<>();
        for (ThreadInfo ti : threadInfos) {
            threadMap.put(ti.getThreadId(), ti);
        }

        System.err.println("┌────────────────────────────────────────────────────────┐");
        System.err.println("│               CIRCULAR DEADLOCK GRAPH                  │");
        System.err.println("└────────────────────────────────────────────────────────┘");

        Set<Long> drawn = new HashSet<>();
        int cycleNum = 1;
        for (long threadId : deadlockedThreads) {
            if (drawn.contains(threadId)) {
                continue;
            }
            List<ThreadInfo> cycle = cycleThrough(threadId, threadMap);
            if (cycle.isEmpty()) {
                continue;
            }
            for (ThreadInfo ti : cycle) {
                drawn.add(ti.getThreadId());
            }
            printCycle(cycleNum, cycle);
            cycleNum++;
        }
        virtual.printCycles(cycleNum);

        System.err.println("=== DETAILED DEADLOCKED THREAD INFOS ===\n");
        for (long threadId : deadlockedThreads) {
            ThreadInfo ti = threadMap.get(threadId);
            if (ti != null) {
                printLockChain(ti, threadMap);
            }
        }
        if (!virtual.cycles().isEmpty()) {
            System.err.println("The stacks of the deadlocked virtual threads are above, first under 'Virtual Threads'.");
        }
    }

    /**
     * {@return the cycle that following lock owners from {@code threadId} runs into, starting at the
     * first thread the walk meets twice, or an empty list when the walk ends without closing} A
     * thread that waits on a cycle without being part of it leads into the cycle and is not in it.
     */
    private static List<ThreadInfo> cycleThrough(long threadId, Map<Long, ThreadInfo> threadMap) {
        List<ThreadInfo> walk = new ArrayList<>();
        Set<Long> seen = new java.util.LinkedHashSet<>();
        long currentId = threadId;
        while (currentId >= 0 && !seen.contains(currentId)) {
            ThreadInfo ti = threadMap.get(currentId);
            if (ti == null) {
                break;
            }
            walk.add(ti);
            seen.add(currentId);
            currentId = ti.getLockOwnerId();
        }
        if (!seen.contains(currentId)) {
            return List.of();
        }
        int start = 0;
        for (int i = 0; i < walk.size(); i++) {
            if (walk.get(i).getThreadId() == currentId) {
                start = i;
                break;
            }
        }
        return walk.subList(start, walk.size());
    }

    private static void printCycle(int number, List<ThreadInfo> cycle) {
        System.err.println("Cycle #" + number + ":");
        for (ThreadInfo ti : cycle) {
            System.err.println(String.format("  [Thread-%d \"%s\"]", ti.getThreadId(), ti.getThreadName()));
            System.err.println(String.format("     │   waiting for lock: %s", ti.getLockName()));
            System.err.println(String.format("     ▼   held by lock owner: Thread-%d", ti.getLockOwnerId()));
        }
        ThreadInfo first = cycle.get(0);
        System.err.println(String.format("  [Thread-%d \"%s\"] (CYCLE START)", first.getThreadId(), first.getThreadName()));
        System.err.println();
    }

    /** Lists the threads that were blocked or waiting when a run timed out with no deadlock to draw. */
    private static void printTimeoutWithoutDeadlock(ThreadInfo[] threadInfos, VirtualThreadDump virtual) {
        if (virtual.unseen() == null) {
            System.err.println("No circular deadlocks detected, but test timed out.");
            System.err.println("Possible causes: Thread starvation, livelock, or infinite loops.\n");
        } else {
            System.err.println("No circular deadlock among platform threads, but test timed out.");
            System.err.println("A deadlock of virtual threads cannot be ruled out. " + virtual.unseen());
            System.err.println("With @AsyncTest(useVirtualThreads = false) such a deadlock is drawn here on every JDK.");
            System.err.println("The log has the stack of each worker that is still stuck, as runner.quiesce.stuck-worker.");
            System.err.println("Possible causes: Deadlocked virtual threads, thread starvation, livelock, or infinite loops.\n");
        }

        System.err.println("--- Blocked/Waiting Threads ---");
        for (ThreadInfo ti : threadInfos) {
            if (ti.getThreadState() == Thread.State.BLOCKED
                    || ti.getThreadState() == Thread.State.WAITING
                    || ti.getThreadState() == Thread.State.TIMED_WAITING) {
                System.err.println(ti.getThreadName() + " (" + ti.getThreadState() + ")");
                if (ti.getLockName() != null) {
                    System.err.println("  Waiting on: " + ti.getLockName());
                }
                if (ti.getLockOwnerId() >= 0) {
                    System.err.println("  Lock owner: Thread-" + ti.getLockOwnerId());
                }
            }
        }
        virtual.printWaiting();
    }

    /**
     * Names the threads of {@code every} that are not in {@code own}, and the virtual ones of a cycle
     * that is not this run's: deadlocked, and not by this run. Prints nothing when there are none.
     */
    private static void printDeadlockedElsewhere(long[] every, long[] own, ThreadInfo[] threadInfos,
                                                 VirtualThreadDump virtual) {
        List<String> others = new ArrayList<>();
        for (ThreadInfo ti : threadInfos) {
            long id = ti.getThreadId();
            if (contains(every, id) && !contains(own, id)) {
                others.add("  \"" + ti.getThreadName() + "\" (Thread-" + id + ") waiting for " + ti.getLockName());
            }
        }
        others.addAll(virtual.deadlockedElsewhere());
        if (others.isEmpty()) {
            return;
        }
        System.err.println();
        System.err.println(others.size() + " deadlocked thread(s) in this JVM are not this run's:"
                + " an earlier test left them behind, or a run beside this one deadlocked them.");
        System.err.println("They never release the locks they hold, so whatever waits for one of those waits forever.");
        others.forEach(System.err::println);
    }

    private static boolean contains(long[] ids, long id) {
        return Arrays.stream(ids).anyMatch(each -> each == id);
    }

    private static void printLockChain(ThreadInfo thread, Map<Long, ThreadInfo> threadMap) {
        System.err.println("Thread-" + thread.getThreadId() + " (" + thread.getThreadName() + "):");
        System.err.println("  State: " + thread.getThreadState());
        
        if (thread.getLockName() != null) {
            System.err.println("  Waiting for lock: " + thread.getLockName());
        }
        
        if (thread.getLockOwnerId() >= 0) {
            System.err.println("  Lock held by: Thread-" + thread.getLockOwnerId());
            
            ThreadInfo lockHolder = threadMap.get(thread.getLockOwnerId());
            if (lockHolder != null) {
                System.err.println("  -> Which is waiting for: " + 
                    (lockHolder.getLockName() != null ? lockHolder.getLockName() : "nothing"));
            }
        }
        
        // Print locked monitors
        MonitorInfo[] monitors = thread.getLockedMonitors();
        if (monitors != null && monitors.length > 0) {
            System.err.println("  Holds monitors:");
            for (MonitorInfo monitor : monitors) {
                System.err.println("    - " + monitor.getClassName() + "@" + monitor.getIdentityHashCode());
            }
        }
        
        System.err.println();
    }

    /**
     * Checks if any threads are in a deadlocked state (blocking on each other's locks).
     * Returns true if a deadlock is detected.
     *
     * <p>This is a JVM-wide snapshot: unlike {@link #analyze()}, it also reports deadlocks
     * that predate any particular detector instance. Platform threads only: a cycle with a virtual
     * thread in it is not seen here on any JDK, and {@link #printThreadDump()} draws it.
     *
     * @return {@code true} when a lock-order cycle was observed
     */
    public static boolean hasDeadlock() {
        ThreadMXBean threadMXBean = ManagementFactory.getThreadMXBean();
        long[] deadlockedThreads = threadMXBean.findDeadlockedThreads();
        return deadlockedThreads != null && deadlockedThreads.length > 0;
    }

    /**
     * Get a summary of current lock contention.
     *
     * @return a human-readable summary of lock contention, for the report
     */
    @SuppressWarnings("PMD.AssignmentInOperand") // counter++ in switch arrow case is idiomatic
    public static String getLockContentionSummary() {
        ThreadMXBean threadMXBean = ManagementFactory.getThreadMXBean();
        ThreadInfo[] threadInfos = threadMXBean.dumpAllThreads(true, true);
        
        int blocked = 0;
        int waiting = 0;
        int running = 0;
        for (ThreadInfo ti : threadInfos) {
            switch (ti.getThreadState()) {
                case BLOCKED -> blocked++;
                case WAITING, TIMED_WAITING -> waiting++;
                case RUNNABLE -> running++;
                default -> { /* NEW, TERMINATED — not counted */ }
            }
        }
        
        return String.format("Running: %d, Waiting: %d, Blocked: %d", running, waiting, blocked);
    }

    /**
     * Print learning content and auto-fix suggestions for deadlocks.
     */
    public static void printLearningAndFix() {
        System.err.println("\n" + "=".repeat(60));
        System.err.println(LearningContent.getDeadlockExplanation());
        System.err.println(AutoFix.getDeadlockFix());
        System.err.println("=".repeat(60) + "\n");
    }

    /**
     * Analyze current JVM thread state for deadlocks.
     * Queries the JVM via JMX and returns a report suitable for use in {@link se.deversity.asynctest.DetectorRegistry}.
     *
     * <p>Deadlocks that already existed when this detector was constructed are excluded,
     * so a report with issues always means the monitored test introduced a new deadlock. So are
     * new ones another run owns ({@link #attributeTo}).
     *
     * @return the findings this detector collected during the run
     */
    public DeadlockReport analyze() {
        if (reportablePlatformDeadlock().length > 0) {
            return DetectorFailurePolicy.checkedReport(this, new DeadlockReport(true));
        }
        return DetectorFailurePolicy.checkedReport(this, new DeadlockReport(false, freshVirtualCycles()));
    }

    /**
     * {@return the ids of the threads in every cycle {@link #analyze()} would report now}
     *
     * <p>For {@code LivelockDetector}, which at a round timeout leaves these threads to this
     * detector rather than calling them starved: one deadlock is one finding (#1387).
     */
    Set<Long> threadsInReportedCycles() {
        Set<Long> ids = new HashSet<>();
        for (long id : reportablePlatformDeadlock()) {
            ids.add(id);
        }
        for (VirtualThreadLockGraph.Cycle cycle : reportableVirtualCycles()) {
            for (long id : idsOf(cycle.threadIds())) {
                ids.add(id);
            }
        }
        return ids;
    }

    /**
     * {@return the ids of the platform threads deadlocked since this detector was created, when
     * the cycle is this run's to report, else an empty array}
     */
    private long[] reportablePlatformDeadlock() {
        long[] current = ManagementFactory.getThreadMXBean().findDeadlockedThreads();
        return current == null ? NO_THREADS : reportable(current);
    }

    /** {@return the threads of {@code current} that deadlocked since this detector was created, when that is this run's to report} */
    private long[] reportable(long[] current) {
        long[] fresh = Arrays.stream(current)
                .filter(id -> !preexistingDeadlockedThreads.contains(id))
                .toArray();
        return fresh.length > 0 && belongsToThisRun(fresh) ? fresh : NO_THREADS;
    }

    /** No thread ids: no deadlock this detector reports. */
    private static final long[] NO_THREADS = new long[0];

    /**
     * {@return the virtual-thread cycles this run introduced, as report lines}
     *
     * <p>Empty when the scan is off, when this JVM's dump does not name monitors, or when nothing
     * new is deadlocked. Those are three different situations and only the third is good news;
     * the runner announces the second at INFO rather than letting it read as the third.
     */
    private List<String> freshVirtualCycles() {
        List<String> lines = new ArrayList<>();
        for (VirtualThreadLockGraph.Cycle cycle : reportableVirtualCycles()) {
            lines.add(String.format("%s, each waiting for a monitor or lock the next one holds (%s)",
                    String.join(" -> ", cycle.threadNames()),
                    String.join(", ", cycle.monitors())));
        }
        return lines;
    }

    /**
     * {@return the virtual-thread cycles this run introduced and owns, or none when the scan is
     * off or this JVM cannot answer}
     */
    private List<VirtualThreadLockGraph.Cycle> reportableVirtualCycles() {
        if (!virtualScanEnabled) {
            return List.of();
        }
        Optional<List<VirtualThreadLockGraph.Cycle>> scan = VirtualThreadLockGraph.scan();
        if (scan.isEmpty()) {
            return List.of();
        }
        List<VirtualThreadLockGraph.Cycle> reportable = new ArrayList<>();
        for (VirtualThreadLockGraph.Cycle cycle : scan.get()) {
            if (reportable(cycle)) {
                reportable.add(cycle);
            }
        }
        return reportable;
    }

    /** {@return whether this run introduced a cycle and owns it} */
    private boolean reportable(VirtualThreadLockGraph.Cycle cycle) {
        return formedAfter(cycle, firstNewThreadId) && belongsToThisRun(idsOf(cycle.threadIds()));
    }

    /** {@return the dump's tids as thread ids, any that is not a number left out} */
    private static long[] idsOf(List<String> tids) {
        return tids.stream().mapToLong(DeadlockDetector::idOf).filter(id -> id >= 0).toArray();
    }

    /** {@return the dump's tid as a thread id, or -1 when it is not a number} */
    static long idOf(String tid) {
        return !tid.isEmpty() && tid.chars().allMatch(Character::isDigit) ? Long.parseLong(tid) : -1;
    }

    public static class DeadlockReport {
        private final boolean deadlocked;
        private final List<String> virtualThreadCycles;
        /**
         * The same findings as {@link Violation}s, one per deadlock, each {@code CRITICAL}: the
         * severity the text has always marked, stated where the {@code failOn} gate reads first.
         */
        public final List<Violation> structuredViolations;
        /**
         * Creates a DeadlockReport.
         *
         * @param deadlocked the {@code deadlocked} flag
         */
        public DeadlockReport(boolean deadlocked) {
            this(deadlocked, List.of());
        }

        /**
         * Creates a DeadlockReport that also carries cycles found among virtual threads.
         *
         * @param deadlocked the {@code deadlocked} flag, from the JMX query
         * @param virtualThreadCycles one line per cycle read out of the JVM's own thread dump
         */
        public DeadlockReport(boolean deadlocked, List<String> virtualThreadCycles) {
            this.deadlocked = deadlocked;
            this.virtualThreadCycles = List.copyOf(virtualThreadCycles);
            List<Violation> findings = new ArrayList<>();
            if (deadlocked) {
                findings.add(critical("Circular lock dependency found between JVM threads", "jmx"));
            }
            for (String cycle : this.virtualThreadCycles) {
                findings.add(critical("Circular lock dependency found between virtual threads: " + cycle,
                        "virtualThreadDump"));
            }
            this.structuredViolations = List.copyOf(findings);
        }

        private static Violation critical(String message, String source) {
            return new Violation("Deadlocks", IssueSeverity.CRITICAL, message, List.of(),
                    Map.of("source", source), Instant.now());
        }

        /**
         * {@return whether there are issues}
         */
        public boolean hasIssues() {
            return deadlocked || !virtualThreadCycles.isEmpty();
        }

        @Override
        public String toString() {
            if (!hasIssues()) {
                return "No deadlocks detected.";
            }
            String found = virtualThreadCycles.isEmpty()
                    ? "  Circular lock dependency found between JVM threads.\n"
                    : "  Circular lock dependency found between virtual threads, which\n"
                      + "  ThreadMXBean.findDeadlockedThreads() does not report:\n"
                      + virtualThreadCycles.stream()
                              .map(c -> "    - " + c + "\n").collect(Collectors.joining());
            // The severity marker must live in the report itself: the runner infers a
            // finding's severity with IssueSeverity.fromReport(), and an untagged report
            // falls through to the HIGH default — which failOn = CRITICAL does not trip.
            // A deadlock is the canonical CRITICAL finding, so it must say so here.
            return IssueSeverity.CRITICAL.format() + ": DEADLOCK DETECTED\n"
                + found
                + "  Why: Thread A holds lock X and waits for lock Y; Thread B holds lock Y and waits for lock X.\n"
                + "       Neither can proceed — both are blocked forever.\n"
                + "  Fix:\n"
                + "    - Establish a consistent global lock-ordering: always acquire locks in the same order\n"
                + "    - Use tryLock() with a timeout instead of unconditional lock() to break cycles\n"
                + "    - Reduce lock scope: restructure code to avoid holding one lock while acquiring another\n"
                + "  Run DeadlockDetector.printThreadDump() for a full lock-chain diagnosis.";
        }
    }
}
