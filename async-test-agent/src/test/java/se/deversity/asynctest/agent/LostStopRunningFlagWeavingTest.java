package se.deversity.asynctest.agent;

import com.example.agentfixture.RunningFlagServer;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A stop() between a loop's launch and the loop's own {@code running = true} is undone, and the woven
 * field reports it (#2262). The twins are in {@link LostStopRunningFlagKeptWeavingTest}.
 */
@Tag("e2e")
class LostStopRunningFlagWeavingTest {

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
    void stopBeforeTheLoopSetsItsFlag() throws InterruptedException {
        RunningFlagServer.stopBeforeTheLoopSetsItsFlag();
    }

    @AfterAll
    static void theLostStopIsReported() {
        try {
            assertTrue(findings.violations().stream()
                            .anyMatch(v -> v.detector().contains("MissedSignal")
                                    && String.valueOf(v.attributes().get("report")).contains("RunningFlagServer.running set false")
                                    && v.sites().stream().anyMatch(s -> "serve".equals(s.methodName()))),
                    "Findings were: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
