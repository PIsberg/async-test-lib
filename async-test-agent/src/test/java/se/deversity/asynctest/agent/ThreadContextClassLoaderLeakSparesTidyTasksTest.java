package se.deversity.asynctest.agent;

import com.example.agentfixture.PluginTasks;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.DetectorType;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The correct twins of {@link ThreadContextClassLoaderLeakWeavingTest}: a task that puts the old class loader back,
 * and a thread that runs one task and ends.
 */
@Tag("e2e")
class ThreadContextClassLoaderLeakSparesTidyTasksTest {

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

    private static final ExecutorService POOL = Executors.newFixedThreadPool(2);

    private static final ExecutorService ONE_THREAD_EACH = Executors.newThreadPerTaskExecutor(Thread::new);

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.THREAD_CONTEXT_CLASSLOADER_LEAK)
    void aPooledTaskPutsItBack() throws Exception {
        assertEquals("reports", PluginTasks.renderedAndPutBackOn(POOL));
    }

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.THREAD_CONTEXT_CLASSLOADER_LEAK)
    void theTestBodyPutsItBack() {
        assertEquals("reports", PluginTasks.renderAndPutBack());
    }

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.THREAD_CONTEXT_CLASSLOADER_LEAK)
    void theThreadEndsWithItsTask() throws Exception {
        assertEquals("reports", PluginTasks.renderedOn(ONE_THREAD_EACH));
    }

    @AfterAll
    static void verdict() {
        try {
            assertTrue(findings.violationsFrom("ThreadContextClassLoaderLeak").isEmpty(),
                    "no thread went on with the plugin's class loader: " + findings.violations());
        } finally {
            POOL.shutdownNow();
            ONE_THREAD_EACH.shutdownNow();
            findings.close();
        }
    }
}
