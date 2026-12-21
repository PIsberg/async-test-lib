package se.deversity.asynctest.agent;

import com.example.agentfixture.NativePages;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.DetectorType;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Cleaner actions that sleep or wait for a lock, found through the real weaver with nothing recorded
 * (#2233). {@link BlockingCleanerActionSparesAnActionThatOnlyFreesTest} runs the correct twins in a
 * class of its own.
 */
@Tag("e2e")
class BlockingCleanerActionWeavingTest {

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

    @AsyncTest(threads = 2, invocations = 1, timeoutMs = 30_000, includes = DetectorType.BLOCKING_CLEANER_ACTION)
    void anActionSleeps() throws InterruptedException {
        NativePages.freedAfterASleep();
    }

    @AsyncTest(threads = 2, invocations = 1, timeoutMs = 30_000, includes = DetectorType.BLOCKING_CLEANER_ACTION)
    void anActionWaitsForALock() throws InterruptedException {
        NativePages.freedUnderALockInUse();
    }

    @AsyncTest(threads = 2, invocations = 1, timeoutMs = 30_000, includes = DetectorType.BLOCKING_CLEANER_ACTION)
    void anActionWaitsToEnterASynchronizedBlock() throws InterruptedException {
        NativePages.freedInsideAMonitorInUse();
    }

    @AsyncTest(threads = 2, invocations = 1, timeoutMs = 30_000, includes = DetectorType.BLOCKING_CLEANER_ACTION)
    void anActionWaitsToEnterASynchronizedMethod() throws InterruptedException {
        NativePages.freedThroughASynchronizedMethodInUse();
    }

    @AfterAll
    static void verdict() {
        try {
            String found = findings.violationsFrom("BlockingCleanerAction").toString();
            assertEquals(4, findings.violationsFrom("BlockingCleanerAction").size(), found);
            assertTrue(found.contains("Thread.sleep at NativePages"), found);
            assertTrue(found.contains("Lock.lock (held by another thread) at NativePages"), found);
            assertTrue(found.contains("synchronized (held by another thread) at NativePages"), found);
            assertTrue(found.contains("synchronized method NativePages$Table.free (held by another thread) at NativePages"), found);
        } finally {
            findings.close();
        }
    }
}
