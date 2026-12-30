package se.deversity.asynctest.agent;

import com.example.agentfixture.PluginLoaders;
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
 * The correct twins of {@link NonParallelCapableClassLoaderWeavingTest}: a registered loader, the application's own, and one for each thread.
 */
@Tag("e2e")
class NonParallelCapableClassLoaderSparesRegisteredLoadersTest {

    private static AsyncFindings findings;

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

    private static final ClassLoader SHARED = new PluginLoaders.Parallel();

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.NON_PARALLEL_CAPABLE_CLASSLOADER)
    void aRegisteredOne() {
        assertTrue(PluginLoaders.has(SHARED, "java.util.ArrayList"));
        assertTrue(PluginLoaders.knows(SHARED, "java.util.ArrayDeque"));
        assertFalse(PluginLoaders.has(SHARED, "com.example.Missing"));
    }

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.NON_PARALLEL_CAPABLE_CLASSLOADER)
    void theApplications() {
        assertTrue(PluginLoaders.has(PluginLoaders.class.getClassLoader(), "java.util.ArrayList"));
    }

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.NON_PARALLEL_CAPABLE_CLASSLOADER)
    void oneForEachThread() {
        assertTrue(PluginLoaders.has(new PluginLoaders.Plain("mine."), "java.util.ArrayList"));
    }

    @AfterAll
    static void verdict() {
        try {
            assertTrue(findings.violationsFrom("NonParallelCapableClassLoader").isEmpty(),
                    "none locks itself while another thread waits: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
