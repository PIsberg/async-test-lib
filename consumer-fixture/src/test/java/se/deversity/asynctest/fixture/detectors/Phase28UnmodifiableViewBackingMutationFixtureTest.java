package se.deversity.asynctest.fixture.detectors;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static se.deversity.asynctest.fixture.detectors.DetectorFixtureSupport.assertAllReported;
import static se.deversity.asynctest.fixture.detectors.DetectorFixtureSupport.reachable;

/**
 * Phase 28, executor, synchronizer and JDK service misuse: {@code UNMODIFIABLE_VIEW_BACKING_MUTATION}.
 *
 * <p>The fixture proves the detector is reachable from the published artifact, records a list that
 * every worker changes and reads through an unmodifiable view
 * through the public recording API, and asserts in {@code @AfterAll} that the finding came back out
 * through {@link AsyncFindings}.
 *
 * <p>See {@code docs/detector-catalog/14-synchronizers-and-executors.md} entry 172 for the
 * buggy-vs-fixed pair.
 */
class Phase28UnmodifiableViewBackingMutationFixtureTest {

    /** One instance for every worker: the class instance is shared by the whole run. */
    private final List<String> items = new ArrayList<>(List.of("tea"));
    private final List<String> view = Collections.unmodifiableList(items);

    private static AsyncFindings findings;

    @BeforeAll
    static void collectFindings() {
        findings = AsyncFindings.collect();
    }

    @AfterAll
    static void everyFedDetectorReported() {
        try {
            assertAllReported(findings, "UnmodifiableViewBackingMutationDetector");
        } finally {
            findings.close();
        }
    }

    @AsyncTest(threads = 2, invocations = 1, timeoutMs = 30_000, licenseMockMode = true,
               includes = {DetectorType.UNMODIFIABLE_VIEW_BACKING_MUTATION})
    void unmodifiableViewBackingMutation() {
        reachable("unmodifiableViewBackingMutationDetector()", AsyncTestContext::unmodifiableViewBackingMutationDetector);

        // The hazard: the view is no copy, so a worker reads what another one is changing.
        var detector = AsyncTestContext.unmodifiableViewBackingMutationDetector();
        detector.recordBackingWrite(items);
        items.set(0, "milk");
        detector.recordViewRead(view, items);
        view.get(0);
    }
}
