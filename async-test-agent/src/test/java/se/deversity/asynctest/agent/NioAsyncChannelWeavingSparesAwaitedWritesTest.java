package se.deversity.asynctest.agent;

import com.example.agentfixture.StalledPeerWriter;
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
 * The negative half of {@link NioAsyncChannelWeavingTest} (#2190): every write is awaited before the
 * next is submitted, so the woven future of the previous one is done when the next arrives.
 */
@Tag("e2e")
class NioAsyncChannelWeavingSparesAwaitedWritesTest {

    private static AsyncFindings findings;
    private static final StalledPeerWriter BEAN = new StalledPeerWriter();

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

    @AsyncTest(threads = 4, invocations = 3, includes = DetectorType.NIO_ASYNC_CHANNEL_CONCURRENCY)
    void writeAndWait() throws Exception {
        BEAN.writeAndWait();
    }

    @AfterAll
    static void verdict() {
        try {
            assertFalse(findings.violations().stream()
                            .anyMatch(v -> v.detector().contains("NioAsyncChannelConcurrency")),
                    "StalledPeerWriter.writeAndWait waits for each write's future before the next "
                            + "write. A finding here means a done future was not swept as completed "
                            + "before the next woven write. Findings were: " + findings.violations());
        } finally {
            findings.close();
            try {
                BEAN.close();
            } catch (IOException e) {
                // the loopback pair is gone with the JVM either way
            }
        }
    }
}
