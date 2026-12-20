package se.deversity.asynctest.diagnostics;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import se.deversity.vibetags.annotations.AITestDriven;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Exchanger;
import java.util.concurrent.Phaser;
import java.util.concurrent.Semaphore;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.StampedLock;

/**
 * Detects the intrinsic monitor of a {@code java.util.concurrent} synchronizer used in place of its
 * own API: {@code synchronized (lock)} instead of {@code lock.lock()}, {@code condition.wait()}
 * instead of {@code condition.await()} (#2231).
 *
 * <p>Every object has a monitor, so both compile. The monitor of a {@code ReentrantLock} has nothing
 * to do with the lock: a thread inside {@code synchronized (lock)} excludes nobody who called
 * {@code lock.lock()}. {@code Condition.notify()} wakes nobody in {@code await()}, and
 * {@code wait()} on a {@code Condition} whose monitor is not held throws
 * {@code IllegalMonitorStateException}, however firmly its lock is held.
 *
 * <p>Three findings:
 * <ul>
 *   <li>{@code bypassedLock} ({@code HIGH}): one {@code Lock}, {@code ReadWriteLock},
 *       {@code StampedLock} or {@code Condition} was used through its monitor and through its API in
 *       the same run, so the two groups of threads do not exclude, or wake, each other;</li>
 *   <li>{@code unheldMonitorCall} ({@code HIGH}): {@code wait}, {@code notify} or {@code notifyAll}
 *       on a synchronizer whose monitor the calling thread did not hold, which always throws;</li>
 *   <li>{@code monitorOnSynchronizer} ({@code MEDIUM}): only the monitor was seen. The block may
 *       exclude every thread that enters it, so nothing is proven broken yet.</li>
 * </ul>
 *
 * <p>Only the JDK's own classes count. A {@code Lock} you write yourself guards its state with
 * {@code synchronized (this)}, and that is correct. {@code AtomicBoolean} and the other atomics are
 * left out too: {@code synchronized (done) { while (!done.get()) done.wait(); }} is correct code.
 *
 * <p>With the agent attached nothing needs recording. {@code collections=true} sees a
 * {@code synchronized} block whose monitor is read from an instance field, every {@code wait},
 * {@code notify} and {@code notifyAll}, and the lock and condition calls; {@code fields=true} adds
 * every other {@code synchronized} block.
 *
 * <p>Usage inside {@code @AsyncTest(includes = DetectorType.INTRINSIC_MONITOR_ON_SYNCHRONIZER)}:
 * <pre>{@code
 * var d = AsyncTestContext.intrinsicMonitorOnSynchronizerDetector();
 * synchronized (lock) {
 *     d.recordMonitorEnter(lock, "orders");     // inside the block
 * }
 * lock.lock();
 * d.recordApiUse(lock, "orders");
 * }</pre>
 *
 * @since 1.17.0
 */
@AIThreadSafe(strategy = AIThreadSafe.Strategy.OTHER,
        note = "Per-synchronizer state in the weakly keyed ConcurrentHashMap of AbstractInstanceDetector; "
                + "thread names and operations are concurrent sets that only grow, and the API flag is "
                + "volatile and only ever set, so every read is of a fact that stays true.")
