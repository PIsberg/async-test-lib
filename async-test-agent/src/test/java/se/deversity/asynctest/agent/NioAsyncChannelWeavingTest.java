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
 * A second write submitted while one is pending, found through the real weaver with nothing
 * recorded (#2190).
 *
 * <p>{@link NioAsyncChannelWeavingSparesAwaitedWritesTest} runs the fix in a class of its own.
 */
@Tag("e2e")
class NioAsyncChannelWeavingTest {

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
    void writeWithoutWaiting() {
        BEAN.writeWithoutWaiting();
    }

    @AfterAll
    static void verdict() {
        try {
            assertFalse(findings.violationsFrom("NioAsyncChannelConcurrency").isEmpty(),
                    "StalledPeerWriter.writeWithoutWaiting submits a second write while the first "
                            + "is still pending on the channel. Nothing was reported, so the woven "
                            + "AsynchronousByteChannel.write did not reach AgentIoHooks. Findings were: "
                            + findings.violations());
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
