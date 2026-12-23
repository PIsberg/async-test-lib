package se.deversity.asynctest.agent;

import com.example.agentfixture.LostStopServer;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The twins of {@link LostStopWeavingTest} (#2046): the same stop() before the loop starts, but the
 * loop leaves the flag alone, so it sees the stop; and the clearing loop started only after the stop,
 * which the woven {@code Thread.start} orders after it, a restart. Neither is reported.
 */
@Tag("e2e")
class LostStopKeptWeavingTest {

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
        LostStopServer.stopBeforeTheLoopStarts(false);
    }

    @AsyncTest(threads = 2, invocations = 10, detectAll = true)
    void aLoopStartedAfterTheStopClearsItAsARestart() throws InterruptedException {
        LostStopServer.stopThenStartTheLoop();
    }

    @AfterAll
    static void nothingIsLost() {
        try {
            assertFalse(findings.violations().stream()
                            .anyMatch(v -> v.detector().contains("MissedSignal")
                                    && String.valueOf(v.attributes().get("report")).contains("LostStopServer.stopped")),
                    "Findings were: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
