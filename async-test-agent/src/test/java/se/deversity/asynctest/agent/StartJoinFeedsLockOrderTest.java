package se.deversity.asynctest.agent;

import com.example.agentfixture.StartJoinOrderBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.function.ThrowingConsumer;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.diagnostics.GradedFindings;
import se.deversity.asynctest.diagnostics.LockOrderValidator;
import se.deversity.asynctest.diagnostics.TrustTier;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Pins that a lock-order inversion between threads the body starts, or tasks it submits, reaches
 * {@code LockOrderValidator} (#2276), and that one a start, a join, a result or a latch keeps apart does not.
 *
 * <p>Only a worker's own nestings used to be recorded, so two threads of the code under test that
 * could deadlock each other drew nothing. Each body runs on one worker of its own, so an inversion
 * can only come from the threads and tasks it starts.
 */
@Tag("e2e")
class StartJoinFeedsLockOrderTest {

    @BeforeAll
    static void attachWithFieldWeaving() {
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

    /** Runs {@code bodies} in turn on one new bean, each on a worker of its own, and reports. */
    @SafeVarargs
    private static LockOrderValidator.LockOrderReport run(ThrowingConsumer<StartJoinOrderBean>... bodies)
            throws InterruptedException {
        AsyncTestContext context =
                new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build());
        StartJoinOrderBean bean = new StartJoinOrderBean();
        for (ThrowingConsumer<StartJoinOrderBean> body : bodies) {
            onAWorker(context, () -> body.accept(bean));
        }
        AsyncTestContext.install(context);
        try {
            return AsyncTestContext.lockOrderValidator().validateLockOrder();
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    private static void onAWorker(AsyncTestContext context, Executable body) throws InterruptedException {
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            AsyncTestContext.install(context);
            try {
                body.execute();
            } catch (Throwable thrown) { // NOPMD AvoidCatchingThrowable - asserted on the test thread
                failed.set(thrown);
            } finally {
                AsyncTestContext.uninstall();
            }
        });
        worker.start();
        worker.join();
        assertNull(failed.get(), "the body failed");
    }

    @SafeVarargs
    private static void assertSilent(ThrowingConsumer<StartJoinOrderBean>... bodies) throws InterruptedException {
        LockOrderValidator.LockOrderReport report = run(bodies);
        assertFalse(report.hasIssues(), "something keeps the two nestings apart: " + report);
    }

    @SafeVarargs
    private static void assertReported(ThrowingConsumer<StartJoinOrderBean>... bodies) throws InterruptedException {
        LockOrderValidator.LockOrderReport report = run(bodies);
        assertEquals(1, report.orderingsOnStartedThreads.size(),
                "nothing keeps the two nestings apart: " + report);
        assertTrue(report.inconsistentOrderings.isEmpty(), "no two workers took part: " + report);
        assertTrue(report.potentialDeadlockCycles.isEmpty(), "no two workers took part: " + report);
        assertEquals(List.of(TrustTier.PROMPT), report.grades().stream().map(GradedFindings.Grade::tier).toList());
    }

    @Test
    void aNestingBeforeTheStartIsKeptApart() throws InterruptedException {
        assertSilent(StartJoinOrderBean::nestsThenStarts);
    }

    @Test
    void aNestingAfterTheJoinIsKeptApart() throws InterruptedException {
        assertSilent(StartJoinOrderBean::joinsThenNests);
    }

    @Test
    void childrenStartedAndJoinedInTurnAreKeptApart() throws InterruptedException {
        assertSilent(StartJoinOrderBean::childrenInTurn);
    }

    @Test
    void aLoopThatStartsAndJoinsIsKeptApart() throws InterruptedException {
        assertSilent(StartJoinOrderBean::aLoopOfChildren);
    }

    @Test
    void aTaskSubmittedAndWaitedForIsKeptApart() throws InterruptedException {
        assertSilent(StartJoinOrderBean::submitsAndGets);
    }

    /** A pool that says it has terminated has ended every task (#2278). */
    @Test
    void aPoolPolledUntilItTerminatedKeepsThemApart() throws InterruptedException {
        assertSilent(StartJoinOrderBean::pollsUntilThePoolTerminated);
    }

    @Test
    void aChildSeenToHaveEndedIsKeptApart() throws InterruptedException {
        assertSilent(StartJoinOrderBean::pollsUntilTheChildEnded);
    }

    @Test
    void aLatchKeepsThemApart() throws InterruptedException {
        assertSilent(StartJoinOrderBean::aLatchBetween);
    }

    @Test
    void aTimedJoinThatReturnedInTimeKeepsThemApart() throws InterruptedException {
        assertSilent(StartJoinOrderBean::aTimedJoin);
    }

    @Test
    void aTimedGetThatReturnedInTimeKeepsThemApart() throws InterruptedException {
        assertSilent(StartJoinOrderBean::aTimedGet);
    }

    @Test
    void siblingsUnderOneGateAreKeptApart() throws InterruptedException {
        assertSilent(StartJoinOrderBean::siblingsUnderOneGate);
    }

    /** The caller waits for the work under the lock, so another caller's work cannot run beside it. */
    @Test
    void workWaitedForUnderTheCallersLockIsKeptApart() throws InterruptedException {
        assertSilent(StartJoinOrderBean::aTaskUnderTheCallersLockForward,
                StartJoinOrderBean::aTaskUnderTheCallersLockReverse);
        assertSilent(StartJoinOrderBean::aChildUnderTheCallersLockForward,
                StartJoinOrderBean::aChildUnderTheCallersLockReverse);
        assertSilent(StartJoinOrderBean::aGrandchildUnderTheCallersLockForward,
                StartJoinOrderBean::aGrandchildUnderTheCallersLockReverse);
    }

    /** The lock was given back before either child nested, so it keeps nobody out. */
    @Test
    void workStartedUnderALockLongGoneIsReported() throws InterruptedException {
        assertReported(StartJoinOrderBean::startedUnderALockLongGoneForward,
                StartJoinOrderBean::startedUnderALockLongGoneReverse);
    }

    @Test
    void timerTasksOfTwoTimersAreReported() throws InterruptedException {
        assertReported(StartJoinOrderBean::aTimerTaskForward, StartJoinOrderBean::aTimerTaskReverse);
    }

    /** One hold covers both children, so it does not keep them from each other. */
    @Test
    void childrenOfOneHolderAreReported() throws InterruptedException {
        assertReported(StartJoinOrderBean::siblingsOfOneHolder);
    }

    /** A notify or a signal keeps them apart, whether the other thread waited for it or came late (#2278). */
    @Test
    void aSignalUnderALockKeepsThemApart() throws InterruptedException {
        assertSilent(StartJoinOrderBean::aNotifyBetween);
        assertSilent(StartJoinOrderBean::aNotifyNobodyWaitedFor);
        assertSilent(StartJoinOrderBean::aNotifyAndANestingInside);
        assertSilent(StartJoinOrderBean::aSignalBetween);
        assertSilent(StartJoinOrderBean::aSignalNobodyWaitedFor);
        assertSilent(StartJoinOrderBean::aNotifyAndThenAStart);
    }

    @Test
    void aSignalThatSaysNothingOfTheNestingIsReported() throws InterruptedException {
        assertReported(StartJoinOrderBean::aNotifyTheOtherNeverHears);
        assertReported(StartJoinOrderBean::aNotifyBeforeTheNesting);
    }

    @Test
    void aResultGotByAnotherThreadKeepsThemApart() throws InterruptedException {
        assertSilent(StartJoinOrderBean::aResultGotByAnotherThread);
    }

    /** Two functions of one completed future can run at once (#2279). */
    @Test
    void twoStageFunctionsAreReported() throws InterruptedException {
        assertReported(StartJoinOrderBean::twoStages);
    }

    /** Two elements of one parallel stream can run at once; two streams in turn cannot (#2279). */
    @Test
    void aParallelStreamIsHeard() throws InterruptedException {
        assertReported(StartJoinOrderBean::aParallelStream);
        assertSilent(StartJoinOrderBean::oneParallelStreamAfterAnother);
        assertSilent(StartJoinOrderBean::eitherSideOfASort);
    }

    @Test
    void stagesThatFollowEachOtherAreKeptApart() throws InterruptedException {
        assertSilent(StartJoinOrderBean::chainedStages);
        assertSilent(StartJoinOrderBean::aStageRegisteredByAnotherThread);
    }

    @Test
    void aStageWaitedForUnderTheCallersLockIsKeptApart() throws InterruptedException {
        assertSilent(StartJoinOrderBean::aStageUnderTheCallersLockForward,
                StartJoinOrderBean::aStageUnderTheCallersLockReverse);
        assertSilent(StartJoinOrderBean::aStageInsideATaskUnderTheCallersLockForward,
                StartJoinOrderBean::aStageInsideATaskUnderTheCallersLockReverse);
    }

    /** What a thread runs while it waits is no part of the task that waits, so nothing guards it (#2289). */
    @Test
    void aStageRunWhileATaskWaitsIsNotGuardedByItsLock() throws InterruptedException {
        assertReported(StartJoinOrderBean::aStageATaskRunsWhileItWaits,
                StartJoinOrderBean::aStageUnderTheCallersLockReverse);
    }

    @Test
    void twoChildrenThatCanOverlapAreReported() throws InterruptedException {
        assertReported(StartJoinOrderBean::siblings);
    }

    @Test
    void aParentThatGoesOnBesideItsChildIsReported() throws InterruptedException {
        assertReported(StartJoinOrderBean::parentAndChild);
    }

    @Test
    void twoTasksOfOnePoolAreReported() throws InterruptedException {
        assertReported(StartJoinOrderBean::twoTasks);
    }

    /** Two workers of one run start the same body at once, so one's child meets the other's nesting. */
    @Test
    void twoWorkersInOneBodyAreStillReported() throws InterruptedException {
        LockOrderValidator.LockOrderReport report =
                run(StartJoinOrderBean::joinsThenNests, StartJoinOrderBean::joinsThenNests);
        assertEquals(1, report.orderingsOnStartedThreads.size(),
                "the child of one worker can nest while the other worker does: " + report);
    }
}
