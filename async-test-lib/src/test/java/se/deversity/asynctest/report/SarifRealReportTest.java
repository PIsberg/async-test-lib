package se.deversity.asynctest.report;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.platform.testkit.engine.EngineTestKit;
import se.deversity.asynctest.AsyncTestListener;
import se.deversity.asynctest.AsyncTestListenerRegistry;
import se.deversity.asynctest.E2E;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

/**
 * A SARIF result for a finding whose report names its site carries that site as its location
 * (#1582). Every Violation a listener received was built with no sites, so every SARIF result had
 * an empty {@code locations} array, which GitHub's SARIF reference lists as required, though the
 * race report printed the line it was first written at.
 */
@E2E
class SarifRealReportTest {

    @Test
    @DisplayName("a real race finding becomes a SARIF result with a physical location")
    void aRealFindingHasALocation() {
        List<Violation> violations = new CopyOnWriteArrayList<>();
        AsyncTestListener capture = new AsyncTestListener() {
            @Override
            public void onViolation(Violation violation) {
                violations.add(violation);
            }
        };
        try (AsyncTestListenerRegistry.Registration r = AsyncTestListenerRegistry.registerScoped(capture)) {
            EngineTestKit.engine("junit-jupiter")
                    .selectors(selectClass(JUnitXmlRealReportTest.RaceFixture.class)).execute();
        }
        List<Violation> races = violations.stream()
                .filter(v -> v.detector().equals("RaceConditionDetector")).toList();
        assertFalse(races.isEmpty(), "the fixture must draw a race finding, or this proves nothing");

        String sarif = new SarifFormatter("test").format(races);

        assertTrue(sarif.contains("\"physicalLocation\"") && sarif.contains("JUnitXmlRealReportTest.java"),
                "the race report names the line the field was first written at: " + sarif);
    }
}
