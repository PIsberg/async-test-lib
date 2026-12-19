package se.deversity.asynctest.agent;

import com.example.agentfixture.PendingReplyClient;
import com.example.agentfixture.ReturnedPendingFutureBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Stored futures nobody can be stuck on stay silent (#1803): a reply that came, a request cancelled
 * and taken out of the map, and a reply future held in a field that a getter hands out (Apache
 * Ratis's {@code PendingClientRequest} shape). The twin that must fire is
 * {@link StoredPendingFutureWeavingTest}.
 */
@Tag("e2e")
class StoredFutureSparedWeavingTest {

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

    private final PendingReplyClient client = new PendingReplyClient();
    private final ReturnedPendingFutureBean bean = new ReturnedPendingFutureBean();

    @AsyncTest(threads = 4, invocations = 10, detectAll = true)
    void repliesCancellationsAndFields() {
        client.sendAndReceive();
        client.sendThenCancel();
        client.queueAndGetATurn();
        client.holdASlotAndFreeIt();
        bean.send().replyFuture();
    }

    @AfterAll
    static void nothingIsReported() {
        try {
            findings.assertNotReported("CompletableFutureCompletionLeakDetector");
        } finally {
            findings.close();
        }
    }
}
