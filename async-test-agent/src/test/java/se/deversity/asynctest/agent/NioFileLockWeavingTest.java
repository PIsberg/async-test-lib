package se.deversity.asynctest.agent;

import com.example.agentfixture.JournalFileLocks;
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
 * Two threads of one JVM locking one file through channels of their own, found through the real
 * weaver with nothing recorded (#2188).
 *
 * <p>{@link NioFileLockWeavingSparesJvmLockTest} runs the fix in a class of its own.
 */
@Tag("e2e")
class NioFileLockWeavingTest {

    private static AsyncFindings findings;
    private static final JournalFileLocks BEAN = new JournalFileLocks();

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

    @AsyncTest(threads = 4, invocations = 3, includes = DetectorType.NIO_FILE_LOCK_CONCURRENCY)
    void appendThroughOwnChannel() throws IOException {
        BEAN.appendThroughOwnChannel();
    }

    @AfterAll
    static void verdict() {
        try {
            assertFalse(findings.violationsFrom("NioFileLockConcurrency").isEmpty(),
                    "JournalFileLocks.appendThroughOwnChannel locks one file from four threads with "
                            + "no JVM lock in common. Nothing was reported, so the woven "
                            + "FileChannel.lock did not reach AgentIoHooks, or FileChannelPaths could "
                            + "not read the channel's file (is sun.nio.ch opened to the library?). "
                            + "Findings were: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
