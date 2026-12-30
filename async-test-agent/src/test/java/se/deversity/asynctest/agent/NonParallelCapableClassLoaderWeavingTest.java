package se.deversity.asynctest.agent;

import com.example.agentfixture.PluginLoaders;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.DetectorType;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Class loaders that lock themselves for each class (#2329): one that all threads load with, and two that ask each other.
 * Nothing is recorded: the loads are woven.
 */
@Tag("e2e")
class NonParallelCapableClassLoaderWeavingTest {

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

    private static final ClassLoader SHARED = new PluginLoaders.Plain("reports.");

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.NON_PARALLEL_CAPABLE_CLASSLOADER)
    void oneLoaderForAllThreads() {
        assertTrue(PluginLoaders.has(SHARED, "java.util.ArrayList"));
    }

    @AsyncTest(threads = 1, invocations = 5, includes = DetectorType.NON_PARALLEL_CAPABLE_CLASSLOADER)
    void twoThatAskEachOther() {
        var orders = new PluginLoaders.Plain("orders.");
        var stock = new PluginLoaders.Plain("stock.");
        orders.dependsOn(stock);
        stock.dependsOn(orders);
        assertFalse(PluginLoaders.has(orders, "stock.Item"));
        assertFalse(PluginLoaders.knows(stock, "orders.Order"));
    }

    @AfterAll
    static void verdict() {
        try {
            var found = findings.violationsFrom("NonParallelCapableClassLoader");
            String text = found.toString();
            assertEquals(2, found.size(), found::toString);
            assertTrue(text.contains(" threads loaded classes with a Plain \"reports.\", at PluginLoaders.has("), text);
            assertTrue(text.contains("the class loaders Plain \"orders.\" and Plain \"stock.\" call into each other"), text);
            assertTrue(text.contains("Plain.findClass("), text);
        } finally {
            findings.close();
        }
    }
}
