package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import se.deversity.vibetags.annotations.AITestDriven;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Reports shutdown hooks that one place in the program keeps registering and nobody removes (#2330).
 *
 * <p>The JVM holds every thread given to {@link Runtime#addShutdownHook(Thread)}, and all it refers to, until it ends or
 * {@link Runtime#removeShutdownHook(Thread)} is called. A client, a cache or a pool that registers a hook when it is
 * opened and does not remove it when it is closed is therefore never collected. When the JVM does end, it starts the
 * hooks of all of them at once and waits for each.
 *
 * <p>One hook that stays is no leak: it is how a component that lives as long as the program cleans up. So a place is
 * reported only when the hooks it left behind were registered in more than one round, or by more than one thread. The
 * second is also what two threads do that both found a component not started yet.
 *
 * <p>Not reported, although it is as wrong: {@code System.exit} inside a hook, which waits for the shutdown it is part of
 * and never returns, and {@code removeShutdownHook} there, which throws. A hook runs when the JVM ends, and the run has
 * reported by then.
 *
 * <p>With the agent every woven {@code addShutdownHook} and {@code removeShutdownHook} is counted. Without it, in an
 * {@code @AsyncTest(includes = DetectorType.SHUTDOWN_HOOK_MISUSE)}:
 * <pre>{@code
 * var detector = AsyncTestContext.shutdownHookMisuseDetector();
 * detector.recordRegistered(hook);
 * Runtime.getRuntime().addShutdownHook(hook);
 * // and in close()
 * if (Runtime.getRuntime().removeShutdownHook(hook)) {
 *     detector.recordRemoved(hook);
 * }
 * }</pre>
 *
 * @since 1.18.0
 */
@AIThreadSafe(strategy = AIThreadSafe.Strategy.OTHER, note = "The hooks are a concurrent map keyed by identity, the round a counter that only the runner's thread moves. A registration is recorded before the JVM has it, so a removal on another thread cannot be recorded first and leave a hook behind that is gone.")
@AITestDriven(testLocation = "src/test/java/se/deversity/asynctest/diagnostics/ShutdownHookMisuseDetectorTest.java", framework = {AITestDriven.Framework.JUNIT_5}, coverageGoal = 80)
public final class ShutdownHookMisuseDetector implements RoundScoped {

    private static final String REMEDY = "keep the hook and pass it to Runtime.removeShutdownHook when the object is closed, "
            + "or register one hook for the program that closes whatever is still open.";

    /** At most this many hooks are followed. */
    private static final int MAX_KEPT = 10_000;

    /** One registration: when, by whom and where. */
    private record Registered(int round, long thread, SiteCapture.@Nullable Site site) {
    }

    /** What one place left behind. */
    private static final class Left {
        final Set<Integer> rounds = new HashSet<>();
        final Set<Long> threads = new HashSet<>();
        int hooks;
        SiteCapture.@Nullable Site site;
    }

    private final Map<Thread, Registered> hooks = new IdentityMap<>();
    private final AtomicInteger round = new AtomicInteger();

    @Override
    public void markInvocationStart() {
        round.incrementAndGet();
    }

    /**
     * Records that the calling thread is about to register {@code hook}. If the JVM refuses it, {@link #recordRemoved}
     * takes that back.
     *
     * @param hook the thread the JVM is to start when it ends; {@code null} is ignored
     */
    public void recordRegistered(@Nullable Thread hook) {
        if (hook != null && hooks.size() < MAX_KEPT) {
            Registered now = new Registered(round.get(), Thread.currentThread().threadId(), SiteCapture.capture().orElse(null));
            hooks.computeIfAbsent(hook, first -> now);
        }
    }

    /**
     * Records that the JVM no longer has {@code hook}.
     *
     * @param hook the one that was registered; {@code null} and one never seen are ignored
     */
    public void recordRemoved(@Nullable Thread hook) {
        if (hook != null) {
            hooks.remove(hook);
        }
    }

    /**
     * Judges what is still registered.
     *
     * @return the places that left hooks behind in more than one round, or from more than one thread
     */
    public Report analyze() {
        Map<String, Left> byPlace = new TreeMap<>();
        hooks.forEach((hook, registered) -> {
            Left left = byPlace.computeIfAbsent(textOf(registered.site), place -> new Left());
            left.rounds.add(registered.round);
            left.threads.add(registered.thread);
            left.hooks++;
            left.site = registered.site;
        });
        Report r = new Report();
        byPlace.forEach((place, left) -> {
            if (left.rounds.size() > 1 || left.threads.size() > 1) {
                add(r, place, left);
            }
        });
        return DetectorFailurePolicy.checkedReport(this, r);
    }

    private static String textOf(SiteCapture.@Nullable Site site) {
        return site == null ? "an unknown place" : site.render();
    }

    private static void add(Report r, String place, Left left) {
        String message = String.format("%d shutdown hooks registered at %s are still registered, from %d round%s and %d thread%s. "
                        + "The JVM keeps each of them, and everything it refers to, until it ends, and then starts them all.",
                left.hooks, place, left.rounds.size(), left.rounds.size() == 1 ? "" : "s", left.threads.size(),
                left.threads.size() == 1 ? "" : "s");
        r.violations.add(message);
        SiteCapture.Site site = left.site;
        r.structuredViolations.add(new Violation("ShutdownHookMisuse", IssueSeverity.MEDIUM, message,
                site == null ? List.of() : List.of(site),
                Map.of("hooks", left.hooks, "rounds", left.rounds.size(), "threads", left.threads.size(), "location", place),
                Instant.now()));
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
            return ReportSections.findingsText("SHUTDOWN HOOKS LEFT BEHIND", violations, REMEDY);
        }
    }
}
