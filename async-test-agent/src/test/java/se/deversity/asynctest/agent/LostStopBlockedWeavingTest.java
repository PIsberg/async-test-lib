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
 * A run loop that clears its stop flag, tests it once and then blocks, as Thrift's serve() does in
 * accept(), loses a stop() that ran first; the woven field reports it once the round ends with the
 * loop still inside the method that cleared the flag (#2261).
 */
@Tag("e2e")
class LostStopBlockedWeavingTest {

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
        LostStopServer.stopBeforeTheBlockingLoop();
    }

    @AfterAll
    static void theLostStopIsReported() {
        try {
            assertTrue(findings.violations().stream()
                            .anyMatch(v -> v.detector().contains("MissedSignal")
                                    && String.valueOf(v.attributes().get("report")).contains("LostStopServer.stopped")
                                    && String.valueOf(v.attributes().get("report")).contains("read it false in LostStopServer.execute and was still inside it")),
                    "Findings were: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
