package se.deversity.asynctest.agent;

import com.example.agentfixture.DroppingLoader;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.DetectorType;

import java.util.concurrent.ThreadPoolExecutor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The correct twins of {@link DiscardedTaskFutureWeavingTest}: a full pool that runs the task on its
 * caller, and a discarding pool given work whose future nobody keeps.
 */
@Tag("e2e")
class DiscardedTaskFutureSparesAToldCallerTest {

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

    @AsyncTest(threads = 2, invocations = 2, includes = DetectorType.DISCARDED_TASK_FUTURE)
    void theCallerRunsWhatTheFullPoolRefuses() throws Exception {
        try (DroppingLoader loader = new DroppingLoader(new ThreadPoolExecutor.CallerRunsPolicy())) {
            assertEquals("value", loader.submitAndWait());
            assertEquals("value", loader.supplyAndWait());
            assertEquals(3, loader.loadAll().size(), "the caller ran all three");
        }
    }

    @AsyncTest(threads = 2, invocations = 2, includes = DetectorType.DISCARDED_TASK_FUTURE)
    void nobodyKeepsTheFutureOfAWarmUp() throws Exception {
        try (DroppingLoader loader = new DroppingLoader(new ThreadPoolExecutor.DiscardPolicy())) {
            loader.warmUp();
        }
    }

    @AfterAll
    static void verdict() {
        try {
            assertTrue(findings.violationsFrom("DiscardedTaskFuture").isEmpty(),
                    "no caller was left waiting: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
