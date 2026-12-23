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

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Awaited writes from several threads with nothing ordering them, reported though they rarely meet
 * (#2190): the woven submissions carry happens-before stamps and locksets, and neither orders them.
 *
 * <p>{@link NioAsyncChannelWeavingSparesAwaitedWritesTest} runs the same writes under one monitor.
 */
@Tag("e2e")
class NioAsyncChannelUnorderedWeavingTest {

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
    void writeAndWaitUnguarded() throws Exception {
        BEAN.writeAndWaitUnguarded();
    }

    @AfterAll
    static void verdict() {
        try {
            assertTrue(findings.violationsFrom("NioAsyncChannelConcurrency").stream()
                            .anyMatch(v -> String.valueOf(v.attributes().get("report")).contains("Unordered writes")),
                    "StalledPeerWriter.writeAndWaitUnguarded writes from four threads with nothing "
                            + "ordering one write after another. Each write is awaited, so they rarely "
                            + "meet, and the woven writes must still be reported as unordered. "
                            + "Findings were: " + findings.violations());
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
