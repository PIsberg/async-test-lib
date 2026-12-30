package se.deversity.asynctest.diagnostics;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import se.deversity.vibetags.annotations.AITestDriven;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.Lock;

/**
 * Reports a {@code CompletableFuture} completed under a lock, whose dependents then ran on the
 * completing thread with that lock held (#2327).
 *
 * <p>{@code complete}, {@code completeExceptionally}, {@code cancel} and the {@code obtrude} methods
 * run every synchronous dependent ({@code thenApply}, {@code thenAccept}, {@code whenComplete} and the
 * like) before they return. The code that completes does not know who registered one, so it hands its
 * lock to functions it cannot see: one that takes a lock of its own makes a lock order nobody chose,
 * one that blocks keeps every user of the lock waiting, and one that calls back in finds the guarded
 * state half updated.
 *
 * <p>What the dependent did decides the severity:
 * <ul>
 *   <li>{@code HIGH} when it took another lock, blocked, or took a lock again that the completing
 *       thread already held;</li>
 *   <li>{@code MEDIUM} when it did none of that and is the function of another class than the one that
 *       completes. A class that runs a short function of its own under its own lock is silent.</li>
 * </ul>
 *
 * <p>The lock is asked whether the thread holds it ({@code Thread.holdsLock}, or the hold count of a
 * {@code ReentrantLock} or a {@code ReentrantReadWriteLock}). So a {@code complete} moved behind the
 * end of the critical section is silent, and so is one under a lock that cannot be asked. A dependent
 * an executor runs on another thread is not under the lock and records nothing.
 *
 * <p>Usage, without the agent:
 * <pre>{@code
 * @AsyncTest(includes = DetectorType.COMPLETABLE_FUTURE_COMPLETE_UNDER_LOCK)
 * void ordersAreConfirmed() {
 *     var detector = AsyncTestContext.completableFutureCompleteUnderLockDetector();
 *     synchronized (desk) {
 *         detector.enterComplete(desk);
 *         confirmation.complete("ok");       // a dependent calls enterDependent("audit"),
 *         detector.exitComplete();           // recordLockAcquired(auditLock) and exitDependent()
 *     }
 * }
 * }</pre>
 *
 * @since 1.18.0
 */
