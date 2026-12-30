package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import se.deversity.vibetags.annotations.AITestDriven;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.net.ssl.SSLEngine;

/**
 * Reports an {@link SSLEngine} that two threads call {@code wrap} on, or {@code unwrap}, at the same time (#2328).
 *
 * <p>TLS numbers its records, and the peer decrypts each with the number it expects. Two threads that each wrap a
 * message and then send it may send them in the other order; the peer answers with {@code bad_record_mac} and the
 * connection is gone. The JDK's engine takes a lock of its own inside each call, which does not help: the order is
 * lost between the call and the send. The same goes for two threads that unwrap what arrived.
 *
 * <p>The two directions are judged apart, as the documentation of {@code SSLEngine} allows: one thread that wraps
 * beside one that unwraps is silent. So is a direction whose calls share a lock, which should be held until the
 * record is sent, and one that is handed from thread to thread in order. The calls that begin a handshake or close
 * the engine are not judged, since nothing forbids them beside the others.
 *
 * <p>With the agent every woven {@code wrap} and {@code unwrap} is recorded. Without it, in an
 * {@code @AsyncTest(includes = DetectorType.SHARED_SSL_ENGINE)}:
 * <pre>{@code
 * AsyncTestContext.sharedSslEngineDetector().recordWrap(engine, "to the peer", Thread.currentThread());
 * engine.wrap(message, record);
 * }</pre>
 *
 * @since 1.18.0
 */
@AIThreadSafe(strategy = AIThreadSafe.Strategy.OTHER, note = "One state per engine in the inherited weak identity map; each direction is a ThreadTrackedInstance, whose verdict moves by compare-and-set.")
@AITestDriven(testLocation = "src/test/java/se/deversity/asynctest/diagnostics/SharedSslEngineDetectorTest.java", framework = {AITestDriven.Framework.JUNIT_5}, coverageGoal = 80)
public final class SharedSslEngineDetector extends AbstractInstanceDetector<SharedSslEngineDetector.Engine> {

    private static final String REMEDY = "hold one lock per direction around the call and what follows it: synchronized "
            + "(outbound) { engine.wrap(message, record); channel.write(record); }, and another lock for unwrap; or give "
            + "each direction to one thread, such as the event loop of the connection.";

    /** The calls to one of the two methods of one engine. */
    static final class Direction extends SelfGuard.ThreadTrackedInstance {
    }

    /** One engine. */
    static final class Engine {
        final String label;
        final Direction wrap = new Direction();
        final Direction unwrap = new Direction();

        Engine(String label) {
            this.label = label;
        }
    }

    @Override
    Engine newState(Object instance, String label) {
        return new Engine(label);
    }

    /**
     * Records a call to {@link SSLEngine#wrap}, on the thread that makes it and under the locks it is made with.
     *
     * @param engine the engine; {@code null} is ignored
     * @param name   what to call it in the report, or {@code null}
     * @param thread the thread that makes the call
     */
    public void recordWrap(@Nullable SSLEngine engine, @Nullable String name, Thread thread) {
        if (engine != null) {
            stateFor(engine, name).wrap.noteAccess(engine, thread);
        }
    }

    /**
     * Records a call to {@link SSLEngine#unwrap}, on the thread that makes it and under the locks it is made with.
     *
     * @param engine the engine; {@code null} is ignored
     * @param name   what to call it in the report, or {@code null}
     * @param thread the thread that makes the call
     */
    public void recordUnwrap(@Nullable SSLEngine engine, @Nullable String name, Thread thread) {
        if (engine != null) {
            stateFor(engine, name).unwrap.noteAccess(engine, thread);
        }
    }

    /**
     * Judges the calls recorded during the run.
     *
     * @return the engines two threads wrapped with, or unwrapped with, at the same time
     */
    public Report analyze() {
        Report r = new Report();
        for (Engine engine : states()) {
            add(r, engine.label, "wrap", engine.wrap,
                    "the records can be sent in another order than they were made in, and the peer ends the connection "
                            + "(bad_record_mac)");
            add(r, engine.label, "unwrap", engine.unwrap,
                    "the records can be read in another order than they arrived in, and the engine ends the connection "
                            + "(bad_record_mac)");
        }
        return DetectorFailurePolicy.checkedReport(this, r);
    }

    private static void add(Report r, String label, String method, Direction calls, String harm) {
        if (!calls.sharedAndUnguarded()) {
            return;
        }
        String message = String.format("SSLEngine '%s': %d threads (%s) called %s() with no lock in common and in no order: %s"
                + SelfGuard.REPORT_NOTE + ".", label, calls.threadCount(), String.join(", ", calls.threadNames()), method, harm);
        r.violations.add(message);
        r.structuredViolations.add(new Violation("SharedSslEngine", IssueSeverity.HIGH, message, List.of(),
                Map.of("label", label, "method", method, "threadCount", calls.threadCount()), Instant.now()));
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
            return ReportSections.findingsText("SHARED SSL ENGINE", violations, REMEDY);
        }
    }
}
