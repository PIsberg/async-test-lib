package se.deversity.asynctest.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.example.agentfixture.WindowedPublisher;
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
 * A drain that returned with work still counted (#1950), found through the real weaver in code that
 * records nothing: {@link WindowedPublisher}, the HiveMQ client's outgoing handler in miniature.
 *
 * <p>Four publishers a round share a window of two. Without the fix the drain sends the first two,
 * finds the window full, and nothing schedules it again: the other publishes wait out their
 * timeout in every round, as the HiveMQ {@code FailoverTest} publishes did, and the report has to
 * name the drain. The twin's acknowledgement reschedules the drain and every publish completes,
 * with nothing reported.
 */
@Tag("e2e")
class AbandonedDrainWeavingTest {

    private static final int THREADS = 4;

    private static AsyncFindings findings;
    private static ExecutorService loop;
    private static ExecutorService acks;
    private static ExecutorService fixedLoop;
    private static ExecutorService fixedAcks;
    private static WindowedPublisher stalled;
    private static WindowedPublisher fixed;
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
        // Acknowledgements come back half a second late, as a broker's would over a slow link: a
        // round's burst of publishes then always fills the first window before an acknowledgement
        // could reopen it, so exactly two are sent however the threads are scheduled. Immediate
        // acknowledgements let a publish that arrived after one came back through as well, and a
        // JDK 25 CI run counted 6 timeouts instead of the expected count (2026-12-15).
        stalled = new WindowedPublisher(loop,
                java.util.concurrent.CompletableFuture.delayedExecutor(500, TimeUnit.MILLISECONDS, acks), 2, false);
        fixed = new WindowedPublisher(fixedLoop, fixedAcks, 2, true);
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

    /** {@return the abandoned-drain findings that name {@code WindowedPublisher}} */
    private static List<String> drainFindings() {
        return findings.violationsFrom("MissedSignal").stream()
                .map(v -> v.message() + " " + v.attributes().get("report"))
                .filter(text -> text.contains("WindowedPublisher stopped draining with work still counted"))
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
                            + "woven getAndIncrement, addAndGet or execute did not reach "
                            + "MissedSignalDetector; a second one is a finding from the fixed run, which "
                            + "is a false positive. Findings were: " + findings.violations());
            assertTrue(stalledFindings.get(0).contains(" holds 6,"),
                    "eight publishes, two sent by the only window: " + stalledFindings.get(0));
        } finally {
            findings.close();
            loop.shutdownNow();
            acks.shutdownNow();
            fixedLoop.shutdownNow();
            fixedAcks.shutdownNow();
        }
    }
}
