package se.deversity.asynctest.agent;

import com.example.agentfixture.DeadlineLastWaitBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The must-fire twin of {@link DeadlineLastWaitLoopWeavingTest}: a single wait behind an {@code if}
 * in a loop that only counts is still reported (#1725).
 *
 * <p>A class of its own because {@code selfAttach} is at most once per JVM and each test class gets
 * a fork of its own.
 */
@Tag("e2e")
class CountingLoopWaitWeavingTest {

    private static AsyncFindings findings;

    @BeforeAll
    static void attachWithMonitorWeaving() {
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

    @AsyncTest(threads = 4, invocations = 10, detectAll = true)
    void aThreadWaitsOnceBehindAnIf() throws InterruptedException {
        DeadlineLastWaitBean.signalledSoon().awaitOnceInACountingLoop();
    }

    @AfterAll
    static void theWaitIsReported() {
        try {
            findings.assertReported("SpuriousWakeupDetector");
        } finally {
            findings.close();
        }
    }
}
