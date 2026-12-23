package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import se.deversity.vibetags.annotations.AITestDriven;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

/**
 * Detects a Kotlin coroutine launched during the run that is still active when the run ends
 * (#2171).
 *
 * <p>{@code GlobalScope.launch}, a fire-and-forget {@code CoroutineScope(Dispatchers.IO).launch}
 * and a detached {@code Job()} start no thread and no executor of the test's own: the coroutine
 * runs on kotlinx's shared {@code Dispatchers.Default} or {@code IO} workers. One that is never
 * awaited or cancelled goes on polling, retrying or writing after the test has passed, while
 * {@code THREAD_LEAKS} and {@code EXECUTOR_SHUTDOWN} have nothing of their own to see.
 *
 * <p>Call {@link #recordLaunched(Object, String)} with each {@code Job} a {@code launch} or
 * {@code async} returns, and where it was launched. When the run ends, each recorded job is read
 * through its public {@code isActive()}; the jobs still active are given a shared grace of
 * {@value #TEARDOWN_GRACE_MILLIS} ms in all to finish, and those still active then are reported.
 * Children of {@code coroutineScope} or {@code runBlocking} have finished when their block returns,
 * and a scope cancelled before the run ends is no longer active, so both are silent. The jobs are
 * held weakly: a collected job is forgotten. One finding per launch site,
 * {@code coroutineOutlivedRun} ({@code HIGH}), with the number of jobs still active and one of
 * them as printed by its {@code toString()}.
 *
 * <p>A scope the test class cancels in {@code @AfterEach} or {@code @AfterAll} is still active when
 * the run ends, so under JUnit the verdict waits for that teardown (#2193): what is still active
 * after {@code @AfterEach} is reported then, as a prompt when the class declares {@code @AfterAll},
 * and judged again, and gated, once {@code @AfterAll} has run, as {@code THREAD_LEAKS} does.
 *
 * <p>With the agent attached ({@code collections=true}) nothing needs recording (#2193): every
 * {@code launch} and {@code async} call in {@code includes=}, and its {@code $default} form, hands
 * the {@code Job} it returned and its call site to {@link #recordLaunched(Object, String)}.
 *
 * <p>Usage inside {@code @AsyncTest(includes = DetectorType.UNSTRUCTURED_COROUTINE_LEAK)}:
 * <pre>{@code
 * val d = AsyncTestContext.unstructuredCoroutineLeakDetector()
 * val job = GlobalScope.launch { while (isActive) { delay(10); refresh() } }
 * d.recordLaunched(job, "refreshInBackground")
 * }</pre>
 *
 * @since 1.16.0
 */
@AIThreadSafe(strategy = AIThreadSafe.Strategy.OTHER,
    note = "Per-job state in the weakly keyed ConcurrentHashMap of AbstractInstanceDetector; each "
        + "state's launch site is final and its job a final weak reference, so a state is read without "
        + "a lock. analyze() reads every job's isActive() when it runs, after the workers quiesced.")
