package se.deversity.asynctest.agent;

import com.example.agentfixture.DroppingLoader;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.report.Violation;

import java.util.List;
import java.util.concurrent.ThreadPoolExecutor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Futures of tasks a full pool dropped in silence, found through the real weaver with nothing recorded
 * (#2232). {@link DiscardedTaskFutureSparesAToldCallerTest} runs the correct twins in a class of its own.
 */
@Tag("e2e")
class DiscardedTaskFutureWeavingTest {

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

    @AsyncTest(threads = 2, invocations = 1, includes = DetectorType.DISCARDED_TASK_FUTURE)
    void submitToAFullDiscardingPool() throws Exception {
        try (DroppingLoader loader = new DroppingLoader(new ThreadPoolExecutor.DiscardPolicy())) {
            assertNull(loader.submitAndWait(), "premise: the value never came");
        }
    }

    @AsyncTest(threads = 2, invocations = 1, includes = DetectorType.DISCARDED_TASK_FUTURE)
    void supplyAsyncToAFullDiscardingPool() throws Exception {
        try (DroppingLoader loader = new DroppingLoader(new ThreadPoolExecutor.DiscardPolicy())) {
            assertNull(loader.supplyAndWait(), "premise: the value never came");
        }
    }

    @AfterAll
    static void verdict() {
        try {
            List<Violation> found = findings.violationsFrom("DiscardedTaskFuture");
            assertEquals(2, found.size(), "each of the two tests left its threads waiting on futures the pool had "
                    + "dropped. Fewer means the woven submit or supplyAsync did not reach the detector: "
                    + findings.violations());
            assertTrue(found.stream().allMatch(v -> v.toString().contains("a thread waited for one")),
                    "and the woven get is what says a thread waited: " + found);
        } finally {
            findings.close();
        }
    }
}