@AIThreadSafe(strategy = AIThreadSafe.Strategy.OTHER, note = "Per-lock state in the weakly keyed ConcurrentHashMap of AbstractInstanceDetector: a ConcurrentHashMap from finding to a LongAdder, bounded by MAX_FINDINGS. The completions a thread is inside of are a linked stack in a ThreadLocal, so each is touched only by its own thread, behind a volatile flag that never goes back: in a JVM that completed nothing under a lock a woven call pays one read.")
@AITestDriven(testLocation = "src/test/java/se/deversity/asynctest/diagnostics/CompletableFutureCompleteUnderLockDetectorTest.java", framework = {AITestDriven.Framework.JUNIT_5}, coverageGoal = 80)
public final class CompletableFutureCompleteUnderLockDetector
        extends AbstractInstanceDetector<CompletableFutureCompleteUnderLockDetector.LockState> {

    private static final String REMEDY = "decide under the lock and complete after it: keep the future and its value "
            + "in local variables, release the lock, then call complete. Where the call must stay inside, use "
            + "completeAsync(supplier, executor), which runs the dependents on the executor's thread.";

    private static final String FUTURE = "java.util.concurrent.CompletableFuture";

    /** The methods of {@code CompletableFuture} that run the dependents before they return. */
    private static final Set<String> COMPLETING =
            Set.of("complete", "completeExceptionally", "cancel", "obtrudeValue", "obtrudeException");

    /** At most this many distinct findings are kept per lock. */
    private static final int MAX_FINDINGS = 64;

    /** Whether any future was completed under a lock in this JVM: the one read a woven call pays otherwise. */
    private static volatile boolean everCompleted;

    /** The completion the calling thread is inside of, the innermost one. */
    private static final ThreadLocal<Completing> NOW = new ThreadLocal<>();

    /** What a dependent did with the lock held. */
    enum Did {
        LOCKED(1), LOCKED_AGAIN(2), BLOCKED(4), RAN(8);

        /** Its bit in {@link Completing#reported}. */
        private final int bit;

        Did(int bit) {
            this.bit = bit;
        }
    }

    /** One thing one dependent did, inside a completion at one place in the code. */
    record Finding(Did did, String operation, String place, String dependent, String what) {
    }

    /** What is known of one lock. */
    static final class LockState {
        final String label;
        final Map<Finding, LongAdder> findings = new ConcurrentHashMap<>();

        LockState(String label) {
            this.label = label;
        }
    }

    /** One finding over every lock it was seen under. */
    private static final class Tally {
        long calls;
        int locks;
        String label = "";
    }

    /** One call that completes a future on the calling thread, which ends it in a {@code finally}. */
    @API(status = Status.INTERNAL)
    public static final class Completing {
        private final CompletableFutureCompleteUnderLockDetector detector;
        private final @Nullable Object lock;
        private final String operation;
        private final @Nullable Completing outer;

        /** Where the call is, once a dependent has something to report. */
        private @Nullable String place;
        private @Nullable Class<?> completer;

        /** How many dependents run now, one inside another. */
        private int running;
        private String dependent = "";
        private @Nullable Class<?> function;

        /** What the running dependent was already reported for, a bit for each {@link Did}. */
        private int reported;

        private Completing(CompletableFutureCompleteUnderLockDetector detector, @Nullable Object lock,
                String operation, @Nullable Completing outer) {
            this.detector = detector;
            this.lock = lock;
            this.operation = operation;
            this.outer = outer;
        }

        /** The call returned: what runs from here on is the outer completion's, if there is one. */
        public void end() {
            if (outer == null) {
                NOW.remove();
            } else {
                NOW.set(outer);
            }
        }

        private void dependentStarts(String name, @Nullable Class<?> of) {
            if (running == 0) {
                dependent = name;
                function = of;
                reported = 0;
            }
            running++;
        }

        private void dependentEnds() {
            if (running > 0) {
                running--;
                if (running == 0 && reported == 0) {
                    did(Did.RAN, "");
                }
            }
        }

        private void did(Did did, String what) {
            if ((reported & did.bit) != 0 || lock == null
                    || !AlienCallUnderLockDetector.heldByCurrentThread(lock)) {
                return; // a completion a throw left open has let go of its lock
            }
            reported |= did.bit;
            if (place == null) {
                findPlace();
            }
            if (did != Did.RAN || function == null || completer == null
                    || !function.getNestHost().equals(completer.getNestHost())) {
                detector.add(lock, new Finding(did, operation, String.valueOf(place), dependent, what));
            }
        }

        /** Finds the caller of the completing method, which the calling thread is still inside of. */
        private void findPlace() {
            boolean[] below = {false};
            StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).walk(frames -> frames
                    .filter(f -> {
                        if (FUTURE.equals(f.getClassName()) && COMPLETING.contains(f.getMethodName())) {
                            below[0] = true;
                        }
                        return below[0] && !SiteCapture.isFrameworkClass(f.getClassName());
                    }).findFirst()).ifPresentOrElse(caller -> {
                        place = SiteCapture.Site.of(caller).render();
                        completer = caller.getDeclaringClass();
                    }, () -> place = "an unknown place");
        }
    }

    @Override
    LockState newState(Object instance, String label) {
        return new LockState(label);
    }

    @Override
    boolean keepsAfterCollection(LockState state) {
        return !state.findings.isEmpty();
    }

    /**
     * Starts watching a woven call that completes a future, if the calling thread holds a lock that
     * can confirm it.
     *
     * @param operation the method called, for the report
     * @return the completion, which the caller ends when the call returned or threw, or {@code null}
     *         when no lock is held
     */
    @API(status = Status.INTERNAL)
    public @Nullable Completing completing(String operation) {
        for (int i = 0, held = HeldLocks.depth(); i < held; i++) {
            Object lock = HeldLocks.heldFromTop(i);
            if (lock != null && AlienCallUnderLockDetector.heldByCurrentThread(lock)) {
                return open(lock, operation);
            }
        }
        return null;
    }

    private Completing open(@Nullable Object lock, String operation) {
        Completing outer = NOW.get();
        while (outer != null && (outer.lock == null || !AlienCallUnderLockDetector.heldByCurrentThread(outer.lock))) {
            outer = outer.outer; // enterComplete without its exitComplete
        }
        Completing now = new Completing(this, lock, operation, outer);
        watch(now);
        return now;
    }

    private static void watch(Completing now) {
        NOW.set(now);
        if (!everCompleted) {
            everCompleted = true;
        }
    }

    /** {@return whether the calling thread is completing a future under a lock, so a caller can skip finding out more} */
    @API(status = Status.INTERNAL)
    public static boolean completesUnderLock() {
        return everCompleted && NOW.get() != null;
    }

    /**
     * A woven dependent starts on the calling thread. Ignored unless that thread is completing a
     * future under a lock.
     *
     * @param name     what the function is, for the report
     * @param function the class of the function the program registered
     */
    @API(status = Status.INTERNAL)
    public static void dependentStarts(String name, Class<?> function) {
        Completing now = everCompleted ? NOW.get() : null;
        if (now != null) {
            now.dependentStarts(name, function);
        }
    }

    /** The dependent {@link #dependentStarts} announced returned or threw. */
    @API(status = Status.INTERNAL)
    public static void dependentEnds() {
        Completing now = everCompleted ? NOW.get() : null;
        if (now != null) {
            now.dependentEnds();
        }
    }

    /**
     * Takes a call the agent saw that is about to wait for another thread, a remote host or a
     * database. Outside a dependent it returns at once.
     *
     * @param operation the call, for the report
     */
    @API(status = Status.INTERNAL)
    public static void wovenBlocking(String operation) {
        blocked(operation);
    }

    /**
     * Takes a lock the calling thread has just acquired. Outside a dependent it returns at once, and
     * so it does for one that is no lock but stands for the bin a map holds locked.
     *
     * @param lock the lock or monitor
     */
    @API(status = Status.INTERNAL)
    static void wovenLockAcquired(Object lock) {
        locked(lock);
    }

    private static void blocked(String operation) {
        Completing now = everCompleted ? NOW.get() : null;
        if (now != null && now.running > 0) {
            now.did(Did.BLOCKED, operation + placeOfTheCall());
        }
    }

    @SuppressWarnings("ReferenceEquality") // a lock is itself by identity
    private static void locked(Object lock) {
        Completing now = everCompleted ? NOW.get() : null;
        if (now != null && now.running > 0 && AlienCallUnderLockDetector.heldByCurrentThread(lock)) {
            now.did(now.lock == lock || heldBefore(lock) // NOPMD CompareObjectsWithEquals - identity
                    ? Did.LOCKED_AGAIN : Did.LOCKED, nameOf(lock) + placeOfTheCall());
        }
    }

    /** {@return whether the calling thread held {@code lock} before it took it just now} */
    @SuppressWarnings("ReferenceEquality") // a lock is itself by identity
    private static boolean heldBefore(Object lock) {
        for (int i = 1, held = HeldLocks.depth(); i < held; i++) {
            if (HeldLocks.heldFromTop(i) == lock) { // NOPMD CompareObjectsWithEquals - identity
                return true;
            }
        }
        return false;
    }

    /** {@return what {@code lock} is, the same for every instance of it, so each round's is one finding} */
    private static String nameOf(Object lock) {
        if (lock instanceof Class<?> type) {
            return "the monitor of the class " + type.getSimpleName();
        }
        return lock instanceof Lock || lock instanceof java.util.concurrent.locks.ReadWriteLock
                ? "a " + lock.getClass().getSimpleName()
                : "the monitor of a " + lock.getClass().getSimpleName();
    }

    private static String placeOfTheCall() {
        return " at " + SiteCapture.capture().map(SiteCapture.Site::render).orElse("an unknown place");
    }

    /**
     * Records that the calling thread is about to complete a future, inside the critical section of
     * {@code lock} if it holds it. Pair it with {@link #exitComplete()}.
     *
     * @param lock the monitor, {@code ReentrantLock} or {@code ReentrantReadWriteLock}; {@code null}
     *             for none
     */
    public void enterComplete(@Nullable Object lock) {
        Completing now = open(lock, "complete");
        SiteCapture.capture().ifPresent(site -> now.place = site.render());
    }

    /** Records that the call {@link #enterComplete} announced returned. */
    public void exitComplete() {
        Completing now = NOW.get();
        if (now != null) {
            now.end();
        }
    }

    /**
     * Records that a dependent of the future starts on the calling thread. Pair it with
     * {@link #exitDependent()}.
     *
     * @param name what the function is, for the report; {@code null} reads as "a dependent"
     */
    public void enterDependent(@Nullable String name) {
        Completing now = NOW.get();
        if (now != null) {
            now.dependentStarts(name == null ? "a dependent" : name, null);
        }
    }

    /** Records that the dependent {@link #enterDependent} announced returned. */
    public void exitDependent() {
        dependentEnds();
    }

    /**
     * Records that the running dependent has taken {@code lock}.
     *
     * @param lock the lock or monitor, which the calling thread holds; {@code null} is ignored
     */
    public void recordLockAcquired(@Nullable Object lock) {
        if (lock != null) {
            locked(lock);
        }
    }

    /**
     * Records that the running dependent is about to block.
     *
     * @param operation the call, for the report, such as {@code "HttpClient.send"}; {@code null} is
     *                  ignored
     */
    public void recordBlocking(@Nullable String operation) {
        if (operation != null) {
            blocked(operation);
        }
    }

    private void add(Object lock, Finding finding) {
        LockState state = stateFor(lock, null);
        LongAdder calls = state.findings.get(finding);
        if (calls == null) {
            if (state.findings.size() >= MAX_FINDINGS) {
                return;
            }
            calls = state.findings.computeIfAbsent(finding, f -> new LongAdder());
        }
        calls.increment();
    }

    /**
     * Judges the completions recorded during the run. A lock made anew for each round is one finding.
     *
     * @return the dependents that ran with the completing thread's lock held
     */
    public Report analyze() {
        Report r = new Report();
        Map<Finding, Tally> found = new HashMap<>();
        for (LockState lock : states()) {
            lock.findings.forEach((finding, calls) -> {
                Tally tally = found.computeIfAbsent(finding, f -> new Tally());
                tally.calls += calls.sum();
                tally.locks++;
                tally.label = lock.label;
            });
        }
        found.entrySet().stream()
                .sorted(Map.Entry.comparingByKey(Comparator.comparing(Finding::toString)))
                .forEach(entry -> add(r, entry.getKey(), entry.getValue()));
        return DetectorFailurePolicy.checkedReport(this, r);
    }

    private static void add(Report r, Finding f, Tally t) {
        String under = t.locks == 1 ? t.label : t.locks + " locks";
        String consequence = switch (f.did()) {
            case LOCKED -> "It took " + f.what() + ", so a thread that takes the two in the other order deadlocks "
                    + "with this one.";
            case LOCKED_AGAIN -> "It took " + f.what() + ", which the completing thread already held, and found the "
                    + "state it guards half updated.";
            case BLOCKED -> "It ran " + f.what() + ", and whoever wants the lock waited as long.";
            case RAN -> "Whatever that function does, now or after its next change, it does with the lock held.";
        };
        Map<String, Object> attributes = new HashMap<>(Map.of("issue", issueOf(f.did()), "operation", f.operation(),
                "location", f.place(), "dependent", f.dependent(), "lock", under, "locks", t.locks, "calls", t.calls));
        if (f.did() != Did.RAN) {
            attributes.put("did", f.what());
        }
        ReportSections.addFinding(r.violations, r.structuredViolations, "CompletableFutureCompleteUnderLock",
                f.did() == Did.RAN ? IssueSeverity.MEDIUM : IssueSeverity.HIGH,
                String.format("CompletableFuture.%s at %s ran a dependent, %s, with %s held (%d time%s). %s",
                        f.operation(), f.place(), f.dependent(), under, t.calls, t.calls == 1 ? "" : "s", consequence),
                attributes);
    }

    private static String issueOf(Did did) {
        return switch (did) {
            case LOCKED -> "externalLock";
            case LOCKED_AGAIN -> "reentry";
            case BLOCKED -> "blockingCall";
            case RAN -> "dependentUnderLock";
        };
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
            return ReportSections.findingsText("COMPLETABLE FUTURE COMPLETED UNDER A LOCK", violations, REMEDY);
        }
    }
}
