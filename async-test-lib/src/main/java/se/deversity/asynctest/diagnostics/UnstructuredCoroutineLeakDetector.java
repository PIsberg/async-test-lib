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
 * <p>A scope the test class cancels in {@code @AfterAll} is still active when the run ends and is
 * reported: record only the launches each test is meant to finish, until the run's teardown
 * judgement covers coroutines (#2193).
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
     * teardown grace is spent.
     *
     * @return the findings this detector collected during the run
     */
    public Report analyze() {
        List<JobState> active = new ArrayList<>();
        for (JobState s : states()) {
            Object job = s.job.get();
            if (job != null && Boolean.TRUE.equals(KotlinJobs.isActive(job))) {
                active.add(s);
            }
        }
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
                    + "still active %d ms after the run ended, nothing awaits or cancels them, and they "
                    + "keep running on the shared dispatcher (e.g. %s).", count, e.getKey(),
                    TEARDOWN_GRACE_MILLIS, example);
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
