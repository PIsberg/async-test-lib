package se.deversity.asynctest.agent;

import com.example.agentfixture.PollOneQueueBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;

import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * An isEmpty check, then a poll whose result is used untested, is the check-then-act #1249 reports
 * for a remove (#1278); the same pair with the result tested for null is the safe take and stays
 * silent. Both workers of a round meet between the check and the poll, so the second always takes
 * a job its check never saw. Each shape runs on its own queue type, which is what tells the reports
 * apart, through a {@code Queue}-typed and a {@code BlockingQueue}-typed reference, which two
 * different weaver tables substitute.
 */
@Tag("e2e")
class UncheckedPollWeavingEndToEndTest {

    private static final int THREADS = 2;

    private static AsyncFindings findings;

    private static final PollOneQueueBean UNCHECKED =
            new PollOneQueueBean(new ConcurrentLinkedQueue<>(), 1_000);
    private static final PollOneQueueBean CHECKED =
            new PollOneQueueBean(new ConcurrentLinkedDeque<>(), 1_000);
    private static final PollOneQueueBean BLOCKING_UNCHECKED =
            new PollOneQueueBean(new LinkedBlockingQueue<>(), 1_000);
    private static final PollOneQueueBean BLOCKING_CHECKED =
            new PollOneQueueBean(new LinkedBlockingDeque<>(), 1_000);

    private static final PollOneQueueBean UNCHECKED_CLOSED =
            PollOneQueueBean.ofCloseables(new java.util.concurrent.ArrayBlockingQueue<>(1_000), 1_000);

    private static final PollOneQueueBean UNCHECKED_IN_A_CATCH =
            PollOneQueueBean.ofCloseables(new java.util.concurrent.LinkedTransferQueue<>(), 1_000);

    private static final PollOneQueueBean UNCHECKED_THEN_INTERRUPTED = PollOneQueueBean.ofThreads(
            new java.util.concurrent.PriorityBlockingQueue<>(11, java.util.Comparator.comparingInt(System::identityHashCode)),
            1_000);

    private static final CyclicBarrier BETWEEN = new CyclicBarrier(THREADS);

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

        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,collections=true");
        findings = AsyncFindings.collect();
    }

    private static void meet() {
        try {
            BETWEEN.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (BrokenBarrierException | TimeoutException e) {
            throw new IllegalStateException("a worker did not reach the poll", e);
        }
    }

    @AsyncTest(threads = THREADS, invocations = 10, detectAll = true)
    void uncheckedPoll() {
        UNCHECKED.pollOneUnchecked(UncheckedPollWeavingEndToEndTest::meet);
    }

    @AsyncTest(threads = THREADS, invocations = 10, detectAll = true)
    void uncheckedPollThenClose() throws Exception {
        UNCHECKED_CLOSED.pollOneUncheckedAndClose(UncheckedPollWeavingEndToEndTest::meet);
    }

    @AsyncTest(threads = THREADS, invocations = 10, detectAll = true)
    void uncheckedPollInACatch() {
        UNCHECKED_IN_A_CATCH.pollOneUncheckedInACatch(UncheckedPollWeavingEndToEndTest::meet);
    }

    @AsyncTest(threads = THREADS, invocations = 10, detectAll = true)
    void uncheckedPollThenInterrupt() {
        UNCHECKED_THEN_INTERRUPTED.pollOneUncheckedAndInterrupt(UncheckedPollWeavingEndToEndTest::meet);
    }

    @AsyncTest(threads = THREADS, invocations = 10, detectAll = true)
    void checkedPoll() {
        CHECKED.pollOneChecked(UncheckedPollWeavingEndToEndTest::meet);
    }

    @AsyncTest(threads = THREADS, invocations = 10, detectAll = true)
    void uncheckedBlockingPoll() {
        BLOCKING_UNCHECKED.pollOneBlockingUnchecked(UncheckedPollWeavingEndToEndTest::meet);
    }

    @AsyncTest(threads = THREADS, invocations = 10, detectAll = true)
    void checkedBlockingPoll() {
        BLOCKING_CHECKED.pollOneBlockingChecked(UncheckedPollWeavingEndToEndTest::meet);
    }

    private static boolean isEmptyThenPollReportedOn(String queueType) {
        return findings.violationsFrom("BlockingQueue").stream()
                .map(v -> String.valueOf(v.attributes().get("report")))
                .anyMatch(report -> report.contains(queueType + "@") && report.contains("isEmpty-then-poll"));
    }

    @AfterAll
    static void bothDirectionsOnBothTables() {
        try {
            assertTrue(isEmptyThenPollReportedOn("ConcurrentLinkedQueue"),
                    "isEmpty then an untested poll on a Queue-typed reference: " + findings.violations());
            assertTrue(isEmptyThenPollReportedOn("LinkedBlockingQueue"),
                    "isEmpty then an untested poll on a BlockingQueue-typed reference: " + findings.violations());
            assertTrue(isEmptyThenPollReportedOn("ArrayBlockingQueue"),
                    "the polled job's close() hands it to a woven hook (#1986), which must not read "
                            + "as a test of it: " + findings.violations());
            assertTrue(isEmptyThenPollReportedOn("PriorityBlockingQueue"),
                    "the interrupt weaver hands the polled thread to a hook before interrupt() (#2098), "
                            + "which must not read as a test of it: " + findings.violations());
            assertTrue(isEmptyThenPollReportedOn("LinkedTransferQueue"),
                    "the catch's hook raises the stack depth; the poll analysis must still read the "
                            + "method (#1964 review): " + findings.violations());
            assertFalse(isEmptyThenPollReportedOn("ConcurrentLinkedDeque"),
                    "a poll tested for null is the safe take: " + findings.violations());
            assertFalse(isEmptyThenPollReportedOn("LinkedBlockingDeque"),
                    "a poll tested for null is the safe take, BlockingQueue-typed: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
