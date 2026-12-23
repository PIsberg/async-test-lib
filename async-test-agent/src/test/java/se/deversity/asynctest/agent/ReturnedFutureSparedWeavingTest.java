package se.deversity.asynctest.agent;

import com.example.agentfixture.ReturnedPendingFutureBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Futures returned pending that nobody can be stuck on stay silent (#1741): a reply future a getter
 * hands out, and a cache entry that lost {@code putIfAbsent}. The twin that must fire is
 * {@link ReturnedPendingFutureWeavingTest}.
 */
@Tag("e2e")
class ReturnedFutureSparedWeavingTest {

    private static AsyncFindings findings;

    @BeforeAll
    static void attachWithMonitorWeaving() {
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

    private final ReturnedPendingFutureBean bean = new ReturnedPendingFutureBean();

    @AsyncTest(threads = 4, invocations = 10, detectAll = true)
    void gettersLosersAndCompletedFutures() {
        bean.lookup(false);
        bean.send().replyFuture();
        bean.lookupGenerically(false);
        bean.send().replyAsObject();
        bean.cached("key");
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
