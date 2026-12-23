package se.deversity.asynctest.agent;

import com.example.agentfixture.ProviderLookup;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.DetectorType;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * One {@code ServiceLoader} iterated by every thread, found through the real weaver with nothing
 * recorded (#2235). {@link SharedServiceLoaderSparesConfinedUseTest} runs the correct twins in a
 * class of its own.
 */
@Tag("e2e")
class SharedServiceLoaderWeavingTest {

    private static AsyncFindings findings;
    private static final ProviderLookup LOOKUP = new ProviderLookup();

    @BeforeAll
    static void attachWithCollectionWeaving() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported,
                "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");

        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,collections=true");
        findings = AsyncFindings.collect();
    }

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.SHARED_SERVICE_LOADER)
    void everyThreadIteratesTheCachedLoader() {
        try {
            LOOKUP.findInTheCachedLoader("none");
        } catch (RuntimeException raced) { // NOPMD - what the race may cost; the detector is under test
            return;
        }
    }

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.SHARED_SERVICE_LOADER)
    void everyThreadWalksTheCachedLoaderAsAnIterable() {
        try {
            LOOKUP.countInTheCachedLoader();
        } catch (RuntimeException raced) { // NOPMD - what the race may cost; the detector is under test
            return;
        }
    }

    @AfterAll
    static void verdict() {
        try {
            assertFalse(findings.violationsFrom("SharedServiceLoader").isEmpty(),
                    "four threads iterated one ServiceLoader. Nothing was reported, so the woven iterator() did not "
                            + "reach the detector: " + findings.violations());
            assertTrue(findings.violationsFrom("SharedServiceLoader").toString().contains("forEach/iterator"),
                    "four threads walked one ServiceLoader through an Iterable variable, with a for-each and with "
                            + "forEach: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
