package se.deversity.asynctest.fixture.detectors;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;

import java.nio.channels.Selector;

import static se.deversity.asynctest.fixture.detectors.DetectorFixtureSupport.assertAllReported;
import static se.deversity.asynctest.fixture.detectors.DetectorFixtureSupport.reachable;

/**
 * Phase 27, resource lifecycle and I/O: {@code NIO_SELECTOR_CONCURRENCY}.
 *
 * <p>The fixture proves the detector is reachable from the published artifact, records a key set
 * read off the selecting thread through the public recording API, and asserts in
 * {@code @AfterAll} that the finding came back out through {@link AsyncFindings}.
 *
 * <p>See {@code docs/detector-catalog/13-lifecycle-and-io.md} entry 157 for the buggy-vs-fixed pair.
 */
class Phase27SelectorFixtureTest {

    private static AsyncFindings findings;

    @BeforeAll
    static void collectFindings() {
        findings = AsyncFindings.collect();
    }

    @AfterAll
    static void everyFedDetectorReported() {
        try {
            assertAllReported(findings, "NioSelectorConcurrencyDetector");
        } finally {
            findings.close();
        }
    }

    @AsyncTest(threads = 1, invocations = 1, timeoutMs = 30_000, licenseMockMode = true,
               includes = {DetectorType.NIO_SELECTOR_CONCURRENCY})
    void nioSelectorConcurrency() throws Exception {
        reachable("nioSelectorConcurrencyDetector()", AsyncTestContext::nioSelectorConcurrencyDetector);

        // The hazard: the selected-key set read on a thread other than the one selecting into it.
        var detector = AsyncTestContext.nioSelectorConcurrencyDetector();
        try (Selector selector = Selector.open()) {
            detector.recordSelect(selector);
            Thread stats = new Thread(() -> detector.recordKeySetAccess(selector));
            stats.start();
            stats.join();
        }
    }
}
