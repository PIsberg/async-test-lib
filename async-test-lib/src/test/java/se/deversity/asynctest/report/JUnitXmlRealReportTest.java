package se.deversity.asynctest.report;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.platform.testkit.engine.EngineTestKit;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestListenerRegistry;
import se.deversity.asynctest.E2E;
import se.deversity.asynctest.FailOn;

import javax.xml.parsers.DocumentBuilderFactory;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

/**
 * The JUnit XML report a real run writes is well-formed (#1577). {@code RaceConditionDetector}
 * prints its severity marker in ANSI colour, the ESC character is not legal XML 1.0 even inside
 * CDATA, and the whole file was rejected by every parser. The listener's own tests fed it
 * hand-written text only, which never carried the marker.
 */
@E2E
class JUnitXmlRealReportTest {

    @TempDir
    Path tempDir;

    /** Increments a field with no lock from four threads: RaceConditionDetector reports it. */
    public static class RaceFixture {
        private int counter;

        @AsyncTest(threads = 4, invocations = 20, detectAll = true, failOn = FailOn.NONE)
        void race() {
            AsyncTestContext.get().sharedRaceConditionDetector().recordFieldWrite(this, "counter");
            counter++;
        }
    }

    @Test
    @DisplayName("a run whose detectors print coloured markers writes a file a parser accepts")
    void aRealReportParses() throws Exception {
        JUnitXmlReportListener xml = new JUnitXmlReportListener(tempDir.toString(), false);
        try (AsyncTestListenerRegistry.Registration r = AsyncTestListenerRegistry.registerScoped(xml)) {
            EngineTestKit.engine("junit-jupiter").selectors(selectClass(RaceFixture.class)).execute();
        }
        assertTrue(xml.getFindingCount() > 0, "the fixture must draw a finding, or this proves nothing");
        Path file = xml.flush();
        assertNotNull(file);

        var doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file.toFile());

        assertTrue(doc.getElementsByTagName("testcase").getLength() > 0);
    }
}
