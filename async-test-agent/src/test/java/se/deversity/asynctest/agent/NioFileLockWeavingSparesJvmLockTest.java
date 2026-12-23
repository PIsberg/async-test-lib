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
 * The negative half of {@link NioFileLockWeavingTest} (#2188): the same file locks through the same
 * woven call sites, serialized by a {@code ReentrantLock} every writer shares.
 */
@Tag("e2e")
class NioFileLockWeavingSparesJvmLockTest {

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
    void appendUnderJvmLock() throws IOException {
        BEAN.appendUnderJvmLock();
    }

    @AfterAll
    static void verdict() {
        try {
            assertFalse(findings.violations().stream()
                            .anyMatch(v -> v.detector().contains("NioFileLockConcurrency")),
                    "JournalFileLocks.appendUnderJvmLock takes the file lock only inside a "
                            + "ReentrantLock every writer shares, so no two holds can meet. A finding "
                            + "here means the woven lock attempt did not see the JVM lock on the "
                            + "woven lockset. Findings were: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
