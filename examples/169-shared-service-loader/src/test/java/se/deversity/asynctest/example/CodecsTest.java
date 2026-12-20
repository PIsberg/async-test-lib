package se.deversity.asynctest.example;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.diagnostics.IssueSeverity;
import se.deversity.asynctest.diagnostics.SharedServiceLoaderDetector;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Test for Codecs.
 *
 * ========================================================================
 * DETECTOR: SharedServiceLoaderDetector (DetectorType.SHARED_SERVICE_LOADER)
 * ========================================================================
 *
 * A ServiceLoader finds its providers while it is iterated and keeps them in
 * plain fields. Its javadoc: instances are not safe for use by multiple
 * concurrent threads.
 *
 * THE BUG:
 *   - Codecs.findInTheLoader: every request iterates the cached loader
 *
 * THE FIX:
 *   - Codecs.find: a List loaded once, in the constructor
 */
class CodecsTest {

    /** Registered in src/main/resources/META-INF/services. */
    private static final String NAME = "base64";

    // -----------------------------------------------------------------------
    // Part 1: one thread at a time, both lookups work.
    // -----------------------------------------------------------------------

    @Test
    void bothLookupsFindTheCodecSequentially() {
        var codecs = new Codecs(Codecs.Probe.NONE);

        assertTrue(codecs.findInTheLoader(NAME).isPresent());
        assertTrue(codecs.find(NAME).isPresent());
        assertTrue(codecs.find("rot13").isEmpty());
    }

    // -----------------------------------------------------------------------
    // Part 2: the bug. Two threads look a codec up through the one loader.
    // -----------------------------------------------------------------------

    @Test
    void findInTheLoader_sharesTheLoader() throws InterruptedException {
        var detector = new SharedServiceLoaderDetector();
        var codecs = new Codecs((loader, operation) -> detector.recordAccess(loader, "codecs", operation));
        Runnable lookup = () -> {
            try {
                codecs.findInTheLoader(NAME);
            } catch (RuntimeException raced) {
                // one of the ways the race shows
            }
        };
        var first = new Thread(lookup);
        var second = new Thread(lookup);
        first.start();
        second.start();
        first.join();
        second.join();

        var v = detector.analyze().structuredViolations.get(0);
        assertEquals("codecs", v.attributes().get("loader"));
        assertEquals(IssueSeverity.HIGH, v.severity());
    }

    // -----------------------------------------------------------------------
    // Part 3: under the runner. failOn = HIGH fails the test on a finding, so
    // switching lookup() to findInTheLoader turns it red.
    // -----------------------------------------------------------------------

    private static final Codecs SHARED = new Codecs((loader, operation) ->
            AsyncTestContext.sharedServiceLoaderDetector().recordAccess(loader, "codecs", operation));

    private static Optional<Codecs.Codec> lookup() {
        return SHARED.find(NAME);
    }

    @AsyncTest(threads = 4, invocations = 20, timeoutMs = 30_000,
               includes = {DetectorType.SHARED_SERVICE_LOADER}, failOn = FailOn.HIGH)
    void lookupsUnderTheRunner() {
        assertTrue(lookup().isPresent());
    }
}
