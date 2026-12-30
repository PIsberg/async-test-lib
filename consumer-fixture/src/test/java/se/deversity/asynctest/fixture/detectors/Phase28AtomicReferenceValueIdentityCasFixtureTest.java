package se.deversity.asynctest.fixture.detectors;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;

import java.util.concurrent.atomic.AtomicReference;

import static se.deversity.asynctest.fixture.detectors.DetectorFixtureSupport.assertAllReported;
import static se.deversity.asynctest.fixture.detectors.DetectorFixtureSupport.reachable;

/**
 * Phase 28, executor, synchronizer and JDK service misuse: {@code ATOMIC_REFERENCE_VALUE_IDENTITY_CAS}.
 *
 * <p>The fixture proves the detector is reachable from the published artifact, records a swap
 * that a number boxed for the call lost,
 * through the public recording API, and asserts in {@code @AfterAll} that the finding came back out
 * through {@link AsyncFindings}.
 *
 * <p>See {@code docs/detector-catalog/14-synchronizers-and-executors.md} entry 177 for the
 * buggy-vs-fixed pair.
 */
class Phase28AtomicReferenceValueIdentityCasFixtureTest {

    private static AsyncFindings findings;

    @BeforeAll
    static void collectFindings() {
        findings = AsyncFindings.collect();
    }

    @AfterAll
    static void everyFedDetectorReported() {
        try {
            assertAllReported(findings, "AtomicReferenceValueIdentityCasDetector");
        } finally {
            findings.close();
        }
    }

    @AsyncTest(threads = 2, invocations = 1, timeoutMs = 30_000, licenseMockMode = true,
               includes = {DetectorType.ATOMIC_REFERENCE_VALUE_IDENTITY_CAS})
    void atomicReferenceValueIdentityCas() {
        reachable("atomicReferenceValueIdentityCasDetector()", AsyncTestContext::atomicReferenceValueIdentityCasDetector);

        // The hazard: 1000 boxed twice is two objects, and an AtomicReference compares those.
        AtomicReference<Integer> count = new AtomicReference<>(1000);
        Integer expected = 1000;
        if (!count.compareAndSet(expected, 1001)) {
            AsyncTestContext.atomicReferenceValueIdentityCasDetector()
                    .recordRefused("AtomicReference", expected, count.get());
        }
    }
}
