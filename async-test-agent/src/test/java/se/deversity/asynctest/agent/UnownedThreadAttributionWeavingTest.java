package se.deversity.asynctest.agent;

import com.example.agentfixture.NullingStreamPublisher;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Opted in with {@code -Dasynctest.attributeUnownedThreads=true}, a woven field access on a thread
 * no run owns counts as the run's while that run is the only one in progress (#2096): Apache CXF
 * 4.2.4's {@code HttpClientBodyPublisher.contentLength} race (#1997) read in a task that code the
 * agent does not weave hands to a pool, as the JDK's HttpClient hands a body publisher to its
 * executor. Without the property the same body reports nothing, which
 * {@code NullCheckThenDereferenceWeavingTest} pins.
 */
@Tag("e2e")
class UnownedThreadAttributionWeavingTest {

    private static final int ROUNDS = 50;
    private static final String PROPERTY = "asynctest.attributeUnownedThreads";

    private static AsyncFindings findings;
    private static final NullingStreamPublisher.OnAPool[] HANDED = new NullingStreamPublisher.OnAPool[ROUNDS];
    private static final AtomicInteger TICKETS = new AtomicInteger();
    /** Created and given tasks in this class, which the agent does not weave. */
    private static final ExecutorService UNWOVEN_POOL = Executors.newSingleThreadExecutor();

    static {
        for (int i = 0; i < ROUNDS; i++) {
            HANDED[i] = new NullingStreamPublisher.OnAPool();
        }
    }

    @BeforeAll
    static void attachWithFieldWeavingAndOptIn() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported, "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");
        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,fields=true");
        System.setProperty(PROPERTY, "true");
        findings = AsyncFindings.collect();
    }

    @AsyncTest(threads = 2, invocations = ROUNDS, detectAll = true)
    void lengthAskedInATaskUnwovenCodeHandsToAPool() throws Exception {
        int ticket = TICKETS.getAndIncrement();
        NullingStreamPublisher.OnAPool publisher = HANDED[ticket / 2];
        if (ticket % 2 == 0) {
            UNWOVEN_POOL.submit(() -> {
                for (int i = 0; i < 20; i++) {
                    try {
                        publisher.contentLength();
                    } catch (NullPointerException raced) {
                        // the defect itself
                    }
                }
            }).get();
        } else {
            publisher.close();
        }
    }

    @AfterAll
    static void thePoolThreadsReadsAreTheRuns() {
        try {
            if (findings == null) {
                return;                                       // @BeforeAll's assumption aborted: nothing ran
            }
            String field = NullingStreamPublisher.OnAPool.class.getName() + ".stream";
            assertTrue(findings.violationsFrom("AtomicityValidator").stream()
                            .map(v -> String.valueOf(v.attributes().get("report")))
                            .anyMatch(report -> report.contains(field + ": state changed between check/use")),
                    "the pool thread tests the field for null and reads through it with no lock while "
                            + "the worker nulls it under the publisher's monitor; opted in, with this run "
                            + "the only one in progress, those reads are the run's. Findings were: "
                            + findings.violations());
        } finally {
            System.clearProperty(PROPERTY);
            UNWOVEN_POOL.shutdownNow();
            if (findings != null) {
                findings.close();
            }
        }
    }
}
