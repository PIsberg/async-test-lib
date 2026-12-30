package se.deversity.asynctest.agent;

import com.example.agentfixture.TlsLink;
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
 * An {@code SSLEngine} that several threads wrap with, and one that they unwrap with (#2328). Nothing is recorded:
 * the calls are woven.
 */
@Tag("e2e")
class SharedSslEngineWeavingTest {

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

    private static final TlsLink SENDING = new TlsLink();
    private static final TlsLink RECEIVING = new TlsLink();

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.SHARED_SSL_ENGINE)
    void manyThreadsSend() throws Exception {
        SENDING.send();
    }

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.SHARED_SSL_ENGINE)
    void manyThreadsReceive() throws Exception {
        RECEIVING.receive();
    }

    @AfterAll
    static void verdict() {
        try {
            var found = findings.violationsFrom("SharedSslEngine");
            String text = found.toString();
            assertEquals(2, found.size(), found::toString);
            assertTrue(text.contains("called wrap()") && text.contains("called unwrap()"), text);
        } finally {
            findings.close();
        }
    }
}
