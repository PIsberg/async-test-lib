package se.deversity.asynctest.agent;

import com.example.agentfixture.RunningFlagServer;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The twins of {@link LostStopRunningFlagWeavingTest} (#2262): a flag set before the launch, which the
 * stop clears for the loop to see, and a loop launched only after the stop. Neither is reported.
 */
@Tag("e2e")
class LostStopRunningFlagKeptWeavingTest {

    private static AsyncFindings findings;

    @BeforeAll
    static void attachWithFieldWeaving() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported,
                "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");

        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,fields=true,collections=true");
        findings = AsyncFindings.collect();
    }

    @AsyncTest(threads = 2, invocations = 10, detectAll = true)
    void aFlagSetBeforeTheLaunchKeepsTheStop() throws InterruptedException {
        RunningFlagServer.startThenServe();
    }

    @AsyncTest(threads = 2, invocations = 10, detectAll = true)
    void aLoopLaunchedAfterTheStopIsARestart() throws InterruptedException {
        assertEquals(1_000, RunningFlagServer.stopThenLaunchAgain(), "the loop runs its passes");
    }

    @AfterAll
    static void nothingIsLost() {
        try {
            assertFalse(findings.violations().stream()
                            .anyMatch(v -> v.detector().contains("MissedSignal")
                                    && String.valueOf(v.attributes().get("report")).contains("RunningFlagServer.running")),
                    "Findings were: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
