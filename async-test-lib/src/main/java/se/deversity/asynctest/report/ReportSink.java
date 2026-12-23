package se.deversity.asynctest.report;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.diagnostics.IssueSeverity;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * What every file-writing report listener does apart from its format: collect findings from any
 * thread, write them at most once, and never let a failed write fail the build being reported on.
 * The listeners are {@code public final} API, so they share this by holding one rather than by
 * extending anything (#701).
 *
 * <p>One sink per output file, JVM-wide (#1581). Every listener for one file holds the same sink,
 * so two test classes that each register one in {@code @BeforeAll} write one report holding every
 * finding, rather than each writing the file from its own list at shutdown, the last one winning.
 */
final class ReportSink {

    /** The sink for each output file, by its absolute path. */
    private static final ConcurrentMap<Path, ReportSink> SINKS = new ConcurrentHashMap<>();

    /**
     * {@return the sink for {@code fileName} in {@code outputDir}, made on first use and shared by
     * every listener for that file after it}
     */
    static ReportSink forFile(String outputDir, String fileName, String formatName, Writer writer) {
        Path file = Paths.get(outputDir).toAbsolutePath().normalize().resolve(fileName);
        return SINKS.computeIfAbsent(file, ignored -> new ReportSink(outputDir, fileName, formatName, writer));
    }

    /** One finding as the last listener on this thread added it, to tell a repeat delivery from a repeat finding. */
    private record LastAdd(Object listener, String detectorName, IssueSeverity severity, String report) { }

    /** Renders {@code findings} into {@code file}; the only part a format owns. */
    @FunctionalInterface
    interface Writer {
        void write(Path file, List<DetectorFinding> findings) throws IOException;
    }

    private final List<DetectorFinding> findings = new CopyOnWriteArrayList<>();
    private final AtomicBoolean flushed = new AtomicBoolean(false);
    private final AtomicBoolean hooked = new AtomicBoolean(false);
    // Per sink on purpose: two sinks writing different files keep separate last adds.
    @SuppressWarnings("ThreadLocalUsage")
    private final ThreadLocal<@Nullable LastAdd> lastAdd = new ThreadLocal<>();
    private final String outputDir;
    private final String fileName;
    private final String formatName;
    private final Writer writer;

    /**
     * @param formatName the noun in the stderr line when the write fails, for example
     *                   {@code "JSON"} in {@code "async-test: Failed to write JSON report: ..."}
     */
    ReportSink(String outputDir, String fileName, String formatName, Writer writer) {
        this.outputDir = outputDir;
        this.fileName = fileName;
        this.formatName = formatName;
        this.writer = writer;
    }

    /**
     * Flushes at JVM exit, with one hook per file however many listeners ask. Called after
     * construction, so the hook never sees a half-built sink.
     */
    void flushOnShutdown(String threadName) {
        if (hooked.compareAndSet(false, true)) {
            Runtime.getRuntime().addShutdownHook(new Thread(this::flush, threadName));
        }
    }

    /**
     * Adds one finding {@code listener} was handed. The registry hands each report to every listener
     * in turn on one thread, so a second listener for this file handed the very finding the last one
     * on this thread just added is the same delivery, and is not added twice. The same listener
     * handed the same text again is a finding of its own, and is.
     */
    @SuppressWarnings("ReferenceEquality") // identity is the point: the same listener instance or another
    void add(Object listener, String detectorName, IssueSeverity severity, String report) {
        LastAdd last = lastAdd.get();
        if (last != null && last.listener() != listener && last.severity() == severity // NOPMD - CompareObjectsWithEquals: identity of the listener instance is the point
                && last.detectorName().equals(detectorName) && last.report().equals(report)) {
            return;
        }
        lastAdd.set(new LastAdd(listener, detectorName, severity, report));
        findings.add(new DetectorFinding(detectorName, severity, report, System.currentTimeMillis()));
    }

    /** Writes once: the first caller with findings wins the CAS, every later call is a no-op. */
    @Nullable Path flush() {
        if (findings.isEmpty() || !flushed.compareAndSet(false, true)) {
            return null;
        }
        try {
            Path dir = Paths.get(outputDir);
            Files.createDirectories(dir);
            Path file = dir.resolve(fileName);
            writer.write(file, List.copyOf(findings));
            return file;
        } catch (IOException e) {
            System.err.println("async-test: Failed to write " + formatName + " report: "
                    + e.getMessage());
            return null;
        }
    }

    int count() {
        return findings.size();
    }
}
