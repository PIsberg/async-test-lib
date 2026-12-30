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
 * A context class loader left on a thread that runs other tasks (#2326): by a task on a pool, and by the test body
 * itself. Nothing is recorded, and the finding names the call.
 */
@Tag("e2e")
class ThreadContextClassLoaderLeakWeavingTest {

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

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.THREAD_CONTEXT_CLASSLOADER_LEAK)
    void aPooledTaskLeavesIt() throws Exception {
        assertEquals("reports", PluginTasks.renderedOn(POOL));
    }

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.THREAD_CONTEXT_CLASSLOADER_LEAK)
    void theTestBodyLeavesIt() {
        assertEquals("reports", PluginTasks.render());
    }

    @AfterAll
    static void verdict() {
        try {
            var found = findings.violationsFrom("ThreadContextClassLoaderLeak");
            String text = found.toString();
            assertEquals(2, found.size(), found::toString);
            assertTrue(text.contains("A task (lambda in PluginTasks) left") && text.contains("The test body left"), text);
            assertEquals(3, text.split("since PluginTasks.render\\(", -1).length, "each names the call: " + text);
        } finally {
            POOL.shutdownNow();
            findings.close();
        }
    }
}
