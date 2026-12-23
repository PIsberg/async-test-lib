package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import se.deversity.vibetags.annotations.AITestDriven;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Reports one {@link ServiceLoader} used by several threads with no lock in common (#2235).
 *
 * <p>A loader finds and instantiates its providers while it is iterated and keeps them in a plain
 * list, so {@code iterator()}, {@code stream()}, {@code findFirst()} and {@code reload()} all work on
 * state no lock guards; its contract says instances are not safe for use by multiple threads. Cached
 * in a static field, as it often is, it answers two threads at once with a
 * {@code ConcurrentModificationException}, a provider instantiated twice, or a provider missing.
 *
 * <p>Uses the loader's own monitor guarded, or a lock the agent saw or the test declared with
 * {@code AsyncTestContext.holdingLock}, do not count. Loading the providers once and sharing the list
 * draws nothing, and neither does a loader per thread.
 *
 * <pre>{@code
 * @AsyncTest(threads = 8, includes = DetectorType.SHARED_SERVICE_LOADER)
 * void codecsAreFound() {
 *     AsyncTestContext.sharedServiceLoaderDetector().recordAccess(CODECS, "codecs", "iterator");
 *     for (Codec codec : CODECS) { ... }
 * }
 * }</pre>
 *
 * @since 1.17.0
 */
@AIThreadSafe(strategy = AIThreadSafe.Strategy.OTHER, note = "Per-loader state in the weakly keyed ConcurrentHashMap of AbstractInstanceDetector; the lock probe, the round verdict and the thread names are SelfGuard's, and the operations are a concurrent set that only grows.")
@AITestDriven(testLocation = "src/test/java/se/deversity/asynctest/diagnostics/SharedServiceLoaderDetectorTest.java", framework = {AITestDriven.Framework.JUNIT_5}, coverageGoal = 80)
public final class SharedServiceLoaderDetector
        extends AbstractInstanceDetector<SharedServiceLoaderDetector.State> {

    private static final String REMEDY = "load the providers once and share the list, "
            + "List.copyOf(ServiceLoader.load(X.class).stream().map(Provider::get).toList()), "
            + "or call ServiceLoader.load in each thread.";

    /** What is known of one loader. */
    static final class State extends SelfGuard.ThreadTrackedInstance {
        final String label;
        final Set<String> operations = ConcurrentHashMap.newKeySet();

        State(String label) {
            this.label = label;
        }
    }

    @Override
    State newState(Object instance, String label) {
        return new State(label);
    }

    /**
     * Records a use of {@code loader} by the calling thread. Call it where the use is made, inside any
     * lock that guards it.
     *
     * @param loader    the loader, tracked by identity; {@code null} is ignored
     * @param name      a label for the report, or {@code null}
     * @param operation the call made, {@code "iterator"}, {@code "stream"}, {@code "findFirst"} or
     *                  {@code "reload"}, or {@code null}
     */
    public void recordAccess(@Nullable ServiceLoader<?> loader, @Nullable String name, @Nullable String operation) {
        if (loader == null) {
            return;
        }
        State s = stateFor(loader, name);
        s.noteAccess(loader, Thread.currentThread());
        if (operation != null) {
            s.operations.add(operation);
        }
    }

    /**
     * Judges the loaders recorded during the run.
     *
     * @return the loaders several threads used with no lock in common
     */
    public Report analyze() {
        Report r = new Report();
        for (State s : states()) {
            if (s.sharedAndUnguarded()) {
                String operations = String.join("/", new TreeSet<>(s.operations));
                ReportSections.addFinding(r.violations, r.structuredViolations, "SharedServiceLoader",
                        IssueSeverity.HIGH,
                        String.format("%s: one ServiceLoader used by %d threads (%s) through %s with no lock in "
                                        + "common%s. A loader finds and instantiates providers while it is iterated, "
                                        + "in state no lock guards.",
                                s.label, s.threadCount(), String.join(", ", s.threadNames()),
                                operations.isEmpty() ? "its methods" : operations, SelfGuard.REPORT_NOTE),
                        Map.of("loader", s.label, "operations", operations, "threadCount", s.threadCount()));
            }
        }
        return DetectorFailurePolicy.checkedReport(this, r);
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
            return ReportSections.findingsText("SHARED SERVICE LOADER", violations, REMEDY);
        }
    }
}
