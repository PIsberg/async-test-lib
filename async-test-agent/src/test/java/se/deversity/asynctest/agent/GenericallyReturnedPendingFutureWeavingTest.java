package se.deversity.asynctest.agent;

import com.example.agentfixture.ReturnedPendingFutureBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A future built and returned pending by a method whose compiled return type is {@code Object}, as a
 * {@code Supplier<T>} lambda's is, is reported like one returned under its own type (#1804). Its silent
 * twin is {@link ReturnedFutureSparedWeavingTest}.
 *
 * <p>A class of its own because {@code selfAttach} is at most once per JVM and each test class gets
 * a fork of its own.
 */
@Tag("e2e")
class GenericallyReturnedPendingFutureWeavingTest {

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

    @AsyncTest(threads = 2, invocations = 3, detectAll = true)
    void theErrorPathReturnsAPendingFutureAsAnObject() {
        bean.lookupGenerically(true);
    }

    @AfterAll
    static void theFutureIsReported() {
        try {
            assertTrue(findings.violations().stream()
                            .anyMatch(v -> v.detector().contains("CompletableFutureCompletionLeak")),
                    "the lambda in lookupGenerically(true) built a future and returned it pending, and nothing completes it. "
                            + "Findings were: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
