package se.deversity.asynctest.agent;

import com.example.agentfixture.HookedClient;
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
 * The correct twins of {@link ShutdownHookMisuseWeavingTest}: clients that remove their hooks, and the one client of the program.
 */
@Tag("e2e")
class ShutdownHookMisuseSparesRemovedHooksTest {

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
    void aClientForEachBodyThatRemovesItsHook() {
        try (HookedClient client = new HookedClient()) {
            assertTrue(client.isConnected());
        }
    }

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.SHUTDOWN_HOOK_MISUSE)
    void oneClientForTheProgram() {
        assertTrue(HookedClient.shared().isConnected());
    }

    @AfterAll
    static void verdict() {
        try {
            assertTrue(findings.violationsFrom("ShutdownHookMisuse").isEmpty(),
                    "none is left but the one that should be: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
