package se.deversity.asynctest;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import se.deversity.asynctest.diagnostics.DetectorDefaultSeverity;
import se.deversity.asynctest.diagnostics.DetectorTrust;
import se.deversity.asynctest.diagnostics.GradedFindings;
import se.deversity.asynctest.diagnostics.IssueSeverity;
import se.deversity.asynctest.diagnostics.SiteCapture;
import se.deversity.asynctest.report.Violation;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One listener set and everything done to it. {@link AsyncTestListenerRegistry} is the JVM-wide
 * static face of exactly one of these.
 *
 * <p>The split exists so this behaviour can be exercised at all. The registry is process-wide, so
 * a test putting registration, firing and snapshot restore under contention on it would be
 * delivering its own synthetic events to the listeners of the very run driving the test. An
 * instance nothing else can see has no such reach.
 *
 * <p>The listener set is one immutable list in a {@code volatile} field rather than a
 * {@code CopyOnWriteArrayList}. That is not a style preference. Restoring a snapshot used to be
 * {@code clear()} followed by {@code addAll()}, which is two mutations, and a fire landing between
 * them iterated an empty registry and dropped the finding without a word. Here every mutation
 * publishes a whole list in one write, so a reader sees the set before or the set after and never
 * a gap, and iteration walks a list that cannot change underneath it.
 *
 * <p>Writers take {@link #writeLock} so two of them cannot read the same set and each publish a
 * copy missing the other's change. Readers never take it, which keeps firing exactly as lock-free
 * as it was. Registration happens once per listener, so ordering writers costs nothing that
 * matters.
 *
 * <p>The logger is deliberately named for {@link AsyncTestListenerRegistry}: these warnings were
 * always attributed to the registry, and a listener that throws should not start appearing under a
 * class name no caller has heard of.
 */
final class ListenerRegistryCore {

    private static final Logger log = LoggerFactory.getLogger(AsyncTestListenerRegistry.class);

    /**
     * The source half of a stack frame as a report prints a captured site,
     * {@code (File.java:42)}; the {@code Class.method} before it is read backwards from the
     * parenthesis by hand, so no pattern backtracks over text the code under test controls. The
     * class is short ({@code SiteCapture.Site.render}) or fully qualified ({@code StackTraceElement}).
     */
    private static final Pattern FRAME_SOURCE = Pattern.compile(
            "\\(([\\w$.-]+\\.(?:java|kt|kts|groovy|scala|clj)):(\\d{1,9})\\)");

    /** GitHub keeps at most ten locations per result; more is noise in any consumer. */
    private static final int MAX_SITES = 10;

    /** ANSI SGR sequences, as {@link IssueSeverity#format()} renders severity markers. */
    private static final Pattern ANSI = Pattern.compile("\\e\\[[;\\d]*m");

    /**
     * The {@code AssertionError}s listeners threw while the runner was delivering a run's reports on
     * this thread (#1579), or {@code null} when nothing is collecting them and such an error leaves
     * the hook as it always did.
     */
    private static final ThreadLocal<@Nullable List<AssertionError>> HELD = new ThreadLocal<>();

    /**
     * Starts holding the {@code AssertionError}s listeners throw on this thread instead of letting
     * them leave the hook, and {@return what was held before, for {@link #release}}: a nested run
     * reporting inside an outer one's delivery keeps the outer's errors apart from its own.
     */
    static @Nullable List<AssertionError> hold() {
        List<AssertionError> outer = HELD.get();
        HELD.set(new ArrayList<>());
        return outer;
    }

    /** Stops holding, puts {@code outer} back, and {@return what was held since {@link #hold}} */
    static List<AssertionError> release(@Nullable List<AssertionError> outer) {
        List<AssertionError> held = HELD.get();
        if (outer == null) {
            HELD.remove();
        } else {
            HELD.set(outer);
        }
        return held == null ? List.of() : held;
    }

    /** Guards the writes below. Readers never take it. */
    private final Object writeLock = new Object();

    /** The listener set: immutable, replaced wholesale, read without locking. */
    private volatile List<AsyncTestListener> listeners = List.of();

    void register(AsyncTestListener listener) {
        if (listener == null) {
            throw new IllegalArgumentException("Listener must not be null");
        }
        synchronized (writeLock) {
            List<AsyncTestListener> next = new ArrayList<>(listeners);
            next.add(listener);
            listeners = List.copyOf(next);
        }
    }

    /**
     * {@return whether a listener was removed}
     *
     * <p>Removes one occurrence, which is what the {@code CopyOnWriteArrayList.remove} this
     * replaced did, and registration has never rejected duplicates.
     */
    boolean unregister(AsyncTestListener listener) {
        synchronized (writeLock) {
            List<AsyncTestListener> current = listeners;
            int index = current.indexOf(listener);
            if (index < 0) {
                return false;
            }
            List<AsyncTestListener> next = new ArrayList<>(current);
            next.remove(index);
            listeners = List.copyOf(next);
            return true;
        }
    }

    void clearAll() {
        synchronized (writeLock) {
            listeners = List.of();
        }
    }

    /** {@return the current set, already immutable and safe to hold} */
    List<AsyncTestListener> snapshot() {
        return listeners;
    }

    /** Puts {@code snapshot} back in one write, so no reader can observe a half-restored set. */
    void restore(List<AsyncTestListener> snapshot) {
        synchronized (writeLock) {
            listeners = snapshot;
        }
    }

    int listenerCount() {
        return listeners.size();
    }

    void fireInvocationStarted(int round, int threads) {
        for (AsyncTestListener listener : listeners) {
            guarded("onInvocationStarted", () -> listener.onInvocationStarted(round, threads));
        }
    }

    void fireInvocationCompleted(int round, long durationMs) {
        for (AsyncTestListener listener : listeners) {
            guarded("onInvocationCompleted",
                    () -> listener.onInvocationCompleted(round, durationMs));
        }
    }

    void fireTestFailed(Throwable cause) {
        for (AsyncTestListener listener : listeners) {
            guarded("onTestFailed", () -> listener.onTestFailed(cause));
        }
    }

    void fireDetectorReport(String detectorName, String report) {
        fireDetectorReport(detectorName, report, null);
    }

    void fireDetectorReport(String detectorName, String report, @Nullable IssueSeverity structuredSeverity) {
        fireDetectorReport(detectorName, report, structuredSeverity, null);
    }

    void fireDetectorReport(String detectorName, String report, @Nullable IssueSeverity structuredSeverity,
                            @Nullable List<GradedFindings.Grade> grades) {
        // One read of the field, used for the emptiness check and the walk both: reading it twice
        // could skip the work for an empty set and then iterate a non-empty one, or the reverse.
        List<AsyncTestListener> current = listeners;
        // No Violation built when nobody is listening: with no listeners this has no observable
        // effect anyway.
        if (current.isEmpty()) {
            return;
        }
        IssueSeverity severity = DetectorDefaultSeverity.of(detectorName, report, structuredSeverity);
        Violation violation = toViolation(detectorName, severity, report, grades);
        for (AsyncTestListener listener : current) {
            guarded("onDetectorReport", () -> listener.onDetectorReport(detectorName, report));
            guarded("onStructuredReport",
                    () -> listener.onStructuredReport(detectorName, severity, report));
            if (violation != null) {
                notifyViolation(listener, violation);
            }
        }
    }

    void fireViolation(@Nullable Violation violation) {
        if (violation == null) {
            return;
        }
        for (AsyncTestListener listener : listeners) {
            notifyViolation(listener, violation);
        }
    }

    void fireTimeout(long timeoutMs) {
        for (AsyncTestListener listener : listeners) {
            guarded("onTimeout", () -> listener.onTimeout(timeoutMs));
        }
    }

    /**
     * One listener hook, contained: a thrower must not silence its peers, or the run. The hook
     * name is an argument, so the format string stays one constant and the rendered line is
     * what it always was ({@code ListenerWarnTextContractTest}).
     */
    private static void guarded(String hook, Runnable call) {
        try {
            call.run();
        } catch (RuntimeException e) {
            log.warn("AsyncTestListener.{} threw: {}", hook, e.toString(), e);
        } catch (AssertionError e) {
            // A listener failing the test on purpose, as StrictModeListener does. While the runner
            // delivers reports it is held, so the listeners after this one and the reports after
            // this one still arrive, and the runner throws it once delivery is done (#1579).
            List<AssertionError> held = HELD.get();
            if (held == null) {
                throw e;
            }
            held.add(e);
        }
    }

    private static void notifyViolation(AsyncTestListener listener, Violation violation) {
        guarded("onViolation", () -> listener.onViolation(violation));
    }

    /**
     * Builds the structured form of a text report: the detector as reported, the parsed
     * severity, the report's first non-blank line as the message (severity markers are
     * rendered with ANSI colour, which is stripped), and the whole report kept under the
     * {@code "report"} attribute so nothing is lost in the conversion. A report that graded its
     * findings also gets {@code "findingTiers"}: each finding's tier in report order, comma-separated,
     * beside {@code "trustTier"}, which is the detector's and so its weakest (#837).
     *
     * @return the violation, or {@code null} if one could not be built — a listener callback
     *         is not worth failing a test run over
     */
    private static @Nullable Violation toViolation(String detectorName, IssueSeverity severity,
                                                   String report, @Nullable List<GradedFindings.Grade> grades) {
        try {
            String detector = (detectorName == null || detectorName.isBlank())
                    ? "UnknownDetector" : detectorName;
            String text = (report == null) ? "" : report;
            String message = firstMeaningfulLine(text);
            String trustTier = DetectorTrust.tierOfDetector(detector).name();
            Map<String, Object> attributes = grades == null || grades.isEmpty()
                    ? Map.of("report", text, "trustTier", trustTier)
                    : Map.of("report", text, "trustTier", trustTier, "findingTiers", tiersOf(grades));
            return new Violation(
                    detector,
                    severity,
                    message.isEmpty() ? detector + " reported a finding" : message,
                    sitesIn(text),
                    attributes,
                    Instant.now());
        } catch (RuntimeException e) {
            log.warn("Could not build a Violation for detector {}: {}", detectorName, e.toString(), e);
            return null;
        }
    }

    /**
     * {@return the sites a report printed, as frames of the code under test: distinct, in report
     * order, at most {@value #MAX_SITES}} (#1582)
     *
     * <p>A detector that captured a site prints it in its report, and the structured form built here
     * from that text had none, so every SARIF result had an empty {@code locations} array. Frames of
     * this library and of the JDK are left out: they are where the finding was recorded, not where
     * the code under test made it.
     */
    static List<SiteCapture.Site> sitesIn(String report) {
        Set<SiteCapture.Site> sites = new LinkedHashSet<>();
        Matcher source = FRAME_SOURCE.matcher(report);
        while (source.find() && sites.size() < MAX_SITES) {
            int start = source.start();
            while (start > 0 && isFrameNameChar(report.charAt(start - 1))) {
                start--;
            }
            String qualified = report.substring(start, source.start());
            int dot = qualified.lastIndexOf('.');
            if (dot <= 0 || dot == qualified.length() - 1) {
                continue; // no Class.method before the parenthesis
            }
            String className = qualified.substring(0, dot);
            if (className.startsWith("se.deversity.asynctest.") || className.startsWith("java.")
                    || className.startsWith("jdk.") || className.startsWith("sun.")) {
                continue;
            }
            if (className.indexOf('.') < 0) {
                // Printed short by Site.render(), which captured it as code under test: its package,
                // when this JVM rendered it (#1593). Judged as printed, so a capture is never refiled.
                String full = SiteCapture.qualifiedNameOf(className, source.group(1));
                if (full != null) {
                    className = full;
                }
            }
            sites.add(new SiteCapture.Site(className, qualified.substring(dot + 1), source.group(1),
                    Integer.parseInt(source.group(2))));
        }
        return List.copyOf(sites);
    }

    /** {@return whether {@code c} can be part of a frame's {@code Class.method} name} */
    private static boolean isFrameNameChar(char c) {
        return Character.isLetterOrDigit(c) || c == '.' || c == '_' || c == '$' || c == '<' || c == '>';
    }

    /** {@return the grades' tier names in report order, joined with commas, e.g. {@code "VERDICT,PROMPT"}} */
    private static String tiersOf(List<GradedFindings.Grade> grades) {
        StringBuilder tiers = new StringBuilder();
        for (GradedFindings.Grade grade : grades) {
            tiers.append(tiers.isEmpty() ? "" : ",").append(grade.tier().name());
        }
        return tiers.toString();
    }

    private static String firstMeaningfulLine(String report) {
        for (String line : report.split("\n", -1)) {
            String stripped = ANSI.matcher(line).replaceAll("").trim();
            if (!stripped.isEmpty()) {
                return stripped;
            }
        }
        return "";
    }
}
