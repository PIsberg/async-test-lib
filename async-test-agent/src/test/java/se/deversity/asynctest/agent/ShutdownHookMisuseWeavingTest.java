package se.deversity.asynctest.agent;

import com.example.agentfixture.HookedClient;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.DetectorType;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Clients that leave their shutdown hooks behind (#2330). Nothing is recorded: {@code addShutdownHook} is woven. The hooks
 * stay until this test's own JVM ends, and then do nothing.
 */
@Tag("e2e")
class ShutdownHookMisuseWeavingTest {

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

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.SHUTDOWN_HOOK_MISUSE)
    void aClientForEachBody() {
        new HookedClient().closeAndForgetTheHook();
    }

    @AfterAll
    static void verdict() {
        try {
            var found = findings.violationsFrom("ShutdownHookMisuse");
            assertEquals(1, found.size(), found::toString);
            assertTrue(found.toString().contains("20 shutdown hooks registered at "), found::toString);
            assertTrue(found.toString().contains("HookedClient.<init>("), found::toString);
        } finally {
            findings.close();
        }
    }
}
