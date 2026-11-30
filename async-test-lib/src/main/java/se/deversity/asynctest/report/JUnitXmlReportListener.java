package se.deversity.asynctest.report;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.AsyncTestListener;
import se.deversity.asynctest.diagnostics.IssueSeverity;
import se.deversity.vibetags.annotations.AIInputSanitized;
import se.deversity.vibetags.annotations.AIInputSanitized.SanitizerType;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.regex.Pattern;

/**
 * An {@link AsyncTestListener} that writes detector findings to a JUnit-compatible XML report.
 *
 * <p>CI systems (GitHub Actions, Jenkins, GitLab CI) parse JUnit XML to surface test failures
 * in their dashboards. Registering this listener ensures every concurrency finding appears
 * as a named test case failure visible in the CI run, not just as stderr noise.
 *
 * <h2>Usage</h2>
 * <pre>{@code
 * @BeforeAll
 * static void setup() {
 *     AsyncTestListenerRegistry.register(new JUnitXmlReportListener());
 * }
 * }</pre>
 *
 * <p>The report is written to {@code target/async-test-reports/TEST-AsyncTestConcurrencyReport.xml}
 * (Maven) or {@code build/async-test-reports/TEST-AsyncTestConcurrencyReport.xml} (Gradle)
 * when the JVM shuts down, or immediately via {@link #flush()}.
 *
 * <h3>GitHub Actions integration</h3>
 * <pre>{@code
 * - name: Upload async-test detector reports
 *   uses: actions/upload-artifact@v4
 *   if: always()
 *   with:
 *     name: async-test-reports
 *     path: target/async-test-reports/
 * }</pre>
 *
 * @see StrictModeListener
 */
@API(status = Status.STABLE)
public final class JUnitXmlReportListener implements AsyncTestListener {

    private static final String REPORT_FILENAME = "TEST-AsyncTestConcurrencyReport.xml";

    /** ANSI SGR sequences, as {@link IssueSeverity#format()} renders severity markers (#1577). */
    private static final Pattern ANSI_SGR = Pattern.compile("\\e\\[[;\\d]*m");

    /**
     * {@return {@code s} without the ANSI colour a severity marker carries} For every sink that is
     * read where colour is not rendered: this file, the JSON report's text and the strict-mode
     * assertion message (#1577, #1586).
     */
    static String withoutColour(String s) {
        return ANSI_SGR.matcher(s).replaceAll("");
    }

    /** What a character XML 1.0 does not allow is written as: U+FFFD, the replacement character. */
    private static final char REPLACEMENT = (char) 0xFFFD;

    private final ReportSink sink;

    /**
     * Creates a listener that auto-detects the output directory (Maven or Gradle build dir).
     * Registers a JVM shutdown hook to flush the report automatically.
     */
    public JUnitXmlReportListener() {
        this(ReportListeners.resolveDefaultOutputDir(), true);
    }

    /**
     * Creates a listener that writes to the given directory.
     * Registers a JVM shutdown hook to flush the report automatically.
     *
     * @param outputDir the directory to write the XML report into
     */
    public JUnitXmlReportListener(String outputDir) {
        this(outputDir, true);
    }

    /**
     * Creates a JUnitXmlReportListener.
     *
     * @param outputDir            the directory to write the XML report into
     * @param registerShutdownHook whether to register a JVM shutdown hook for auto-flush
     */
    public JUnitXmlReportListener(String outputDir, boolean registerShutdownHook) {
        this.sink = ReportSink.forFile(outputDir, REPORT_FILENAME, "JUnit XML",
                JUnitXmlReportListener::writeXml);
        if (registerShutdownHook) {
            sink.flushOnShutdown("async-test-xml-report-flush");
        }
    }

    @Override
    public void onStructuredReport(String detectorName, IssueSeverity severity,
            @AIInputSanitized(SanitizerType.XSS) String report) {
        sink.add(this, detectorName, severity, report);
    }

