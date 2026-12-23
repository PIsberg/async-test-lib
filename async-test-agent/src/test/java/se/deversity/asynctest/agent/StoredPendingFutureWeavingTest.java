package se.deversity.asynctest.agent;

import com.example.agentfixture.PendingReplyClient;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A reply future left in a map, pending, by a method that returns nothing is reported (#1803). Its
 * silent twin is {@link StoredFutureSparedWeavingTest}.
 *
 * <p>A class of its own because {@code selfAttach} is at most once per JVM and each test class gets
 * a fork of its own.
 */
@Tag("e2e")
class StoredPendingFutureWeavingTest {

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

    @AsyncTest(threads = 2, invocations = 3, detectAll = true)
    void theReplyNeverComes() {
        client.sendLost();
        client.sendLostThroughCompute();
        client.queueForever();
        client.queueTwoForever();
        client.holdASlotForever();
    }

    @AfterAll
    static void theFuturesAreReported() {
        try {
            assertTrue(findings.violations().stream()
                            .filter(v -> v.detector().contains("CompletableFutureCompletionLeak"))
                            .anyMatch(v -> v.message().contains("36 uncompleted CompletableFuture(s)")),
                    "six put and six computeIfAbsent futures are still in the map, six added and twelve from "
                            + "addAll in the queue and six in the slots, and nothing completes them. Findings were: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
