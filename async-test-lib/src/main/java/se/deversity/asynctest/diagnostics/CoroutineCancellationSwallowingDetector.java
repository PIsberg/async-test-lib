package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import se.deversity.vibetags.annotations.AITestDriven;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Detects a Kotlin coroutine that catches its own cancellation and goes on running (#2164).
 *
 * <p>{@code kotlinx.coroutines.CancellationException} is {@code java.util.concurrent.CancellationException},
 * a {@code RuntimeException}, so every {@code catch (e: Exception)} and {@code runCatching} around a
 * suspending call catches coroutine cancellation. A handler that neither rethrows it nor returns
 * lets a cancelled coroutine go on to its next step: the retry, the write, the next turn of a
 * {@code while (true)} poll loop, whose {@code delay} now throws at once, so the loop spins until
 * something else stops it and {@code cancelAndJoin()} waits for it. It is the coroutine form of a
 * swallowed {@code InterruptedException}, which never sets the thread's interrupt flag, so
 * {@code INTERRUPT_SWALLOWING} cannot see it.
 *
 * <p>Call {@link #recordCaught(Object, Throwable)} in the handler with the coroutine's own
 * {@code Job} ({@code coroutineContext[Job]}) and what was caught, {@link #recordRethrown(Object)}
 * where it rethrows, and {@link #recordContinued(Object, String)} where the coroutine goes on: its
 * next suspension point, or a normal return. A catch counts only when what was caught is a
 * {@code CancellationException} and the coroutine's own {@code Job} reports {@code isCancelled()}
 * at that moment. A {@code CancellationException} thrown by an awaited {@code Deferred} or a
 * {@code supervisorScope} child, caught while the caller's own {@code Job} is active, is error
 * recovery and stays silent.
 *
 * <p>The {@code Job} is read reflectively through its public {@code isCancelled()}, so the library
 * needs no Kotlin dependency; an object without one, or whose call throws, records nothing. One
 * finding per step, {@code swallowedCancellation} ({@code HIGH}), with the number of swallows and
 * of coroutines that made them.
 *
 * <p>Usage inside {@code @AsyncTest(includes = DetectorType.COROUTINE_CANCELLATION_SWALLOWING)}:
 * <pre>{@code
 * val d = AsyncTestContext.coroutineCancellationSwallowingDetector()
 * while (true) {
 *     try {
 *         delay(100); poll()
 *     } catch (e: Exception) {
 *         d.recordCaught(coroutineContext[Job], e)
 *         log(e)
 *     }
 *     d.recordContinued(coroutineContext[Job], "poll loop")
 * }
 * }</pre>
 *
 * @since 1.16.0
 */
@AIThreadSafe(strategy = AIThreadSafe.Strategy.OTHER,
    note = "Per-coroutine state in the weakly keyed ConcurrentHashMap of AbstractInstanceDetector, "
        + "changed under the state's own monitor; the isCancelled() method of each Job class is "
        + "resolved once in a ClassValue; findings are tallies per step in a ConcurrentHashMap, each "
        + "under its own monitor.")
@AITestDriven(
    framework = {AITestDriven.Framework.JUNIT_5},
    coverageGoal = 80,
    testLocation = "src/test/java/se/deversity/asynctest/diagnostics/CoroutineCancellationSwallowingDetectorTest.java"
)
public final class CoroutineCancellationSwallowingDetector
        extends AbstractInstanceDetector<CoroutineCancellationSwallowingDetector.JobState> {

    private static final String REMEDY = "Rethrow CancellationException before handling other "
            + "exceptions (catch (e: CancellationException) { throw e } first, or "
            + "if (e is CancellationException) throw e), never wrap a suspending call in runCatching, "
            + "and call ensureActive() after a handler that must not rethrow.";

    /** The public isCancelled() of each class, found once; empty when it has none. */
    private static final ClassValue<Optional<Method>> IS_CANCELLED = new ClassValue<>() {
        @Override
        protected Optional<Method> computeValue(Class<?> type) {
            return Optional.ofNullable(publicIsCancelled(type));
        }
    };

    /** One coroutine: whether it caught its own cancellation and has not rethrown it. */
    static final class JobState {
        boolean swallowing;
        @Nullable String caughtOn;
        final Set<String> steps = new HashSet<>();
    }

    /** Swallows at one step; guarded by its own monitor. */
    static final class Tally {
        final String step;
        int count;
        int coroutines;
        @Nullable String last;

        Tally(String step) {
            this.step = step;
        }
    }

    private final Map<String, Tally> tallies = new ConcurrentHashMap<>();

    @Override
    JobState newState(Object instance, String label) {
        return new JobState();
    }

    /**
     * Records that a handler in the coroutine whose {@code Job} is {@code job} caught {@code caught}.
     * It counts only when {@code caught} is a {@code CancellationException} and {@code job} is
     * cancelled now.
     *
     * @param job    the catching coroutine's own {@code Job}; {@code null} records nothing
     * @param caught what the handler caught; {@code null} records nothing
     */
    public void recordCaught(@Nullable Object job, @Nullable Throwable caught) {
        if (job == null || !(caught instanceof CancellationException) || !isCancelled(job)) {
            return;
        }
        JobState s = stateFor(job, null);
        String on = String.format("%s caught on thread '%s'", caught.getClass().getSimpleName(),
                Thread.currentThread().getName());
        synchronized (s) {
            s.swallowing = true;
            s.caughtOn = on;
        }
    }

    /**
     * Records that the handler rethrew the cancellation, or threw it again through
     * {@code ensureActive()}.
     *
     * @param job the coroutine's own {@code Job}; {@code null} records nothing
     */
    public void recordRethrown(@Nullable Object job) {
        if (job == null) {
            return;
        }
        JobState s = trackedState(job);
        if (s != null) {
            synchronized (s) {
                s.swallowing = false;
            }
        }
    }

    /**
     * Records that the coroutine went on to {@code step}: its next suspension point, or a normal
     * return. Reported when it caught its own cancellation and did not rethrow it.
     *
     * @param job  the coroutine's own {@code Job}; {@code null} records nothing
     * @param step where it went on, for the report; {@code null} reads as "the next step"
     */
    public void recordContinued(@Nullable Object job, @Nullable String step) {
        if (job == null) {
            return;
        }
        JobState s = trackedState(job);
        if (s == null) {
            return;
        }
        String where = step == null ? "the next step" : step;
        boolean firstForCoroutine;
        String on;
        synchronized (s) {
            if (!s.swallowing || s.caughtOn == null) {
                return;
            }
            s.swallowing = false;
            on = s.caughtOn;
            firstForCoroutine = s.steps.add(where);
        }
        Tally t = tallies.computeIfAbsent(where, Tally::new);
        synchronized (t) {
            t.count++;
            if (firstForCoroutine) {
                t.coroutines++;
            }
            t.last = on;
        }
    }

    private static boolean isCancelled(Object job) {
        Optional<Method> m = IS_CANCELLED.get(job.getClass());
        if (m.isEmpty()) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(m.get().invoke(job));
        } catch (ReflectiveOperationException | IllegalArgumentException ignored) {
            return false;
        }
    }

    /**
     * The no-argument {@code boolean isCancelled()} that {@code type} has, declared by a public
     * class or interface so it can be called on an instance of a non-public subclass, such as
     * kotlinx's {@code StandaloneCoroutine}.
     */
    static @Nullable Method publicIsCancelled(Class<?> type) {
        Deque<Class<?>> todo = new ArrayDeque<>();
        Set<Class<?>> seen = new HashSet<>();
        todo.add(type);
        while (!todo.isEmpty()) {
            Class<?> c = todo.poll();
            if (!seen.add(c)) {
                continue;
            }
            if (Modifier.isPublic(c.getModifiers())) {
                try {
                    Method m = c.getMethod("isCancelled");
                    if (m.getReturnType() == boolean.class
                            && Modifier.isPublic(m.getDeclaringClass().getModifiers())) {
                        return m;
                    }
                } catch (NoSuchMethodException ignored) {
                    // look further up
                }
            }
            Class<?> sup = c.getSuperclass();
            if (sup != null) {
                todo.add(sup);
            }
            todo.addAll(Arrays.asList(c.getInterfaces()));
        }
        return null;
    }

    /**
     * Analyses what has been recorded and builds the report.
     *
     * @return the findings this detector collected during the run
     */
    public Report analyze() {
        Report r = new Report();
        for (Tally t : tallies.values()) {
            int count;
            int coroutines;
            String last;
            synchronized (t) {
                count = t.count;
                coroutines = t.coroutines;
                last = t.last;
            }
            if (count == 0 || last == null) {
                continue;
            }
            String msg = String.format("Swallowed coroutine cancellation before %s: %d cancelled "
                    + "coroutine(s) caught their own CancellationException and went on, so the work "
                    + "after cancel() still runs and cancelAndJoin() waits for it (%d swallow(s), "
                    + "last: %s).", t.step, coroutines, count, last);
            Map<String, Object> attributes = new LinkedHashMap<>();
            attributes.put("issue", "swallowedCancellation");
            attributes.put("step", t.step);
            attributes.put("count", count);
            attributes.put("coroutines", coroutines);
            attributes.put("last", last);
            ReportSections.addFinding(r.violations, r.structuredViolations, "CoroutineCancellationSwallowing",
                    IssueSeverity.HIGH, msg, attributes);
        }
        return DetectorFailurePolicy.checkedReport(this, r);
    }

    /** Clears every coroutine and finding. */
    public void reset() {
        clearStates();
        tallies.clear();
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
            return ReportSections.findingsText("COROUTINE CANCELLATION SWALLOWING", violations, REMEDY);
        }
    }
}
