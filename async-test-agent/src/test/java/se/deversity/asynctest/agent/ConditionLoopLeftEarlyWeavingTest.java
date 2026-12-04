package se.deversity.asynctest.agent;

import com.example.agentfixture.ConditionSignalHandOffBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A correct {@code Condition} loop that gives up at its deadline, past the back-edge, stays silent
 * (#1732). {@link ConditionSignalWeavingTest} is the twin that must fire: the same lost signal and
 * the same timed await behind an {@code if}.
 */
@Tag("e2e")
class ConditionLoopLeftEarlyWeavingTest {

    private static AsyncFindings findings;

    private final ConditionSignalHandOffBean handOff = new ConditionSignalHandOffBean();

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
    void givingUpAtTheDeadlineAfterTheSignalWasLost() throws InterruptedException {
        handOff.signalThenAwaitUntilTheDeadline();
    }

    @AfterAll
    static void theLoopIsNotReported() {
        try {
            assertFalse(findings.violations().stream()
                            .anyMatch(v -> v.detector().contains("ConditionVariable")),
                    "The loop reads its state before every await, so a signal it did not hear cannot "
                            + "strand it, and it leaves by the deadline's return, past the back-edge. A "
                            + "finding here means the await was not confirmed as it returned: "
                            + findings.violations());
        } finally {
            findings.close();
        }
    }
}