    /**
     * Writes the accumulated findings to a JUnit XML file.
     * Safe to call multiple times; the report is written only once. Every listener for the same
     * file shares one report (#1581), so this writes the findings all of them were handed, and a
     * later flush, by any of them or by the shutdown hook, writes nothing more: with listeners in
     * several test classes, leave the flush to the shutdown hook rather than one class's
     * {@code @AfterAll}.
     *
     * @return the path of the written report file, or {@code null} if there were no findings
     */
    public @Nullable Path flush() {
        return sink.flush();
    }

    /**
     * Returns the number of accumulated findings in this listener's file, shared by every listener
     * for it (#1581); useful for assertions in tests of this listener.
     *
     * @return the number of findings written so far
     */
    public int getFindingCount() {
        return sink.count();
    }

    private static void writeXml(Path xmlFile, List<DetectorFinding> snapshot) throws IOException {
        int count = snapshot.size();
        StringBuilder sb = new StringBuilder(Math.max(1024, count * 300));
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        sb.append("<testsuite name=\"AsyncTest Concurrency Detector Report\"")
          .append(" tests=\"").append(count).append("\"")
          .append(" failures=\"").append(count).append("\"")
          .append(" errors=\"0\" skipped=\"0\" time=\"0.000\"")
          .append(" timestamp=\"").append(Instant.now()).append("\">\n");

        for (DetectorFinding f : snapshot) {
            String detector = xmlText(f.detectorName);
            // Escaped once, where the attribute is written (#1587).
            String message = "[" + f.severity.name() + "] " + detector
                           + " detected a concurrency issue";
            sb.append("  <testcase name=\"").append(xmlEscape(detector))
              .append("\" classname=\"se.deversity.asynctest.detectors\"")
              .append(" time=\"0.000\">\n");
            sb.append("    <failure message=\"").append(xmlEscape(message))
              .append("\" type=\"ConcurrencyIssueDetected\"><![CDATA[")
              .append(cdataEscape(xmlText(f.report)))
              .append("]]></failure>\n");
            sb.append("  </testcase>\n");
        }
        sb.append("</testsuite>\n");

        Files.writeString(xmlFile, sb.toString(), StandardCharsets.UTF_8);
    }

    /**
     * {@return {@code s} without ANSI colour, and with every character XML 1.0 does not allow
     * replaced by U+FFFD} (#1577)
     *
     * <p>A severity marker is printed in colour, and the ESC that starts the colour code is not a
     * legal XML character anywhere, CDATA included: one coloured report made the whole file
     * unparseable. Report text also carries runtime values the code under test controls, a thread
     * name for one, so any other control character, or an unpaired surrogate, is replaced too.
     * Tab, newline and carriage return are legal and kept, and so is a character outside the BMP.
     */
    static String xmlText(String s) {
        String plain = withoutColour(s);
        StringBuilder out = new StringBuilder(plain.length());
        for (int i = 0; i < plain.length(); ) {
            int cp = plain.codePointAt(i);
            boolean legal = cp == 0x9 || cp == 0xA || cp == 0xD
                    || (cp >= 0x20 && cp <= 0xD7FF)
                    || (cp >= 0xE000 && cp <= 0xFFFD)
                    || (cp >= 0x10000 && cp <= 0x10FFFF);
            if (legal) {
                out.appendCodePoint(cp);
            } else {
                out.append(REPLACEMENT);
            }
            i += Character.charCount(cp);
        }
        return out.toString();
    }

    private static String xmlEscape(String s) {
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }

    /**
     * Neutralizes the CDATA terminator sequence {@code ]]>} inside untrusted report text so it
     * cannot close the CDATA section early and inject arbitrary XML into the report. The report
     * carries runtime-captured data (e.g. thread names) that the code under test controls, so it
     * must not be trusted to be free of {@code ]]>}. The standard trick splits the terminator
     * across two CDATA sections, leaving the rendered text unchanged.
     */
    private static String cdataEscape(String report) {
        return report.replace("]]>", "]]]]><![CDATA[>");
    }
}
