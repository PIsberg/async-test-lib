package se.deversity.asynctest.agent;

import com.example.agentfixture.TlsLink;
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
 * The correct twins of {@link SharedSslEngineWeavingTest}: one lock around the call and the queue, one thread per
 * direction, and an engine closed while another thread sends.
 */
@Tag("e2e")
class SharedSslEngineSparesOrderedLinksTest {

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

    private static final TlsLink LOCKED = new TlsLink();
    private static final TlsLink DUPLEX = new TlsLink();
    private static final TlsLink CLOSING = new TlsLink();

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.SHARED_SSL_ENGINE)
    void manyThreadsSendUnderOneLock() throws Exception {
        LOCKED.sendInOrder();
    }

    @AsyncTest(threads = 2, invocations = 5, includes = DetectorType.SHARED_SSL_ENGINE)
    void oneSendsAndOneReceives() throws Exception {
        DUPLEX.sendOrReceive();
    }

    @AsyncTest(threads = 2, invocations = 5, includes = DetectorType.SHARED_SSL_ENGINE)
    void oneSendsAndOneCloses() throws Exception {
        CLOSING.closeBesideASender();
    }

    @AfterAll
    static void verdict() {
        try {
            assertTrue(findings.violationsFrom("SharedSslEngine").isEmpty(),
                    "each direction has one thread at a time: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
