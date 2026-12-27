package se.deversity.asynctest.example;

import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.example.service.DataProcessingService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Demonstrates Phase 11 detectors: SharedMatcherDetector, SharedDecimalFormatDetector,
 * and SharedMessageDigestDetector.
 *
 * THE PATTERN:
 *
 * A single service instance holds three shared, stateful JDK objects:
 *   - Matcher        — stateful regex engine
 *   - DecimalFormat  — stateful number formatter
 *   - MessageDigest  — stateful hash engine
 *
 * All three are non-thread-safe: they maintain mutable internal state that is
 * corrupted when multiple threads call them concurrently without synchronization.
 *
 * WHY @Test PASSES:
 * Single-threaded execution serialises every call. There is never more than one
 * thread touching the shared object at once, so no corruption occurs and all
 * assertions pass deterministically.
 *
 * WHY @AsyncTest DETECTS THE BUG:
 * With multiple threads colliding on the same object simultaneously the detectors
 * report which threads accessed which instance — the access pattern alone is
 * sufficient to flag the risk, similar to a race detector:
 *   - SharedMatcherDetector     reports 'txIdMatcher' accessed from N threads
 *   - SharedDecimalFormatDetector reports 'amountFormat' accessed from N threads
 *   - SharedMessageDigestDetector reports 'sha256' accessed from N threads
 */
class SharedNonThreadSafeTypesTest {

    /** SHA-256 of "TX-123456-USD". */
    private static final String FINGERPRINT =
            "c7eecf0d6ea52ff2496583c6bf29308ff4b2ea942b5b0905ab245b677b7c1703";

    private DataProcessingService service;

    @BeforeEach
    void setUp() {
        service = new DataProcessingService();
    }

    // =========================================================================
    // Part 1: @Test — passes, gives false confidence
    // =========================================================================

    /**
     * Sequential execution: all operations complete correctly because there is
     * never contention on the shared objects.
     */
    @Test
    void testValidate_singleThread() {
        assertTrue(service.validateTransactionId("TX-123456-USD"),
                "Valid transaction ID should pass validation");
        assertFalse(service.validateTransactionId("INVALID"),
                "Invalid format should fail validation");
    }

    @Test
    void testFormat_singleThread() {
        assertEquals("1,234.56", service.formatAmount(1234.56),
                "Amount should be formatted with grouping and two decimal places");
        assertEquals("0.01", service.formatAmount(0.01));
    }

    @Test
    void testFingerprint_singleThread() {
        String hash = service.fingerprint("TX-123456-USD");
        assertEquals(64, hash.length(), "SHA-256 hex digest must be 64 characters");
        assertEquals(hash, service.fingerprint("TX-123456-USD"),
                "Same input must produce the same hash");
    }

    // =========================================================================
    // Part 2: @AsyncTest, where each detector reports its shared object
    // =========================================================================

    /**
     * Eight workers validate with the one Matcher of the service.
     */
    @Disabled("Remove @Disabled to see the bug reported by SharedMatcherDetector")
    @AsyncTest(threads = 8, invocations = 10, failOn = FailOn.LOW,
            includes = DetectorType.SHARED_MATCHER)
    void testSharedMatcher_concurrent() {
        AsyncTestContext.sharedMatcherDetector()
                .recordAccess(service.getBuggyMatcher(), "txIdMatcher", Thread.currentThread());
        ignoringTornState(() -> service.validateTransactionId("TX-123456-USD"));
    }

    /**
     * Eight workers format with the one DecimalFormat of the service.
     */
    @Disabled("Remove @Disabled to see the bug reported by SharedDecimalFormatDetector")
    @AsyncTest(threads = 8, invocations = 10, failOn = FailOn.LOW,
            includes = DetectorType.SHARED_DECIMAL_FORMAT)
    void testSharedDecimalFormat_concurrent() {
        AsyncTestContext.sharedDecimalFormatDetector()
                .recordAccess(service.getBuggyAmountFormat(), "amountFormat", Thread.currentThread());
        ignoringTornState(() -> service.formatAmount(9999.99));
    }

    /**
     * Eight workers hash with the one MessageDigest of the service. Their updates end up in one hash, so
     * the fingerprints they get may differ although the input is the same.
     */
    @Disabled("Remove @Disabled to see the bug reported by SharedMessageDigestDetector")
    @AsyncTest(threads = 8, invocations = 10, failOn = FailOn.LOW,
            includes = DetectorType.SHARED_MESSAGE_DIGEST)
    void testSharedMessageDigest_concurrent() {
        AsyncTestContext.sharedMessageDigestDetector()
                .recordAccess(service.getBuggyMessageDigest(), "sha256", Thread.currentThread());
        ignoringTornState(() -> service.fingerprint("TX-123456-USD"));
    }

    /**
     * Runs one call on a shared object, which may throw when another worker tears its state. That is
     * the bug, but an exception that left the test body would fail the run before the detector's report.
     */
    private static void ignoringTornState(Runnable call) {
        try {
            call.run();
        } catch (RuntimeException corrupted) {
            // Evidence, not a failure.
        }
    }

    // =========================================================================
    // Part 3: Fixed versions, which hold under @AsyncTest
    // =========================================================================

    /**
     * A new Matcher and MessageDigest per call and a DecimalFormat per thread: every worker gets the
     * right answer in every round.
     */
    @AsyncTest(threads = 8, invocations = 50, failOn = FailOn.LOW,
            includes = {DetectorType.SHARED_MATCHER, DetectorType.SHARED_DECIMAL_FORMAT,
                        DetectorType.SHARED_MESSAGE_DIGEST})
    void testFixed_concurrent() {
        assertTrue(service.validateTransactionIdFixed("TX-123456-USD"));
        assertFalse(service.validateTransactionIdFixed("bad-format"));
        assertEquals("1,234.56", service.formatAmountFixed(1234.56));
        assertEquals(FINGERPRINT, service.fingerprintFixed("TX-123456-USD"));
    }
}
