package se.deversity.asynctest.report;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.w3c.dom.Document;
import se.deversity.asynctest.diagnostics.IssueSeverity;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class JUnitXmlReportListenerTest {

    @TempDir
    Path tempDir;

    @Test
    void noFindings_flushReturnsNull() {
        JUnitXmlReportListener listener = new JUnitXmlReportListener(tempDir.toString(), false);
        Path result = listener.flush();
        assertNull(result, "flush() should return null when there are no findings");
    }

    @Test
    void onStructuredReport_incrementsFindingCount() {
        JUnitXmlReportListener listener = new JUnitXmlReportListener(tempDir.toString(), false);
        listener.onStructuredReport("FalseSharingDetector", IssueSeverity.HIGH, "False sharing detected");
        listener.onStructuredReport("DeadlockDetector", IssueSeverity.CRITICAL, "Deadlock detected");
        assertEquals(2, listener.getFindingCount());
    }

    @Test
    void flush_writesXmlFile() throws IOException {
        JUnitXmlReportListener listener = new JUnitXmlReportListener(tempDir.toString(), false);
        listener.onStructuredReport("FalseSharingDetector", IssueSeverity.HIGH,
            "False sharing detected in field 'counter'");

        Path result = listener.flush();

        assertNotNull(result, "flush() should return the written file path");
        assertTrue(Files.exists(result), "XML report file should exist on disk");
    }

    @Test
    void flush_xmlContainsTestsuite() throws IOException {
        JUnitXmlReportListener listener = new JUnitXmlReportListener(tempDir.toString(), false);
        listener.onStructuredReport("VisibilityMonitor", IssueSeverity.HIGH, "Visibility issue detected");

        Path result = listener.flush();
        String xml = Files.readString(result, StandardCharsets.UTF_8);

        assertTrue(xml.contains("<testsuite"), "XML should contain <testsuite>");
        assertTrue(xml.contains("tests=\"1\""), "XML should report 1 test");
        assertTrue(xml.contains("failures=\"1\""), "XML should report 1 failure");
    }

    @Test
    void flush_xmlContainsDetectorName() throws IOException {
        JUnitXmlReportListener listener = new JUnitXmlReportListener(tempDir.toString(), false);
        listener.onStructuredReport("ReentrantLockDetector", IssueSeverity.HIGH, "Lock acquired unfairly");

        Path result = listener.flush();
        String xml = Files.readString(result, StandardCharsets.UTF_8);

        assertTrue(xml.contains("ReentrantLockDetector"),
            "XML should contain the detector name");
        assertTrue(xml.contains("ConcurrencyIssueDetected"),
            "XML failure type should be ConcurrencyIssueDetected");
    }

    @Test
    void flush_xmlContainsReportContent() throws IOException {
        JUnitXmlReportListener listener = new JUnitXmlReportListener(tempDir.toString(), false);
        String report = "Thread t1 acquired lock A before lock B, violating established order";
        listener.onStructuredReport("LockOrderValidator", IssueSeverity.HIGH, report);

        Path result = listener.flush();
        String xml = Files.readString(result, StandardCharsets.UTF_8);

        assertTrue(xml.contains(report), "XML should contain the full report text in CDATA");
    }

    @Test
    void flush_multipleFindings_allIncluded() throws IOException {
        JUnitXmlReportListener listener = new JUnitXmlReportListener(tempDir.toString(), false);
        listener.onStructuredReport("DetectorA", IssueSeverity.HIGH, "Report A");
        listener.onStructuredReport("DetectorB", IssueSeverity.MEDIUM, "Report B");
        listener.onStructuredReport("DetectorC", IssueSeverity.LOW, "Report C");

        Path result = listener.flush();
        String xml = Files.readString(result, StandardCharsets.UTF_8);

        assertTrue(xml.contains("tests=\"3\""), "XML should report 3 tests");
        assertTrue(xml.contains("failures=\"3\""), "XML should report 3 failures");
        assertTrue(xml.contains("DetectorA"));
        assertTrue(xml.contains("DetectorB"));
        assertTrue(xml.contains("DetectorC"));
    }

    @Test
    void flush_idempotent_secondCallDoesNothing() throws IOException {
        JUnitXmlReportListener listener = new JUnitXmlReportListener(tempDir.toString(), false);
        listener.onStructuredReport("SomeDetector", IssueSeverity.HIGH, "Some report");

        Path first = listener.flush();
        assertNotNull(first);

        listener.onStructuredReport("AnotherDetector", IssueSeverity.MEDIUM, "Another report");
        Path second = listener.flush();
        assertNull(second, "Second flush() call should be a no-op");

        // File should contain only 1 finding (the one before first flush)
        String xml = Files.readString(first, StandardCharsets.UTF_8);
        assertTrue(xml.contains("tests=\"1\""), "Only findings before first flush should be included");
    }

    @Test
    void flush_xmlEscapesSpecialChars() throws Exception {
        JUnitXmlReportListener listener = new JUnitXmlReportListener(tempDir.toString(), false);
        listener.onStructuredReport("Detector<A>&B\"", IssueSeverity.HIGH, "Normal report content");

        Path result = listener.flush();
        String xml = Files.readString(result, StandardCharsets.UTF_8);

        assertTrue(xml.contains("Detector&lt;A&gt;&amp;B&quot;"),
            "Special characters in detector name should be XML-escaped");
        // Parsed the way a CI dashboard reads it, the message holds the name verbatim: escaped
        // once, not twice (#1587).
        DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
        dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        Document doc = dbf.newDocumentBuilder()
                .parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
        String message = ((org.w3c.dom.Element) doc.getElementsByTagName("failure").item(0))
                .getAttribute("message");
        assertTrue(message.contains("Detector<A>&B\""), "parsed failure message: " + message);
    }

    @Test
    void flush_reportWithCdataTerminator_cannotBreakOutOfCdata() throws Exception {
        JUnitXmlReportListener listener = new JUnitXmlReportListener(tempDir.toString(), false);
        // Simulates a thread name (runtime-controlled by code under test) crafted to close the
        // CDATA section early and inject a forged passing test case into the CI-consumed report.
        String malicious = "state]]></failure></testcase>"
                         + "<testcase name=\"forged.SecurityTest\" time=\"0.000\"/>"
                         + "<testcase name=\"x\"><failure><![CDATA[rest";
        listener.onStructuredReport("SharedMessageDigestDetector", IssueSeverity.HIGH, malicious);

        Path result = listener.flush();
        String xml = Files.readString(result, StandardCharsets.UTF_8);

        // Parse the emitted report the way a CI JUnit consumer would. The forged breakout must
        // remain inert CDATA text, so the document must contain exactly one <testcase> element.
        DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
        dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        Document doc = dbf.newDocumentBuilder().parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));

        assertEquals(1, doc.getElementsByTagName("testcase").getLength(),
            "Exactly one <testcase> must exist; the injected report text must not forge more");
        assertEquals(0, doc.getElementsByTagName("forged").getLength(),
            "No forged element name attribute should ever become a real element");
        assertTrue(malicious.contains("]]>") && !xml.contains("]]></failure></testcase><testcase"),
            "The raw CDATA terminator must be neutralized, not emitted verbatim");
    }

    @Test
    void fromReport_critical() {
        assertEquals(IssueSeverity.CRITICAL, IssueSeverity.fromReport("🔴 CRITICAL: deadlock imminent"));
    }

    @Test
    void fromReport_high() {
        assertEquals(IssueSeverity.HIGH, IssueSeverity.fromReport("🟠 HIGH: data corruption possible"));
    }

    @Test
    void fromReport_medium() {
        assertEquals(IssueSeverity.MEDIUM, IssueSeverity.fromReport("🟡 MEDIUM: performance issue"));
    }

    @Test
    void fromReport_low() {
        assertEquals(IssueSeverity.LOW, IssueSeverity.fromReport("🟢 LOW: minor inefficiency"));
    }

    @Test
    void fromReport_unknownDefaultsToHigh() {
        assertEquals(IssueSeverity.HIGH, IssueSeverity.fromReport("Something went wrong"));
    }

    @Test
    void flush_xmlContainsSeverityInMessage() throws IOException {
        JUnitXmlReportListener listener = new JUnitXmlReportListener(tempDir.toString(), false);
        listener.onStructuredReport("DeadlockDetector", IssueSeverity.CRITICAL,
            "🔴 CRITICAL: Thread deadlock detected");

        Path result = listener.flush();
        String xml = Files.readString(result, StandardCharsets.UTF_8);

        assertTrue(xml.contains("[CRITICAL]"),
            "Severity should appear in the failure message attribute");
    }

    @Test
    @org.junit.jupiter.api.DisplayName("#1577: a coloured severity marker and a control character in a report still parse")
    void flush_reportWithAnsiMarkerAndControlChars_isWellFormed() throws Exception {
        JUnitXmlReportListener listener = new JUnitXmlReportListener(tempDir.toString(), false);
        char bell = (char) 7;
        String report = IssueSeverity.HIGH.format() + ": Potential race conditions detected on thread 'w"
                + bell + "rker'";
        listener.onStructuredReport("RaceConditionDetector", IssueSeverity.HIGH, report);

        String xml = Files.readString(listener.flush(), StandardCharsets.UTF_8);
        assertFalse(xml.indexOf((char) 27) >= 0, "the ANSI escape must not reach the file");
        Document doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));

        String text = doc.getElementsByTagName("failure").item(0).getTextContent();
        assertTrue(text.contains("HIGH") && text.contains("Potential race conditions detected"), text);
        assertTrue(text.contains(new String(Character.toChars(0x1F7E0))),
                "a character outside the BMP is legal XML and is kept: " + text);
        assertFalse(text.indexOf(bell) >= 0, "a control character is replaced, not written: " + text);
    }

    @Test
    @org.junit.jupiter.api.DisplayName("#1577: a control character in a detector name, an attribute, still parses")
    void flush_controlCharInDetectorName_isWellFormed() throws Exception {
        JUnitXmlReportListener listener = new JUnitXmlReportListener(tempDir.toString(), false);
        listener.onStructuredReport("Custom" + (char) 27 + "Detector", IssueSeverity.MEDIUM, "found");

        String xml = Files.readString(listener.flush(), StandardCharsets.UTF_8);
        Document doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
        assertTrue(doc.getElementsByTagName("testcase").item(0).getAttributes()
                .getNamedItem("name").getNodeValue().startsWith("Custom"));
    }

    @Test
    @org.junit.jupiter.api.DisplayName("#1581: two listeners for one file write one report holding every finding once")
    void twoListenersForOneFileShareOneReport() throws Exception {
        // As two test classes each registering one in @BeforeAll: the first sees every finding, the
        // second only those after it was registered, and a finding delivered to both is one finding.
        JUnitXmlReportListener first = new JUnitXmlReportListener(tempDir.toString(), false);
        first.onStructuredReport("RaceConditionDetector", IssueSeverity.HIGH, "race on counter");
        first.onStructuredReport("SharedCollectionDetector", IssueSeverity.HIGH, "shared list");
        JUnitXmlReportListener second = new JUnitXmlReportListener(tempDir.toString(), false);
        first.onStructuredReport("SharedRandomDetector", IssueSeverity.MEDIUM, "shared random");
        second.onStructuredReport("SharedRandomDetector", IssueSeverity.MEDIUM, "shared random");

        Path written = first.flush();
        assertNotNull(written);
        assertNull(second.flush(), "the file is written once, for every listener that shares it");

        Document doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(written.toFile());
        assertEquals(3, doc.getElementsByTagName("testcase").getLength(),
                "every finding of the JVM, the one delivered to both listeners written once");
    }

    @Test
    @org.junit.jupiter.api.DisplayName("#1581: one listener handed the same finding twice keeps both")
    void aRepeatedFindingToOneListenerIsKept() throws Exception {
        JUnitXmlReportListener only = new JUnitXmlReportListener(tempDir.toString(), false);
        only.onStructuredReport("SharedRandomDetector", IssueSeverity.MEDIUM, "shared random");
        only.onStructuredReport("SharedRandomDetector", IssueSeverity.MEDIUM, "shared random");

        assertEquals(2, only.getFindingCount(), "two runs that found the same thing are two findings");
    }

    @Test
    @org.junit.jupiter.api.DisplayName("#1581: listeners for different directories keep separate reports")
    void listenersForDifferentFilesStayApart() throws Exception {
        JUnitXmlReportListener a = new JUnitXmlReportListener(tempDir.resolve("a").toString(), false);
        JUnitXmlReportListener b = new JUnitXmlReportListener(tempDir.resolve("b").toString(), false);
        a.onStructuredReport("DetectorA", IssueSeverity.HIGH, "a");
        b.onStructuredReport("DetectorB", IssueSeverity.HIGH, "b");

        assertEquals(1, a.getFindingCount());
        assertEquals(1, b.getFindingCount());
        assertNotNull(a.flush());
        assertNotNull(b.flush(), "a different file has a sink of its own");
    }
}
