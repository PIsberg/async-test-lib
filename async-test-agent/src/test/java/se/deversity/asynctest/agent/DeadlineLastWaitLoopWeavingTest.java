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
 * A guarded wait loop that its deadline test closes is correct, and {@code SpuriousWakeupDetector}
 * reported it at FACT (#1725). The twin that must fire is {@link CountingLoopWaitWeavingTest}.
 *
 * <p>A class of its own because {@code selfAttach} is at most once per JVM and each test class gets
 * a fork of its own.
 */
@Tag("e2e")
class DeadlineLastWaitLoopWeavingTest {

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
    void aThreadLeavesThroughThePredicateTest() throws InterruptedException {
        DeadlineLastWaitBean.signalledSoon().awaitGuarded();
    }

    @AfterAll
    static void theLoopIsNotReported() {
        try {
            findings.assertNotReported("SpuriousWakeupDetector");
        } finally {
            findings.close();
        }
    }
}
