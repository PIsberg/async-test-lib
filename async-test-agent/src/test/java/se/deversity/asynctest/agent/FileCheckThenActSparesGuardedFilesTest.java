package se.deversity.asynctest.agent;

import com.example.agentfixture.ModelFiles;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.DetectorType;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The correct twins of {@link FileCheckThenActWeavingTest}: the check or the read and the write it
 * decides under one lock.
 */
@Tag("e2e")
class FileCheckThenActSparesGuardedFilesTest {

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

    @AsyncTest(threads = 2, invocations = 5, includes = DetectorType.FILE_CHECK_THEN_ACT)
    void oneCallerDownloadsTheModel() throws Exception {
        ModelFiles.downloadedOnce();
    }

    @AsyncTest(threads = 2, invocations = 5, includes = DetectorType.FILE_CHECK_THEN_ACT)
    void bothIncrementsAreKept() throws Exception {
        ModelFiles.countedTwice();
    }

    @AsyncTest(threads = 2, invocations = 5, includes = DetectorType.FILE_CHECK_THEN_ACT)
    void streamsOpenedUnderOneLock() throws Exception {
        ModelFiles.streamedUnderOneLock();
    }

    @AfterAll
    static void verdict() {
        try {
            assertTrue(findings.violationsFrom("FileCheckThenAct").isEmpty(),
                    "no write rested on a stale check: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
