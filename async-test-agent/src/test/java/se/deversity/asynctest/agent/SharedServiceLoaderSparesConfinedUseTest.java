package se.deversity.asynctest.agent;

import com.example.agentfixture.ProviderLookup;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.DetectorType;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The correct twins of {@link SharedServiceLoaderWeavingTest}: a loader per call, a list loaded once,
 * and the cached loader under a lock.
 */
@Tag("e2e")
class SharedServiceLoaderSparesConfinedUseTest {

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
    void aFreshLoaderOrALoadedList() {
        assertTrue(LOOKUP.findInAFreshLoader("jar"));
        assertTrue(LOOKUP.findInTheList("jar"));
        assertTrue(LOOKUP.countInAFreshLoader() > 0);
    }

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.SHARED_SERVICE_LOADER)
    void theCachedLoaderUnderALock() {
        assertTrue(LOOKUP.findUnderALock("jar"));
    }

    @AfterAll
    static void verdict() {
        try {
            assertTrue(findings.violationsFrom("SharedServiceLoader").isEmpty(),
                    "no loader was used by two threads without a lock: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
