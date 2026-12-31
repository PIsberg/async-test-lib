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
 * A file read inside a {@code synchronized} method, found through the real weaver with nothing
 * recorded (#2185).
 *
 * <p>{@link BlockingIoUnderLockWeavingSparesIoOutsideLockTest} runs the fix in a class of its own,
 * so each class's findings belong to its own rows.
 */
@Tag("e2e")
class BlockingIoUnderLockWeavingTest {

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
    void loadUnderMonitor() throws IOException {
        CACHE.loadUnderMonitor();
    }

    @AfterAll
    static void theReadUnderTheMonitorIsReported() {
        try {
            assertFalse(findings.violationsFrom("BlockingIoUnderLock").isEmpty(),
                    "SettingsFileCache.loadUnderMonitor reads a file inside the cache's monitor. "
                            + "Nothing was reported, so the woven Files.readString and "
                            + "FileInputStream.read did not reach AgentIoHooks: check "
                            + "IoCloseSubstitutionTable.IO_ENTRIES and its wiring in AsyncTestAgent. "
                            + "Findings were: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
