package se.deversity.asynctest.agent;

import com.example.agentfixture.NullingStreamPublisher;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestRunner;
import se.deversity.asynctest.runner.ConcurrencyRunner;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Under JUnit parallel execution {@code -Dasynctest.attributeUnownedThreads=true} is refused, for the
 * telemetry bridge as for the hooks (#2252): the CXF-shaped field race that
 * {@code UnownedThreadAttributionWeavingTest} reports through the bridge is not reported while the
 * runner is told JUnit runs in parallel, and is reported again once it is not. The flag is set the
 * way the JUnit extension sets it, around a run on the same thread.
 *
 * <p>Own class, because {@code selfAttach} is at most once per JVM; {@code forkEvery=1} gives it its
 * own JVM.
 */
@Tag("e2e")
class UnownedAttributionRefusedWeavingTest {

    private static final int ROUNDS = 50;
    private static final String PROPERTY = "asynctest.attributeUnownedThreads";
    private static final String FIELD = NullingStreamPublisher.OnAPool.class.getName() + ".stream";

    private static AsyncFindings findings;
    /** Created and given tasks in this class, which the agent does not weave. */
    private static final ExecutorService UNWOVEN_POOL = Executors.newSingleThreadExecutor();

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

    @AfterAll
    static void optOut() {
        System.clearProperty(PROPERTY);
        UNWOVEN_POOL.shutdownNow();
        if (findings != null) {
            findings.close();
        }
    }

    private static long racesReported() {
        return findings.violationsFrom("AtomicityValidator").stream()
                .map(v -> String.valueOf(v.attributes().get("report")))
                .filter(report -> report.contains(FIELD + ": state changed between check/use"))
                .count();
    }

    /** One run of the race: one worker reads the field in a task an unwoven pool runs, the other nulls it. */
    private static void raceOnAPool(boolean junitParallel) throws Throwable {
        NullingStreamPublisher.OnAPool[] handed = new NullingStreamPublisher.OnAPool[ROUNDS];
        for (int i = 0; i < ROUNDS; i++) {
            handed[i] = new NullingStreamPublisher.OnAPool();
        }
        AtomicInteger tickets = new AtomicInteger();
        AsyncTestConfig config = AsyncTestConfig.builder().threads(2).invocations(ROUNDS)
                .useVirtualThreads(false).detectAll(true).timeoutMs(60_000).licenseMockMode(true).build();
        ConcurrencyRunner.junitParallel(junitParallel);
        try {
            AsyncTestRunner.run(config, () -> {
                int ticket = tickets.getAndIncrement();
                NullingStreamPublisher.OnAPool publisher = handed[ticket / 2];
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
            });
        } finally {
            ConcurrencyRunner.junitParallel(false);
        }
    }

    @Test
    void refusedUnderParallelExecutionThenTakenOnceSerial() throws Throwable {
        long before = racesReported();
        raceOnAPool(true);
        assertEquals(before, racesReported(),
                "refused under parallel execution: the pool thread's reads are no run's: " + findings.violations());
        raceOnAPool(false);
        assertTrue(racesReported() > before,
                "serial again, the same reads are the run's (the control): " + findings.violations());
    }
}
