package se.deversity.asynctest.agent;

import com.example.agentfixture.HandedOverBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.DetectorType;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A task that waits for another of its own pool deadlocks it however the other was handed over: here through an
 * {@code ExecutorCompletionService} around that pool (#2290), as with a plain {@code submit} (#1160).
 */
@Tag("e2e")
class CompletionServiceDeadlockWeavingTest {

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

        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,collections=true,fields=true");
        findings = AsyncFindings.collect();
    }

    @AsyncTest(threads = 2, invocations = 2, includes = DetectorType.EXECUTOR_DEADLOCK)
    void waitOnTheOnlyThread() throws ExecutionException, InterruptedException {
        ExecutorService one = Executors.newFixedThreadPool(1);
        try {
            new HandedOverBean().waitForAPieceOnItsOwnPool(one);
        } finally {
            one.shutdownNow();
        }
    }

    @AfterAll
    static void verdict() {
        try {
            assertTrue(findings.violations().stream().anyMatch(v -> v.detector().contains("ExecutorDeadlock")),
                    "the task waits for one that only its own thread can run. Findings were: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
