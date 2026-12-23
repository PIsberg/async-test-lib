package se.deversity.asynctest.agent;

import com.example.agentfixture.SettingsFileCache;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.DetectorType;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The negative half of {@link BlockingIoUnderLockWeavingTest} (#2185): the same file reads through
 * the same woven call sites, made before the monitor is taken to publish what was read.
 *
 * <p>Reading a file is ordinary; reading it while holding a lock is the mistake. A hook that
 * reported here would be reporting the I/O rather than the holding.
 */
@Tag("e2e")
class BlockingIoUnderLockWeavingSparesIoOutsideLockTest {

    private static AsyncFindings findings;
    private static final SettingsFileCache CACHE = new SettingsFileCache();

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

    @AsyncTest(threads = 4, invocations = 3, includes = DetectorType.BLOCKING_IO_UNDER_LOCK)
    void loadOutsideMonitor() throws IOException {
        CACHE.loadOutsideMonitor();
    }

    @AfterAll
    static void readingBeforeTheMonitorIsNotReported() {
        try {
            assertFalse(findings.violations().stream()
                            .anyMatch(v -> v.detector().contains("BlockingIoUnderLock")),
                    "SettingsFileCache.loadOutsideMonitor reads the file before it takes the "
                            + "monitor, so no caller waits on the disk. A finding here means "
                            + "AgentIoHooks records without HeldLocks.anyHeld(), or the lockset "
                            + "kept a monitor the method had released. Findings were: "
                            + findings.violations());
        } finally {
            findings.close();
        }
    }
}
