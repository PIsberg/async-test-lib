package se.deversity.asynctest.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.example.agentfixture.LongCountingPublisher;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;

/**
 * {@link AbandonedDrainSubclassWeavingTest} with a counter class that extends {@code AtomicLong}
 * (#2105): {@link LongCountingPublisher}'s adds are calls javac names by the subclass. Before, the
 * weaver resolved subclasses of {@code AtomicInteger} only, left them alone, and the stalled run
 * reported nothing.
 */
@Tag("e2e")
class AbandonedDrainLongSubclassWeavingTest {

    private static final int THREADS = 4;

    private static AsyncFindings findings;
    private static ExecutorService loop;
    private static ExecutorService acks;
    private static ExecutorService fixedLoop;
    private static ExecutorService fixedAcks;
    private static LongCountingPublisher stalled;
    private static LongCountingPublisher fixed;
    private static final AtomicInteger TIMED_OUT = new AtomicInteger();
    private static final AtomicInteger FIXED_ACKED = new AtomicInteger();

    @BeforeAll
    static void attach() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported,
                "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");

        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,fields=true,collections=true");
        findings = AsyncFindings.collect();
        loop = Executors.newSingleThreadExecutor();
        acks = Executors.newSingleThreadExecutor();
        fixedLoop = Executors.newSingleThreadExecutor();
        fixedAcks = Executors.newSingleThreadExecutor();
        stalled = new LongCountingPublisher(loop, acks, 2, false);
        fixed = new LongCountingPublisher(fixedLoop, fixedAcks, 2, true);
    }

    @AsyncTest(threads = THREADS, invocations = 2, detectAll = true)
    void publishesPastAFullWindowWaitForADrainThatNeverComes() throws Exception {
        try {
            stalled.publish().get(1_500, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            TIMED_OUT.incrementAndGet();
        }
    }

    @AsyncTest(threads = THREADS, invocations = 2, detectAll = true)
    void anAcknowledgementReschedulesTheDrain() throws ExecutionException, InterruptedException, TimeoutException {
        fixed.publish().get(10, TimeUnit.SECONDS);
        FIXED_ACKED.incrementAndGet();
    }

    /** {@return the abandoned-drain findings that name {@code LongCountingPublisher}} */
    private static List<String> drainFindings() {
        return findings.violationsFrom("MissedSignal").stream()
                .map(v -> v.message() + " " + v.attributes().get("report"))
                .filter(text -> text.contains("LongCountingPublisher stopped draining with work still counted"))
                .toList();
    }

    @AfterAll
    static void bothDirectionsHold() {
        try {
            assertEquals(6, TIMED_OUT.get(), "two publishes fit the first window and the other six "
                    + "wait forever, or the fixture no longer reproduces the HiveMQ stall");
            assertEquals(THREADS * 2, FIXED_ACKED.get(), "the fix completes every publish");
            List<String> stalledFindings = drainFindings();
            assertEquals(1, stalledFindings.size(),
                    "the stalled publisher's run must name its drain once. A missing finding means the "
                            + "getAndIncrement or addAndGet the subclass calls on itself was not woven, or did not reach "
                            + "MissedSignalDetector; a second one is a finding from the fixed run, which "
                            + "is a false positive. Findings were: " + findings.violations());
            assertTrue(stalledFindings.get(0).contains(" holds 6,"),
                    "eight publishes, two sent by the only window: " + stalledFindings.get(0));
            // The subclass's calls now reach every rule the AtomicLong hooks feed; none but the
            // drain rule and the stalled publishes' futures may name the publisher (#2105 review).
            List<String> others = findings.violations().stream()
                    .filter(v -> !v.detector().startsWith("MissedSignal")
                            && !v.detector().startsWith("CompletableFutureCompletionLeak"))
                    .map(v -> v.detector() + ": " + v.message() + " " + v.attributes().get("report"))
                    .filter(text -> text.contains("LongCountingPublisher"))
                    .toList();
            assertEquals(List.of(), others, "another rule reported the publisher");
        } finally {
            findings.close();
            loop.shutdownNow();
            acks.shutdownNow();
            fixedLoop.shutdownNow();
            fixedAcks.shutdownNow();
        }
    }
}
