package se.deversity.asynctest.agent;

import com.example.agentfixture.StartedThreadWorkBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.function.ThrowingConsumer;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestContext;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Pins that a thread the body starts, and a task it submits, feed the detectors that used to hear
 * only a worker: thread leaks, daemon hygiene, blocking queues and the ABA problem (#2277).
 */
@Tag("e2e")
class StartedThreadsFeedDetectorsTest {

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
    }

    /** Runs {@code body} on one worker, then {@code question} with the bean's threads still held back. */
    private static boolean answer(ThrowingConsumer<StartedThreadWorkBean> body, Supplier<Boolean> question)
            throws InterruptedException {
        AsyncTestContext context =
                new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build());
        StartedThreadWorkBean bean = new StartedThreadWorkBean();
        AtomicReference<Throwable> failed = new AtomicReference<>();
        AtomicReference<Boolean> answered = new AtomicReference<>();
        Function<Executable, Thread> worker = work -> new Thread(() -> {
            AsyncTestContext.install(context);
            try {
                work.execute();
            } catch (Throwable thrown) { // NOPMD AvoidCatchingThrowable - asserted on the test thread
                failed.set(thrown);
            } finally {
                AsyncTestContext.uninstall();
            }
        });
        try {
            for (Executable work : new Executable[] {() -> body.accept(bean), () -> answered.set(question.get())}) {
                Thread thread = worker.apply(work);
                thread.setDaemon(true); // as the runner's are, so a flag inherited from one says nothing
                thread.start();
                thread.join();
            }
        } finally {
            bean.letGo();
        }
        assertNull(failed.get(), "the body failed");
        return answered.get();
    }

    private static boolean leaks() {
        return AsyncTestContext.threadLeakDetector().analyzeLeaks().hasIssues();
    }

    private static boolean undecided() {
        return AsyncTestContext.daemonThreadHygieneDetector().analyze().hasIssues();
    }

    private static boolean queues() {
        return AsyncTestContext.blockingQueueDetector().analyze().hasIssues();
    }

    private static boolean aba() {
        return AsyncTestContext.abaProblemDetector().analyzeABA().hasIssues();
    }

    @Test
    void aThreadLeftByAStartedThreadIsALeak() throws InterruptedException {
        assertTrue(answer(StartedThreadWorkBean::aThreadLeavesAThread, StartedThreadsFeedDetectorsTest::leaks));
        assertTrue(answer(StartedThreadWorkBean::aThreadLeavesAThread, StartedThreadsFeedDetectorsTest::undecided));
    }

    @Test
    void aThreadLeftByATaskIsALeak() throws InterruptedException {
        assertTrue(answer(StartedThreadWorkBean::aTaskLeavesAThread, StartedThreadsFeedDetectorsTest::leaks));
        assertTrue(answer(StartedThreadWorkBean::aTaskLeavesAThread, StartedThreadsFeedDetectorsTest::undecided));
    }

    /** The pool's own thread is a daemon because the worker is, which is not so outside the test. */
    @Test
    void aThreadLeftByAPoolThreadThatInheritedItsFlagIsUndecided() throws InterruptedException {
        assertTrue(answer(StartedThreadWorkBean::aPlainPoolThreadLeavesAThread, StartedThreadsFeedDetectorsTest::undecided));
    }

    @Test
    void aThreadAStartedThreadWaitedForIsSilent() throws InterruptedException {
        assertFalse(answer(StartedThreadWorkBean::aThreadJoinsAThread, StartedThreadsFeedDetectorsTest::leaks));
        assertFalse(answer(StartedThreadWorkBean::aThreadJoinsAThread, StartedThreadsFeedDetectorsTest::undecided));
        assertFalse(answer(StartedThreadWorkBean::aThreadLeavesADaemon, StartedThreadsFeedDetectorsTest::undecided),
                "somebody decided it is a daemon");
        assertFalse(answer(StartedThreadWorkBean::aDaemonLeavesAThread, StartedThreadsFeedDetectorsTest::undecided),
                "its parent is a daemon outside the test as well, so it is one there too");
        assertTrue(answer(StartedThreadWorkBean::aDaemonLeavesAThread, StartedThreadsFeedDetectorsTest::leaks),
                "but it was left running");
        assertFalse(answer(StartedThreadWorkBean::aVirtualThreadLeavesAThread, StartedThreadsFeedDetectorsTest::undecided),
                "a virtual thread is always a daemon");
    }

    @Test
    void anElementAStartedThreadDroppedIsReported() throws InterruptedException {
        assertTrue(answer(StartedThreadWorkBean::aThreadDropsAnElement, StartedThreadsFeedDetectorsTest::queues));
        assertFalse(answer(StartedThreadWorkBean::aThreadChecksItsOffer, StartedThreadsFeedDetectorsTest::queues));
        assertFalse(answer(StartedThreadWorkBean::aThreadFillsAQueue, StartedThreadsFeedDetectorsTest::queues),
                "a full bounded queue is backpressure");
    }

    @Test
    void aCheckAndItsActPairWithinOneStageFunctionOnly() throws InterruptedException {
        assertTrue(answer(StartedThreadWorkBean::aStageActsOnAnOvertakenCheck, StartedThreadsFeedDetectorsTest::queues));
        assertTrue(answer(StartedThreadWorkBean::aStageActsOnACheckMadeBeforeAnInlineStage,
                        StartedThreadsFeedDetectorsTest::queues),
                "a function that ran inline in between does not make it other work");
        assertFalse(answer(StartedThreadWorkBean::aStageActsAfterAnothersCheck, StartedThreadsFeedDetectorsTest::queues),
                "the later function relied on no check");
    }

    @Test
    void aValueAStartedThreadSwappedOutAndBackIsReported() throws InterruptedException {
        assertTrue(answer(StartedThreadWorkBean::aThreadSwapsOutAndBack, StartedThreadsFeedDetectorsTest::aba));
        assertFalse(answer(StartedThreadWorkBean::aThreadSwapsBeforeTheRead, StartedThreadsFeedDetectorsTest::aba));
    }

    @Test
    void aTaskIsJudgedByItsOwnReadOnly() throws InterruptedException {
        assertTrue(answer(StartedThreadWorkBean::aTaskSwapsWhatItRead, StartedThreadsFeedDetectorsTest::aba));
        assertFalse(answer(StartedThreadWorkBean::aTaskSwapsWhatTheBodyRead, StartedThreadsFeedDetectorsTest::aba),
                "the value it swapped was read after it came back, on another thread");
    }

    /** A stage function has no task id, so its loan tells it from the next one (#2280). */
    @Test
    void aStageIsJudgedByItsOwnReadOnly() throws InterruptedException {
        assertTrue(answer(StartedThreadWorkBean::aStageSwapsWhatItRead, StartedThreadsFeedDetectorsTest::aba),
                "a function that ran inline in between does not make it other work");
        assertFalse(answer(StartedThreadWorkBean::aStageSwapsWhatTheBodyRead, StartedThreadsFeedDetectorsTest::aba),
                "the value it swapped was read after it came back, on another thread");
    }

    @Test
    void aTaskRunOnTheWorkerItselfIsPartOfTheBody() throws InterruptedException {
        assertTrue(answer(StartedThreadWorkBean::aCallerRunTaskSwapsWhatTheBodyRead, StartedThreadsFeedDetectorsTest::aba));
    }
}
