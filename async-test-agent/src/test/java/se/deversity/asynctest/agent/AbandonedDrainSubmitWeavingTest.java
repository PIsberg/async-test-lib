package se.deversity.asynctest.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.example.agentfixture.SubmittingPublisher;
import com.example.agentfixture.SubmittingPublisher.Via;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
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
 * {@link AbandonedDrainWeavingTest} with the drain scheduled by {@code submit} and by a zero-delay
 * {@code schedule} (#2105). Before #2105 only {@code execute} gated a drain, so both stalled
 * publishers reported nothing; the twins, whose acknowledgement reschedules the drain, stay silent.
 */
@Tag("e2e")
class AbandonedDrainSubmitWeavingTest {

    private static final int THREADS = 4;

    /** The stalled submit publisher's loop: a finding names its executor's class, so each run's is told apart. */
    static final class SubmitLoop extends java.util.concurrent.ScheduledThreadPoolExecutor {
        SubmitLoop() {
            super(1);
        }
    }

    /** The stalled schedule publisher's loop, named for the same reason. */
    static final class ScheduleLoop extends java.util.concurrent.ScheduledThreadPoolExecutor {
        ScheduleLoop() {
            super(1);
        }
    }

    private static AsyncFindings findings;
    private static ExecutorService acks;
    private static ScheduledExecutorService submitLoop;
    private static ScheduledExecutorService scheduleLoop;
    private static ScheduledExecutorService fixedLoop;
    private static SubmittingPublisher submitted;
    private static SubmittingPublisher scheduled;
    private static SubmittingPublisher fixedSubmitted;
    private static SubmittingPublisher fixedScheduled;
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
        acks = Executors.newSingleThreadExecutor();
        submitLoop = new SubmitLoop();
        scheduleLoop = new ScheduleLoop();
        fixedLoop = Executors.newSingleThreadScheduledExecutor();
        // Acknowledgements come back half a second late, as a broker's would over a slow link: a
        // round's burst of publishes then always fills the first window before an acknowledgement
        // could reopen it, so exactly two are sent however the threads are scheduled. Immediate
        // acknowledgements let a publish that arrived after one came back through as well, and a
        // JDK 25 CI run counted 6 timeouts instead of 12 (2026-12-15).
        java.util.concurrent.Executor lateAcks =
                java.util.concurrent.CompletableFuture.delayedExecutor(500, TimeUnit.MILLISECONDS, acks);
        submitted = new SubmittingPublisher(submitLoop, Via.SUBMIT, lateAcks, 2, false);
        scheduled = new SubmittingPublisher(scheduleLoop, Via.SCHEDULE, lateAcks, 2, false);
        fixedSubmitted = new SubmittingPublisher(fixedLoop, Via.SUBMIT, acks, 2, true);
        fixedScheduled = new SubmittingPublisher(fixedLoop, Via.SCHEDULE, acks, 2, true);
    }

    @AsyncTest(threads = THREADS, invocations = 2, detectAll = true)
    void aSubmittedDrainThatNeverComesBack() throws Exception {
        awaitOrCount(submitted);
    }

    @AsyncTest(threads = THREADS, invocations = 2, detectAll = true)
    void aScheduledDrainThatNeverComesBack() throws Exception {
        awaitOrCount(scheduled);
    }

    @AsyncTest(threads = THREADS, invocations = 2, detectAll = true)
    void anAcknowledgementResubmitsTheDrain() throws ExecutionException, InterruptedException, TimeoutException {
        fixedSubmitted.publish().get(10, TimeUnit.SECONDS);
        FIXED_ACKED.incrementAndGet();
    }

    @AsyncTest(threads = THREADS, invocations = 2, detectAll = true)
    void anAcknowledgementReschedulesTheDrain() throws ExecutionException, InterruptedException, TimeoutException {
        fixedScheduled.publish().get(10, TimeUnit.SECONDS);
        FIXED_ACKED.incrementAndGet();
    }

    private static void awaitOrCount(SubmittingPublisher publisher) throws Exception {
        try {
            publisher.publish().get(1_500, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            TIMED_OUT.incrementAndGet();
        }
    }

    /** {@return the abandoned-drain findings that name {@code SubmittingPublisher}} */
    private static List<String> drainFindings() {
        return findings.violationsFrom("MissedSignal").stream()
                .map(v -> v.message() + " " + v.attributes().get("report"))
                .filter(text -> text.contains("SubmittingPublisher stopped draining with work still counted"))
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
                            + "woven submit or schedule did not gate the drain; a third is a finding from "
                            + "a fixed run, which is a false positive. Findings were: " + findings.violations());
            assertEquals(1, drains.stream().filter(d -> d.contains(" on SubmitLoop ")).count(),
                    "the submitted drain is named once: " + drains);
            assertEquals(1, drains.stream().filter(d -> d.contains(" on ScheduleLoop ")).count(),
                    "the scheduled drain is named once: " + drains);
        } finally {
            findings.close();
            acks.shutdownNow();
            submitLoop.shutdownNow();
            scheduleLoop.shutdownNow();
            fixedLoop.shutdownNow();
        }
    }
}