@AITestDriven(
    framework = {AITestDriven.Framework.JUNIT_5},
    coverageGoal = 80,
    testLocation = "src/test/java/se/deversity/asynctest/diagnostics/UnstructuredCoroutineLeakDetectorTest.java"
)
public final class UnstructuredCoroutineLeakDetector
        extends AbstractInstanceDetector<UnstructuredCoroutineLeakDetector.JobState> {

    /** The time, in all, given to the jobs still active at the end of the run to finish. */
    static final long TEARDOWN_GRACE_MILLIS = 200;

    /** Whether {@link #analyze()} holds the coroutines still active for {@link #analyzeAfterTeardown()} (#2193). */
    private volatile boolean holdUntilTeardown;

    /** The coroutines {@link #analyze()} found active while holding. */
    private final List<JobState> heldUntilTeardown = new CopyOnWriteArrayList<>();

    private static final String REMEDY = "Launch in a scope the caller owns and ends: coroutineScope { } "
            + "or runBlocking { } for work the test waits for, or a CoroutineScope the owner cancels "
            + "(scope.cancel() in close()); never GlobalScope for work that touches the test's state.";

    /** One launched job, held weakly, and where it was launched. */
    static final class JobState {
        final WeakReference<Object> job;
        final String site;

        JobState(Object job, String site) {
            this.job = new WeakReference<>(job);
            this.site = site;
        }
    }

    @Override
    JobState newState(Object instance, String label) {
        return new JobState(instance, "launch");
    }

    @Override
    boolean keepsAfterCollection(JobState state) {
        return false;
    }

    /**
     * Records a job that a {@code launch} or {@code async} returned.
     *
     * @param job  the {@code Job}; {@code null} records nothing
     * @param site where it was launched, for the report; {@code null} reads as "launch"
     */
    public void recordLaunched(@Nullable Object job, @Nullable String site) {
        if (job == null) {
            return;
        }
        String where = site == null ? "launch" : site;
        stateFor(job, null, "job", label -> new JobState(job, where));
    }

    /**
     * Analyses what has been recorded and builds the report: the jobs still active once the
     * teardown grace is spent. While {@link #holdActiveUntilTeardown() holding}, the jobs still
     * active are kept for {@link #analyzeAfterTeardown()} instead, and nothing is reported (#2193).
     *
     * @return the findings this detector collected during the run
     */
    public Report analyze() {
        List<JobState> active = new ArrayList<>();
        for (JobState s : states()) {
            if (stillActive(s)) {
                active.add(s);
            }
        }
        if (holdUntilTeardown) {
            // A scope the test class cancels in @AfterEach or @AfterAll is still active here, which
            // is inside the test method; analyzeAfterTeardown judges these once it has run (#2193).
            heldUntilTeardown.addAll(active);
            return DetectorFailurePolicy.checkedReport(this, new Report());
        }
        return report(active, "the run ended");
    }

    /**
     * Internal: makes {@link #analyze()} hold the coroutines still active until
     * {@link #analyzeAfterTeardown()}, because a test class may cancel the scope that launched them
     * in {@code @AfterEach} or {@code @AfterAll}, which JUnit runs after the test method and so after
     * analysis (#2193). The runner calls it only where something will call
     * {@link #analyzeAfterTeardown()}.
     *
     * @since 1.16.0
     */
    public void holdActiveUntilTeardown() {
        holdUntilTeardown = true;
    }

    /**
     * Internal: the coroutines {@link #analyze()} held back that are still active now that the
     * test's teardown has run (#2193), after the shared grace of {@value #TEARDOWN_GRACE_MILLIS} ms.
     * What it reports stays held, so a call after the class's {@code @AfterAll} asks again.
     *
     * @return report of the coroutines teardown did not cancel either
     * @since 1.16.0
     */
    public Report analyzeAfterTeardown() {
        List<JobState> active = new ArrayList<>(heldUntilTeardown);
        Report r = report(active, "the test's teardown");
        heldUntilTeardown.retainAll(active);
        holdUntilTeardown = false;
        return r;
    }

    /**
     * {@return the report of the coroutines in {@code active} still active once the shared grace is
     * spent}, removing from {@code active} the ones that finished
     */
    private Report report(List<JobState> active, String after) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TEARDOWN_GRACE_MILLIS);
        while (!active.isEmpty() && System.nanoTime() < deadline) {
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            active.removeIf(s -> !stillActive(s));
        }
        active.removeIf(s -> !stillActive(s));
        Map<String, List<Object>> bySite = new LinkedHashMap<>();
        for (JobState s : active) {
            Object job = s.job.get();
            if (job != null) {
                bySite.computeIfAbsent(s.site, k -> new ArrayList<>()).add(job);
            }
        }
        Report r = new Report();
        for (Map.Entry<String, List<Object>> e : bySite.entrySet()) {
            int count = e.getValue().size();
            String example = String.valueOf(e.getValue().get(0));
            String msg = String.format("Coroutine outlived the run: %d coroutine(s) launched at %s were "
                    + "still active %d ms after %s, nothing awaits or cancels them, and they "
                    + "keep running on the shared dispatcher (e.g. %s).", count, e.getKey(),
                    TEARDOWN_GRACE_MILLIS, after, example);
            Map<String, Object> attributes = new LinkedHashMap<>();
            attributes.put("issue", "coroutineOutlivedRun");
            attributes.put("site", e.getKey());
            attributes.put("count", count);
            attributes.put("example", example);
            ReportSections.addFinding(r.violations, r.structuredViolations, "UnstructuredCoroutineLeak",
                    IssueSeverity.HIGH, msg, attributes);
        }
        return DetectorFailurePolicy.checkedReport(this, r);
    }

    private static boolean stillActive(JobState s) {
        Object job = s.job.get();
        return job != null && Boolean.TRUE.equals(KotlinJobs.isActive(job));
    }

    /** Forgets every launch. */
    public void reset() {
        clearStates();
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
            return ReportSections.findingsText("UNSTRUCTURED COROUTINE LEAK", violations, REMEDY);
        }
    }
}
