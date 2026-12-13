package se.deversity.asynctest.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.example.agentfixture.CountingPublisher;
import com.example.agentfixture.LookalikeCounter;
import com.example.agentfixture.OverridingCounter;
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
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;

/**
 * {@link AbandonedDrainWeavingTest} with the counter as the drain class itself (#2105):
 * {@link CountingPublisher} extends {@code AtomicInteger}, so its adds are calls javac names by the
 * subclass. Before #2105 the weaver matched only the exact owner {@code AtomicInteger}, left them
 * alone, and the stalled run reported nothing.
 */
@Tag("e2e")
class AbandonedDrainSubclassWeavingTest {

    private static final int THREADS = 4;

    private static AsyncFindings findings;
    private static ExecutorService loop;
    private static ExecutorService acks;
    private static ExecutorService fixedLoop;
    private static ExecutorService fixedAcks;
    private static CountingPublisher stalled;
    private static CountingPublisher fixed;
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
        stalled = new CountingPublisher(loop, acks, 2, false);
        fixed = new CountingPublisher(fixedLoop, fixedAcks, 2, true);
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

    /**
     * A subclass's override is its own code, so a call that may reach one is never substituted: the
     * hook would run {@code AtomicInteger}'s method and skip it, even where the override is declared
     * below the call's owner.
     */
    @Test
    void aSubclassOverrideStillRuns() {
        OverridingCounter.Scaled scaled = new OverridingCounter.Scaled();
        scaled.set(3);
        assertEquals(6, scaled.read(), "a call named by a superclass of the override");
        assertEquals(6, scaled.readHere(), "a call named by the class declaring the override");
    }

    /** A class with an {@code AtomicInteger} method's name and shape that is not one is left alone. */
    @Test
    void aLookalikeCounterOutsideTheHierarchyIsLeftAlone() {
        LookalikeCounter counter = new LookalikeCounter();
        assertEquals(0, counter.bump());
        assertEquals(10, counter.bump(), "its own getAndIncrement counts by ten");
    }

    /** {@return the abandoned-drain findings that name {@code CountingPublisher}} */
    private static List<String> drainFindings() {
        return findings.violationsFrom("MissedSignal").stream()
                .map(v -> v.message() + " " + v.attributes().get("report"))
                .filter(text -> text.contains("CountingPublisher stopped draining with work still counted"))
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
            // The subclass's calls now reach every rule the AtomicInteger hooks feed; none but the
            // drain rule and the stalled publishes' futures may name the publisher (#2105 review).
            List<String> others = findings.violations().stream()
                    .filter(v -> !v.detector().startsWith("MissedSignal")
                            && !v.detector().startsWith("CompletableFutureCompletionLeak"))
                    .map(v -> v.detector() + ": " + v.message() + " " + v.attributes().get("report"))
                    .filter(text -> text.contains("CountingPublisher"))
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
