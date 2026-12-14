package se.deversity.asynctest.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.example.agentfixture.SwappingPublisher;
import com.example.agentfixture.SwappingPublisher.Via;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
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
 * {@link AbandonedDrainWeavingTest} with a drain that takes its work off through a swap (#2105): a
 * {@code compareAndSet} loop, and {@code updateAndGet}. Before #2105 neither take reached the drain
 * gate, which was never taken from and stayed unjudged, so both stalled publishers reported
 * nothing; the twins, whose acknowledgement reschedules the drain, stay silent.
 */
@Tag("e2e")
class AbandonedDrainSwapWeavingTest {

    private static final int THREADS = 4;

    /** The compareAndSet publisher's loop: a finding names its executor's class, so each run's is told apart. */
    static final class CasLoop extends ThreadPoolExecutor {
        CasLoop() {
            super(1, 1, 0, TimeUnit.MILLISECONDS, new java.util.concurrent.LinkedBlockingQueue<>());
        }
    }

    /** The update publisher's loop, named for the same reason. */
    static final class UpdateLoop extends ThreadPoolExecutor {
        UpdateLoop() {
            super(1, 1, 0, TimeUnit.MILLISECONDS, new java.util.concurrent.LinkedBlockingQueue<>());
        }
    }

    private static AsyncFindings findings;
    private static ExecutorService casAcks;
    private static ExecutorService updateAcks;
    private static ExecutorService fixedAcks;
    private static ExecutorService casLoop;
    private static ExecutorService updateLoop;
    private static ExecutorService fixedLoop;
    private static SwappingPublisher swapped;
    private static SwappingPublisher updated;
    private static SwappingPublisher fixedSwapped;
    private static SwappingPublisher fixedUpdated;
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
        casAcks = Executors.newSingleThreadExecutor();
        updateAcks = Executors.newSingleThreadExecutor();
        fixedAcks = Executors.newSingleThreadExecutor();
        casLoop = new CasLoop();
        updateLoop = new UpdateLoop();
        fixedLoop = Executors.newSingleThreadExecutor();
        swapped = new SwappingPublisher(casLoop, Via.CAS, casAcks, 2, false);
        updated = new SwappingPublisher(updateLoop, Via.UPDATE, updateAcks, 2, false);
        fixedSwapped = new SwappingPublisher(fixedLoop, Via.CAS, fixedAcks, 2, true);
        fixedUpdated = new SwappingPublisher(fixedLoop, Via.UPDATE, fixedAcks, 2, true);
    }

    @AsyncTest(threads = THREADS, invocations = 2, detectAll = true)
    void aCompareAndSetDrainThatNeverComesBack() throws Exception {
        awaitOrCount(swapped);
    }

    @AsyncTest(threads = THREADS, invocations = 2, detectAll = true)
    void anUpdateDrainThatNeverComesBack() throws Exception {
        awaitOrCount(updated);
    }

    @AsyncTest(threads = THREADS, invocations = 2, detectAll = true)
    void anAcknowledgementReschedulesTheCompareAndSetDrain()
            throws ExecutionException, InterruptedException, TimeoutException {
        fixedSwapped.publish().get(10, TimeUnit.SECONDS);
        FIXED_ACKED.incrementAndGet();
    }

    @AsyncTest(threads = THREADS, invocations = 2, detectAll = true)
    void anAcknowledgementReschedulesTheUpdateDrain()
            throws ExecutionException, InterruptedException, TimeoutException {
        fixedUpdated.publish().get(10, TimeUnit.SECONDS);
        FIXED_ACKED.incrementAndGet();
    }

    private static void awaitOrCount(SwappingPublisher publisher) throws Exception {
        try {
            publisher.publish().get(1_500, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            TIMED_OUT.incrementAndGet();
        }
    }

    /** {@return the abandoned-drain findings that name {@code SwappingPublisher}} */
    private static List<String> drainFindings() {
        return findings.violationsFrom("MissedSignal").stream()
                .map(v -> v.message() + " " + v.attributes().get("report"))
                .filter(text -> text.contains("SwappingPublisher stopped draining with work still counted"))
                .toList();
    }

    @AfterAll
    static void bothDirectionsHold() {
        try {
            assertEquals(12, TIMED_OUT.get(), "two publishes fit each first window and the other six "
                    + "of each stalled publisher wait forever, or the fixture no longer reproduces the stall");
            assertEquals(THREADS * 4, FIXED_ACKED.get(), "the fix completes every publish");
            List<String> drains = drainFindings();
            assertEquals(2, drains.size(),
                    "each stalled publisher's run must name its drain once. A missing finding means the "
                            + "drain's woven swap or update was not read as a take; a third is a finding from "
                            + "a fixed run, which is a false positive. Findings were: " + findings.violations());
            assertEquals(1, drains.stream().filter(d -> d.contains(" on CasLoop ")).count(),
                    "the compareAndSet drain is named once: " + drains);
            assertEquals(1, drains.stream().filter(d -> d.contains(" on UpdateLoop ")).count(),
                    "the update drain is named once: " + drains);
        } finally {
            findings.close();
            casAcks.shutdownNow();
            updateAcks.shutdownNow();
            fixedAcks.shutdownNow();
            casLoop.shutdownNow();
            updateLoop.shutdownNow();
            fixedLoop.shutdownNow();
        }
    }
}
