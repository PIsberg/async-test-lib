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
 * A file written on a stale check or a stale read, found through the real weaver with nothing recorded
 * (#2034, #1975). {@link FileCheckThenActSparesGuardedFilesTest} runs the correct twins in a class of
 * its own.
 */
@Tag("e2e")
class FileCheckThenActWeavingTest {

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
    void bothCallersDownloadTheModel() throws Exception {
        ModelFiles.downloadedTwice();
    }

    @AsyncTest(threads = 2, invocations = 5, includes = DetectorType.FILE_CHECK_THEN_ACT)
    void oneIncrementIsLost() throws Exception {
        ModelFiles.countedOnce();
    }

    @AsyncTest(threads = 2, invocations = 5, includes = DetectorType.FILE_CHECK_THEN_ACT)
    void bothCallersOpenAStreamOnTheModel() throws Exception {
        ModelFiles.streamedTwice();
    }

    @AsyncTest(threads = 2, invocations = 5, includes = DetectorType.FILE_CHECK_THEN_ACT)
    void oneIncrementWrittenThroughAWriterIsLost() throws Exception {
        ModelFiles.streamCountedOnce();
    }

    @AfterAll
    static void verdict() {
        try {
            String found = findings.violationsFrom("FileCheckThenAct").toString();
            assertTrue(found.contains("model.bin: the write at ModelFiles"),
                    "two threads found no model and both wrote it: " + found);
            assertTrue(found.contains("counter.txt: the write at ModelFiles"),
                    "two threads read one count and both wrote it back: " + found);
            assertTrue(found.contains("streamed.bin: the write at ModelFiles"),
                    "two threads found no model and both opened a FileOutputStream on it: " + found);
            assertTrue(found.contains("tally.txt: the write at ModelFiles"),
                    "two threads read one count with a FileReader and both wrote it with a FileWriter: " + found);
        } finally {
            findings.close();
        }
    }
}
