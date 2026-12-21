package se.deversity.asynctest.agent;

import com.example.agentfixture.InterruptedPoolTask;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestRunner;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@code injectInterrupts = true} also reaches a task a worker handed to a pool (#2077): in every
 * other round, the one the seed's worker submitted is interrupted while it waits in its own code,
 * and is judged when it ends. A task that returns normally with the flag cleared lost the
 * interrupt, as a body does; one that keeps the flag or lets {@code InterruptedException} out
 * passed it on to whoever reads its future.
 *
 * <p>Own class, because {@code selfAttach} is at most once per JVM; {@code forkEvery=1} gives it
 * its own JVM.
 */
@Tag("e2e")
class TaskInterruptInjectionWeavingTest {

    private static final int ROUNDS = 4;
    private static ExecutorService pool;

    @BeforeAll
    static void attach() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported, "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");
        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,collections=true");
        pool = Executors.newFixedThreadPool(2);
    }

    @AfterAll
    static void shutDown() {
        if (pool != null) {
            pool.shutdownNow();
        }
    }

    private static AsyncTestConfig config() {
        return AsyncTestConfig.builder().threads(2).invocations(ROUNDS).useVirtualThreads(false)
                .injectInterrupts(true).timeoutMs(60_000).licenseMockMode(true).build();
    }

    @Test
    void aPoolTaskThatSwallowsTheInterruptFailsTheRun() {
        AssertionError e = assertThrows(AssertionError.class,
                () -> AsyncTestRunner.run(config(), () -> InterruptedPoolTask.swallowing(pool)));
        assertTrue(e.getMessage().contains("task") && e.getMessage().contains("lost"), e.getMessage());
        assertTrue(e.getMessage().contains("Thread.sleep"), "names where the task waited: " + e.getMessage());
    }

    @Test
    void aPoolTaskThatRestoresTheFlagPasses() throws Throwable {
        AsyncTestRunner.run(config(), () -> InterruptedPoolTask.restoring(pool));
    }

    @Test
    void aPoolTaskThatLetsInterruptedExceptionOutPasses() throws Throwable {
        AsyncTestRunner.run(config(), () -> InterruptedPoolTask.lettingItOut(pool));
    }
}
