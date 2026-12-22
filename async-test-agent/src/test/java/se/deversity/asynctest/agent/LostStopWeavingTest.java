package se.deversity.asynctest.agent;

import com.example.agentfixture.LostStopServer;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A stop() that runs before the loop it stops has started is undone when the loop clears the flag
 * as it starts, and the woven field reports it (#2046). The twin, whose loop leaves the flag alone,
 * is {@link LostStopKeptWeavingTest}.
 */
@Tag("e2e")
class LostStopWeavingTest {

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
    void stopBeforeTheLoopStarts() throws InterruptedException {
        LostStopServer.stopBeforeTheLoopStarts(true);
    }

    @AfterAll
    static void theLostStopIsReported() {
        try {
            assertTrue(findings.violations().stream()
                            .anyMatch(v -> v.detector().contains("MissedSignal")
                                    && String.valueOf(v.attributes().get("report")).contains("LostStopServer.stopped")
                                    && v.sites().stream().anyMatch(s -> "serveClearing".equals(s.methodName()))),
                    "Findings were: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
