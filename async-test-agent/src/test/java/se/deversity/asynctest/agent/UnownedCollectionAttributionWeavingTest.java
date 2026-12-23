package se.deversity.asynctest.agent;

import com.example.agentfixture.UnownedPoolCache;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;

import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Opted in with {@code -Dasynctest.attributeUnownedThreads=true}, the collection hooks' detectors see
 * a thread no run owns while the run is the only one in progress (#2253), as the field detectors do
 * since #2096: a get-then-put on a {@code ConcurrentHashMap} made only in tasks that code the agent
 * does not weave hands to a pool is reported, and its {@code computeIfAbsent} twin is not.
 *
 * <p>Own class, because {@code selfAttach} is at most once per JVM; {@code forkEvery=1} gives it its
 * own JVM.
 */
@Tag("e2e")
class UnownedCollectionAttributionWeavingTest {

    private static final int ROUNDS = 30;
    private static final String PROPERTY = "asynctest.attributeUnownedThreads";
    private static final String DETECTOR = "NonAtomicConcurrentMapUpdateDetector";

    private static AsyncFindings findings;
    private static final UnownedPoolCache BROKEN = new UnownedPoolCache(true);
    private static final UnownedPoolCache CORRECT = new UnownedPoolCache(false);
    private static final AtomicInteger TICKETS = new AtomicInteger();
    /** Created and given tasks in this class, which the agent does not weave. */
    private static final ExecutorService UNWOVEN_POOL = Executors.newFixedThreadPool(2);

    @BeforeAll
    static void attachWithCollectionWeavingAndOptIn() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported, "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");
        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,collections=true");
        System.setProperty(PROPERTY, "true");
        findings = AsyncFindings.collect();
    }

    /** One round's two pool tasks meet here, so both fill the miss at once. */
    private static final CyclicBarrier[] MEET = new CyclicBarrier[2 * ROUNDS];

    static {
        for (int i = 0; i < MEET.length; i++) {
            MEET[i] = new CyclicBarrier(2);
        }
    }

    private static void fillOnThePool(UnownedPoolCache cache, int offset) throws Exception {
        int ticket = TICKETS.getAndIncrement();
        CyclicBarrier meet = MEET[offset + (ticket % (2 * ROUNDS)) / 2];
        String key = "k" + (ticket / 2);
        UNWOVEN_POOL.submit(() -> {
            meet.await();
            return cache.getOrCreate(key);
        }).get();
    }

    @AsyncTest(threads = 2, invocations = ROUNDS, detectAll = true)
    void aMissFilledInTasksUnwovenCodeHandsToAPool() throws Exception {
        fillOnThePool(BROKEN, 0);
    }

    @AsyncTest(threads = 2, invocations = ROUNDS, detectAll = true)
    void aMissFilledWithComputeIfAbsentInThoseTasks() throws Exception {
        fillOnThePool(CORRECT, 0);
    }

    @AfterAll
    static void thePoolThreadsMapCallsAreTheRuns() {
        try {
            if (findings == null) {
                return;                                       // @BeforeAll's assumption aborted: nothing ran
            }
            List<String> reports = findings.violationsFrom(DETECTOR).stream()
                    .map(v -> String.valueOf(v.attributes().get("report"))).toList();
            assertTrue(reports.stream().anyMatch(r -> r.contains("UnownedPoolCache.getOrCreate")
                            && r.contains("get-then-put")),
                    "two pool threads both missed and both put; opted in, with this run the only one in "
                            + "progress, those calls are the run's. Findings were: " + findings.violations());
            List<String> findingsLines = reports.stream().flatMap(String::lines)
                    .filter(line -> line.startsWith("  - ")).toList();
            assertFalse(findingsLines.stream().anyMatch(line -> line.contains("getOrCreateAtomically")),
                    "computeIfAbsent fills once: " + findingsLines);
        } finally {
            System.clearProperty(PROPERTY);
            UNWOVEN_POOL.shutdownNow();
            if (findings != null) {
                findings.close();
            }
        }
    }
}
