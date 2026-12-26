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
 * {@code injectInterrupts = true} also reaches a value-returning task a worker handed to a pool
 * (#2077): in every other round, the one the seed's worker submitted is interrupted while it waits in
 * its own code, and is judged when it ends. A task that returns its value normally with the flag
 * cleared lost the interrupt; one that keeps the flag or lets {@code InterruptedException} out passed
 * it on to whoever reads its future, and the body letting that future's failure out passes too.
 *
 * <p>Own class, because {@code selfAttach} is at most once per JVM; {@code forkEvery=1} gives it
 * its own JVM.
 */
@Tag("e2e")
class TaskInterruptInjectionWeavingTest {

    /**
     * Round 0 interrupts the worker when the pool has not started its task yet, and odd rounds always
     * do. Each even round after that aims at the task alone, but misses when the delay it draws, up to
     * the length of the last body, ends after the task's wait. There are four of those, so that one
     * miss does not fail the test.
     */
    private static final int ROUNDS = 10;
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
        int before = InterruptedPoolTask.TASK_INTERRUPTS.get();
        AsyncTestRunner.run(config(), () -> InterruptedPoolTask.restoring(pool));
        assertTrue(InterruptedPoolTask.TASK_INTERRUPTS.get() > before,
                "an even round, once the run handed a task over, interrupts the task and not the worker");
    }

    @Test
    void aPoolTaskThatLetsInterruptedExceptionOutPassesThroughTheBodysThrow() throws Throwable {
        int before = InterruptedPoolTask.TASK_INTERRUPTS.get();
        // The body lets the future's ExecutionException out: the interrupt passed on, not a failure.
        AsyncTestRunner.run(config(), () -> InterruptedPoolTask.lettingItOut(pool));
        assertTrue(InterruptedPoolTask.TASK_INTERRUPTS.get() > before, "the task was interrupted");
    }
}