@AITestDriven(
    framework = {AITestDriven.Framework.JUNIT_5},
    coverageGoal = 80,
    testLocation = "src/test/java/se/deversity/asynctest/diagnostics/IntrinsicMonitorOnSynchronizerDetectorTest.java"
)
public final class IntrinsicMonitorOnSynchronizerDetector
        extends AbstractInstanceDetector<IntrinsicMonitorOnSynchronizerDetector.State> {

    private static final String REMEDY = "Use the synchronizer's own API: lock()/unlock() instead of "
            + "synchronized, await()/signal()/signalAll() instead of wait()/notify()/notifyAll(). "
            + "For an intrinsic monitor, synchronize on a private final Object.";

    /** What a class is to this detector; asked once per class. */
    private enum Kind {
        /** Not a JDK synchronizer: its monitor is as good as any other object's. */
        OTHER,
        /** Its API excludes or wakes threads, as its monitor claims to, so the two compete. */
        EXCLUSION,
        /** A latch, barrier, phaser, semaphore or exchanger. */
        COORDINATION
    }

    private static final ClassValue<Kind> KINDS = new ClassValue<>() {
        @Override
        protected Kind computeValue(Class<?> type) {
            if (!type.getName().startsWith("java.util.concurrent.")) {
                return Kind.OTHER;
            }
            if (Lock.class.isAssignableFrom(type) || ReadWriteLock.class.isAssignableFrom(type)
                    || StampedLock.class.isAssignableFrom(type) || Condition.class.isAssignableFrom(type)) {
                return Kind.EXCLUSION;
            }
            return Semaphore.class.isAssignableFrom(type) || CountDownLatch.class.isAssignableFrom(type)
                    || CyclicBarrier.class.isAssignableFrom(type) || Phaser.class.isAssignableFrom(type)
                    || Exchanger.class.isAssignableFrom(type) ? Kind.COORDINATION : Kind.OTHER;
        }
    };

    static final class State {
        final String label;
        final String type;
        final boolean exclusion;
        /** Set once the synchronizer's own API was used on it. */
        volatile boolean apiUsed;
        /** {@code synchronized}, {@code wait}, {@code notify}, {@code notifyAll}: made holding the monitor. */
        final Set<String> monitorUses = ConcurrentHashMap.newKeySet();
        /** The calls made without it, each of which threw. */
        final Set<String> unheldCalls = ConcurrentHashMap.newKeySet();
        final Set<Long> threadIds = ConcurrentHashMap.newKeySet();
        final Set<String> threads = ConcurrentHashMap.newKeySet();

        State(String label, Object instance) {
            this.label = label;
            this.type = instance.getClass().getSimpleName();
            this.exclusion = KINDS.get(instance.getClass()) == Kind.EXCLUSION;
        }

        void use(Set<String> uses, String operation) {
            if (!uses.contains(operation)) {
                uses.add(operation);
            }
            Thread current = Thread.currentThread();
            if (SelfGuard.addThreadId(threadIds, current.threadId())) {
                threads.add(ReportSections.threadLabel(current));
            }
        }
    }

    @Override
    State newState(Object instance, String label) {
        return new State(label, instance);
    }

    /** A synchronizer only ever used through its API has nothing to report once it is gone. */
    @Override
    boolean keepsAfterCollection(State state) {
        return !state.monitorUses.isEmpty() || !state.unheldCalls.isEmpty();
    }

    /**
     * Records that the calling thread is inside {@code synchronized (monitor)}.
     *
     * <p>Call it inside the block. The JVM is asked whether the thread holds the monitor, and a
     * record made without it is ignored.
     *
     * @param monitor the object synchronized on; ignored unless it is a JDK synchronizer
     * @param name    a label for the report, or {@code null}
     */
    public void recordMonitorEnter(@Nullable Object monitor, @Nullable String name) {
        if (monitor != null && isSynchronizer(monitor) && Thread.holdsLock(monitor)) {
            State s = stateFor(monitor, name);
            s.use(s.monitorUses, "synchronized");
        }
    }

    /**
     * Records a woven {@code synchronized} block's entry, just before the {@code MONITORENTER}.
     *
     * @param monitor the monitor about to be entered
     */
    @API(status = Status.INTERNAL)
    public void recordObservedMonitorEnter(@Nullable Object monitor) {
        if (monitor != null && isSynchronizer(monitor)) {
            State s = stateFor(monitor, null);
            s.use(s.monitorUses, "synchronized");
        }
    }

    /**
     * Records a call to {@code wait}, {@code notify} or {@code notifyAll} on the calling thread.
     *
     * <p>Call it right before the call. The JVM is asked whether the thread holds the monitor: a
     * call made without it throws {@code IllegalMonitorStateException}.
     *
     * @param target    the object the method is called on; ignored unless it is a JDK synchronizer
     * @param name      a label for the report, or {@code null}
     * @param operation {@code "wait"}, {@code "notify"} or {@code "notifyAll"}
     */
    public void recordMonitorCall(@Nullable Object target, @Nullable String name, String operation) {
        if (target != null && isSynchronizer(target)) {
            State s = stateFor(target, name);
            s.use(Thread.holdsLock(target) ? s.monitorUses : s.unheldCalls, operation);
        }
    }

    /**
     * Records that a synchronizer was used as intended: a lock acquired, a condition awaited or
     * signalled.
     *
     * @param synchronizer the lock or condition; ignored unless it is a JDK synchronizer
     * @param name         a label for the report, or {@code null}
     */
    public void recordApiUse(@Nullable Object synchronizer, @Nullable String name) {
        if (synchronizer != null && isSynchronizer(synchronizer)) {
            State s = stateFor(synchronizer, name);
            if (!s.apiUsed) {
                s.apiUsed = true;
            }
        }
    }

    private static boolean isSynchronizer(Object candidate) {
        return KINDS.get(candidate.getClass()) != Kind.OTHER;
    }

    /**
     * Judges every synchronizer seen used through its monitor.
     *
     * @return the findings this detector collected during the run
     */
    public Report analyze() {
        Report r = new Report();
        for (State s : states()) {
            String threads = String.join(", ", new TreeSet<>(s.threads));
            if (!s.unheldCalls.isEmpty()) {
                String calls = String.join("/", new TreeSet<>(s.unheldCalls));
                add(r, s, "unheldMonitorCall", IssueSeverity.HIGH, calls, String.format(
                        "%s '%s': Object.%s called without holding its monitor by threads %s. Holding the lock is not "
                            + "holding the monitor, so the call throws IllegalMonitorStateException.",
                        s.type, s.label, calls, threads));
            }
            if (s.monitorUses.isEmpty()) {
                continue;
            }
            String uses = String.join("/", new TreeSet<>(s.monitorUses));
            if (s.exclusion && s.apiUsed) {
                add(r, s, "bypassedLock", IssueSeverity.HIGH, uses, String.format(
                        "%s '%s' was used through its intrinsic monitor (%s, by threads %s) and through its own API in the "
                            + "same run. The two are unrelated: threads using one neither exclude nor wake threads using the other.",
                        s.type, s.label, uses, threads));
            } else {
                add(r, s, "monitorOnSynchronizer", IssueSeverity.MEDIUM, uses, String.format(
                        "%s '%s' was used through its intrinsic monitor (%s, by threads %s). Its monitor is unrelated to its "
                            + "own API, so code that uses that API is not excluded by, or woken from, this block.",
                        s.type, s.label, uses, threads));
            }
        }
        return DetectorFailurePolicy.checkedReport(this, r);
    }

    private static void add(Report r, State s, String issue, IssueSeverity severity, String operations, String message) {
        ReportSections.addFinding(r.violations, r.structuredViolations, "IntrinsicMonitorOnSynchronizer", severity, message,
                Map.of("issue", issue, "synchronizer", s.label, "type", s.type, "operations", operations));
    }

    /** What {@link #analyze()} found. */
    public static final class Report {
        /** Findings as human-readable lines, for the text report. */
        public final List<String> violations = new ArrayList<>();
        /** The same findings as {@link Violation} objects, for machine-readable reports. */
        public final List<Violation> structuredViolations = new ArrayList<>();

        /**
         * {@return whether there are issues}
         */
        public boolean hasIssues() {
            return !violations.isEmpty();
        }

        @Override
        public String toString() {
            return ReportSections.findingsText("INTRINSIC MONITOR ON A SYNCHRONIZER", violations, REMEDY);
        }
    }
}
