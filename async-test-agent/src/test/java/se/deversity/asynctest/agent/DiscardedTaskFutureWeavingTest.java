package se.deversity.asynctest.agent;

import com.example.agentfixture.DroppingLoader;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestRunner;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.report.Violation;

import java.util.List;
import java.util.concurrent.ThreadPoolExecutor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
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

    /** The call never returns, so the run ends on its timeout; the report says why (#2240). */
    @Test
    void invokeAllOnAFullDiscardingPool() {
        AssertionError timedOut = assertThrows(AssertionError.class, () -> AsyncTestRunner.run(
                AsyncTestConfig.builder().threads(2).invocations(1).timeoutMs(2_000).licenseMockMode(true)
                        .includes(new DetectorType[] {DetectorType.DISCARDED_TASK_FUTURE}).build(),
                DiscardedTaskFutureWeavingTest::loadAllAndWait));
        assertTrue(String.valueOf(timedOut.getMessage()).contains("timed out"),
                "premise: the threads were stuck in invokeAll: " + timedOut.getMessage());
    }

    private static void loadAllAndWait() {
        try (DroppingLoader loader = new DroppingLoader(new ThreadPoolExecutor.DiscardPolicy())) {
            loader.loadAll();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); // the runner ends a round that timed out
        }
    }

    @AfterAll
    static void verdict() {
        try {
            List<Violation> found = findings.violationsFrom("DiscardedTaskFuture");
            List<Violation> inInvokeAll = found.stream().filter(v -> v.toString().contains("invokeAll")).toList();
            assertFalse(inInvokeAll.isEmpty(), "the pools dropped tasks the threads waited for in invokeAll: "
                    + findings.violations());
            List<Violation> futures = found.stream().filter(v -> !inInvokeAll.contains(v)).toList();
            assertEquals(2, futures.size(), "each of the first two tests left its threads waiting on futures the "
                    + "pool had dropped. Fewer means the woven submit or supplyAsync did not reach the detector: "
                    + findings.violations());
            assertTrue(futures.stream().allMatch(v -> v.toString().contains("a thread waited for one")),
                    "and the woven get is what says a thread waited: " + futures);
        } finally {
            findings.close();
        }
    }
}
